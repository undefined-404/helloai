package com.helloai.core.agent.runtime.workspace;

import com.helloai.common.config.WorkspaceSyncProperties;
import com.helloai.core.agent.mapper.WorkspaceMapper;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.agent.runtime.git.WorkspaceRepoGateway;
import com.helloai.core.system.port.TaskWorkspacePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;

/**
 * 拆解前工作区同步（`RT-3`）。
 *
 * <p>同步写 workspace 行状态 + 仓库 ref，不占 {@code workspace_lease}，不 checkout 任务分支。
 * 状态认领用 CAS：同一 workspace 同时只有一个 syncer；SYNCING 超过
 * {@code helloai.workspace.sync.stale-minutes} 后可由下一人回收。认领时间
 * {@code sync_attempted_at} 同时作为 fencing 值，旧 syncer 即使跑完也写不回新结果。</p>
 *
 * <p><b>不猜工作区</b>：带 {@code workspaceAuto} 的新任务在入口建档 / 校正；其余任务只用
 * 已绑定的 workspace，没有就返回 {@link Status#FAILED}（{@code WORKSPACE_MISSING}），
 * 不按 repoUrl 去猜一个目录或 workspace。</p>
 */
@Slf4j
@Service
public class WorkspaceSyncService {

    public enum Status {
        READY,
        /** 另一个 syncer 正持有未过期的 SYNCING；本次不执行 git。 */
        BUSY,
        FAILED,
        /** 任务没有 repoUrl —— 不属于本链路。 */
        SKIPPED
    }

    public record Result(Status status, Long workspaceId, String headSha, String errorCode, String message) {

        public boolean ok() {
            return status == Status.READY;
        }

        static Result ready(Long workspaceId, String headSha) {
            return new Result(Status.READY, workspaceId, headSha, null, "工作区已同步");
        }

        static Result failed(Long workspaceId, String errorCode, String message) {
            return new Result(Status.FAILED, workspaceId, null, errorCode, message);
        }
    }

    private final WorkspaceProvisioner workspaceProvisioner;
    private final WorkspaceMapper workspaceMapper;
    private final TaskWorkspacePort taskWorkspacePort;
    private final WorkspaceRepoGateway repoGateway;
    private final WorkspaceSyncProperties syncProperties;

    public WorkspaceSyncService(WorkspaceProvisioner workspaceProvisioner, WorkspaceMapper workspaceMapper,
                                TaskWorkspacePort taskWorkspacePort, WorkspaceRepoGateway repoGateway,
                                WorkspaceSyncProperties syncProperties) {
        this.workspaceProvisioner = workspaceProvisioner;
        this.workspaceMapper = workspaceMapper;
        this.taskWorkspacePort = taskWorkspacePort;
        this.repoGateway = repoGateway;
        this.syncProperties = syncProperties;
    }

