package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 拆解前工作区仓库通道（`RT-3`）：clone / fetch / base 分支 fast-forward 都收口在这里。
 *
 * <p>本类是 {@link GitRepoProvisioner} 与 {@link GitRemoteGateway} 的组合：clone 复用既有
 * 幂等实现，fetch 复用远端网关；本类只增加「把本地 base 分支快进到远端 base」这一段。
 * 它不感知任务派发 / 审核，也不 checkout 任务分支；默认不 force。</p>
 *
 * <p><b>只更新 ref，不改工作树</b>：工作区可能在排队的执行任务旁被共享，拆解同步只占
 * {@code workspace} 行状态、不占 {@code workspace_lease}，因此不能把工作树当成可随意
 * checkout 的私有目录。Recon 从对象库读提交树，不需要工作树；后续执行走独立 exec clone。</p>
 */
@Component
public class WorkspaceRepoGateway {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceRepoGateway.class);

    public enum Status {
        /** 仓库已就位且 base 分支已快进到远端目标。 */
        SYNCED,
        /** 仓库 / base 分支不可用或更新失败。 */
        FAILED
    }

    public record Result(Status status, String headSha, String errorCode, String message) {

        public boolean ok() {
            return status == Status.SYNCED;
        }

        static Result synced(String headSha) {
            return new Result(Status.SYNCED, headSha, null, "工作区 base 分支已就绪");
        }

        static Result failed(String errorCode, String message) {
            return new Result(Status.FAILED, null, errorCode, message);
        }
    }

    private final GitRepoProvisioner provisioner;
    private final GitRemoteGateway remoteGateway;

    public WorkspaceRepoGateway(GitRepoProvisioner provisioner, GitRemoteGateway remoteGateway) {
        this.provisioner = provisioner;
        this.remoteGateway = remoteGateway;
    }

    /**
     * 确保工作区仓库在位，并把 base 分支快进到远端当前 tip。
     *
     * @param taskId    任务 ID（凭证解析 / 工作区定位）
     * @param decl      仓库声明（repoUrl 必填；branchName 应已由调用方设为 workspace base）
     * @param baseBranch 工作区 base 分支短名
     */
    public Result sync(Long taskId, RepoDeclaration decl, String baseBranch) {
        if (decl == null || !decl.hasRepoUrl()) {
            return Result.failed("REPO_MISSING", "任务未声明仓库地址（context.repoUrl）");
        }
        if (baseBranch == null || baseBranch.isBlank()) {
            return Result.failed("BASE_BRANCH_MISSING", "工作区未声明 base 分支");
        }
        GitRepoProvisioner.Result ensured = provisioner.ensureRepo(taskId, decl);
        if (!ensured.ok()) {
            return Result.failed(codeOf(ensured.status()), ensured.message());
        }
        Path repoDir = ensured.repoDir();
        if (repoDir == null) {
            return Result.failed("REPO_UNAVAILABLE", "仓库已就位但目录为空: " + decl.repoUrl());
        }
        CredentialsProvider override = provisioner.taskCredentials(taskId, decl.repoUrl());
        GitRemoteGateway.FetchResult fetched = remoteGateway.fetchInto(repoDir, override);
        if (!fetched.ok()) {
            return Result.failed(fetchCode(fetched), fetched.message());
        }
        String remoteSha = fetched.remoteRefs().get(baseBranch);
        if (remoteSha == null || remoteSha.isBlank()) {
            return Result.failed("BRANCH_NOT_FOUND",
                    "远端不存在 base 分支: " + baseBranch + "（repo=" + decl.repoUrl() + "）");
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            ObjectId remoteId = ObjectId.fromString(remoteSha);
            Ref local = repository.exactRef(Constants.R_HEADS + baseBranch);
            if (local == null) {
                return updateRef(repository, baseBranch, remoteId, remoteSha, false);
            }
            ObjectId localId = local.getObjectId();
            if (localId.equals(remoteId)) {
                return Result.synced(remoteSha);
            }
            try (RevWalk walk = new RevWalk(repository)) {
                RevCommit localCommit = walk.parseCommit(localId);
                RevCommit remoteCommit = walk.parseCommit(remoteId);
                if (!walk.isMergedInto(localCommit, remoteCommit)) {
                    return Result.failed("DIVERGED",
                            "工作区 base 分支与远端分叉，拒绝 force 覆盖: " + baseBranch
                                    + " local=" + localId.name() + " remote=" + remoteSha);
                }
            }
            return updateRef(repository, baseBranch, remoteId, remoteSha, true);
        } catch (IOException | RuntimeException e) {
            log.warn("工作区 base 分支快进失败: taskId={}, branch={}, cause={}",
                    taskId, baseBranch, e.toString());
            return Result.failed("LOCAL_UPDATE_FAILED", "工作区 base 分支更新失败: " + e.getMessage());
        }
    }

    private static Result updateRef(Repository repository, String baseBranch, ObjectId remoteId,
                                    String remoteSha, boolean existed) {
        RefUpdate update;
        try {
            update = repository.updateRef(Constants.R_HEADS + baseBranch);
        } catch (IOException e) {
            return Result.failed("LOCAL_UPDATE_FAILED", "创建 base 分支 ref 更新器失败: " + e.getMessage());
        }
        update.setNewObjectId(remoteId);
        update.setForceUpdate(false);
        update.setRefLogMessage(existed ? "workspace sync base fast-forward"
                : "workspace sync base branch", false);
        RefUpdate.Result result;
        try {
            result = update.update();
        } catch (IOException e) {
            return Result.failed("LOCAL_UPDATE_FAILED", "更新 base 分支 ref 失败: " + e.getMessage());
        }
        boolean accepted = existed
                ? result == RefUpdate.Result.FAST_FORWARD || result == RefUpdate.Result.NO_CHANGE
                : result == RefUpdate.Result.NEW || result == RefUpdate.Result.NO_CHANGE;
        if (!accepted) {
            return Result.failed("LOCAL_UPDATE_FAILED",
                    "base 分支 ref 更新被拒绝: " + baseBranch + " result=" + result);
        }
        return Result.synced(remoteSha);
    }

    private static String codeOf(GitRepoProvisioner.Status status) {
        if (status == GitRepoProvisioner.Status.REJECTED) {
            return "REPO_REJECTED";
        }
        if (status == GitRepoProvisioner.Status.SKIPPED) {
            return "GIT_DISABLED";
        }
        if (status == GitRepoProvisioner.Status.FAILED) {
            return "CLONE_FAILED";
        }
        return "REPO_UNAVAILABLE";
    }

    private static String fetchCode(GitRemoteGateway.FetchResult fetched) {
        return fetched.kind() == null ? "FETCH_FAILED" : "FETCH_" + fetched.kind().name();
    }
}
