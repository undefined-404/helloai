package com.helloai.core.agent.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.core.agent.mapper.ProjectMapper;
import com.helloai.core.agent.mapper.WorkspaceMapper;
import com.helloai.core.agent.port.TaskStatePort;
import com.helloai.core.agent.runtime.workspace.Project;
import com.helloai.core.agent.runtime.workspace.Workspace;
import com.helloai.core.agent.runtime.workspace.WorkspaceLeaseService;
import com.helloai.core.agent.service.ProjectLifecycleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * {@link ProjectLifecycleService} 实现（`GT-14-F1`）。
 *
 * <p>本类只做两件事：占用检查、软删一行。真正的目录删除在
 * {@code WorkspaceRetentionService}（下一轮扫描时按「下架 ∧ 过保留期」执行）——下架接口<b>不碰磁盘</b>，
 * 这样接口是毫秒级、且删目录永远只有回收服务那一个入口（不出现第二条删除路径）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectLifecycleServiceImpl implements ProjectLifecycleService {

    private final ProjectMapper projectMapper;
    private final WorkspaceMapper workspaceMapper;
    private final WorkspaceLeaseService leaseService;
    private final TaskStatePort taskStatePort;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int retire(Long projectId) {
        if (projectId == null) {
            throw new BizException(400, "项目 id 不能为空");
        }
        // selectById 带 @TableLogic 自动补 deleted = 0 ⇒ 已下架的项目在这里查不到，正好用于报错
        Project project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new BizException(400, "项目不存在或已下架: id=" + projectId);
        }

        List<Workspace> workspaces = workspaceMapper.selectLiveByProjectId(projectId);
        for (Workspace workspace : workspaces) {
            // 先租约：它是「正在执行」的权威事实；任务状态在「终态已写、释放未落」的窗口里会说谎
            if (leaseService.findActiveByWorkspace(workspace.getId()) != null) {
                throw new BizException(400, "项目仍在执行中（工作区 " + workspace.getId()
                        + " 持有租约），请先释放或等待任务结束再下架");
            }
            if (taskStatePort.hasActiveTaskInWorkspace(workspace.getId())) {
                throw new BizException(400, "项目仍有未结束的任务（工作区 " + workspace.getId()
                        + "），下架会让它们在已被回收的目录上继续跑，请先处理这些任务");
            }
        }

        int rows = projectMapper.retireById(projectId);
        if (rows == 0) {
            // 并发下架的败者：另一个请求已经删了。这不是脏数据，直接按「已下架」报错即可
            throw new BizException(400, "项目已被下架: id=" + projectId);
        }
        log.warn("项目已下架（目录将在保留期后由回收服务删除）: projectId={}, repoUrl={}, workspaces={}",
                projectId, project.getRepoUrl(), workspaces.size());
        return workspaces.size();
    }
}
