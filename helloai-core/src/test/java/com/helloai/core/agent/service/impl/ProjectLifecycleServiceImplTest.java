package com.helloai.core.agent.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.core.agent.mapper.ProjectMapper;
import com.helloai.core.agent.mapper.WorkspaceMapper;
import com.helloai.core.agent.port.TaskStatePort;
import com.helloai.core.agent.runtime.workspace.Project;
import com.helloai.core.agent.runtime.workspace.Workspace;
import com.helloai.core.agent.runtime.workspace.WorkspaceLease;
import com.helloai.core.agent.runtime.workspace.WorkspaceLeaseService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 项目下架（`GT-14-F1`）单测。
 *
 * <p>本类的失败形态是<b>跨用户</b>的：下架一个被多个用户共用的仓库，会让所有人的
 * {@code workspace-{W}} 在保留期后被回收。所以除了「能下架」，重点钉<b>拒绝</b>那两条——
 * 且必须断言「拒绝时没调用软删」，否则一个「先删再检查」的实现也能让前半段断言全绿
 * （判据 32：断言要落在会因该条件而改变的分支上）。</p>
 */
@DisplayName("ProjectLifecycleService（GT-14-F1 项目下架）")
@ExtendWith(MockitoExtension.class)
class ProjectLifecycleServiceImplTest {

    @Mock
    private ProjectMapper projectMapper;
    @Mock
    private WorkspaceMapper workspaceMapper;
    @Mock
    private WorkspaceLeaseService leaseService;
    @Mock
    private TaskStatePort taskStatePort;

    @InjectMocks
    private ProjectLifecycleServiceImpl service;

    @Test
    @DisplayName("无占用的项目 ⇒ 软删一行并回显受影响工作区数")
    void retiresIdleProject() {
        when(projectMapper.selectById(7L)).thenReturn(project(7L));
        when(workspaceMapper.selectLiveByProjectId(7L)).thenReturn(List.of(workspace(70L), workspace(71L)));
        when(projectMapper.retireById(7L)).thenReturn(1);

        int affected = service.retire(7L);

        assertThat(affected).isEqualTo(2);
        verify(projectMapper).retireById(7L);
    }

    @Test
    @DisplayName("项目不存在或已下架 ⇒ 400，且不碰软删")
    void rejectsMissingProject() {
        when(projectMapper.selectById(7L)).thenReturn(null);

        assertThatThrownBy(() -> service.retire(7L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("项目不存在或已下架");
        verify(projectMapper, never()).retireById(anyLong());
    }

    @Test
    @DisplayName("并发下架的败者（软删 0 行）⇒ 400，不假装成功")
    void rejectsConcurrentRetire() {
        when(projectMapper.selectById(7L)).thenReturn(project(7L));
        when(workspaceMapper.selectLiveByProjectId(7L)).thenReturn(List.of());
        when(projectMapper.retireById(7L)).thenReturn(0);

        assertThatThrownBy(() -> service.retire(7L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已被下架");
    }

    @Test
    @DisplayName("★工作区仍持租约 ⇒ 400 且未软删（先拦后删，不是先删后拦）")
    void rejectsProjectWithActiveLease() {
        when(projectMapper.selectById(7L)).thenReturn(project(7L));
        when(workspaceMapper.selectLiveByProjectId(7L)).thenReturn(List.of(workspace(70L)));
        when(leaseService.findActiveByWorkspace(70L)).thenReturn(new WorkspaceLease());

        assertThatThrownBy(() -> service.retire(7L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("仍在执行中");
        verify(projectMapper, never()).retireById(anyLong());
        // 租约占用的项目连「有没有非终态任务」都不用再问——顺序本身就是口径
        verify(taskStatePort, never()).hasActiveTaskInWorkspace(any());
    }

    @Test
    @DisplayName("★工作区仍有非终态任务（但无租约）⇒ 400 且未软删")
    void rejectsProjectWithActiveTask() {
        when(projectMapper.selectById(7L)).thenReturn(project(7L));
        when(workspaceMapper.selectLiveByProjectId(7L)).thenReturn(List.of(workspace(70L)));
        // 无租约走 Mock 缺省（null），此处只造「有未结束任务」
        when(taskStatePort.hasActiveTaskInWorkspace(70L)).thenReturn(true);

        assertThatThrownBy(() -> service.retire(7L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("未结束的任务");
        verify(projectMapper, never()).retireById(anyLong());
    }

    @Test
    @DisplayName("多基线项目必须逐条检查：第二条基线上有任务同样拒删")
    void checksEveryWorkspaceOfProject() {
        when(projectMapper.selectById(7L)).thenReturn(project(7L));
        when(workspaceMapper.selectLiveByProjectId(7L)).thenReturn(List.of(workspace(70L), workspace(71L)));
        // 第一条干净、第二条有任务：只查「任一条」的实现会放行。
        // 两条都要显式桩：Mockito 严格模式对「同方法不同参数」的未覆盖调用会直接报错
        when(taskStatePort.hasActiveTaskInWorkspace(70L)).thenReturn(false);
        when(taskStatePort.hasActiveTaskInWorkspace(71L)).thenReturn(true);

        assertThatThrownBy(() -> service.retire(7L)).isInstanceOf(BizException.class);
        verify(projectMapper, never()).retireById(anyLong());
    }

    private static Project project(Long id) {
        Project project = new Project();
        project.setId(id);
        project.setRepoUrl("https://git.example.com/o/r");
        return project;
    }

    private static Workspace workspace(Long id) {
        Workspace workspace = new Workspace();
        workspace.setId(id);
        return workspace;
    }
}
