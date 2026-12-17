package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.TaskTimelinePort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 主任务交付分支收口：让远端只留下 {@code helloai/t{taskId}} 这一条长期交付分支。
 *
 * <p>子任务执行者分支是隔离/审查用的临时 branch：审核通过并发布到任务分支后删除；
 * 未合入/被打回的尝试先推归档 tag（{@code helloai-archive/...}）再到删除远端分支。
 * 任何一步失败都保留远端分支并写失败时间线，不把“清理失败”伪装成清理成功。</p>
 *
 * <p>任务终态（{@code HUMAN_ACCEPTED / DONE}）另有一次兜底扫：覆盖之前清理失败、历史遗留
 * 或只有平台本地 ref 的执行者分支。扫描由 helloai-job 的定时任务触发；本轮失败写任务
 * context 状态并允许有限次重试。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GitExecutorBranchCleanupService {

    /** task.context 的清理状态键；job 按这几个键捞待办。 */
    public static final String STATUS_KEY = "gitExecutorBranchCleanupStatus";
    public static final String ATTEMPTS_KEY = "gitExecutorBranchCleanupAttempts";
    public static final String ERROR_KEY = "gitExecutorBranchCleanupError";
    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";
    public static final int MAX_RETRY_ATTEMPTS = 5;

    private static final int ERROR_MAX_CHARS = 600;

    private final GitProperties gitProperties;
    private final GitWorkspaceLocator workspaceLocator;
    private final GitRemoteGateway remoteGateway;
    private final GitCredentialBindingService gitCredentialBindingService;
    private final TaskTimelinePort taskTimelinePort;
    private final GitTaskContextPort gitTaskContextPort;

    /** 单轮任务终态兜底清扫统计。 */
    public record SweepReport(int scanned, int cleanedBranches, int failedBranches) {
        public boolean isEmpty() {
            return scanned == 0;
        }
    }

    /** 单个任务终态清理结果（cleaned/failed 计的是被清理或失败的 ref，不是任务数）。 */
    public record TaskCleanupResult(boolean ok, int cleanedBranches, int failedBranches, String message) {
    }

    /**
     * 任务收尾时登记“待清理”。只对声明了仓库的 git 任务写入；非 git 任务零副作用。
     *
     * <p>写 context 而不直接在收尾路径上跑 fetch/push：收尾可能是同步 API 路径，网络动作
     * 交后台 job；登记的 PENDING 即使进程崩溃，也会被下一轮 job 重新捞到。</p>
     */
    public void requestCleanup(Long taskId) {
        if (taskId == null || !gitProperties.isEnabled()) {
            return;
        }
        Map<String, Object> context = gitTaskContextPort.findContext(taskId);
        if (context == null || !RepoDeclaration.fromContext(context).hasRepoUrl()) {
            return;
        }
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put(STATUS_KEY, STATUS_PENDING);
        patch.put(ATTEMPTS_KEY, 0);
        patch.put(ERROR_KEY, "");
        gitTaskContextPort.patchContext(taskId, patch);
    }

    /**
     * 定时任务入口：扫 pending/failed 且未超过重试上限的已收尾 git 任务。
     *
     * <p>每一轮都对单任务做幂等清理；远端已不存在的分支视为成功。失败时写 FAILED 与错误，
     * 由 SQL 的 attempts 上限封顶，避免凭证/权限这类不可自愈错误无限打远端。</p>
     */
    public SweepReport sweepPending(int limit) {
        if (limit <= 0 || !gitProperties.isEnabled()) {
            return new SweepReport(0, 0, 0);
        }
        List<Long> taskIds = gitTaskContextPort.listTasksPendingExecutorBranchCleanup(limit);
        if (taskIds == null || taskIds.isEmpty()) {
            return new SweepReport(0, 0, 0);
        }
        int cleaned = 0;
        int failed = 0;
        for (Long taskId : taskIds) {
            try {
                TaskCleanupResult result = cleanupTask(taskId);
                cleaned += result.cleanedBranches();
                failed += result.failedBranches();
            } catch (Exception e) {
                failed++;
                Map<String, Object> context = gitTaskContextPort.findContext(taskId);
                int attempts = intValue(context == null ? null : context.get(ATTEMPTS_KEY));
                Map<String, Object> patch = new LinkedHashMap<>();
                patch.put(STATUS_KEY, STATUS_FAILED);
                patch.put(ATTEMPTS_KEY, attempts + 1);
                patch.put(ERROR_KEY, abbreviate(e.getClass().getSimpleName() + ": " + e.getMessage()));
                gitTaskContextPort.patchContext(taskId, patch);
                recordTaskFailure(taskId, "sweep", e.getClass().getSimpleName() + ": " + e.getMessage());
                log.warn("执行者分支兜底清理异常: taskId={}, err={}", taskId, e.toString());
            }
        }
        return new SweepReport(taskIds.size(), cleaned, failed);
    }

    /**
     * 对一个已收尾 git 任务做完整兜底清理：远端和平台本地执行者分支都尽量收掉。
     *
     * <p>任务分支本身永远不删；只处理 {@code helloai/t{taskId}-s...-a{n}}。
     * 有任一 ref 清理失败就整体记 FAILED，供 job 有限重试与人工看时间线。</p>
     */
    public TaskCleanupResult cleanupTask(Long taskId) {
        Map<String, Object> context = gitTaskContextPort.findContext(taskId);
        if (context == null) {
            return new TaskCleanupResult(false, 0, 0, "任务 context 不可读，无法清理执行者分支");
        }
        int attempts = intValue(context.get(ATTEMPTS_KEY));
        TaskCleanupResult result = cleanupTaskBranches(taskId, context);
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put(ATTEMPTS_KEY, attempts + 1);
        patch.put(STATUS_KEY, result.ok() ? STATUS_DONE : STATUS_FAILED);
        patch.put(ERROR_KEY, result.ok() ? "" : abbreviate(result.message()));
        gitTaskContextPort.patchContext(taskId, patch);
        return result;
    }

    private TaskCleanupResult cleanupTaskBranches(Long taskId, Map<String, Object> context) {
        if (!gitProperties.isEnabled()) {
            return new TaskCleanupResult(true, 0, 0, "git 能力未启用，跳过执行者分支清理");
        }
        if (!RepoDeclaration.fromContext(context).hasRepoUrl()) {
            return new TaskCleanupResult(true, 0, 0, "非 git 任务，无需清理执行者分支");
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            String message = "无法定位任务仓库目录，无法清理执行者分支: taskId=" + taskId;
            recordTaskFailure(taskId, "workspace", message);
            return new TaskCleanupResult(false, 0, 1, message);
        }
        CredentialsProvider override = boundProvider(context);
        GitRemoteGateway.FetchResult fetched = remoteGateway.fetchInto(repoDir, override);
        if (!fetched.ok()) {
            String message = "清理前 fetch 失败: " + fetched.message();
            recordTaskFailure(taskId, "fetch", message);
            return new TaskCleanupResult(false, 0, 1, message);
        }
        String taskBranch = BranchNaming.task(taskId);
        String taskTip = fetched.remoteRefs().get(taskBranch);
        if (taskTip == null) {
            taskTip = refSha(repoDir, taskBranch);
        }
        if (taskTip == null) {
            String message = "无法确定任务分支 tip，拒绝清理执行者分支: " + taskBranch;
            recordTaskFailure(taskId, "task_branch", message);
            return new TaskCleanupResult(false, 0, 1, message);
        }

        int cleaned = 0;
        int failed = 0;
        List<String> errors = new ArrayList<>();

        // 1) 远端执行者分支：已合入的直接删；未合入/被打回的先推归档 tag 再删。
        for (Map.Entry<String, String> entry : fetched.remoteRefs().entrySet()) {
            String branchName = entry.getKey();
            BranchNaming.Parsed parsed = BranchNaming.parse(branchName).orElse(null);
            if (parsed == null || !parsed.executor() || parsed.taskId() != taskId) {
                continue;
            }
            String sourceSha = entry.getValue();
            boolean ok;
            if (isAncestor(repoDir, sourceSha, taskTip)) {
                ok = deleteMergedRemote(taskId, parsed.subTaskId(), repoDir, branchName, sourceSha,
                        taskBranch, taskTip, override);
            } else {
                ok = archiveAndDeleteRemote(taskId, parsed.subTaskId(), repoDir, branchName, sourceSha,
                        taskBranch, taskTip, override);
            }
            if (ok) {
                cleaned++;
            } else {
                failed++;
                errors.add(branchName + " 远端清理失败");
            }
        }

        // 2) 平台本地执行者分支：内部 LLM 的 a{n} 通常只存在本地，任务终态也要收掉。
        for (Map.Entry<String, String> entry : localExecutorBranches(repoDir, taskId).entrySet()) {
            String branchName = entry.getKey();
            String localSha = entry.getValue();
            BranchNaming.Parsed parsed = BranchNaming.parse(branchName).orElse(null);
            if (parsed == null || !parsed.executor() || parsed.taskId() != taskId) {
                continue;
            }
            boolean ok;
            if (isAncestor(repoDir, localSha, taskTip)) {
                ok = deleteLocalBranchRef(repoDir, branchName, localSha);
                if (!ok) {
                    recordCleanupFailure(taskId, parsed.subTaskId(), branchName, localSha,
                            taskBranch, taskTip, "local_delete", "删除本地执行者分支失败", "LOCAL");
                }
            } else {
                ok = archiveAndDeleteLocal(taskId, parsed.subTaskId(), repoDir, branchName, localSha,
                        taskBranch, taskTip, override);
            }
            if (ok) {
                cleaned++;
            } else {
                failed++;
                errors.add(branchName + " 本地清理失败");
            }
        }

        if (failed == 0) {
            log.info("执行者分支兜底清理完成: taskId={}, cleanedRefs={}", taskId, cleaned);
            return new TaskCleanupResult(true, cleaned, 0, "cleaned=" + cleaned);
        }
        String message = "执行者分支兜底清理未全部成功（失败 " + failed + " 个）: "
                + String.join("; ", errors);
        recordTaskFailure(taskId, "sweep", message);
        return new TaskCleanupResult(false, cleaned, failed, message);
    }

    /**
     * 发布成功后的即时清理：只当远端执行者分支 tip 确实是已发布任务分支的祖先时才删除。
     *
     * <p>失败只写时间线，不回滚已成功的候选发布（代码已经安全在任务分支上）；任务终态兜底
     * 会再次尝试。内部 LLM 的本地执行者分支没有远端 ref，本方法自然跳过。</p>
     */
    public void cleanupMergedAttempt(Long taskId, Long subTaskId, String branchName,
                                     String publishedSha, CredentialsProvider override) {
        if (taskId == null || branchName == null
                || !GitPublishPolicy.isExecutorBranch(branchName) || !gitProperties.isEnabled()) {
            return;
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            recordCleanupFailure(taskId, subTaskId, branchName, null, BranchNaming.task(taskId),
                    publishedSha, "workspace", "无法定位任务仓库目录", "REMOTE");
            return;
        }
        GitRemoteGateway.FetchResult fetched = remoteGateway.fetchInto(repoDir, override);
        if (!fetched.ok()) {
            recordCleanupFailure(taskId, subTaskId, branchName, null, BranchNaming.task(taskId),
                    publishedSha, "fetch", "清理前 fetch 失败: " + fetched.message(), "REMOTE");
            return;
        }
        String sourceSha = fetched.remoteRefs().get(branchName);
        if (sourceSha == null) {
            // 内部 LLM 的 a{n} 通常只在本地 exec clone；任务终态兜底统一清本地 ref。
            return;
        }
        if (!isAncestor(repoDir, sourceSha, publishedSha)) {
            recordCleanupFailure(taskId, subTaskId, branchName, sourceSha, BranchNaming.task(taskId),
                    publishedSha, "merge_guard",
                    "执行者分支 tip 不是已发布任务分支的祖先，拒绝删除", "REMOTE");
            return;
        }
        String taskBranch = BranchNaming.task(taskId);
        boolean ok = deleteMergedRemote(taskId, subTaskId, repoDir, branchName, sourceSha,
                taskBranch, publishedSha, override);
        if (!ok) {
            log.warn("发布后即时清理执行者分支失败（任务终态兜底将重试）: taskId={}, branch={}",
                    taskId, branchName);
        }
    }

    /**
     * 审核驳回/核验未通过后：远端执行者分支未合入，先归档再删除；归档失败则保留分支。
     */
    public void archiveRejectedAttempt(Long taskId, Long subTaskId, String branchName,
                                       CredentialsProvider override) {
        if (taskId == null || branchName == null
                || !GitPublishPolicy.isExecutorBranch(branchName) || !gitProperties.isEnabled()) {
            return;
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            recordCleanupFailure(taskId, subTaskId, branchName, null, BranchNaming.task(taskId),
                    null, "workspace", "无法定位任务仓库目录", "REMOTE");
            return;
        }
        GitRemoteGateway.FetchResult fetched = remoteGateway.fetchInto(repoDir, override);
        if (!fetched.ok()) {
            recordCleanupFailure(taskId, subTaskId, branchName, null, BranchNaming.task(taskId),
                    null, "fetch", "归档前 fetch 失败: " + fetched.message(), "REMOTE");
            return;
        }
        String sourceSha = fetched.remoteRefs().get(branchName);
        if (sourceSha == null) {
            return; // 远端无分支（内部 LLM/执行者尚未 push），本地 ref 由任务终态兜底处理
        }
        String taskBranch = BranchNaming.task(taskId);
        String taskTip = fetched.remoteRefs().get(taskBranch);
        if (taskTip == null) {
            taskTip = refSha(repoDir, taskBranch);
        }
        if (taskTip == null) {
            recordCleanupFailure(taskId, subTaskId, branchName, sourceSha, taskBranch, null,
                    "task_branch", "无法确定任务分支 tip，拒绝归档删除", "REMOTE");
            return;
        }
        if (isAncestor(repoDir, sourceSha, taskTip)) {
            deleteMergedRemote(taskId, subTaskId, repoDir, branchName, sourceSha,
                    taskBranch, taskTip, override);
        } else {
            archiveAndDeleteRemote(taskId, subTaskId, repoDir, branchName, sourceSha,
                    taskBranch, taskTip, override);
        }
    }

    private boolean deleteMergedRemote(Long taskId, Long subTaskId, Path repoDir, String branchName,
                                       String sourceSha, String taskBranch, String taskTip,
                                       CredentialsProvider override) {
        GitRemoteGateway.DeleteBranchResult deleted =
                remoteGateway.deleteRemoteBranch(repoDir, branchName, override);
        if (!deleted.ok()) {
            recordCleanupFailure(taskId, subTaskId, branchName, sourceSha, taskBranch, taskTip,
                    "delete_remote", deleted.message(), "REMOTE");
            return false;
        }
        recordEvent(taskId, subTaskId, TimelineEventCode.GIT_EXECUTOR_BRANCH_CLEANED,
                payload("scope", "REMOTE", "sourceBranch", branchName, "sourceSha", sourceSha,
                        "taskBranch", taskBranch, "publishedSha", taskTip,
                        "deleteStatus", deleted.status().name(), "message", deleted.message()));
        return true;
    }

    private boolean archiveAndDeleteRemote(Long taskId, Long subTaskId, Path repoDir, String branchName,
                                           String sourceSha, String taskBranch, String taskTip,
                                           CredentialsProvider override) {
        String tag = BranchNaming.archiveTag(branchName);
        GitRemoteGateway.ArchiveTagResult archived =
                remoteGateway.pushArchiveTag(repoDir, tag, sourceSha, override);
        if (!archived.ok()) {
            recordCleanupFailure(taskId, subTaskId, branchName, sourceSha, taskBranch, taskTip,
                    "archive_tag", archived.message(), "REMOTE");
            return false;
        }
        GitRemoteGateway.DeleteBranchResult deleted =
                remoteGateway.deleteRemoteBranch(repoDir, branchName, override);
        if (!deleted.ok()) {
            recordCleanupFailure(taskId, subTaskId, branchName, sourceSha, taskBranch, taskTip,
                    "delete_after_archive", deleted.message(), "REMOTE");
            return false;
        }
        recordEvent(taskId, subTaskId, TimelineEventCode.GIT_EXECUTOR_BRANCH_ARCHIVED,
                payload("scope", "REMOTE", "sourceBranch", branchName, "sourceSha", sourceSha,
                        "archiveTag", tag, "taskBranch", taskBranch, "taskTip", taskTip,
                        "deleteStatus", deleted.status().name(), "message", archived.message()));
        return true;
    }

    private boolean archiveAndDeleteLocal(Long taskId, Long subTaskId, Path repoDir, String branchName,
                                          String localSha, String taskBranch, String taskTip,
                                          CredentialsProvider override) {
        String tag = BranchNaming.archiveTag(branchName);
        GitRemoteGateway.ArchiveTagResult archived =
                remoteGateway.pushArchiveTag(repoDir, tag, localSha, override);
        if (!archived.ok()) {
            recordCleanupFailure(taskId, subTaskId, branchName, localSha, taskBranch, taskTip,
                    "archive_local_tag", archived.message(), "LOCAL");
            return false;
        }
        if (!deleteLocalBranchRef(repoDir, branchName, localSha)) {
            recordCleanupFailure(taskId, subTaskId, branchName, localSha, taskBranch, taskTip,
                    "delete_local_after_archive", "删除本地执行者分支失败", "LOCAL");
            return false;
        }
        recordEvent(taskId, subTaskId, TimelineEventCode.GIT_EXECUTOR_BRANCH_ARCHIVED,
                payload("scope", "LOCAL", "sourceBranch", branchName, "sourceSha", localSha,
                        "archiveTag", tag, "taskBranch", taskBranch, "taskTip", taskTip,
                        "message", archived.message()));
        return true;
    }

    private boolean deleteLocalBranchRef(Path repoDir, String branchName, String expectedSha) {
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            String fullName = Constants.R_HEADS + branchName;
            if (fullName.equals(repository.getFullBranch())) {
                return false;
            }
            Ref before = repository.exactRef(fullName);
            if (before == null || before.getObjectId() == null
                    || !expectedSha.equals(before.getObjectId().getName())) {
                return false;
            }
            // 调用方已经通过 ancestor 校验（已合入）或先推了归档 tag（未合入）；这里是纯本地
            // 临时 branch 收口，使用 JGit BranchDeleteCommand。必须回读 ref 确认真不存在，
            // 不能只看命令没抛异常。
            git.branchDelete().setBranchNames(branchName).setForce(true).call();
            return repository.exactRef(fullName) == null;
        } catch (Exception e) {
            log.warn("删除本地执行者分支异常: dir={}, branch={}, err={}",
                    repoDir, branchName, e.toString());
            return false;
        }
    }

    private Map<String, String> localExecutorBranches(Path repoDir, Long taskId) {
        Map<String, String> result = new LinkedHashMap<>();
        try (Git git = Git.open(repoDir.toFile())) {
            for (Ref ref : git.getRepository().getRefDatabase().getRefsByPrefix(Constants.R_HEADS)) {
                String full = ref.getName();
                if (full == null || !full.startsWith(Constants.R_HEADS) || ref.getObjectId() == null) {
                    continue;
                }
                String shortName = full.substring(Constants.R_HEADS.length());
                BranchNaming.Parsed parsed = BranchNaming.parse(shortName).orElse(null);
                if (parsed != null && parsed.executor() && parsed.taskId() == taskId) {
                    result.put(shortName, ref.getObjectId().getName());
                }
            }
        } catch (Exception e) {
            log.warn("列出本地执行者分支失败: dir={}, err={}", repoDir, e.toString());
        }
        return result;
    }

    private boolean isAncestor(Path repoDir, String ancestorSha, String descendantSha) {
        if (ancestorSha == null || descendantSha == null) {
            return false;
        }
        try (Git git = Git.open(repoDir.toFile());
             RevWalk walk = new RevWalk(git.getRepository())) {
            RevCommit ancestor = walk.parseCommit(ObjectId.fromString(ancestorSha));
            RevCommit descendant = walk.parseCommit(ObjectId.fromString(descendantSha));
            return walk.isMergedInto(ancestor, descendant);
        } catch (Exception e) {
            log.debug("判断提交祖先失败（按未合入 fail-close）: dir={}, ancestor={}, descendant={}, err={}",
                    repoDir, ancestorSha, descendantSha, e.toString());
            return false;
        }
    }

    private String refSha(Path repoDir, String branchName) {
        try (Git git = Git.open(repoDir.toFile())) {
            ObjectId id = git.getRepository().resolve(Constants.R_HEADS + branchName);
            return id == null ? null : id.getName();
        } catch (Exception e) {
            return null;
        }
    }

    private CredentialsProvider boundProvider(Map<String, Object> context) {
        if (gitCredentialBindingService == null || context == null) {
            return null;
        }
        try {
            String repoUrl = RepoDeclaration.fromContext(context).repoUrl();
            Object raw = context.get("conversationId");
            if (repoUrl == null || raw == null) {
                return null;
            }
            Long conversationId = raw instanceof Number number
                    ? number.longValue() : Long.valueOf(String.valueOf(raw).trim());
            GitCredentialBindingService.Bound bound =
                    gitCredentialBindingService.resolve(conversationId, null, repoUrl);
            if (bound == null) {
                return null;
            }
            String username = bound.username() == null || bound.username().isBlank()
                    ? "oauth2" : bound.username().trim();
            return new UsernamePasswordCredentialsProvider(username, bound.token());
        } catch (Exception e) {
            log.warn("解析会话级 Git 凭证失败（清理按全局凭据处理）: err={}", e.getMessage());
            return null;
        }
    }

    private void recordCleanupFailure(Long taskId, Long subTaskId, String branchName, String sourceSha,
                                      String taskBranch, String taskTip, String stage,
                                      String reason, String scope) {
        recordEvent(taskId, subTaskId, TimelineEventCode.GIT_EXECUTOR_BRANCH_CLEANUP_FAILED,
                payload("scope", scope, "branch", branchName, "sourceSha", sourceSha,
                        "taskBranch", taskBranch, "taskTip", taskTip, "stage", stage,
                        "reason", reason));
    }

    private void recordTaskFailure(Long taskId, String stage, String reason) {
        recordEvent(taskId, null, TimelineEventCode.GIT_EXECUTOR_BRANCH_CLEANUP_FAILED,
                payload("scope", "TASK", "stage", stage, "reason", reason));
    }

    private void recordEvent(Long taskId, Long subTaskId, TimelineEventCode code, Map<String, Object> payload) {
        if (taskTimelinePort == null) {
            return;
        }
        try {
            taskTimelinePort.recordEvent(taskId, subTaskId, code.code(), AgentRole.SYSTEM, null, payload);
        } catch (Exception e) {
            log.warn("写执行者分支清理时间线失败（不吞清理结果，返回给上层 job/日志）: "
                    + "taskId={}, code={}, err={}", taskId, code.code(), e.getMessage());
        }
    }

    private static Map<String, Object> payload(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (pairs[i] != null) {
                map.put(String.valueOf(pairs[i]), pairs[i + 1]);
            }
        }
        return map;
    }

    private static int intValue(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw != null) {
            try {
                return Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException ignored) {
                // JSON 脏值按 0 处理，交给重试上限兜底
            }
        }
        return 0;
    }

    private static String abbreviate(String message) {
        if (message == null) {
            return "";
        }
        return message.length() <= ERROR_MAX_CHARS
                ? message : message.substring(0, ERROR_MAX_CHARS) + "...";
    }
}