    /**
     * 确保任务工作区仓库就位，并把 base 分支快进到远端当前 tip。
     *
     * @param taskId         任务 ID
     * @param decl           仓库声明；repoUrl 为空返回 SKIPPED
     * @param conversationId 来源会话（凭证解析）
     * @param workspaceAuto  新任务自动建档标记；false 时只使用既有绑定
     */
    public Result ensureSynced(Long taskId, RepoDeclaration decl, Long conversationId, boolean workspaceAuto) {
        if (decl == null || !decl.hasRepoUrl()) {
            return new Result(Status.SKIPPED, null, null, null, "任务未声明仓库地址");
        }
        Long workspaceId;
        String baseBranch = null;
        if (workspaceAuto) {
            WorkspaceProvisioner.Result provisioned = workspaceProvisioner.ensure(
                    taskId, decl.repoUrl(), decl.branchName(), conversationId);
            if (!provisioned.bound()) {
                return Result.failed(null, "WORKSPACE_PROVISION_FAILED", provisioned.message());
            }
            workspaceId = provisioned.workspaceId();
            baseBranch = provisioned.baseBranch();
        } else {
            workspaceId = taskWorkspacePort.findWorkspaceIdByTaskId(taskId);
            if (workspaceId == null) {
                return Result.failed(null, "WORKSPACE_MISSING",
                        "任务带 repoUrl 但未绑定项目工作区（且无 workspaceAuto 标记），不猜目录");
            }
        }
        Workspace workspace = workspaceId == null ? null : workspaceMapper.selectById(workspaceId);
        if (workspace == null) {
            return Result.failed(workspaceId, "WORKSPACE_MISSING",
                    "任务绑定的工作区不存在或已删除: workspaceId=" + workspaceId);
        }
        if (baseBranch == null || baseBranch.isBlank()) {
            baseBranch = workspace.getBaseBranch();
        }
        if (baseBranch == null || baseBranch.isBlank()) {
            return Result.failed(workspaceId, "BASE_BRANCH_MISSING",
                    "工作区未声明 base 分支: workspaceId=" + workspaceId);
        }

        OffsetDateTime claimAt = OffsetDateTime.now();
        long staleMinutes = syncProperties == null ? 10L : syncProperties.getStaleMinutes();
        if (staleMinutes <= 0) {
            staleMinutes = 10L;
        }
        int claimed;
        try {
            claimed = workspaceMapper.claimSync(workspaceId, claimAt, claimAt.minusMinutes(staleMinutes));
        } catch (RuntimeException e) {
            log.warn("工作区同步认领异常: workspaceId={}, err={}", workspaceId, e.getMessage());
            return Result.failed(workspaceId, "SYNC_STATE_ERROR",
                    "工作区同步认领失败: " + e.getMessage());
        }
        if (claimed != 1) {
            return new Result(Status.BUSY, workspaceId, null, "SYNC_BUSY",
                    "同一工作区已有同步正在执行（或认领尚未过期）: workspaceId=" + workspaceId);
        }
        try {
            RepoDeclaration syncDecl = new RepoDeclaration(decl.repoUrl(), decl.baseSha(),
                    baseBranch, decl.startFrom());
            WorkspaceRepoGateway.Result synced = repoGateway.sync(taskId, syncDecl, baseBranch);
            if (!synced.ok()) {
                markFailedQuietly(workspaceId, synced.errorCode(), synced.message(), claimAt);
                return Result.failed(workspaceId, synced.errorCode(), synced.message());
            }
            int ready = workspaceMapper.markSyncReady(workspaceId, synced.headSha(), claimAt);
            if (ready != 1) {
                log.warn("工作区同步完成写未命中认领（可能已被回收重认）: workspaceId={}, head={}",
                        workspaceId, synced.headSha());
                return Result.failed(workspaceId, "SYNC_CLAIM_LOST",
                        "同步完成时认领已失效，本次结果不写回: workspaceId=" + workspaceId);
            }
            log.info("工作区仓库已同步: workspaceId={}, baseBranch={}, head={}",
                    workspaceId, baseBranch, synced.headSha());
            return Result.ready(workspaceId, synced.headSha());
        } catch (RuntimeException e) {
            log.warn("工作区同步异常: workspaceId={}, err={}", workspaceId, e.getMessage());
            markFailedQuietly(workspaceId, "SYNC_FAILED", e.getMessage(), claimAt);
            return Result.failed(workspaceId, "SYNC_FAILED",
                    "工作区同步异常: " + e.getMessage());
        }
    }

    private void markFailedQuietly(Long workspaceId, String errorCode, String message,
                                   OffsetDateTime claimAt) {
        try {
            workspaceMapper.markSyncFailed(workspaceId, errorCode, truncate(message), claimAt);
        } catch (RuntimeException e) {
            log.warn("记录工作区同步失败状态失败（下一次认领会覆盖）: workspaceId={}, code={}, err={}",
                    workspaceId, errorCode, e.getMessage());
        }
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= 1024 ? trimmed : trimmed.substring(0, 1024);
    }
}
