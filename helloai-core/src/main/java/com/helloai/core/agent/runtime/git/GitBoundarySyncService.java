package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.ManualInterventionReasons;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.TaskContextKeys;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.SubTaskCommandPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.port.TaskDeliveryStatePort;
import com.helloai.core.agent.port.TaskTimelinePort;
import com.helloai.core.agent.service.AgentService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 子任务边界上的 git 收口（`GT-8` / `GT-12A` / `GT-12B` / `B4-2` 候选集成）。
 *
 * <p>B4-2 起审核通过前在独立 integration clone 中合并出候选提交，候选验收与审核都绑定
 * 同一 {@code candidateSha}；审核通过后才在任务锁内做四值闸门、FF 任务分支与无 force 发布。
 * 审核/验收失败只阻塞交付，不回退任务分支（不调用 {@code rollbackTaskBranch}）。</p>
 */
@Component
public class GitBoundarySyncService {

    private static final Logger log = LoggerFactory.getLogger(GitBoundarySyncService.class);

    public static final String REASON_MERGE_FAILED = ManualInterventionReasons.GIT_MERGE_FAILED;
    public static final String REASON_PUBLISH_FAILED = ManualInterventionReasons.GIT_PUBLISH_FAILED;
    public static final String REASON_ADVANCE_BLOCKED = ManualInterventionReasons.GIT_WORKSPACE_ADVANCE_BLOCKED;
    public static final String REASON_ACCEPTANCE_FAILED = ManualInterventionReasons.GIT_ACCEPTANCE_FAILED;
    public static final String REASON_ACCEPTANCE_ENV_UNAVAILABLE =
            ManualInterventionReasons.GIT_ACCEPTANCE_ENV_UNAVAILABLE;
    public static final String REASON_ACCEPTANCE_NOT_DECLARED =
            ManualInterventionReasons.GIT_ACCEPTANCE_NOT_DECLARED;
    public static final String REASON_DELIVERY_MISMATCH =
            ManualInterventionReasons.GIT_DELIVERY_MISMATCH;
    public static final String REASON_TASK_LOCK_TIMEOUT = GitTaskLockService.REASON_TASK_LOCK_TIMEOUT;

    public static final String KEY_AUDIT_BASE = "gitAuditBase";
    public static final String KEY_PUBLISHED = "gitPublished";
    public static final String CANDIDATE_WORK_DIR = AcceptanceVerifier.CANDIDATE_WORK_DIR;
    public static final String KEY_CANDIDATE_BASE_MOVED = "CANDIDATE_BASE_MOVED";

    /** FIX-7：复杂多文件任务的候选 patch 需足够展示全部 changed view/API；仍保留上限防 prompt 失控。 */
    private static final int CANDIDATE_DIFF_MAX_CHARS = 64_000;
    /** FIX-7：patch 被截断时补入候选 changed 文件正文的总预算，避免大任务的关键文件只能重传。 */
    private static final int CANDIDATE_FILE_CONTENT_MAX_CHARS = 96_000;
    private static final int COMMIT_LIST_MAX = 30;

    private final GitProperties gitProperties;
    private final GitWorkspaceLocator workspaceLocator;
    private final GitRemoteGateway remoteGateway;
    private final GitMergeCoordinator mergeCoordinator;
    private final ExecutorBranchService branchService;
    private final SubTaskQueryPort subTaskQueryPort;
    private final SubTaskCommandPort subTaskCommandPort;
    private final TaskTimelinePort taskTimelinePort;
    private final AcceptanceVerifier acceptanceVerifier;
    private final GitTaskContextPort gitTaskContextPort;
    private final GitCredentialBindingService gitCredentialBindingService;
    private final TaskDeliveryStatePort taskDeliveryStatePort;
    /** 判定外部执行者：外部提交只在远端，不能用内部 LLM 的 exec clone 作候选源。 */
    private final AgentService agentService;
    /** FIX：发布成功后的执行者分支即时清理；任务终态另由 lifecycle + job 兜底。 */
    private final GitExecutorBranchCleanupService gitExecutorBranchCleanupService;

    public GitBoundarySyncService(GitProperties gitProperties,
                                  GitWorkspaceLocator workspaceLocator,
                                  GitRemoteGateway remoteGateway,
                                  GitMergeCoordinator mergeCoordinator,
                                  ExecutorBranchService branchService,
                                  SubTaskQueryPort subTaskQueryPort,
                                  SubTaskCommandPort subTaskCommandPort,
                                  TaskTimelinePort taskTimelinePort,
                                  AcceptanceVerifier acceptanceVerifier) {
        this(gitProperties, workspaceLocator, remoteGateway, mergeCoordinator, branchService,
                subTaskQueryPort, subTaskCommandPort, taskTimelinePort, acceptanceVerifier,
                null, null, null, null, null);
    }

