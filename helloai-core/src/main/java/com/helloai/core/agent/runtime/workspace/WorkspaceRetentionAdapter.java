package com.helloai.core.agent.runtime.workspace;

import com.helloai.core.agent.mapper.ProjectMapper;
import com.helloai.core.agent.mapper.WorkspaceMapper;
import com.helloai.core.agent.port.WorkspaceRetentionPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * {@link WorkspaceRetentionPort} 的物理实现（`GT-14-F1`）：把三张表的事实翻译成回收侧要的四个答案。
 *
 * <p>本类不持有任何判据（判据全在 {@code WorkspaceRetentionService}），只做「读/写一条记录」——
 * 判据与读写分开，才能让每条判据单测时只换一个假实现。</p>
 */
@Slf4j
@Component
public class WorkspaceRetentionAdapter implements WorkspaceRetentionPort {

    private final ProjectMapper projectMapper;
    private final WorkspaceMapper workspaceMapper;
    private final WorkspaceLeaseService leaseService;

    public WorkspaceRetentionAdapter(ProjectMapper projectMapper,
                                     WorkspaceMapper workspaceMapper,
                                     WorkspaceLeaseService leaseService) {
        this.projectMapper = projectMapper;
        this.workspaceMapper = workspaceMapper;
        this.leaseService = leaseService;
    }

    @Override
    public WorkspaceRow findWorkspace(Long workspaceId) {
        if (workspaceId == null) {
            return null;
        }
        Workspace row = workspaceMapper.selectIncludingDeletedById(workspaceId);
        if (row == null) {
            return null;
        }
        // deleted 是 SMALLINT 映射的 Integer；null 视为未删（老数据 / 手工插入）
        boolean live = row.getDeleted() == null || row.getDeleted() == 0;
        return new WorkspaceRow(row.getProjectId(), live);
    }

    @Override
    public OffsetDateTime projectRetiredAt(Long projectId) {
        return projectId == null ? null : projectMapper.selectRetiredTimeById(projectId);
    }

    @Override
    public boolean hasActiveLease(Long workspaceId) {
        return leaseService.findActiveByWorkspace(workspaceId) != null;
    }

    @Override
    public void softDeleteWorkspace(Long workspaceId) {
        int rows = workspaceMapper.retireById(workspaceId);
        if (rows == 0) {
            // 0 行不是错误：可能是并发下架，或上一次已经落删（幂等）。留 debug 便于对时间线
            log.debug("工作区行落软删影响 0 行（已软删或不存在，幂等）: workspaceId={}", workspaceId);
            return;
        }
        log.info("工作区行已落软删（目录已回收）: workspaceId={}", workspaceId);
    }
}
