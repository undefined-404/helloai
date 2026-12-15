package com.helloai.core.task.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import cn.dev33.satoken.stp.StpUtil;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.ReviewResult;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.runtime.git.BranchNaming;
import com.helloai.core.agent.runtime.git.DeliverySnapshotReader;
import com.helloai.core.agent.runtime.git.GitAuditReader;
import com.helloai.core.agent.runtime.git.GitWorkspaceLocator;
import com.helloai.core.agent.runtime.workspace.WorkspaceLease;
import com.helloai.core.agent.runtime.workspace.WorkspaceLeaseService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ProjectCatalogService;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.entity.TaskTimeline;
import com.helloai.core.task.mapper.SubTaskMapper;
import com.helloai.core.task.mapper.TaskMapper;
import com.helloai.core.task.port.LatestReview;
import com.helloai.core.task.port.ReviewPort;
import com.helloai.core.task.port.TaskGitDeliveryView;
import com.helloai.core.task.service.DeliveryStateService;
import com.helloai.core.task.service.TaskGitDeliveryService;
import com.helloai.core.task.service.TaskLifecycleService;
import com.helloai.core.task.service.TaskTimelineService;
import com.helloai.core.task.service.TaskWorkspaceQueueService;
import com.helloai.core.shared.util.CurrentUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Git 交付面板聚合实现（`GT-15` / `B4-3` + `GT-16b`）。
 *
 * <p>四区全部由既有事实现算：工作区读 project/workspace + JGit HEAD + 租约/队列；
 * 改动按 {@code baseSha..mergedSha} 现算 diff 与提交区间；验收优先
 * {@code task.context.gitDelivery} 证据包、缺失字段回落 {@code git_acceptance_verified}
 * 时间线；未知值保持 {@code null} 并写 {@code warnings}，不造字段。</p>
 *
 * <p><b>归属纪律（2026-12-14 复核补）</b>：三个端点全部先过 {@link #requireVisibleTask}——
 * 仅任务 {@code owner_id} 本人或持 {@code task:manage} 可调，判据与
 * {@code TaskWorkspaceQueueServiceImpl#releaseManually} 同一口径（只用 {@code owner_id}，
 * 不用 {@code createBy}：MetaObjectHandler 恒填 {@code "system"}，是假守卫）。
 * 读端点收益不止「元数据」：{@code files[].diff} 是完整源码，列表过滤了而读点没过滤，
 * 等于把他人私有仓库的改动原文读走。</p>
 *
 * <p><b>写端点三段门禁</b>：① 归属（同上）；② 状态必须恰为 {@code READY_FOR_HUMAN}；
 * ③ 无未完成子任务。②③ 缺一不可——{@code HUMAN_ACCEPTED} 与 {@code DELIVERY_BLOCKED}
 * 都是吸收态，误写只能改库恢复，所以宁可拒绝也不能放宽。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskGitDeliveryServiceImpl implements TaskGitDeliveryService {

    private static final String KEY_AUDIT_BASE = "gitAuditBase";
    private static final Set<String> ACCEPTANCE_STATUSES = Set.of(
            "PASSED", "FAILED", "ENVIRONMENT_UNAVAILABLE", "INCONCLUSIVE",
            "NOT_APPLICABLE", "NOT_EXECUTED", "NOT_DECLARED");

    private final TaskMapper taskMapper;
    private final SubTaskMapper subTaskMapper;
    private final TaskTimelineService taskTimelineService;
    private final TaskWorkspaceQueueService taskWorkspaceQueueService;
    private final DeliveryStateService deliveryStateService;
    private final ProjectCatalogService projectCatalogService;
    private final GitWorkspaceLocator gitWorkspaceLocator;
    private final WorkspaceLeaseService workspaceLeaseService;
    private final ReviewPort reviewPort;
    private final AgentService agentService;
    /** 人工通过验收后重放收尾判据（任务 DONE 以交付签收为前置，见 tryCloseTask）。 */
    private final TaskLifecycleService taskLifecycleService;

    @Override
    public TaskGitDeliveryView get(Long taskId) {
        Task task = requireVisibleTask(taskId);
        DeliveryState state = stateOf(task);
        boolean required = state != DeliveryState.NOT_REQUIRED;
        Map<String, Object> context = task.getContext() != null ? task.getContext() : Map.of();
        Map<String, Object> evidence = asMap(context.get(DeliveryStateService.KEY_DELIVERY_EVIDENCE));
        List<String> warnings = new ArrayList<>();

        TaskTimeline latestAcceptance = safeLatest(taskId, TimelineEventCode.GIT_ACCEPTANCE_VERIFIED);
        TaskTimeline latestBoundary = safeLatest(taskId, TimelineEventCode.GIT_BOUNDARY_SYNCED);
        Map<String, Object> acceptancePayload = payloadOf(latestAcceptance);
        Map<String, Object> boundaryPayload = payloadOf(latestBoundary);

        String branch = BranchNaming.task(taskId);
        Path repoDir = null;
        String baseBranch = null;
        TaskGitDeliveryView.Workspace workspaceView = null;

        if (task.getWorkspaceId() == null) {
            warnings.add("任务未绑定项目工作区（workspace_id 为空），无法读取云端仓库与交付状态");
            repoDir = gitWorkspaceLocator.repoDir(taskId);
        } else {
            ProjectCatalogService.WorkspaceDetails details =
                    projectCatalogService.describeWorkspace(task.getWorkspaceId());
            if (details == null || details.status() != ProjectCatalogService.WorkspaceStatus.USABLE) {
                if (details != null && details.status() == ProjectCatalogService.WorkspaceStatus.PROJECT_RETIRED) {
                    warnings.add("任务绑定的项目已下架，无法读取云端仓库与交付状态");
                } else {
                    warnings.add("任务绑定的工作区不可用，无法读取云端仓库与交付状态");
                }
                repoDir = gitWorkspaceLocator.repoDir(taskId);
            } else {
                baseBranch = details.baseBranch();
                repoDir = gitWorkspaceLocator.repoDir(taskId);
                String workspacePath = null;
                Path boundPath = gitWorkspaceLocator.workspaceRepoPath(task.getWorkspaceId());
                if (boundPath != null) {
                    workspacePath = boundPath.toString();
                } else {
                    warnings.add("未配置工作区根目录，无法定位云端仓库路径");
                }

                String headSha = null;
                String headSubject = null;
                String headAt = null;
                if (repoDir == null) {
                    warnings.add("无法定位任务仓库目录（git 未启用或未配置工作区根目录）");
                } else if (!isGitRepo(repoDir)) {
                    warnings.add("云端仓库尚未就位（目录不存在或不是 git 仓库）: " + repoDir);
                } else {
                    try {
                        DeliverySnapshotReader.HeadInfo head = DeliverySnapshotReader.head(repoDir, branch);
                        if (head == null) {
                            warnings.add("任务分支 " + branch + " 尚未创建");
                        } else {
                            headSha = head.sha();
                            headSubject = head.subject();
                            headAt = head.at();
                        }
                    } catch (GitAuditReader.NotARepositoryException e) {
                        warnings.add("读取任务分支 HEAD 失败: " + e.getMessage());
                    }
                }

                String leaseOwner = null;
                try {
                    WorkspaceLease lease = workspaceLeaseService.findActiveByWorkspace(task.getWorkspaceId());
                    if (lease != null && lease.getTaskId() != null) {
                        leaseOwner = "task:" + lease.getTaskId();
                    }
                } catch (Exception e) {
                    log.warn("读取工作区租约失败: taskId={}, workspaceId={}, err={}",
                            taskId, task.getWorkspaceId(), e.getMessage());
                }

                Integer queuePosition = null;
                Integer queueTotal = null;
                try {
                    TaskWorkspaceQueueService.QueuePosition queuePositionInfo =
                            taskWorkspaceQueueService.queuePosition(taskId);
                    if (queuePositionInfo != null && queuePositionInfo.position() > 0) {
                        queuePosition = queuePositionInfo.position();
                        queueTotal = queuePositionInfo.total() > 0 ? queuePositionInfo.total() : null;
                    }
                } catch (Exception e) {
                    log.warn("读取工作区队列位置失败: taskId={}, err={}", taskId, e.getMessage());
                }

                workspaceView = new TaskGitDeliveryView.Workspace(
                        emptyIfNull(details.projectName()),
                        emptyIfNull(details.repoUrl()),
                        details.projectId(),
                        details.workspaceId(),
                        workspacePath,
                        baseBranch,
                        branch,
                        headSha,
                        headSubject,
                        headAt,
                        leaseOwner,
                        queuePosition,
                        queueTotal);
            }
        }

        TaskGitDeliveryView.Changes changes = buildChanges(taskId, state, required, context, evidence,
                boundaryPayload, baseBranch, repoDir, warnings);
        LatestReview latestReview = null;
        try {
            latestReview = reviewPort.latestReviewByTaskId(taskId);
        } catch (Exception e) {
            log.warn("读取任务最新审查记录失败: taskId={}, err={}", taskId, e.getMessage());
        }
        TaskGitDeliveryView.Acceptance acceptance = buildAcceptance(taskId, state, required, evidence,
                latestAcceptance, acceptancePayload, boundaryPayload, latestReview, repoDir, warnings);
        TaskGitDeliveryView.Actions actions = buildActions(state, task);

        return new TaskGitDeliveryView(
                taskId,
                emptyIfNull(task.getTitle()),
                state,
                required,
                workspaceView,
                changes,
                acceptance,
                "git fetch origin " + branch + " && git checkout -b review/t" + taskId + " FETCH_HEAD",
                actions,
                warnings);
    }

    @Override
    public void accept(Long taskId) {
        Task task = requireHumanAcceptable(taskId, "通过验收");
        deliveryStateService.moveTo(task.getId(), DeliveryState.HUMAN_ACCEPTED, "HUMAN_ACCEPTED");
        // 签收是任务收尾的最后一个前置（TaskLifecycleServiceImpl#tryCloseTask）：通过后立刻重放收尾；
        // 失败不把已提交的签收回滚为错误——巡检①（reconcileSettledTasks）会按同一判据补收尾。
        try {
            taskLifecycleService.tryCloseTask(task.getId());
        } catch (Exception e) {
            log.warn("通过验收后任务收尾失败（巡检兜底）: taskId={}, err={}", task.getId(), e.getMessage());
        }
    }

    @Override
    public void reject(Long taskId, String reason) {
        // 先归属与门禁、后参数：越权者对他人任务无论传什么原因都应拿到同一个 403，
        // 不能靠「400 还是 403」区分出任务是否存在、状态如何。
        Task task = requireHumanAcceptable(taskId, "驳回");
        if (reason == null || reason.isBlank()) {
            throw new BizException(400, "驳回原因不能为空");
        }
        deliveryStateService.moveTo(task.getId(), DeliveryState.DELIVERY_BLOCKED, "HUMAN_REJECTED");
    }

    /**
     * 读取任务并校验可读性（`B4-3` 复核补）。
     *
     * <p>{@code owner_id} 为空的存量任务按「不归属任何人」处理：只有 {@code task:manage}
     * 可读（fail-close）。{@code CurrentUser.userId()} 取不到时同样走权限码分支，
     * 取不到即拒——异步线程无上下文的情况不该读到源码 diff。</p>
     */
    private Task requireVisibleTask(Long taskId) {
        Task task = taskId == null ? null : taskMapper.selectById(taskId);
        if (task == null) {
            throw new BizException(400, "任务不存在: " + taskId);
        }
        if (!isOwnerOrManager(task)) {
            throw new BizException(403, "无权访问该任务的交付详情: taskId=" + taskId);
        }
        return task;
    }

    /**
     * 人工验收前置三判（`D1` 归属 / `D3` 状态门禁 / `D5` 未完成子任务），全部在写库前，
     * 任一不符即拒绝且不落库。
     *
     * <p><b>为什么状态必须恰为 {@code READY_FOR_HUMAN}</b>：迁移矩阵允许「任意非吸收态 →
     * {@code DELIVERY_BLOCKED}」，若只靠矩阵，{@code EXECUTING} 的任务也能被一次点击推进
     * 吸收态并永久卡死。矩阵表达的是「状态机允许怎么走」，端点表达的是「人此刻能做什么」，
     * 后者更窄，必须单独收紧。</p>
     *
     * <p><b>为什么还要看子任务</b>：多子任务任务的第一个子任务发布后即进入
     * {@code READY_FOR_HUMAN}，此时任务仍在执行；若此时点通过，状态轴进吸收态，后续所有
     * {@code moveIfRequired} 都会因非法迁移被吞成 WARN —— 面板显示「已验收」而任务其实还在跑。
     * 所以「所有子任务都已 DONE / CANCELLED」是人工收尾的前提。</p>
     */
    private Task requireHumanAcceptable(Long taskId, String action) {
        Task task = requireVisibleTask(taskId);
        if (isTaskTerminal(task)) {
            throw new BizException(400, "任务已结束，交付状态只读，不可" + action + ": taskId=" + taskId);
        }
        DeliveryState state = stateOf(task);
        if (state != DeliveryState.READY_FOR_HUMAN) {
            throw new BizException(400, "仅「待人工验收」状态可" + action + "，当前交付状态: " + state);
        }
        long unfinished = countUnfinishedSubTasks(taskId);
        if (unfinished < 0) {
            // 查不到就不能假定「没有」：吸收态误写不可逆，宁可让操作者晚点重试
            throw new BizException(400, "无法确认任务子任务完成情况，请稍后重试: taskId=" + taskId);
        }
        if (unfinished > 0) {
            throw new BizException(400, "任务仍有 " + unfinished + " 个子任务未完成，暂不可" + action
                    + "（需所有子任务交付完成后才能收尾）");
        }
        return task;
    }

    /**
     * 未完成子任务计数。
     *
     * @return 计数（0 = 全部终态 / 无子任务）；{@code -1} = 查询失败（调用方按 fail-close 拒绝）
     */
    private long countUnfinishedSubTasks(Long taskId) {
        try {
            Long count = subTaskMapper.selectCount(new LambdaQueryWrapper<SubTask>()
                    .eq(SubTask::getTaskId, taskId)
                    .notIn(SubTask::getStatus, SubTaskStatus.DONE, SubTaskStatus.CANCELLED));
            return count == null ? 0L : count;
        } catch (Exception e) {
            log.warn("统计未完成子任务失败（fail-close，拒绝人工验收）: taskId={}, err={}",
                    taskId, e.getMessage());
            return -1L;
        }
    }

    private static DeliveryState stateOf(Task task) {
        return task.getDeliveryState() != null ? task.getDeliveryState() : DeliveryState.NOT_REQUIRED;
    }

    private static boolean isOwnerOrManager(Task task) {
        Long current = CurrentUser.userId();
        if (current != null && task.getOwnerId() != null && current.equals(task.getOwnerId())) {
            return true;
        }
        try {
            return StpUtil.hasPermission("task:manage");
        } catch (Exception e) {
            return false;
        }
    }

    private TaskGitDeliveryView.Changes buildChanges(Long taskId, DeliveryState state, boolean required,
                                                     Map<String, Object> context, Map<String, Object> evidence,
                                                     Map<String, Object> boundaryPayload,
                                                     String baseBranch, Path repoDir, List<String> warnings) {
        String baseSha = firstText(context.get(KEY_AUDIT_BASE), evidence.get("baseSha"));
        if (baseSha == null && repoDir != null && isGitRepo(repoDir) && !isBlank(baseBranch)) {
            try {
                baseSha = DeliverySnapshotReader.resolve(repoDir, baseBranch);
            } catch (GitAuditReader.NotARepositoryException e) {
                log.debug("解析项目基线失败: taskId={}, branch={}, err={}", taskId, baseBranch, e.getMessage());
            }
        }
        String mergedSha = text(boundaryPayload.get("mergedSha"));

        List<TaskGitDeliveryView.FileChange> files = new ArrayList<>();
        List<TaskGitDeliveryView.Commit> commits = new ArrayList<>();
        if (baseSha != null && mergedSha != null) {
            if (repoDir == null || !isGitRepo(repoDir)) {
                warnings.add("任务仓库不可读，无法计算改动清单");
            } else {
                try {
                    List<DeliverySnapshotReader.FileDiff> diffs =
                            DeliverySnapshotReader.diff(repoDir, baseSha, mergedSha);
                    for (DeliverySnapshotReader.FileDiff diff : diffs) {
                        files.add(new TaskGitDeliveryView.FileChange(diff.path(), diff.changeType(),
                                diff.additions(), diff.deletions(), diff.binary(), diff.diff()));
                    }
                    List<DeliverySnapshotReader.CommitInfo> commitInfos =
                            DeliverySnapshotReader.commits(repoDir, baseSha, mergedSha);
                    for (DeliverySnapshotReader.CommitInfo commit : commitInfos) {
                        commits.add(new TaskGitDeliveryView.Commit(commit.sha(), commit.subTaskId(),
                                commit.author(), commit.subject(), commit.at()));
                    }
                } catch (GitAuditReader.NotARepositoryException e) {
                    warnings.add("读取 Git 改动失败: " + e.getMessage());
                }
            }
        } else if ((required || state != DeliveryState.NOT_REQUIRED)
                && state != DeliveryState.PREPARING && state != DeliveryState.EXECUTING
                && state != DeliveryState.REVIEWING) {
            warnings.add("缺少基线或合并提交，无法计算改动清单");
        }
        return new TaskGitDeliveryView.Changes(baseSha, mergedSha, commits.size(), files, commits);
    }

    private TaskGitDeliveryView.Acceptance buildAcceptance(Long taskId, DeliveryState state, boolean required,
                                                           Map<String, Object> evidence,
                                                           TaskTimeline latestAcceptance,
                                                           Map<String, Object> acceptancePayload,
                                                           Map<String, Object> boundaryPayload,
                                                           LatestReview latestReview, Path repoDir,
                                                           List<String> warnings) {
        String command = firstText(evidence.get("acceptanceCommand"), acceptancePayload.get("cmd"));
        String status = text(acceptancePayload.get("status"));
        if (status == null || !ACCEPTANCE_STATUSES.contains(status)) {
            status = "NOT_EXECUTED";
        }
        Integer exitCode = firstInt(evidence.get("exitCode"), acceptancePayload.get("exitCode"));
        Long durationMs = firstLong(evidence.get("durationMs"), acceptancePayload.get("durationMs"));
        String environment = firstText(evidence.get("env"), acceptancePayload.get("env"),
                acceptancePayload.get("environment"));
        String executedAt = latestAcceptance != null && latestAcceptance.getCreateTime() != null
                ? latestAcceptance.getCreateTime().toString() : null;
        String verifiedSha = firstText(evidence.get("verifiedSha"), acceptancePayload.get("verifiedSha"));
        String publishedSha = firstText(evidence.get("publishedSha"),
                boundaryPayload.get("mergedSha"));
        String reviewedSha = text(evidence.get("reviewedSha"));
        String consistency = consistency(verifiedSha, publishedSha, reviewedSha, repoDir);
        String outputSummary = text(acceptancePayload.get("output"));

        Long relatedSubTaskId = latestAcceptance != null ? latestAcceptance.getSubTaskId() : null;
        if (relatedSubTaskId == null && latestReview != null) {
            relatedSubTaskId = latestReview.subTaskId();
        }
        AcceptanceKind kind = resolveKind(relatedSubTaskId);

        if ((state == DeliveryState.VERIFYING || state == DeliveryState.READY_FOR_HUMAN
                || state == DeliveryState.HUMAN_ACCEPTED || state == DeliveryState.DELIVERY_BLOCKED)
                && kind == AcceptanceKind.AUTOMATED && command == null) {
            warnings.add("验收类型为 AUTOMATED 但未声明验收命令，无法判定机器验收通过");
        }

        TaskGitDeliveryView.Reviewer reviewer = buildReviewer(latestReview);
        return new TaskGitDeliveryView.Acceptance(kind, command, status, exitCode, durationMs,
                environment, executedAt, verifiedSha, publishedSha, consistency, outputSummary,
                reviewer);
    }

    private AcceptanceKind resolveKind(Long subTaskId) {
        if (subTaskId == null) {
            return AcceptanceKind.DEFAULT();
        }
        try {
            SubTask subTask = subTaskMapper.selectById(subTaskId);
            if (subTask != null && subTask.getAcceptanceKind() != null) {
                return subTask.getAcceptanceKind();
            }
        } catch (Exception e) {
            log.warn("读取子任务验收类型失败: subTaskId={}, err={}", subTaskId, e.getMessage());
        }
        return AcceptanceKind.DEFAULT();
    }

    private TaskGitDeliveryView.Reviewer buildReviewer(LatestReview latestReview) {
        if (latestReview == null) {
            return new TaskGitDeliveryView.Reviewer("PENDING", "—", null, null);
        }
        String verdict = mapVerdict(latestReview.result());
        String agentName = resolveAgentName(latestReview.reviewerAgentId());
        String at = latestReview.at() != null ? latestReview.at().toString() : null;
        return new TaskGitDeliveryView.Reviewer(verdict, agentName, at, latestReview.comment());
    }

    private String resolveAgentName(Long reviewerAgentId) {
        if (reviewerAgentId == null) {
            return "—";
        }
        try {
            AgentProfileSnapshot profile = agentService.getProfileById(reviewerAgentId);
            if (profile != null && profile.name() != null && !profile.name().isBlank()) {
                return profile.name();
            }
        } catch (Exception e) {
            log.warn("读取审核者名称失败: agentId={}, err={}", reviewerAgentId, e.getMessage());
        }
        return "—";
    }

    private static String mapVerdict(ReviewResult result) {
        if (result == null) {
            return "PENDING";
        }
        return switch (result) {
            case APPROVED -> "APPROVED";
            case REJECTED -> "CHANGES_REQUESTED";
            default -> "PENDING";
        };
    }

    /**
     * 提交一致性（`B4-2` 前的现有语义）：verified 与 published 等值 + reviewed 是 published
     * 祖先（相等也算）⇒ MATCH；reviewed 缺失 fail-close 为 MISMATCH。
     */
    private String consistency(String verifiedSha, String publishedSha, String reviewedSha, Path repoDir) {
        if (isBlank(verifiedSha)) {
            return "NOT_VERIFIED";
        }
        if (isBlank(publishedSha)) {
            return "NOT_PUBLISHED";
        }
        if (!verifiedSha.equals(publishedSha)) {
            return "MISMATCH";
        }
        if (isBlank(reviewedSha)) {
            return "MISMATCH";
        }
        if (reviewedSha.equals(publishedSha)) {
            return "MATCH";
        }
        if (repoDir != null && isGitRepo(repoDir)) {
            try {
                return DeliverySnapshotReader.isAncestor(repoDir, reviewedSha, publishedSha)
                        ? "MATCH" : "MISMATCH";
            } catch (GitAuditReader.NotARepositoryException e) {
                log.debug("判定 reviewedSha 祖先关系失败: reviewed={}, published={}, err={}",
                        reviewedSha, publishedSha, e.getMessage());
            }
        }
        return "MISMATCH";
    }

    private TaskGitDeliveryView.Actions buildActions(DeliveryState state, Task task) {
        boolean terminal = isTaskTerminal(task);
        boolean canApprove = !terminal && state == DeliveryState.READY_FOR_HUMAN;
        boolean canReject = canApprove;
        boolean canRerun = !terminal && state == DeliveryState.DELIVERY_BLOCKED;
        String blockedReason;
        if (terminal) {
            blockedReason = "任务已结束，交付信息只读";
        } else {
            blockedReason = canApprove ? null : blockedReasonFor(state);
        }
        return new TaskGitDeliveryView.Actions(canApprove, canReject, canRerun, terminal, blockedReason);
    }

    private static boolean isTaskTerminal(Task task) {
        return task != null && (task.getStatus() == TaskStatus.DONE || task.getStatus() == TaskStatus.CANCELLED);
    }

    private static String blockedReasonFor(DeliveryState state) {
        return switch (state) {
            case NOT_REQUIRED -> "非代码交付任务，无需人工验收";
            case PREPARING -> "工作区准备中，暂不可验收";
            case EXECUTING -> "任务执行中，暂不可验收";
            case REVIEWING -> "审核中，暂不可验收";
            case INTEGRATING -> "集成中，暂不可验收";
            case VERIFYING -> "验收中，暂不可验收";
            case HUMAN_ACCEPTED -> "已人工通过验收，交付流程已结束";
            case DELIVERY_BLOCKED -> "交付受阻，请查看验收结论与告警信息";
            default -> "当前状态暂不可验收";
        };
    }

    private TaskTimeline safeLatest(Long taskId, TimelineEventCode code) {
        try {
            return taskTimelineService.latestByTaskIdAndEventType(taskId, code.code());
        } catch (Exception e) {
            log.warn("读取任务时间线失败: taskId={}, eventType={}, err={}",
                    taskId, code.code(), e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return Map.of();
    }

    private static Map<String, Object> payloadOf(TaskTimeline timeline) {
        return timeline == null || timeline.getPayload() == null
                ? Map.of() : timeline.getPayload();
    }

    private static boolean isGitRepo(Path repoDir) {
        return repoDir != null && Files.isDirectory(repoDir.resolve(".git"));
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String s) {
            return s.isBlank() ? null : s;
        }
        if (value instanceof Number || value instanceof Boolean) {
            String s = String.valueOf(value);
            return s.isBlank() ? null : s;
        }
        return null;
    }

    private static String firstText(Object... values) {
        for (Object value : values) {
            String text = text(value);
            if (text != null) {
                return text;
            }
        }
        return null;
    }

    private static Integer firstInt(Object... values) {
        for (Object value : values) {
            Integer parsed = intValue(value);
            if (parsed != null) {
                return parsed;
            }
        }
        return null;
    }

    private static Integer intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        String text = text(value);
        if (text != null) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Long firstLong(Object... values) {
        for (Object value : values) {
            Long parsed = longValue(value);
            if (parsed != null) {
                return parsed;
            }
        }
        return null;
    }

    private static Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        String text = text(value);
        if (text != null) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String emptyIfNull(String value) {
        return value == null ? "" : value;
    }
}