    public GitBoundarySyncService(GitProperties gitProperties,
                                  GitWorkspaceLocator workspaceLocator,
                                  GitRemoteGateway remoteGateway,
                                  GitMergeCoordinator mergeCoordinator,
                                  ExecutorBranchService branchService,
                                  SubTaskQueryPort subTaskQueryPort,
                                  SubTaskCommandPort subTaskCommandPort,
                                  TaskTimelinePort taskTimelinePort,
                                  AcceptanceVerifier acceptanceVerifier,
                                  GitTaskContextPort gitTaskContextPort,
                                  GitCredentialBindingService gitCredentialBindingService,
                                  TaskDeliveryStatePort taskDeliveryStatePort) {
        this(gitProperties, workspaceLocator, remoteGateway, mergeCoordinator, branchService,
                subTaskQueryPort, subTaskCommandPort, taskTimelinePort, acceptanceVerifier,
                gitTaskContextPort, gitCredentialBindingService, taskDeliveryStatePort, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GitBoundarySyncService(GitProperties gitProperties,
                                  GitWorkspaceLocator workspaceLocator,
                                  GitRemoteGateway remoteGateway,
                                  GitMergeCoordinator mergeCoordinator,
                                  ExecutorBranchService branchService,
                                  SubTaskQueryPort subTaskQueryPort,
                                  SubTaskCommandPort subTaskCommandPort,
                                  TaskTimelinePort taskTimelinePort,
                                  AcceptanceVerifier acceptanceVerifier,
                                  GitTaskContextPort gitTaskContextPort,
                                  GitCredentialBindingService gitCredentialBindingService,
                                  TaskDeliveryStatePort taskDeliveryStatePort,
                                  AgentService agentService,
                                  GitExecutorBranchCleanupService gitExecutorBranchCleanupService) {
        this.gitProperties = gitProperties;
        this.workspaceLocator = workspaceLocator;
        this.remoteGateway = remoteGateway;
        this.mergeCoordinator = mergeCoordinator;
        this.branchService = branchService;
        this.subTaskQueryPort = subTaskQueryPort;
        this.subTaskCommandPort = subTaskCommandPort;
        this.taskTimelinePort = taskTimelinePort;
        this.acceptanceVerifier = acceptanceVerifier;
        this.gitTaskContextPort = gitTaskContextPort;
        this.gitCredentialBindingService = gitCredentialBindingService;
        this.taskDeliveryStatePort = taskDeliveryStatePort;
        this.agentService = agentService;
        this.gitExecutorBranchCleanupService = gitExecutorBranchCleanupService;
    }

    public record Result(Outcome outcome, String message, String headSha, boolean published) {
        public boolean ok() {
            return outcome == Outcome.NOT_GIT_TASK || outcome == Outcome.NOTHING_TO_SYNC
                    || outcome == Outcome.ALREADY_SYNCED || outcome == Outcome.MERGED_AND_PUBLISHED
                    || outcome == Outcome.CANDIDATE_READY;
        }
    }

    public enum Outcome {
        NOT_GIT_TASK,
        NOTHING_TO_SYNC,
        CANDIDATE_READY,
        MERGED_AND_PUBLISHED,
        ALREADY_SYNCED,
        MERGE_FAILED,
        PUBLISH_FAILED,
        ACCEPTANCE_FAILED,
        ACCEPTANCE_ENV_UNAVAILABLE,
        ACCEPTANCE_NOT_DECLARED,
        DELIVERY_MISMATCH,
        TASK_LOCK_TIMEOUT
    }

    /** 候选集成快照（审阅侧读取 task.context.gitDelivery）。 */
    public record CandidateSnapshot(String subTaskId, String baseSha, String candidateSha,
                                    String verifiedSha, String reviewedSha, String publishedSha,
                                    String sourceBranch, String candidateWorkDir, String candidateDiff,
                                    String acceptanceStatus, String reason) {
        public boolean readyForReview() {
            return DeliveryShaGate.candidateReady(candidateSha, verifiedSha, acceptanceStatus);
        }
    }

    // ------------------------------------------------------------------ 审核通过：候选门 -> FF -> 发布

    public Result onSubTaskApproved(Long subTaskId) {
        if (subTaskId == null) {
            return new Result(Outcome.NOT_GIT_TASK, "subTaskId 为空，跳过 git 收口", null, false);
        }
        if (!gitProperties.isEnabled()) {
            return new Result(Outcome.NOT_GIT_TASK, "git 能力未启用（helloai.git.enabled=false）", null, false);
        }
        SubTaskSnapshot subTask = subTaskQueryPort.findById(subTaskId);
        if (subTask == null) {
            return new Result(Outcome.NOT_GIT_TASK, "子任务不存在: " + subTaskId, null, false);
        }
        Long taskId = subTask.taskId();
        GitDispatchPayload payload = payloadOf(subTask);
        if (payload == null || payload.branchName() == null || payload.branchName().isBlank()) {
            return new Result(Outcome.NOT_GIT_TASK,
                    "子任务没有 git 派发载荷，按非 git 任务跳过合并与发布", null, false);
        }
        if (taskId == null) {
            return new Result(Outcome.NOT_GIT_TASK, "子任务未挂任务，无法定位任务分支", null, false);
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            String message = "无法定位任务仓库目录（git 未开 / 未配 workspace-root / taskId 为空）: taskId=" + taskId;
            markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message));
            return new Result(Outcome.MERGE_FAILED, message, null, false);
        }
        String taskBranch = BranchNaming.task(taskId);
        if (!GitPublishPolicy.isExecutorBranch(payload.branchName())) {
            String message = "源分支不是执行者分支，不取回也不合并: " + payload.branchName()
                    + "（只允许 helloai/t{..}-s{..}-a{n} 形态；任务分支之间不合并）"
                    + "；★" + taskBranch + " 当前不含本子任务的提交";
            markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message,
                    "sourceBranch", payload.branchName(), "taskBranch", taskBranch));
            return new Result(Outcome.MERGE_FAILED, message, null, false);
        }
        try {
            return mergeCoordinator.withTaskLock(taskId, () -> {
                Map<String, Object> evidence = existingEvidenceFor(taskId, subTaskId);
                Path integrationDir = workspaceLocator.boundIntegrationRepoDir(taskId);
                try {
                    Prepared prepared = readyPrepared(evidence, subTaskId, integrationDir);
                    boolean preparedNow = false;
                    if (prepared == null) {
                        prepared = prepareLocked(taskId, subTaskId, subTask, payload, repoDir,
                                taskBranch, evidence);
                        preparedNow = true;
                    }
                    if (!prepared.ok()) {
                        if (prepared.outcome() != Outcome.NOTHING_TO_SYNC) {
                            moveDeliveryStateQuietly(taskId, DeliveryState.DELIVERY_BLOCKED,
                                    "candidate_prepare_failed");
                        }
                        writeDeliveryEvidence(taskId, evidence);
                        return new Result(prepared.outcome(), prepared.message(),
                                prepared.candidateSha(), false);
                    }
                    if (preparedNow) {
                        recordReviewedShaLocked(taskId, subTaskId, prepared.candidateSha(), evidence);
                        moveDeliveryStateQuietly(taskId, DeliveryState.REVIEWING,
                                "candidate_acceptance_closed");
                    }
                    Result result = promoteLocked(taskId, subTaskId, subTask, payload, repoDir,
                            taskBranch, integrationDir, prepared, evidence);
                    if (!result.published()) {
                        moveDeliveryStateQuietly(taskId, DeliveryState.DELIVERY_BLOCKED,
                                result.outcome().name());
                    }
                    return result;
                } finally {
                    cleanupIntegrationDir(integrationDir);
                    evidence.put("integrationCleaned", true);
                    writeDeliveryEvidence(taskId, evidence);
                }
            });
        } catch (GitTaskLockService.TaskLockTimeoutException e) {
            Map<String, Object> evidence = existingEvidenceFor(taskId, subTaskId);
            evidence.put("reason", REASON_TASK_LOCK_TIMEOUT);
            evidence.put("message", e.getMessage());
            evidence.put("subTaskId", String.valueOf(subTaskId));
            writeDeliveryEvidence(taskId, evidence);
            moveDeliveryStateQuietly(taskId, DeliveryState.DELIVERY_BLOCKED, REASON_TASK_LOCK_TIMEOUT);
            markManual(subTaskId, REASON_TASK_LOCK_TIMEOUT, Map.of(
                    "message", "任务锁获取超时，不发布: " + e.getMessage(),
                    "taskBranch", taskBranch));
            return new Result(Outcome.TASK_LOCK_TIMEOUT,
                    "任务锁获取超时（" + REASON_TASK_LOCK_TIMEOUT + "），不发布", null, false);
        }
    }

    /**
     * 审核前候选准备 + 候选验收（留在任务锁内完成合并与验收；候选 clone 留给审核只读挂载）。
     * 审核完成后由 {@link #onSubTaskApproved(Long)} 做四值闸门 / FF / 发布。
     */
    public Result prepareAndVerifyForReview(Long subTaskId) {
        if (subTaskId == null) {
            return new Result(Outcome.NOT_GIT_TASK, "subTaskId 为空", null, false);
        }
        if (!gitProperties.isEnabled()) {
            return new Result(Outcome.NOT_GIT_TASK, "git 能力未启用", null, false);
        }
        SubTaskSnapshot subTask = subTaskQueryPort.findById(subTaskId);
        if (subTask == null) {
            return new Result(Outcome.NOT_GIT_TASK, "子任务不存在: " + subTaskId, null, false);
        }
        GitDispatchPayload payload = payloadOf(subTask);
        if (payload == null || payload.branchName() == null || payload.branchName().isBlank()) {
            return new Result(Outcome.NOT_GIT_TASK, "子任务没有 git 派发载荷", null, false);
        }
        Long taskId = subTask.taskId();
        if (taskId == null) {
            return new Result(Outcome.NOT_GIT_TASK, "子任务未挂任务", null, false);
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        String taskBranch = BranchNaming.task(taskId);
        if (repoDir == null) {
            return new Result(Outcome.MERGE_FAILED, "无法定位任务仓库目录: taskId=" + taskId, null, false);
        }
        if (!GitPublishPolicy.isExecutorBranch(payload.branchName())) {
            return new Result(Outcome.MERGE_FAILED, "源分支不是执行者分支: " + payload.branchName(), null, false);
        }
        try {
            return mergeCoordinator.withTaskLock(taskId, () -> {
                Map<String, Object> evidence = existingEvidenceFor(taskId, subTaskId);
                Path integrationDir = workspaceLocator.boundIntegrationRepoDir(taskId);
                // ★幂等（B4-2 并发闭环）：候选已就绪且验收通过、集成目录仍在盘上 ⇒ 直接返回，
                //   禁止再次 prepareLocked（其 evidence.clear() 会清空先到者已写的证据与 reviewedSha，
                //   并发/重复触发的后到请求会把正常审核打成 REVIEWED_SHA_MISSING）。
                Prepared ready = readyPrepared(evidence, subTaskId, integrationDir);
                if (ready != null) {
                    return new Result(Outcome.CANDIDATE_READY, ready.message(), ready.candidateSha(), false);
                }
                Prepared prepared = prepareLocked(taskId, subTaskId, subTask, payload, repoDir,
                        taskBranch, evidence);
                if (!prepared.ok()) {
                    cleanupIntegrationDir(integrationDir);
                    evidence.put("integrationCleaned", true);
                    writeDeliveryEvidence(taskId, evidence);
                    if (prepared.outcome() != Outcome.NOTHING_TO_SYNC) {
                        moveDeliveryStateQuietly(taskId, DeliveryState.DELIVERY_BLOCKED,
                                "candidate_prepare_failed");
                    }
                    return new Result(prepared.outcome(), prepared.message(), prepared.candidateSha(), false);
                }
                evidence.put("integrationCleaned", false);
                writeDeliveryEvidence(taskId, evidence);
                moveDeliveryStateQuietly(taskId, DeliveryState.REVIEWING, "candidate_acceptance_closed");
                return new Result(Outcome.CANDIDATE_READY, prepared.message(),
                        prepared.candidateSha(), false);
            });
        } catch (GitTaskLockService.TaskLockTimeoutException e) {
            Map<String, Object> evidence = existingEvidenceFor(taskId, subTaskId);
            evidence.put("reason", REASON_TASK_LOCK_TIMEOUT);
            evidence.put("message", e.getMessage());
            evidence.put("subTaskId", String.valueOf(subTaskId));
            writeDeliveryEvidence(taskId, evidence);
            moveDeliveryStateQuietly(taskId, DeliveryState.DELIVERY_BLOCKED, REASON_TASK_LOCK_TIMEOUT);
            markManual(subTaskId, REASON_TASK_LOCK_TIMEOUT, Map.of(
                    "message", "任务锁获取超时，不进入审核: " + e.getMessage(),
                    "taskBranch", taskBranch));
            return new Result(Outcome.TASK_LOCK_TIMEOUT,
                    "任务锁获取超时（" + REASON_TASK_LOCK_TIMEOUT + "）", null, false);
        }
    }

    /** 审核驳回 / 失败时清理候选 clone（任务锁内，不触碰任务分支）。 */
    public void cleanupCandidate(Long subTaskId) {
        if (subTaskId == null || !gitProperties.isEnabled()) {
            return;
        }
        SubTaskSnapshot subTask = subTaskQueryPort.findById(subTaskId);
        if (subTask == null || subTask.taskId() == null) {
            return;
        }
        Long taskId = subTask.taskId();
        try {
            mergeCoordinator.withTaskLock(taskId, () -> {
                Path integrationDir = workspaceLocator.boundIntegrationRepoDir(taskId);
                cleanupIntegrationDir(integrationDir);
                Map<String, Object> evidence = existingEvidenceFor(taskId, subTaskId);
                evidence.put("integrationCleaned", true);
                writeDeliveryEvidence(taskId, evidence);
                return null;
            });
        } catch (Exception e) {
            log.warn("清理候选集成目录失败（不阻断驳回）: taskId={}, subTaskId={}, err={}",
                    taskId, subTaskId, e.getMessage());
        }
    }

    /**
     * 审核驳回/核验后归档并清理尚未合入的远端执行者分支。
     *
     * <p>与候选 clone 清理同点调用，但属于远端引用清理，故独立成方法；失败只由清理服务
     * 写失败时间线并保留远端分支，绝不影响驳回本身。</p>
     */
    public void archiveRejectedAttempt(Long subTaskId) {
        if (subTaskId == null || !gitProperties.isEnabled()
                || gitExecutorBranchCleanupService == null) {
            return;
        }
        SubTaskSnapshot subTask = subTaskQueryPort.findById(subTaskId);
        if (subTask == null || subTask.taskId() == null) {
            return;
        }
        GitDispatchPayload payload = payloadOf(subTask);
        if (payload == null || payload.branchName() == null
                || !GitPublishPolicy.isExecutorBranch(payload.branchName())) {
            return;
        }
        gitExecutorBranchCleanupService.archiveRejectedAttempt(
                subTask.taskId(), subTaskId, payload.branchName(), boundProvider(subTask.taskId()));
    }

    /** 读取任务当前交付证据对应的候选快照。 */
    public CandidateSnapshot candidateSnapshot(Long taskId) {
        if (taskId == null || gitTaskContextPort == null) {
            return null;
        }
        try {
            Map<String, Object> ctx = gitTaskContextPort.findContext(taskId);
            Object raw = ctx == null ? null : ctx.get(TaskContextKeys.GIT_DELIVERY);
            if (!(raw instanceof Map<?, ?> map)) {
                return null;
            }
            return new CandidateSnapshot(
                    text(map.get("subTaskId")), text(map.get("baseSha")), text(map.get("candidateSha")),
                    text(map.get("verifiedSha")), text(map.get("reviewedSha")),
                    text(map.get("publishedSha")), text(map.get("sourceBranch")),
                    text(map.get("candidateWorkDir")), text(map.get("candidateDiff")),
                    text(map.get("acceptanceStatus")), text(map.get("reason")));
        } catch (Exception e) {
            log.warn("读取候选快照失败: taskId={}, err={}", taskId, e.getMessage());
            return null;
        }
    }

    /** 当前子任务是否已具备「候选 + 候选验收通过」且 integration clone 仍在盘上。 */
    public boolean hasPreparedCandidate(Long subTaskId) {
        if (subTaskId == null) {
            return false;
        }
        SubTaskSnapshot subTask = subTaskQueryPort.findById(subTaskId);
        if (subTask == null || subTask.taskId() == null) {
            return false;
        }
        CandidateSnapshot snapshot = candidateSnapshot(subTask.taskId());
        if (snapshot == null || !snapshot.readyForReview()
                || !String.valueOf(subTaskId).equals(snapshot.subTaskId())) {
            return false;
        }
        Path integrationDir = workspaceLocator.boundIntegrationRepoDir(subTask.taskId());
        return integrationDir != null && Files.isDirectory(integrationDir.resolve(".git"));
    }

    // ------------------------------------------------------------------ 候选准备 + 候选验收

    private record Prepared(boolean ok, Outcome outcome, String message, String baseSha,
                            String candidateSha, String verifiedSha, boolean verifiedRequired) {
    }

    private Prepared readyPrepared(Map<String, Object> evidence, Long subTaskId, Path integrationDir) {
        String candidate = stringOf(evidence.get("candidateSha"));
        String verified = stringOf(evidence.get("verifiedSha"));
        String status = stringOf(evidence.get("acceptanceStatus"));
        if (!DeliveryShaGate.candidateReady(candidate, verified, status)) {
            return null;
        }
        if (!String.valueOf(subTaskId).equals(stringOf(evidence.get("subTaskId")))) {
            return null;
        }
        if (integrationDir == null || !Files.isDirectory(integrationDir.resolve(".git"))) {
            return null;
        }
        boolean required = AcceptanceVerifier.Status.PASSED.name().equals(status);
        return new Prepared(true, Outcome.CANDIDATE_READY, "候选已准备并完成验收",
                stringOf(evidence.get("baseSha")), candidate, verified, required);
    }

    /**
     * 是否为外部 CLI 执行者。
     *
     * <p>外部执行者在自己的工作机 clone 并 push；内部 LLM 才写平台 exec clone。
     * 旧载荷可能把 {@code workDir} 也写给外部执行者，不能只凭该字段判定来源；
     * 这里以执行者接入类型为准，查询失败时回落到既有 {@code workDir} 判据。</p>
     */
    private boolean isExternalExecutor(SubTaskSnapshot subTask) {
        if (subTask == null || subTask.assignedAgentId() == null || agentService == null) {
            return false;
        }
        try {
            AgentProfileSnapshot executor = agentService.getProfileById(subTask.assignedAgentId());
            return executor != null && executor.accessType() == AgentAccessType.CLI_CLIENT;
        } catch (Exception e) {
            log.debug("查询执行者接入类型失败，回落 workDir 判据: subTaskId={}, agentId={}, err={}",
                    subTask.id(), subTask.assignedAgentId(), e.getMessage());
            return false;
        }
    }

    private Prepared prepareLocked(Long taskId, Long subTaskId, SubTaskSnapshot subTask,
                                   GitDispatchPayload payload, Path repoDir, String taskBranch,
                                   Map<String, Object> evidence) {
        evidence.clear();
        evidence.put("subTaskId", String.valueOf(subTaskId));
        evidence.put("repoUrl", payload.repoUrl());
        evidence.put("sourceBranch", payload.branchName());
        evidence.put("taskBranch", taskBranch);
        evidence.put("baseSha", null);
        evidence.put("candidateSha", null);
        evidence.put("candidateDiff", null);
        evidence.put("candidateWorkDir", CANDIDATE_WORK_DIR);
        evidence.put("verifiedSha", null);
        evidence.put("reviewedSha", null);
        evidence.put("publishedSha", null);
        evidence.put("preFfTip", null);
        evidence.put("postFfTip", null);
        evidence.put("actualTipAtFf", null);
        evidence.put("integrationCleaned", false);
        evidence.put("acceptanceCommand", null);
        evidence.put("acceptanceStatus", null);
        evidence.put("exitCode", null);
        evidence.put("env", null);
        evidence.put("durationMs", null);
        evidence.put("reviewRunId", null);
        evidence.put("publishedAt", null);
        evidence.put("reason", null);

        moveDeliveryStateQuietly(taskId, DeliveryState.INTEGRATING, "candidate_integration_start");

        CredentialsProvider override = boundProvider(taskId);
        GitRemoteGateway.FetchResult fetched = remoteGateway.fetchInto(repoDir, override);
        if (!fetched.ok()) {
            String message = "候选准备前刷新任务分支基线失败（fail-close）: " + fetched.message();
            markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message,
                    "sourceBranch", payload.branchName(), "taskBranch", taskBranch));
            return new Prepared(false, Outcome.MERGE_FAILED, message, null, null, null, false);
        }
        String localTip = refSha(repoDir, taskBranch);
        String remoteTip = trackingSha(repoDir, taskBranch);
        if (remoteTip != null) {
            if (localTip == null) {
                try (Git git = Git.open(repoDir.toFile())) {
                    RefUpdate update = git.getRepository().updateRef(Constants.R_HEADS + taskBranch);
                    update.setNewObjectId(ObjectId.fromString(remoteTip));
                    update.setForceUpdate(false);
                    update.setRefLogMessage("baseline refresh from remote", false);
                    RefUpdate.Result ur = update.update();
                    if (ur != RefUpdate.Result.NEW && ur != RefUpdate.Result.FAST_FORWARD
                            && ur != RefUpdate.Result.NO_CHANGE && ur != RefUpdate.Result.FORCED) {
                        String message = "任务分支基线刷新失败: " + taskBranch + " result=" + ur;
                        markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message));
                        return new Prepared(false, Outcome.MERGE_FAILED, message, null, null, null, false);
                    }
                } catch (Exception e) {
                    String message = "任务分支基线刷新异常: " + e.getMessage();
                    markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message));
                    return new Prepared(false, Outcome.MERGE_FAILED, message, null, null, null, false);
                }
                localTip = remoteTip;
            } else if (!localTip.equals(remoteTip)) {
                if (!mergeCoordinator.isAncestor(repoDir, localTip, remoteTip)) {
                    String message = "任务分支基线分叉（本地 " + localTip + " 与远端 " + remoteTip
                            + " 不可快进），按 fail-close 不生成候选";
                    markManual(subTaskId, REASON_MERGE_FAILED, Map.of(
                            "message", message, "localTip", localTip, "remoteTip", remoteTip));
                    return new Prepared(false, Outcome.MERGE_FAILED, message, null, null, null, false);
                }
                try (Git git = Git.open(repoDir.toFile())) {
                    RefUpdate update = git.getRepository().updateRef(Constants.R_HEADS + taskBranch);
                    update.setNewObjectId(ObjectId.fromString(remoteTip));
                    update.setForceUpdate(false);
                    update.setRefLogMessage("baseline fast-forward from remote", false);
                    RefUpdate.Result ur = update.update();
                    if (ur != RefUpdate.Result.FAST_FORWARD && ur != RefUpdate.Result.NO_CHANGE) {
                        String message = "任务分支基线快进本地失败: " + taskBranch + " result=" + ur;
                        markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message));
                        return new Prepared(false, Outcome.MERGE_FAILED, message, null, null, null, false);
                    }
                } catch (Exception e) {
                    String message = "任务分支基线快进本地异常: " + e.getMessage();
                    markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message));
                    return new Prepared(false, Outcome.MERGE_FAILED, message, null, null, null, false);
                }
                localTip = remoteTip;
            }
        }
        String baseSha = localTip != null ? localTip : refSha(repoDir, "HEAD");
        if (baseSha == null || baseSha.isBlank()) {
            String message = "无法确定任务分支基线（任务分支与 HEAD 均不可读），按 fail-close 不生成候选";
            markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message));
            return new Prepared(false, Outcome.MERGE_FAILED, message, null, null, null, false);
        }
        evidence.put("baseSha", baseSha);
        evidence.put("preFfTip", localTip == null ? "ABSENT" : localTip);
        writeDeliveryEvidence(taskId, evidence);

        Path integrationDir = workspaceLocator.boundIntegrationRepoDir(taskId);
        if (integrationDir == null) {
            String message = "无法定位独立候选集成目录（未配 workspace-root）: taskId=" + taskId;
            markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message));
            return new Prepared(false, Outcome.MERGE_FAILED, message, baseSha, null, null, false);
        }
        cleanupIntegrationDir(integrationDir);
        String candidateSha;
        try {
            Files.createDirectories(integrationDir.getParent());
            Git.cloneRepository()
                    .setURI(repoDir.toAbsolutePath().toUri().toString())
                    .setDirectory(integrationDir.toFile())
                    .setNoCheckout(true)
                    .call().close();
            // JGit 从浅克隆源再 clone 不会复制 .git/shallow；候选仓若自称完整却缺少边界父提交，
            // 后续 fetch/merge 会以 Missing commit <base 的父> 失败（平台仓默认 cloneDepth=1）。
            GitRepoProvisioner.inheritShallowBoundary(repoDir, integrationDir);
            try (Git git = Git.open(integrationDir.toFile())) {
                Repository repository = git.getRepository();
                git.checkout().setCreateBranch(true).setName("candidate")
                        .setStartPoint(baseSha).setForced(true).call();
                String sourceRef = "refs/heads/" + payload.branchName();
                boolean sourceAbsent = false;
                // 外部执行者的提交只在真实远端；即使旧载荷带了 workDir，也不能去读内部 exec clone
                if (payload.workDir() != null && !isExternalExecutor(subTask)) {
                    Path execRepo = workspaceLocator.execRepoDir(taskId, subTaskId);
                    if (execRepo == null || !Files.isDirectory(execRepo)) {
                        String message = "载荷声明了执行方工作目录但定位不到目录（exec/s" + subTaskId
                                + "）: taskId=" + taskId + "；候选未生成";
                        markManual(subTaskId, REASON_MERGE_FAILED, Map.of("message", message,
                                "sourceBranch", payload.branchName()));
                        return new Prepared(false, Outcome.MERGE_FAILED, message, baseSha, null, null, false);
                    }
                    ObjectId sourceBefore = null;
                    try (Git execGit = Git.open(execRepo.toFile())) {
                        Ref r = execGit.getRepository().exactRef(sourceRef);
                        sourceBefore = r == null ? null : r.getObjectId();
                    }
                    if (sourceBefore == null) {
                        sourceAbsent = true;
                    } else {
                        git.fetch()
                                .setRemote(execRepo.toAbsolutePath().toUri().toString())
                                .setRefSpecs(new RefSpec("+" + sourceRef + ":" + sourceRef))
                                .call();
                    }
                } else {
                    GitRemoteGateway.BranchFetchResult fetchResult =
                            remoteGateway.fetchBranchForReviewFromRemote(
                                    integrationDir, payload.repoUrl(), payload.branchName());
                    if (!fetchResult.ok()) {
                        if (fetchResult.remoteAbsent()) {
                            sourceAbsent = true;
                        } else {
                            String message = "候选准备取回执行者分支失败: " + fetchResult.message();
                            markManual(subTaskId, REASON_MERGE_FAILED, Map.of(
                                    "message", message,
                                    "sourceBranch", payload.branchName(),
                                    "fetchStatus", fetchResult.status().name()));
                            return new Prepared(false, Outcome.MERGE_FAILED, message, baseSha, null, null, false);
                        }
                    }
                }
                if (sourceAbsent || repository.exactRef(sourceRef) == null) {
                    return new Prepared(false, Outcome.NOTHING_TO_SYNC,
                            "执行者分支不存在，无可合并（执行方未提交）: " + payload.branchName(),
                            baseSha, null, null, false);
                }
                ObjectId sourceId = repository.exactRef(sourceRef).getObjectId();
                MergeResult mergeResult = git.merge()
                        .include(sourceId)
                        .setFastForward(MergeCommand.FastForwardMode.NO_FF)
                        .setCommit(true)
                        .setSquash(false)
                        .call();
                MergeResult.MergeStatus ms = mergeResult.getMergeStatus();
                if (ms == MergeResult.MergeStatus.CONFLICTING || ms == MergeResult.MergeStatus.FAILED) {
                    try {
                        git.reset().setMode(ResetType.HARD).setRef(baseSha).call();
                    } catch (Exception ignored) {
                        // 候选 clone 即将清理；失败不影响 fail-close 结论
                    }
                    String message = "候选集成合并冲突（status=" + ms + "），不生成候选；★"
                            + taskBranch + " 未改动；冲突文件: " + mergeResult.getConflicts();
                    markManual(subTaskId, REASON_MERGE_FAILED, Map.of(
                            "message", message, "sourceBranch", payload.branchName(),
                            "taskBranch", taskBranch, "mergeStatus", String.valueOf(ms)));
                    return new Prepared(false, Outcome.MERGE_FAILED, message, baseSha, null, null, false);
                }
                if (ms != MergeResult.MergeStatus.MERGED
                        && ms != MergeResult.MergeStatus.FAST_FORWARD
                        && ms != MergeResult.MergeStatus.ALREADY_UP_TO_DATE) {
                    String message = "候选集成合并失败（status=" + ms + "）: " + mergeResult;
                    markManual(subTaskId, REASON_MERGE_FAILED, Map.of(
                            "message", message, "sourceBranch", payload.branchName(),
                            "taskBranch", taskBranch, "mergeStatus", String.valueOf(ms)));
                    return new Prepared(false, Outcome.MERGE_FAILED, message, baseSha, null, null, false);
                }
                ObjectId candidateId = repository.resolve("refs/heads/candidate");
                if (candidateId == null) {
                    candidateId = repository.resolve(baseSha);
                }
                candidateSha = candidateId.getName();
                evidence.put("candidateSha", candidateSha);
                evidence.put("candidateDiff", buildCandidateDiff(repository, baseSha, candidateSha));
                log.info("候选集成完成: taskId={}, subTaskId={}, base={}, candidate={}, source={}",
                        taskId, subTaskId, baseSha, candidateSha, payload.branchName());
            }
        } catch (Exception e) {
            String message = "候选集成异常（未生成候选，任务分支未改动）: " + e.getMessage();
            log.warn(message + ": taskId={}, subTaskId={}", taskId, subTaskId, e);
            markManual(subTaskId, REASON_MERGE_FAILED, Map.of(
                    "message", message, "sourceBranch", payload.branchName(), "taskBranch", taskBranch));
            return new Prepared(false, Outcome.MERGE_FAILED, message, baseSha, null, null, false);
        }

        // 候选验收：在独立候选工作区执行，expectedSha = candidateSha
        moveDeliveryStateQuietly(taskId, DeliveryState.VERIFYING, "candidate_acceptance_verify");
        writeDeliveryEvidence(taskId, evidence);
        Map<String, Object> context = subTask.context();
        AcceptanceCommand command = AcceptanceCommand.parse(
                context == null ? null : context.get(AcceptanceCommand.CONTEXT_KEY));
        AcceptanceKind kind = resolveAcceptanceKind(context);
        AcceptanceVerifier.Result acceptance = acceptanceVerifier.verifyForCandidate(
                taskId, subTaskId, command, kind, candidateSha);
        evidence.put("verifiedSha", acceptance.verifiedSha());
        evidence.put("acceptanceStatus", acceptance.status().name());
        evidence.put("acceptanceCommand", acceptance.command());
        evidence.put("exitCode", acceptance.exitCode());
        recordAcceptance(taskId, subTaskId, acceptance, candidateSha);

        PublishGate.Decision gate = PublishGate.judge(acceptance, kind,
                command != null && command.effectiveVerifiesCode());
        if (!gate.publishable()) {
            String reason;
            Outcome outcome;
            String next;
            switch (gate.blockReason()) {
                case FAILED -> {
                    reason = REASON_ACCEPTANCE_FAILED;
                    outcome = Outcome.ACCEPTANCE_FAILED;
                    next = "需修正代码或调整验收命令后重试";
                }
                case NOT_DECLARED -> {
                    reason = REASON_ACCEPTANCE_NOT_DECLARED;
                    outcome = Outcome.ACCEPTANCE_NOT_DECLARED;
                    next = "代码类子任务必须显式声明 acceptanceCommand 后才能发布（勘察类命令写 verifiesCode=false）";
                }
                default -> {
                    reason = REASON_ACCEPTANCE_ENV_UNAVAILABLE;
                    outcome = Outcome.ACCEPTANCE_ENV_UNAVAILABLE;
                    next = "属平台侧环境问题，非代码不合格";
                }
            }
            String message = "候选（" + candidateSha + "）验收未通过（"
                    + acceptance.status() + "）：" + gate.message()
                    + "；★任务分支 " + taskBranch + " 未改动、远端未发布；" + next;
            markManual(subTaskId, reason, new HashMap<>(Map.of(
                    "taskBranch", taskBranch,
                    "candidateSha", candidateSha == null ? "" : candidateSha,
                    "acceptanceStatus", acceptance.status().name(),
                    "gateReason", gate.blockReason().name(),
                    "message", message)));
            return new Prepared(false, outcome, message, baseSha, candidateSha,
                    acceptance.verifiedSha(), acceptance.status() == AcceptanceVerifier.Status.PASSED);
        }
        boolean required = acceptance.status() == AcceptanceVerifier.Status.PASSED;
        return new Prepared(true, Outcome.CANDIDATE_READY,
                "候选集成与候选验收完成: " + candidateSha, baseSha, candidateSha,
                acceptance.verifiedSha(), required);
    }

    // ------------------------------------------------------------------ 审核通过后：四值闸门 + FF + 发布

    private Result promoteLocked(Long taskId, Long subTaskId, SubTaskSnapshot subTask,
                                 GitDispatchPayload payload, Path repoDir, String taskBranch,
                                 Path integrationDir, Prepared prepared, Map<String, Object> evidence) {
        String candidateSha = prepared.candidateSha();
        String baseSha = prepared.baseSha();
        String reviewedSha = stringOf(evidence.get("reviewedSha"));
        evidence.put("verifiedSha", prepared.verifiedSha());
        evidence.put("acceptanceStatus", prepared.verifiedRequired() ? "PASSED" : "NOT_APPLICABLE");

        // 1) 发布前四值闸门（candidate / verified / reviewed / 候选 tip）
        DeliveryShaGate.Decision preGate = DeliveryShaGate.judgeBeforePublish(
                candidateSha, prepared.verifiedSha(), reviewedSha, candidateSha,
                prepared.verifiedRequired());
        if (!preGate.publishable()) {
            String message = "候选 " + candidateSha + " 发布前四值闸门不成立："
                    + preGate.message() + "；任务分支未改动、未发布";
            evidence.put("gateReason", preGate.blockReason().name());
            markManual(subTaskId, REASON_DELIVERY_MISMATCH, new HashMap<>(Map.of(
                    "taskBranch", taskBranch, "candidateSha", candidateSha,
                    "baseSha", baseSha, "gateReason", preGate.blockReason().name(),
                    "message", message)));
            return new Result(Outcome.DELIVERY_MISMATCH, message, candidateSha, false);
        }
        if (integrationDir == null || !Files.isDirectory(integrationDir.resolve(".git"))) {
            String message = "候选集成目录不存在，无法推进任务分支；按 fail-close 不发布";
            markManual(subTaskId, REASON_DELIVERY_MISMATCH, new HashMap<>(Map.of(
                    "taskBranch", taskBranch, "candidateSha", candidateSha, "message", message)));
            return new Result(Outcome.DELIVERY_MISMATCH, message, candidateSha, false);
        }

        // 2) FF 前重读基线：远端任务分支必须与本地一致且候选第一父提交等于当前 tip
        CredentialsProvider override = boundProvider(taskId);
        GitRemoteGateway.FetchResult refreshed = remoteGateway.fetchInto(repoDir, override);
        if (!refreshed.ok()) {
            String message = "发布前刷新任务分支基线失败（fail-close，不发布）: " + refreshed.message();
            markManual(subTaskId, REASON_DELIVERY_MISMATCH, new HashMap<>(Map.of(
                    "taskBranch", taskBranch, "candidateSha", candidateSha,
                    "message", message, "reason", KEY_CANDIDATE_BASE_MOVED)));
            return new Result(Outcome.DELIVERY_MISMATCH, message, candidateSha, false);
        }
        String actualTipAtFf = refSha(repoDir, taskBranch);
        String remoteTipAtFf = trackingSha(repoDir, taskBranch);
        evidence.put("actualTipAtFf", actualTipAtFf == null ? "ABSENT" : actualTipAtFf);
        if (remoteTipAtFf != null && (actualTipAtFf == null || !remoteTipAtFf.equals(actualTipAtFf))) {
            return baseMoved(taskId, subTaskId, taskBranch, taskBranch, evidence, candidateSha,
                    baseSha, actualTipAtFf, "远端任务分支 tip " + remoteTipAtFf
                            + " 已不等于本地 tip " + actualTipAtFf);
        }
        String firstParent = firstParent(integrationDir, candidateSha);
        boolean alreadyAtTip = candidateSha.equals(actualTipAtFf)
                || (actualTipAtFf == null && candidateSha.equals(baseSha));
        boolean parentOk = alreadyAtTip || (actualTipAtFf != null
                ? actualTipAtFf.equals(firstParent)
                : (firstParent != null && firstParent.equals(baseSha)));
        if (!parentOk) {
            return baseMoved(taskId, subTaskId, taskBranch, taskBranch, evidence, candidateSha,
                    baseSha, actualTipAtFf, "候选第一父提交 " + firstParent
                            + " 不等于当前任务分支 tip " + actualTipAtFf);
        }

        // 3) 把候选对象搬进平台仓（仅内部 ref，不碰任务分支），然后仅 FF 更新任务分支
        //    平台仓 HEAD 若正停在任务分支上，直接移动 ref 会让 index/worktree 留在旧基线，
        //    下一次 fastForwardWorkspace 把这种「只暂存、未提交」的残留判成脏工作区而失败。
        //    故在移动 ref 前记录「是否干净 + 是否正停在任务分支」，成功后只在干净时同步工作区。
        try {
            try (Git platform = Git.open(repoDir.toFile())) {
                boolean headOnTaskBranch = taskBranch.equals(platform.getRepository().getBranch());
                boolean cleanBefore = platform.status().call().isClean();
                if (headOnTaskBranch && !cleanBefore) {
                    log.warn("平台仓工作区有未提交改动，移动任务分支后不自动重置工作区（保留用户改动）: "
                            + "taskBranch={}, dir={}", taskBranch, repoDir);
                }
                platform.fetch()
                        .setRemote(integrationDir.toAbsolutePath().toUri().toString())
                        .setRefSpecs(new RefSpec("+refs/heads/candidate:refs/helloai-candidates/s"
                                + subTaskId))
                        .call();
                Repository repository = platform.getRepository();
                RefUpdate update = repository.updateRef(Constants.R_HEADS + taskBranch);
                update.setNewObjectId(ObjectId.fromString(candidateSha));
                update.setForceUpdate(false);
                update.setRefLogMessage("candidate fast-forward", false);
                RefUpdate.Result ur;
                if (actualTipAtFf == null) {
                    ur = update.update();
                    if (ur != RefUpdate.Result.NEW && ur != RefUpdate.Result.FAST_FORWARD
                            && ur != RefUpdate.Result.NO_CHANGE) {
                        return baseMoved(taskId, subTaskId, taskBranch, taskBranch, evidence,
                                candidateSha, baseSha, actualTipAtFf,
                                "新建任务分支失败: result=" + ur);
                    }
                } else if (actualTipAtFf.equals(candidateSha)) {
                    ur = RefUpdate.Result.NO_CHANGE;
                } else {
                    if (!mergeCoordinator.isAncestor(repoDir, actualTipAtFf, candidateSha)) {
                        return baseMoved(taskId, subTaskId, taskBranch, taskBranch, evidence,
                                candidateSha, baseSha, actualTipAtFf,
                                "候选不是当前任务分支 tip 的后代，非快进");
                    }
                    update.setExpectedOldObjectId(ObjectId.fromString(actualTipAtFf));
                    ur = update.update();
                    if (ur != RefUpdate.Result.FAST_FORWARD && ur != RefUpdate.Result.NO_CHANGE) {
                        return baseMoved(taskId, subTaskId, taskBranch, taskBranch, evidence,
                                candidateSha, baseSha, actualTipAtFf,
                                "任务分支快进被拒绝: result=" + ur);
                    }
                }
                log.info("任务分支快进结果: taskBranch={}, candidate={}, result={}",
                        taskBranch, candidateSha, ur);
                if (headOnTaskBranch && cleanBefore) {
                    // 只移动 ref 会让 index/worktree 停留旧基线；此处仅在工作区「移动前干净 +
                    // 正停在任务分支」时同步，任何用户未提交改动都不重置（见上方 warn）。
                    platform.reset().setMode(ResetType.HARD).setRef(candidateSha).call();
                    log.info("平台仓工作区已同步到任务分支新 tip: taskBranch={}, candidate={}",
                            taskBranch, candidateSha);
                }
            }
        } catch (Exception e) {
            String message = "任务分支快进失败（不 reset / 不 force push）: " + e.getMessage();
            markManual(subTaskId, REASON_DELIVERY_MISMATCH, new HashMap<>(Map.of(
                    "taskBranch", taskBranch, "candidateSha", candidateSha,
                    "message", message, "reason", KEY_CANDIDATE_BASE_MOVED)));
            return new Result(Outcome.DELIVERY_MISMATCH, message, candidateSha, false);
        }
        String postFfTip = refSha(repoDir, taskBranch);
        evidence.put("postFfTip", postFfTip);
        if (!candidateSha.equals(postFfTip)) {
            return baseMoved(taskId, subTaskId, taskBranch, taskBranch, evidence, candidateSha,
                    baseSha, actualTipAtFf, "FF 后任务分支 tip " + postFfTip + " 不等于候选 " + candidateSha);
        }

        // 4) 无 force 发布
        GitRemoteGateway.PublishResult published = remoteGateway.publish(repoDir, taskBranch, override);
        if (!published.ok()) {
            String message = "任务分支已快进到候选（" + candidateSha + "）但发布失败（status="
                    + published.status() + "）: " + published.message()
                    + "；★远端 " + taskBranch + " 尚未包含本子任务的提交；未调用 rollbackTaskBranch";
            markManual(subTaskId, REASON_PUBLISH_FAILED, new HashMap<>(Map.of(
                    "taskBranch", taskBranch, "candidateSha", candidateSha,
                    "publishStatus", published.status().name(), "message", message)));
            return new Result(Outcome.PUBLISH_FAILED, message, candidateSha, false);
        }

        // 5) 发布后读回远端 task 分支实际 sha
        String publishedSha = null;
        try {
            GitRemoteGateway.FetchResult readback = remoteGateway.fetchInto(repoDir, override);
            if (readback.ok()) {
                publishedSha = trackingSha(repoDir, taskBranch);
            }
        } catch (Exception e) {
            log.warn("发布后读回远端任务分支失败: taskId={}, branch={}, err={}",
                    taskId, taskBranch, e.getMessage());
        }
        evidence.put("publishedSha", publishedSha);
        DeliveryShaGate.Decision postGate = DeliveryShaGate.judge(
                candidateSha, prepared.verifiedSha(), reviewedSha, publishedSha, postFfTip,
                prepared.verifiedRequired());
        if (!postGate.publishable()) {
            evidence.put("gateReason", postGate.blockReason().name());
            String message = "发布后四值闸门不成立（" + postGate.blockReason() + "）："
                    + postGate.message() + "；★远端读回 " + publishedSha + "，候选 " + candidateSha;
            markManual(subTaskId, REASON_DELIVERY_MISMATCH, new HashMap<>(Map.of(
                    "taskBranch", taskBranch, "candidateSha", candidateSha,
                    "publishedSha", publishedSha == null ? "" : publishedSha,
                    "gateReason", postGate.blockReason().name(), "message", message)));
            recordTimeline(taskId, subTaskId, TimelineEventCode.GIT_BOUNDARY_SYNCED,
                    timelinePayload(taskBranch, payload.branchName(), baseSha, candidateSha,
                            publishedSha == null ? "" : publishedSha, "PUBLISHED_SHA_MISMATCH"));
            return new Result(Outcome.DELIVERY_MISMATCH, message, candidateSha, false);
        }

        evidence.put("publishedAt", OffsetDateTime.now().toString());
        evidence.put("reason", null);
        recordTimeline(taskId, subTaskId, TimelineEventCode.GIT_BOUNDARY_SYNCED,
                timelinePayload(taskBranch, payload.branchName(), baseSha, candidateSha,
                        publishedSha, published.status().name()));
        boolean already = actualTipAtFf != null && actualTipAtFf.equals(candidateSha)
                && published.status() == GitRemoteGateway.PublishStatus.UP_TO_DATE;
        moveDeliveryStateQuietly(taskId, DeliveryState.READY_FOR_HUMAN, "git_published");
        // 远端发布已成功后的“收尾”：确认执行者分支 tip 是任务分支祖先，再删除远端临时分支。
        // 清理失败只写失败时间线并交给任务终态兜底重试，不回滚已经安全发布的候选。
        if (gitExecutorBranchCleanupService != null) {
            try {
                gitExecutorBranchCleanupService.cleanupMergedAttempt(
                        taskId, subTaskId, payload.branchName(), candidateSha, override);
            } catch (Exception e) {
                log.warn("发布后清理执行者分支异常（任务分支发布已成功，终态兜底会重试）: "
                        + "taskId={}, subTaskId={}, branch={}, err={}",
                        taskId, subTaskId, payload.branchName(), e.getMessage());
            }
        }
        String message = "候选 " + candidateSha + " 已 FF 到 " + taskBranch + " 并发布（"
                + published.status() + "），远端读回 " + publishedSha;
        log.info("git 子任务边界收口完成: subTaskId={}, {}", subTaskId, message);
        return new Result(already ? Outcome.ALREADY_SYNCED : Outcome.MERGED_AND_PUBLISHED,
                message, candidateSha, true);
    }

    private Result baseMoved(Long taskId, Long subTaskId, String taskBranch, String branch,
                             Map<String, Object> evidence, String candidateSha, String baseSha,
                             String actualTipAtFf, String detail) {
        evidence.put("reason", KEY_CANDIDATE_BASE_MOVED);
        String message = "任务分支在候选生成后发生移动，无法快进（fail-close，不 reset / 不 force / 不发布）："
                + detail + "；base=" + baseSha + ", candidate=" + candidateSha
                + ", preFfTip=" + evidence.get("preFfTip")
                + ", actualTipAtFf=" + actualTipAtFf;
        markManual(subTaskId, REASON_DELIVERY_MISMATCH, new HashMap<>(Map.of(
                "taskBranch", taskBranch, "branch", branch,
                "baseSha", baseSha == null ? "" : baseSha,
                "candidateSha", candidateSha == null ? "" : candidateSha,
                "preFfTip", String.valueOf(evidence.getOrDefault("preFfTip", "")),
                "actualTipAtFf", actualTipAtFf == null ? "ABSENT" : actualTipAtFf,
                "reason", KEY_CANDIDATE_BASE_MOVED, "message", message)));
        recordTimeline(taskId, subTaskId, TimelineEventCode.GIT_WORKSPACE_ADVANCE_FAILED,
                new HashMap<>(Map.of("reason", KEY_CANDIDATE_BASE_MOVED,
                        "baseSha", baseSha == null ? "" : baseSha,
                        "candidateSha", candidateSha == null ? "" : candidateSha,
                        "actualTipAtFf", actualTipAtFf == null ? "ABSENT" : actualTipAtFf)));
        return new Result(Outcome.DELIVERY_MISMATCH, message, candidateSha, false);
    }

    private void moveDeliveryStateQuietly(Long taskId, DeliveryState target, String reason) {
        if (taskDeliveryStatePort == null || taskId == null) {
            return;
        }
        try {
            taskDeliveryStatePort.moveIfRequired(taskId, target, reason);
        } catch (Exception e) {
            log.warn("推进交付状态失败（不阻断 git 收口）: taskId={}, target={}, reason={}, err={}",
                    taskId, target, reason, e.getMessage());
        }
    }

    /**
     * 记录审核对象 sha（reviewedSha）：仅当既有证据归属同一子任务且候选 sha 一致时合并写入。
     */
    public boolean recordReviewedSha(Long taskId, Long subTaskId, String candidateSha) {
        if (taskId == null || subTaskId == null || candidateSha == null || candidateSha.isBlank()) {
            return false;
        }
        try {
            Map<String, Object> evidence = existingEvidenceFor(taskId, subTaskId);
            if (!recordReviewedShaLocked(taskId, subTaskId, candidateSha, evidence)) {
                return false;
            }
            writeDeliveryEvidence(taskId, evidence);
            return true;
        } catch (Exception e) {
            log.warn("记录审核对象 reviewedSha 失败（不阻断审核）: taskId={}, subTaskId={}, err={}",
                    taskId, subTaskId, e.toString());
            return false;
        }
    }

    private boolean recordReviewedShaLocked(Long taskId, Long subTaskId, String candidateSha,
                                            Map<String, Object> evidence) {
        if (candidateSha == null || candidateSha.isBlank()
                || !String.valueOf(subTaskId).equals(stringOf(evidence.get("subTaskId")))
                || !candidateSha.equals(stringOf(evidence.get("candidateSha")))) {
            log.warn("审核对象 reviewedSha 写入被拒（候选缺失或不匹配）: taskId={}, subTaskId={}, candidateSha={}",
                    taskId, subTaskId, candidateSha);
            return false;
        }
        evidence.put("reviewedSha", candidateSha);
        return true;
    }

    private Map<String, Object> existingEvidenceFor(Long taskId, Long subTaskId) {
        if (gitTaskContextPort == null) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> ctx = gitTaskContextPort.findContext(taskId);
            Object raw = ctx == null ? null : ctx.get(TaskContextKeys.GIT_DELIVERY);
            if (raw instanceof Map<?, ?> map
                    && String.valueOf(subTaskId).equals(text(map.get("subTaskId")))
                    && map.get("candidateSha") != null) {
                Map<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    copy.put(String.valueOf(entry.getKey()), entry.getValue());
                }
                return copy;
            }
        } catch (Exception e) {
            log.debug("读取既有交付证据失败: taskId={}, err={}", taskId, e.getMessage());
        }
        return new LinkedHashMap<>();
    }

    private void writeDeliveryEvidence(Long taskId, Map<String, Object> evidence) {
        if (gitTaskContextPort == null || taskId == null || evidence == null) {
            return;
        }
        try {
            gitTaskContextPort.patchContextInNewTx(taskId,
                    Map.of(TaskContextKeys.GIT_DELIVERY, new LinkedHashMap<>(evidence)));
        } catch (Exception e) {
            log.warn("写入交付证据包失败（不阻断 git 收口）: taskId={}, err={}", taskId, e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 候选 clone 辅助

    private static void cleanupIntegrationDir(Path integrationDir) {
        if (integrationDir == null || !Files.exists(integrationDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(integrationDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    // Windows 下 .git 对象/包文件常为只读，直接 delete 会静默失败留下半截目录
                    path.toFile().setWritable(true);
                    Files.deleteIfExists(path);
                } catch (Exception e) {
                    log.warn("清理候选集成文件失败: path={}, err={}", path, e.getMessage());
                }
            });
        } catch (Exception e) {
            log.warn("清理候选集成目录失败: dir={}, err={}", integrationDir, e.getMessage());
        }
    }

    private String firstParent(Path integrationDir, String candidateSha) {
        try (Git git = Git.open(integrationDir.toFile());
             RevWalk walk = new RevWalk(git.getRepository())) {
            RevCommit commit = walk.parseCommit(ObjectId.fromString(candidateSha));
            if (commit.getParentCount() == 0) {
                return null;
            }
            return commit.getParent(0).getId().getName();
        } catch (Exception e) {
            log.warn("读取候选第一父提交失败: dir={}, candidate={}, err={}",
                    integrationDir, candidateSha, e.getMessage());
            return null;
        }
    }

    private String buildCandidateDiff(Repository repository, String baseSha, String candidateSha) {
        StringBuilder sb = new StringBuilder();
        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit base = walk.parseCommit(ObjectId.fromString(baseSha));
            RevCommit candidate = walk.parseCommit(ObjectId.fromString(candidateSha));
            sb.append("### 提交清单（").append(baseSha).append("..").append(candidateSha).append("）\n");
            walk.markStart(candidate);
            walk.markUninteresting(base);
            int commits = 0;
            for (RevCommit commit : walk) {
                if (commits++ >= COMMIT_LIST_MAX) {
                    sb.append("- ...（提交清单已截断）\n");
                    break;
                }
                String shortMsg = commit.getShortMessage();
                sb.append("- ").append(commit.getName(), 0, 12).append(' ')
                        .append(shortMsg == null ? "" : shortMsg).append('\n');
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            List<DiffEntry> entries;
            try (DiffFormatter formatter = new DiffFormatter(out)) {
                formatter.setRepository(repository);
                CanonicalTreeParser oldTree = new CanonicalTreeParser();
                CanonicalTreeParser newTree = new CanonicalTreeParser();
                try (ObjectReader reader = repository.newObjectReader()) {
                    oldTree.reset(reader, base.getTree());
                    newTree.reset(reader, candidate.getTree());
                }
                entries = formatter.scan(oldTree, newTree);
                sb.append("### 变更文件（").append(entries.size()).append("）\n");
                for (DiffEntry entry : entries) {
                    sb.append("- ").append(entry.getChangeType()).append(' ')
                            .append(entry.getNewPath()).append('\n');
                }
                formatter.format(entries);
            }
            String patch = out.toString(StandardCharsets.UTF_8);
            sb.append("### 受控 patch\n");
            if (patch.length() > CANDIDATE_DIFF_MAX_CHARS) {
                sb.append(patch, 0, CANDIDATE_DIFF_MAX_CHARS)
                        .append("\n[... candidate diff 已截断，原长 ")
                        .append(patch.length()).append(" 字符]\n");
                appendCandidateFileContents(sb, repository, candidate, entries);
            } else {
                sb.append(patch);
            }
        } catch (Exception e) {
            sb.append("[候选 diff 生成失败: ").append(e.getMessage()).append("]\n");
        }
        return sb.toString();
    }

    /**
     * FIX-7：patch 截断时从候选提交读取 changed 文件正文，作为审核可读的补全段。
     *
     * <p>不做无限注入：总预算 96,000 字符；超预算后明确提示使用
     * {@code internal_git_diff} 或只读候选目录，绝不要求执行者重传。</p>
     */
    private void appendCandidateFileContents(StringBuilder sb, Repository repository,
                                             RevCommit candidate, List<DiffEntry> entries) {
        sb.append("### 候选文件正文补全（patch 截断；来自候选提交）\n");
        int remaining = CANDIDATE_FILE_CONTENT_MAX_CHARS;
        for (DiffEntry entry : entries) {
            if (entry.getChangeType() == DiffEntry.ChangeType.DELETE) {
                continue;
            }
            String path = entry.getNewPath();
            if (path == null || path.isBlank() || "/dev/null".equals(path)) {
                continue;
            }
            if (remaining <= 0) {
                sb.append("- ...（正文补全预算已用尽，剩余文件见变更文件清单，"
                        + "请用 internal_git_diff 或只读候选目录）\n");
                break;
            }
            try {
                TreeWalk treeWalk = TreeWalk.forPath(repository, path, candidate.getTree());
                if (treeWalk == null) {
                    sb.append("- ").append(path).append("：未在候选树中定位\n");
                    continue;
                }
                byte[] bytes = repository.open(treeWalk.getObjectId(0)).getBytes();
                if (RawText.isBinary(bytes)) {
                    sb.append("- ").append(path).append("：二进制文件，正文不注入\n");
                    continue;
                }
                String content = new String(bytes, StandardCharsets.UTF_8);
                int take = Math.min(content.length(), remaining);
                sb.append("#### ").append(path).append("（").append(content.length()).append(" 字符）\n");
                sb.append("<<<<<<< FILE\n").append(content, 0, take);
                if (take < content.length()) {
                    sb.append("\n[... 文件正文在补全预算内截短，剩余 ")
                            .append(content.length() - take)
                            .append(" 字符请用 internal_git_diff 或只读候选目录读取]\n");
                } else {
                    sb.append('\n');
                }
                sb.append(">>>>>>> FILE\n");
                remaining -= take;
            } catch (Exception e) {
                sb.append("- ").append(path).append("：正文补全读取失败（")
                        .append(e.getMessage()).append("）\n");
            }
        }
    }

    // ------------------------------------------------------------------ GT-12A / 兼容入口

    /**
     * 兼容保留：review 前把外部执行者分支取回到 exec clone。B4-2 审核链路改用候选 clone，
     * 此方法仅供尚未迁移的调用方使用。
     */
    public GitRemoteGateway.BranchFetchResult syncExecutorBranchForReview(Long subTaskId) {
        if (subTaskId == null) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED, "subTaskId 为空");
        }
        if (!gitProperties.isEnabled()) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED, "git 能力未启用");
        }
        SubTaskSnapshot subTask = subTaskQueryPort.findById(subTaskId);
        if (subTask == null) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED, "子任务不存在: " + subTaskId);
        }
        GitDispatchPayload payload = payloadOf(subTask);
        if (payload == null || payload.branchName() == null || payload.branchName().isBlank()) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED, "子任务没有 git 派发载荷");
        }
        if (!GitPublishPolicy.isExecutorBranch(payload.branchName())) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED,
                    "源分支不是执行者分支，拒绝取回: " + payload.branchName());
        }
        Path execRepo = workspaceLocator.execRepoDir(subTask.taskId(), subTaskId);
        if (execRepo == null) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED,
                    "定位不到执行方 review 副本: exec/s" + subTaskId);
        }
        GitRemoteGateway.BranchFetchResult fetched =
                remoteGateway.fetchBranchForReviewFromRemote(execRepo, payload.repoUrl(), payload.branchName());
        if (!fetched.ok()) {
            return fetched;
        }
        try (Git git = Git.open(execRepo.toFile())) {
            git.reset().setMode(ResetType.HARD)
                    .setRef("refs/heads/" + payload.branchName()).call();
        } catch (Exception e) {
            return GitRemoteGateway.BranchFetchResult.fail(
                    GitRemoteGateway.BranchFetchStatus.FAILED,
                    "取回后更新 review 工作区失败: " + e.getMessage());
        }
        return fetched;
    }

    public Result fastForwardWorkspace(Long taskId) {
        if (taskId == null || !gitProperties.isEnabled()) {
            return new Result(Outcome.NOT_GIT_TASK, "未启用 git 或无 taskId，跳过工作区前进", null, false);
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            return new Result(Outcome.NOT_GIT_TASK,
                    "无法定位任务仓库目录（未配 workspace-root？）: taskId=" + taskId, null, false);
        }
        String taskBranch = BranchNaming.task(taskId);
        String merged = refSha(repoDir, taskBranch);
        if (merged == null) {
            return new Result(Outcome.NOTHING_TO_SYNC,
                    "任务分支尚不存在，无需前进: " + taskBranch, null, false);
        }
        CredentialsProvider override = boundProvider(taskId);
        GitRemoteGateway.FetchResult fetched = remoteGateway.fetchInto(repoDir, override);
        if (!fetched.ok()) {
            return new Result(Outcome.MERGE_FAILED,
                    "前进前 fetch 失败（reviewer 将看到旧代码）: " + fetched.message(), null, false);
        }
        if (remoteGateway.hasUncommittedChanges(repoDir)) {
            return new Result(Outcome.MERGE_FAILED,
                    "平台工作区有未提交改动，拒绝快进（不自动 stash）: dir=" + repoDir, null, false);
        }
        GitRemoteGateway.PublishResult advanced = remoteGateway.fastForwardTo(repoDir, taskBranch);
        if (!advanced.ok()) {
            return new Result(Outcome.MERGE_FAILED,
                    "工作区前进失败: " + advanced.message(), null, false);
        }
        String newHead = refSha(repoDir, "HEAD");
        log.info("平台工作区已前进: taskId={}, branch={}, status={}, head={}",
                taskId, taskBranch, advanced.status(), newHead);
        return new Result(Outcome.ALREADY_SYNCED,
                "工作区已前进到 " + taskBranch + "（" + advanced.status() + "），审计基线应重算为 "
                        + newHead, newHead, false);
    }

    private CredentialsProvider boundProvider(Long taskId) {
        if (gitCredentialBindingService == null || gitTaskContextPort == null || taskId == null) {
            return null;
        }
        try {
            Map<String, Object> context = gitTaskContextPort.findContext(taskId);
            if (context == null) {
                return null;
            }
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
            log.warn("解析会话级 Git 凭证失败（工作区前进按全局处理）: taskId={}, err={}", taskId, e.getMessage());
            return null;
        }
    }

    public String resolveAuditBase(Long taskId, String recordedBase, String fallbackBranch) {
        if (recordedBase != null && !recordedBase.isBlank()) {
            return recordedBase.trim();
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            return null;
        }
        return refSha(repoDir, fallbackBranch);
    }

    public GitRemoteGateway.CreateBranchResult ensureRemoteTaskBranch(Long taskId, String baseSha) {
        return ensureRemoteTaskBranch(taskId, baseSha, null);
    }

    public GitRemoteGateway.CreateBranchResult ensureRemoteTaskBranch(
            Long taskId, String baseSha, CredentialsProvider override) {
        if (taskId == null) {
            return GitRemoteGateway.CreateBranchResult.of(
                    GitRemoteGateway.CreateBranchStatus.FAILED, "taskId 为空");
        }
        if (!gitProperties.isEnabled()) {
            return GitRemoteGateway.CreateBranchResult.of(
                    GitRemoteGateway.CreateBranchStatus.FAILED,
                    "git 能力未启用（helloai.git.enabled=false）");
        }
        Path repoDir = workspaceLocator.repoDir(taskId);
        if (repoDir == null) {
            return GitRemoteGateway.CreateBranchResult.of(
                    GitRemoteGateway.CreateBranchStatus.FAILED,
                    "无法定位任务仓库目录（检查 SANDBOX_VOLUME_WORKSPACE_ROOT）: taskId=" + taskId);
        }
        String startSha = baseSha;
        if (startSha == null || startSha.isBlank()) {
            startSha = refSha(repoDir, "HEAD");
        }
        return remoteGateway.createRemoteBranch(repoDir, BranchNaming.task(taskId), startSha, override);
    }

    // ------------------------------------------------------------------ 内部

    private static GitDispatchPayload payloadOf(SubTaskSnapshot subTask) {
        return GitDispatchPayload.from(subTask.context() == null
                ? null : subTask.context().get(GitDispatchPayload.KEY));
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String stringOf(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private void markManual(Long subTaskId, String reason, Map<String, Object> extra) {
        Map<String, Object> payload = new HashMap<>(extra);
        payload.putIfAbsent("action", switch (reason) {
            case REASON_MERGE_FAILED -> "人工确认是否重试候选集成：修正冲突 / 补建分支后重新审核";
            case REASON_PUBLISH_FAILED -> "人工确认远端状态：远端可能已前进，需先取回再重投";
            case REASON_ACCEPTANCE_FAILED -> "人工确认代码或验收命令：修正后重新审核，或由人工裁定放行";
            case REASON_ACCEPTANCE_ENV_UNAVAILABLE -> "人工确认验收环境（镜像 / 规格 / cwd），修好后重新审核";
            case REASON_ACCEPTANCE_NOT_DECLARED -> "补齐 acceptanceCommand（勘察类命令写 verifiesCode:false）后重新审核，或由人工裁定放行";
            case REASON_DELIVERY_MISMATCH -> "人工核对任务分支：确认基线移动 / 候选关系后重新审核，禁止 reset / force push";
            case REASON_TASK_LOCK_TIMEOUT -> "任务锁获取超时，稍后重试审核收口";
            default -> "人工确认工作区状态：清理未提交改动后重试前进";
        });
        subTaskCommandPort.markManualIntervention(subTaskId, reason, payload);
    }

    private static AcceptanceKind resolveAcceptanceKind(Map<String, Object> context) {
        Object declared = context == null
                ? null : context.get(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED);
        return AcceptanceKind.parse(declared instanceof String text ? text : null);
    }

    private void recordTimeline(Long taskId, Long subTaskId, TimelineEventCode code,
                                Map<String, Object> payload) {
        try {
            taskTimelinePort.recordEvent(taskId, subTaskId, code.code(), AgentRole.SYSTEM, null,
                    new HashMap<>(payload));
        } catch (Exception e) {
            log.debug("记录 git 边界事件失败: taskId={}, subTaskId={}, code={}, err={}",
                    taskId, subTaskId, code, e.getMessage());
        }
    }

    private static Map<String, Object> timelinePayload(String taskBranch, String sourceBranch,
                                                       String baseSha, String candidateSha,
                                                       String publishedSha, String publishStatus) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("taskBranch", taskBranch);
        payload.put("sourceBranch", sourceBranch == null ? "" : sourceBranch);
        payload.put("baseSha", baseSha == null ? "" : baseSha);
        payload.put("candidateSha", candidateSha == null ? "" : candidateSha);
        payload.put("publishedSha", publishedSha == null ? "" : publishedSha);
        payload.put("publishStatus", publishStatus == null ? "" : publishStatus);
        return payload;
    }

    private void recordAcceptance(Long taskId, Long subTaskId, AcceptanceVerifier.Result acceptance,
                                  String candidateSha) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("status", acceptance.status().name());
        payload.put("message", acceptance.message());
        payload.put("candidateSha", candidateSha == null ? "" : candidateSha);
        if (acceptance.verifiedSha() != null) {
            payload.put("verifiedSha", acceptance.verifiedSha());
        }
        if (acceptance.command() != null) {
            payload.put("cmd", acceptance.command());
        }
        if (acceptance.exitCode() != null) {
            payload.put("exitCode", acceptance.exitCode());
        }
        if (acceptance.output() != null) {
            payload.put("output", acceptance.output());
        }
        recordTimeline(taskId, subTaskId, TimelineEventCode.GIT_ACCEPTANCE_VERIFIED, payload);
    }

    private String refSha(Path repoDir, String ref) {
        try {
            return branchService.refSha(repoDir, ref).orElse(null);
        } catch (ExecutorBranchService.BranchCreateException e) {
            log.warn("读取分支 sha 失败: ref={}, err={}", ref, e.getMessage());
            return null;
        }
    }

    private static String trackingSha(Path repoDir, String taskBranch) {
        try (Git git = Git.open(repoDir.toFile())) {
            Ref tracking = git.getRepository()
                    .exactRef(Constants.R_REMOTES + "origin/" + taskBranch);
            return tracking == null || tracking.getObjectId() == null
                    ? null : tracking.getObjectId().getName();
        } catch (Exception e) {
            return null;
        }
    }
}
