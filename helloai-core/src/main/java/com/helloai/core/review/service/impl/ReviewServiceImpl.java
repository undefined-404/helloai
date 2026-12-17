package com.helloai.core.review.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentEventType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.ReviewResult;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.event.AgentEventContextResolver;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.quality.DefectLabelParser;
import com.helloai.core.agent.quality.QualityProfileUpdater;
import com.helloai.core.agent.runtime.git.GitBoundarySyncService;
import com.helloai.core.agent.runtime.git.GitDispatchPayload;
import com.helloai.core.agent.runtime.git.GitMergeCoordinator;
import com.helloai.core.agent.runtime.git.GitTaskLockService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ExecutionCommandService;
import com.helloai.core.review.dto.DefectDistribution;
import com.helloai.core.review.dto.QualityTrendPoint;
import com.helloai.core.review.dto.RecheckStats;
import com.helloai.core.review.dto.ReviewerLeniency;
import com.helloai.core.review.dto.ReworkRoundPoint;
import com.helloai.core.review.entity.ReviewRecheckLog;
import com.helloai.core.review.entity.ReviewRecord;
import com.helloai.core.review.mapper.ReviewRecheckLogMapper;
import com.helloai.core.review.mapper.ReviewRecordMapper;
import com.helloai.core.review.service.ReviewService;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.agent.service.RewardService;
import com.helloai.core.task.service.DeliveryStateService;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 审查服务实现：人工审查、自动核验落库与审查记录查询。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewServiceImpl extends ServiceImpl<ReviewRecordMapper, ReviewRecord>
        implements ReviewService {

    private final SubTaskService subTaskService;
    private final RewardService rewardService;
    private final AgentService agentService;
    private final ExecutionCommandService executionCommandService;
    private final TaskTimelineService taskTimelineService;
    /** Agent 事件记录器（人工审核终态事件 REVIEW_APPROVED/REVIEW_REJECTED）。 */
    private final AgentEventRecorder agentEventRecorder;
    /** 反馈回路第 1 层：review_record 落库后同事务增量维护质量画像（best-effort 不阻断）。 */
    private final QualityProfileUpdater qualityProfileUpdater;
    /** 反馈回路：抽检候选查询与抽检日志落库（review_recheck_log，同域 Mapper）。 */
    private final ReviewRecheckLogMapper reviewRecheckLogMapper;
    /** `GT-8`/`GT-12B`：人工验收通过后的合并 + 发布（与自动核验同一出口）。 */
    private final GitBoundarySyncService gitBoundarySyncService;
    /** `GT-2` / `GT-15`：人工路径发布事实与交付状态写回通道。 */
    private final TaskService taskService;
    private final DeliveryStateService deliveryStateService;
    /** `GT-15 / B4-2`：人工通过整条链路（校验 → 候选准备 → 审核事务 → git 收口）的任务级锁（可重入）。 */
    private final GitMergeCoordinator mergeCoordinator;
    /** 人工通过链路内「审核落库」事务的事务管理器（构建独立 TransactionTemplate，见 {@link #initCreateReviewTx}）。 */
    private final PlatformTransactionManager transactionManager;

    private TransactionTemplate createReviewTx;

    @PostConstruct
    void initCreateReviewTx() {
        this.createReviewTx = new TransactionTemplate(transactionManager);
    }

    private static final Map<Integer, Integer> SCORE_RULES = Map.of(
            5, 5,   // 超出预期
            4, 5,   // 完全达标
            3, 0,   // 基本达标
            2, -5,  // 部分不足
            1, -5   // 严重不足
    );

    @Override
    public void validateManualReviewRequest(Long subTaskId, ReviewResult result, int score, String issues) {
        validateManualReviewRequestAndGet(subTaskId, result, score, issues);
    }

    @Override
    public ReviewRecord approveManualReview(Long subTaskId, Long reviewerAgentId,
                                            int score, String issues, String comment, Long reworkAgentId) {
        if (subTaskId == null) {
            throw new BizException("子任务 ID 不能为空");
        }
        // 先做无副作用廉价校验，非法请求不抢锁
        SubTaskView visible = validateManualReviewRequestAndGet(
                subTaskId, ReviewResult.APPROVED, score, issues);
        Long taskId = visible.taskId();
        if (taskId == null) {
            return approveManualReviewLocked(subTaskId, reviewerAgentId, score, issues, comment, reworkAgentId);
        }
        try {
            // ★B4-2 并发闭环：校验 → 候选准备 → 审核事务（提交后释放行锁）→ git 收口整条链入任务锁；
            //   同线程嵌套的候选准备 / onSubTaskApproved 走 ReentrantLock 重入，不重复抢 DB 租约。
            return mergeCoordinator.withTaskLock(taskId, () ->
                    approveManualReviewLocked(subTaskId, reviewerAgentId, score, issues, comment, reworkAgentId));
        } catch (GitTaskLockService.TaskLockTimeoutException e) {
            throw new BizException("任务交付锁获取超时（" + e.reason() + "），人工审核未执行: taskId=" + taskId);
        }
    }

    /**
     * 任务锁内的人工通过链路：拿锁后复查子任务状态（并发后到者见到 DONE 直接拒绝，零副作用），
     * 再准备候选、经独立事务提交审核落库、最后在事务外做 git 收口。
     */
    private ReviewRecord approveManualReviewLocked(Long subTaskId, Long reviewerAgentId,
                                                   int score, String issues, String comment, Long reworkAgentId) {
        SubTaskView subTask = validateManualReviewRequestAndGet(
                subTaskId, ReviewResult.APPROVED, score, issues);
        prepareCandidateForManualApproval(subTaskId);
        ReviewRecord record = createReviewTx.execute(status -> doCreateReview(
                subTask, reviewerAgentId, ReviewResult.APPROVED, score, issues, comment, reworkAgentId));
        finalizeApprovedManualReview(subTaskId);
        return record;
    }

    /** 人工审查请求的廉价校验（无副作用），返回子任务视图供事务内方法复用。 */
    private SubTaskView validateManualReviewRequestAndGet(Long subTaskId, ReviewResult result,
                                                          int score, String issues) {
        if (result == null
                || (result != ReviewResult.APPROVED && result != ReviewResult.REJECTED)) {
            // `RV-2`：INCONCLUSIVE 只能由自动核验产生；人工入口只允许通过/驳回，
            // 否则会落入下方 else 支路被当成「驳回」并触发返工（与 INCONCLUSIVE 语义冲突）
            throw new BizException("人工审查结论仅支持 APPROVED / REJECTED");
        }
        if (result == ReviewResult.REJECTED && (issues == null || issues.isBlank())) {
            throw new BizException("驳回时必须填写问题描述（issues）");
        }
        if (score < 1 || score > 5) {
            throw new BizException("评分必须 1-5，当前: " + score);
        }

        SubTaskView subTask = subTaskService.getView(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        // 核验熔断（返工达上限）后子任务已转入 DEAD_LETTER 死信池，
        // 人工介入面板仍通过 reviewApi 处置（直接通过 → complete；驳回改派 → reworkFresh），
        // 故 DEAD_LETTER 与 REVIEW 同等可审查。
        if (subTask.status() != SubTaskStatus.REVIEW
                && subTask.status() != SubTaskStatus.DEAD_LETTER) {
            throw new BizException("子任务状态为 " + subTask.status() + "，只有 REVIEW/DEAD_LETTER 状态才能审查");
        }
        return subTask;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReviewRecord createReview(Long subTaskId, Long reviewerAgentId,
                                     ReviewResult result, int score,
                                     String issues, String comment, Long reworkAgentId) {
        SubTaskView subTask = validateManualReviewRequestAndGet(subTaskId, result, score, issues);
        return doCreateReview(subTask, reviewerAgentId, result, score, issues, comment, reworkAgentId);
    }

    /**
     * 审核落库与流转本体。调用方必须已在事务内（{@link #createReview} 的 {@code @Transactional}
     * 或 {@link #approveManualReviewLocked} 的 {@link #createReviewTx}）。
     */
    private ReviewRecord doCreateReview(SubTaskView subTask, Long reviewerAgentId,
                                        ReviewResult result, int score,
                                        String issues, String comment, Long reworkAgentId) {
        Long subTaskId = subTask.id();
        Long executorAgentId = subTask.assignedAgentId();
        issues = issues == null ? null : issues.trim();

        if (result == ReviewResult.APPROVED) {
            // B4-2：候选准备是长耗时/非幂等外部操作，必须在事务外由 prepareCandidateForManualApproval
            // 完成；事务内只做只读防御检查，禁止无候选直接 FF/发布。
            requirePreparedCandidateForManualApproval(subTask);
        }

        long round = count(new LambdaQueryWrapper<ReviewRecord>()
                .eq(ReviewRecord::getSubTaskId, subTaskId)) + 1;

        ReviewRecord record = new ReviewRecord();
        record.setSubTaskId(subTaskId);
        record.setReviewerAgentId(reviewerAgentId);
        record.setResult(result);
        record.setScore(score);
        record.setIssues(issues);
        record.setComment(comment);
        record.setRound((int) round);
        save(record);

        // 反馈回路第 1 层：画像增量维护与 review_record 同事务（失败不阻断审查主链路）
        qualityProfileUpdater.onReviewRecordPersisted(executorAgentId,
                record.getId(), record.getRound(), record.getResult(),
                record.getScore(), record.getIssues());

        if (result == ReviewResult.APPROVED) {
            // 修复: APPROVED 走 complete() 触发 5 因子隐式评分（score_factors/composite_score/score_grade/completed_at + reward_log）
            subTaskService.complete(subTaskId);
            // ★GT-8 + GT-12B 闸门的人工分支：与 SubTaskReviewServiceImpl 的自动通过分支是
            // 同一个闸门、同一个出口。两条路径都要接——只接自动那条，人工验收通过的产出
            // 永远不会合进任务分支、也永远不发布，而「审核通过」看起来完全正常。
            // ★B4-2/S2：git 收口（onSubTaskApproved：四值闸门/FF/发布/交付状态）必须在
            //   本事务提交、task 行锁释放之后由调用方执行 finalizeApprovedManualReview；
            //   留在事务内会与证据/发布事实的 REQUIRES_NEW 写回争同一 task 行 → 自锁。
            // 可观测：人工验收通过落 timeline（OPS 泳道），与自动核验 sub_task_auto_review_passed 对称；
            // 修复前人工审查路径无任何 timeline 事件，死信回收后时间线断层（LOG-20260903-005）
            recordManualReviewEvent(subTask, reviewerAgentId, result, score, issues, comment, reworkAgentId, round);
            // 埋点补齐（对账发现）：人工验收仅落 timeline、不落 agent_event，
            // 导致 DONE 终态末条事件非 review_approved（对账 WARN 41 条，命中样本 c3gs-r1 同源）；
            // 补发 REVIEW_APPROVED 使终态投影一致（与自动核验 recordReviewEventSafely 同构降级）
            recordReviewEventSafely(subTask, reviewerAgentId, AgentEventType.REVIEW_APPROVED,
                    score, issues, comment, round);
        } else {
            // 人工驳回同样落 timeline（人工驳回审查事件；改派/重置由 reworkFresh 落 sub_task_manual_rework_reset）
            recordManualReviewEvent(subTask, reviewerAgentId, result, score, issues, comment, reworkAgentId, round);
            // 人工驳回补发 REVIEW_REJECTED（reworkFresh 后 REWORK 期望末条
            // 为 review_rejected/rework_started），与自动核验驳回路径对称
            recordReviewEventSafely(subTask, reviewerAgentId, AgentEventType.REVIEW_REJECTED,
                    score, issues, comment, round);
            // 人工驳回的原因不只落 review_record / timeline，还要进入返工上下文：
            // 内部 LLM 的返工 prompt 与外部 Agent 的收件箱摘要都读取 reviewHistory。
            appendManualRejectHistory(subTaskId, reviewerAgentId, score, issues, comment);
            // §6.57 人工驳回 = 用户拍板开启新一轮：reworkFresh 重置返工计数并清除人工介入标记，
            // 避免改派后的新执行者提交时仍命中 skip_max_rework 跳过自动核验、无节点流转
            subTaskService.reworkFresh(subTaskId, reworkAgentId);
            try {
                gitBoundarySyncService.cleanupCandidate(subTaskId);
            } catch (Exception e) {
                log.warn("人工驳回后清理候选集成目录失败（不阻断驳回）: subTaskId={}, err={}",
                        subTaskId, e.getMessage());
            }
            try {
                gitBoundarySyncService.archiveRejectedAttempt(subTaskId);
            } catch (Exception e) {
                log.warn("人工驳回后归档执行者分支失败（不阻断驳回，保留远端分支）: subTaskId={}, err={}",
                        subTaskId, e.getMessage());
            }
            // §6.100 人工驳回改派内循环闭合：对 API_KEY_LLM 执行者补发执行命令。
            // 执行链完全由 execution_record 驱动，改派不补命令则子任务永久停留 REWORK 卡死
            // （与 SubTaskReviewServiceImpl.rejectAndRework 自动驳回补发范式对齐）。
            Long targetExecutor = reworkAgentId != null ? reworkAgentId : subTask.assignedAgentId();
            if (targetExecutor != null) {
                AgentProfileSnapshot executor = agentService.getProfileById(targetExecutor);
                if (executor != null && executor.accessType() == AgentAccessType.API_KEY_LLM) {
                    try {
                        // LOG-20260904-009：requiredSkills 装箱透传
                        // （task 域数据随命令正向传入执行侧，禁止执行侧反向依赖 task）
                        // G-010：改用并集装箱（子任务级 ∪ 任务级），核验与执行同清单
                        executionCommandService.createAssignedCommand(subTaskId, targetExecutor, "manual-review-rework",
                                subTaskService.mergeSkills(subTask.id()));
                        log.info("人工驳回返工执行命令已下发: subTaskId={}, executorAgentId={}",
                                subTaskId, targetExecutor);
                    } catch (Exception e) {
                        log.warn("人工驳回返工执行命令下发失败（子任务停留 REWORK 等兜底）: subTaskId={}, err={}",
                                subTaskId, e.getMessage());
                    }
                }
            }
        }

        // 简易奖励（与原 行为兼容：按 review.score 直接加减固定分）
        if (executorAgentId != null) {
            Integer delta = SCORE_RULES.get(score);
            if (delta != null && delta != 0) {
                rewardService.addReward(executorAgentId, "审查评分 " + score + " 分", delta, subTaskId);
            }
        }

        log.info("审查完成: subTaskId={}, result={}, score={}, round={}",
                subTaskId, result.name(), score, round);
        return record;
    }

    /**
     * 把人工驳回意见写入 {@code sub_task.context.reviewHistory}（与自动核验驳回同形）。
     *
     * <p>人工审查原先只落 {@code review_record} / timeline；内部 LLM 的返工 prompt 与外部
     * Agent 的收件箱摘要都从 {@code reviewHistory} 读取返工原因，不补这一笔时人工填写的
     * 驳回内容只能人工去查，执行者拿不到。结构沿用自动路径的字段，避免两套 schema。</p>
     */
    @SuppressWarnings("unchecked")
    private void appendManualRejectHistory(Long subTaskId, Long reviewerAgentId,
                                           int score, String issues, String comment) {
        try {
            SubTaskView fresh = subTaskService.getView(subTaskId);
            if (fresh == null) {
                return;
            }
            Map<String, Object> ctx = new HashMap<>(
                    fresh.context() != null ? fresh.context() : Map.of());
            List<Map<String, Object>> history = new ArrayList<>();
            Object existing = ctx.get("reviewHistory");
            if (existing instanceof List<?> existingList) {
                for (Object item : existingList) {
                    if (item instanceof Map<?, ?> map) {
                        history.add(new HashMap<>((Map<String, Object>) map));
                    }
                }
            } else if (ctx.get("lastAutoReview") instanceof Map<?, ?> legacy) {
                Map<String, Object> first = new HashMap<>();
                first.put("round", 1);
                first.put("ts", OffsetDateTime.now().toString());
                first.put("reviewerAgentId", legacy.get("reviewerAgentId"));
                first.put("issues", legacy.get("issues"));
                first.put("comment", legacy.get("comment"));
                first.put("score", legacy.get("score"));
                first.put("executorDoneIssues", List.of());
                history.add(first);
            }
            Map<String, Object> current = new HashMap<>();
            current.put("round", history.size() + 1);
            current.put("ts", OffsetDateTime.now().toString());
            current.put("reviewerAgentId", reviewerAgentId);
            current.put("issues", issues);
            current.put("comment", comment);
            current.put("score", score);
            current.put("executorDoneIssues", List.of());
            history.add(current);

            Map<String, Object> patch = new HashMap<>();
            patch.put("reviewHistory", history);
            patch.put("lastAutoReview", current);
            subTaskService.mergeContextInTx(subTaskId, patch);
        } catch (Exception e) {
            log.warn("人工驳回意见写入 reviewHistory 失败（不阻断驳回）: subTaskId={}, err={}",
                    subTaskId, e.getMessage());
        }
    }

    /**
     * 人工通过前的候选闸门（非事务公开入口）：git 子任务若尚无「候选 + 候选验收通过」，
     * 必须先补做候选集成 + 候选验收；失败时写 DELIVERY_BLOCKED 并拒绝通过，绝不放行。
     */
    @Override
    public void prepareCandidateForManualApproval(Long subTaskId) {
        if (subTaskId == null) {
            throw new BizException("子任务 ID 不能为空");
        }
        SubTaskView subTask = subTaskService.getView(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        if (subTask.id() == null || subTask.context() == null) {
            return;
        }
        GitDispatchPayload payload = GitDispatchPayload.from(
                subTask.context().get(GitDispatchPayload.KEY));
        if (payload == null || payload.branchName() == null || payload.branchName().isBlank()) {
            return;
        }
        if (gitBoundarySyncService.hasPreparedCandidate(subTask.id())) {
            recordReviewedShaFromSnapshot(subTask);
            return;
        }
        GitBoundarySyncService.Result result =
                gitBoundarySyncService.prepareAndVerifyForReview(subTask.id());
        if (result != null && result.outcome() == GitBoundarySyncService.Outcome.CANDIDATE_READY) {
            String candidateSha = result.headSha();
            if (candidateSha == null || candidateSha.isBlank()) {
                candidateSha = currentCandidateSha(subTask);
            }
            gitBoundarySyncService.recordReviewedSha(subTask.taskId(), subTask.id(), candidateSha);
            return;
        }
        String outcome = result == null ? "NO_RESULT" : result.outcome().name();
        String message = result == null ? "候选集成/验收未返回结论" : result.message();
        // 与 S3/D4 口径对齐：NOTHING_TO_SYNC（执行方未交代码）不是交付失败，
        // 不得写吸收态 DELIVERY_BLOCKED；仍拒绝人工通过（无候选可发布）。
        if (result == null || result.outcome() != GitBoundarySyncService.Outcome.NOTHING_TO_SYNC) {
            moveDeliveryBlockedQuietly(subTask.taskId(), "CANDIDATE_NOT_READY");
        }
        throw new BizException("候选集成或候选验收未通过，不能通过审核（" + outcome + "）：" + message);
    }

    /**
     * 人工通过后的 git 边界收口（非事务公开入口，调用时机 = {@link #createReview} 事务提交之后）。
     *
     * <p>把 {@code onSubTaskApproved}（四值闸门 → FF → 发布 → 发布事实写回 → 交付状态推进）
     * 从审核事务中移出：收口链路既有 {@code UPDATE task}（交付状态），又有
     * {@code REQUIRES_NEW} 写回 task 上下文（证据包 / gitPublished），同一事务内会自锁。</p>
     */
    @Override
    public void finalizeApprovedManualReview(Long subTaskId) {
        if (subTaskId == null) {
            return;
        }
        SubTaskView subTask = subTaskService.getView(subTaskId);
        if (subTask == null) {
            log.warn("人工通过后 git 收口跳过：子任务不存在 subTaskId={}", subTaskId);
            return;
        }
        syncGitBoundary(subTask);
    }

    private void recordReviewedShaFromSnapshot(SubTaskView subTask) {
        String candidateSha = currentCandidateSha(subTask);
        gitBoundarySyncService.recordReviewedSha(subTask.taskId(), subTask.id(), candidateSha);
    }

    private String currentCandidateSha(SubTaskView subTask) {
        GitBoundarySyncService.CandidateSnapshot snapshot =
                gitBoundarySyncService.candidateSnapshot(subTask.taskId());
        if (snapshot == null
                || !String.valueOf(subTask.id()).equals(snapshot.subTaskId())) {
            return null;
        }
        return snapshot.candidateSha();
    }

    /** 事务内只读防御检查：候选必须已由非事务入口准备就绪。 */
    private void requirePreparedCandidateForManualApproval(SubTaskView subTask) {
        if (subTask == null || subTask.id() == null || subTask.context() == null) {
            return;
        }
        GitDispatchPayload payload = GitDispatchPayload.from(
                subTask.context().get(GitDispatchPayload.KEY));
        if (payload == null || payload.branchName() == null || payload.branchName().isBlank()) {
            return;
        }
        if (!gitBoundarySyncService.hasPreparedCandidate(subTask.id())) {
            throw new BizException("候选集成尚未就绪，不能通过审核（请先完成候选准备）");
        }
    }

    /**
     * 人工验收通过后的 git 边界收口（`GT-8` 合并 + `GT-12B` 发布）。
     *
     * <p><b>为什么人工路径必须显式接一遍</b>：它与 {@code SubTaskReviewServiceImpl} 的自动通过
     * 分支是同一个闸门的两个入口，但两者没有共同调用点（一个在自动核验服务、一个在人工审查服务）。
     * 只接自动那条的症状是「自动核验的任务能合能发，人工验收通过的任务永远留在本地」——
     * 而「审核通过」在所有界面与日志上都显示正常，没有任何报错。</p>
     *
     * <p><b>失败不阻断审核结论</b>：合并/发布失败属「交付之后的搬运问题」，抛出去会让整轮
     * 人工审查事务回滚（{@code reviewRecord} 也不落库），而审核其实已经通过了。
     * 故就地消化为人工标记。</p>
     */
    private void syncGitBoundary(SubTaskView subTask) {
        Long subTaskId = subTask == null ? null : subTask.id();
        try {
            GitBoundarySyncService.Result result = gitBoundarySyncService.onSubTaskApproved(subTaskId);
            recordPublishedQuietly(subTask, result);
            if (!result.ok()) {
                log.warn("git 边界收口未完成（审核结论不变，已挂人工标记）: subTaskId={}, outcome={}, msg={}",
                        subTaskId, result.outcome(), result.message());
            }
            syncDeliveryStateAfterGit(subTask, result);
        } catch (Exception e) {
            log.warn("git 边界收口异常（审核结论不变）: subTaskId={}, err={}", subTaskId, e.toString());
            moveDeliveryBlockedQuietly(subTask == null ? null : subTask.taskId(), "GIT_BOUNDARY_EXCEPTION");
        }
    }

    /** 与自动核验路径对称：人工通过后同样写 {@code task.context.gitPublished}（`GT-2` 第①层）。 */
    private void recordPublishedQuietly(SubTaskView subTask, GitBoundarySyncService.Result result) {
        if (subTask == null || subTask.taskId() == null || result == null) {
            return;
        }
        GitDispatchPayload dispatch = GitDispatchPayload.from(subTask.context() == null
                ? null : subTask.context().get(GitDispatchPayload.KEY));
        if (dispatch == null) {
            return;
        }
        Map<String, Object> value = new HashMap<>();
        value.put("ok", result.published());
        value.put("at", OffsetDateTime.now().toString());
        if (result.headSha() != null && !result.headSha().isBlank()) {
            value.put("sha", result.headSha());
        }
        try {
            taskService.updateContextInNewTx(subTask.taskId(),
                    Map.of(GitBoundarySyncService.KEY_PUBLISHED, value));
        } catch (Exception e) {
            log.warn("git 发布事实写回失败（回收退回时间窗策略）: taskId={}, subTaskId={}, err={}",
                    subTask.taskId(), subTask.id(), e.toString());
        }
    }

    /** 按 git 边界结论推进任务交付状态（`GT-15`）：发布成功 → READY_FOR_HUMAN；失败 → DELIVERY_BLOCKED。 */
    private void syncDeliveryStateAfterGit(SubTaskView subTask, GitBoundarySyncService.Result result) {
        if (subTask == null || subTask.taskId() == null || result == null) {
            return;
        }
        try {
            if (result.published()) {
                deliveryStateService.moveIfRequired(subTask.taskId(), DeliveryState.READY_FOR_HUMAN,
                        "git_published");
            } else if (!result.ok()) {
                // ★判据用 Result#ok() 而非 `outcome != NOT_GIT_TASK`：后者把两种「无需人工处置」
                //   的结论也记成交付受阻 —— NOTHING_TO_SYNC（执行方没交代码）与「工作区前进」路径
                //   的 ALREADY_SYNCED（该路径 published=false）。写进 DELIVERY_BLOCKED 是吸收态，
                //   只能改库恢复，且面板会把「没东西可交付」显示成「交付失败」。
                deliveryStateService.moveIfRequired(subTask.taskId(), DeliveryState.DELIVERY_BLOCKED,
                        result.outcome().name());
            }
            // else：无交付内容（NOT_GIT_TASK / NOTHING_TO_SYNC / 工作区前进的 ALREADY_SYNCED）
            // ⇒ 状态轴停在原位，既不伪造「待人工验收」，也不误标「受阻」。
        } catch (Exception e) {
            log.warn("推进交付状态失败（不阻断审核结论）: taskId={}, subTaskId={}, outcome={}, err={}",
                    subTask.taskId(), subTask.id(), result.outcome(), e.getMessage());
        }
    }

    /** 异常兜底：best-effort 写 DELIVERY_BLOCKED。 */
    private void moveDeliveryBlockedQuietly(Long taskId, String reason) {
        if (taskId == null) {
            return;
        }
        try {
            deliveryStateService.moveIfRequired(taskId, DeliveryState.DELIVERY_BLOCKED, reason);
        } catch (Exception e) {
            log.warn("兜底推进交付状态失败: taskId={}, reason={}, err={}", taskId, reason, e.getMessage());
        }
    }

    /**
     * 人工审查结果落 timeline（LOG-20260903-005）：approve/reject 均写入，
     * 与自动核验 sub_task_auto_review_passed/rejected 对称；失败不阻断审查主链路。
     */
    private void recordManualReviewEvent(SubTaskView subTask, Long reviewerAgentId, ReviewResult result,
                                         int score, String issues, String comment, Long reworkAgentId, long round) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("score", score);
            payload.put("round", round);
            if (comment != null && !comment.isBlank()) {
                payload.put("comment", comment);
            }
            if (issues != null && !issues.isBlank()) {
                payload.put("issues", issues);
            }
            if (reworkAgentId != null) {
                payload.put("reworkAgentId", reworkAgentId);
            }
            String eventType = result == ReviewResult.APPROVED
                    ? TimelineEventCode.SUB_TASK_MANUAL_REVIEW_PASSED.code() : TimelineEventCode.SUB_TASK_MANUAL_REVIEW_REJECTED.code();
            taskTimelineService.recordEvent(subTask.taskId(), subTask.id(),
                    eventType, AgentRole.REVIEWER, reviewerAgentId, payload);
        } catch (Exception e) {
            log.warn("人工审查 timeline 记录失败（不影响审查主链路）: subTaskId={}, result={}, err={}",
                    subTask.id(), result, e.getMessage());
        }
    }

    /**
     * 人工审核终态事件记录（REVIEW_APPROVED / REVIEW_REJECTED，Run 级 turn=0/step=0）。
     * 与自动核验 recordReviewEventSafely 同构：同事务双写 agent_event + outbox，
     * 供 B3 对账终态投影校验（DONE → review_approved、REWORK → review_rejected/rework_started）。
     *
     * <p><b>★事务语义订正（原注释「事件 write-only，失败不阻断主链路」是错的）</b>：
     * 本方法的唯一调用方 {@link #createReview} 带 {@code @Transactional}，
     * 而 {@code agentEventRecorder.record} 与之<b>合并同一事务</b> ⇒ 事件 insert 失败会把该事务
     * 标记 rollback-only，<b>人工审核的通过/驳回一并回滚</b>，最终在 commit 处抛
     * {@code UnexpectedRollbackException}。下方 try-catch 只挡得住<b>异常冒泡</b>，
     * 挡不住事务标记 ⇒ <b>并非真正的「不阻断」</b>。
     * 保留 try-catch 是为了让上下文日志（type/subTaskId）跟得上，但须知道：
     * 一旦触发，本次审查事务注定回滚。详见 {@link AgentEventRecorder#record} 契约。</p>
     */
    private void recordReviewEventSafely(SubTaskView subTask, Long reviewerAgentId, AgentEventType eventType,
                                         int score, String issues, String comment, long round) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("reviewerAgentId", reviewerAgentId);
            payload.put("score", score);
            payload.put("round", round);
            if (comment != null && !comment.isBlank()) {
                payload.put("comment", comment);
            }
            if (issues != null && !issues.isBlank()) {
                payload.put("issues", issues);
            }
            agentEventRecorder.record(
                    AgentEventContextResolver.resolveRunId(subTask.taskId()),
                    subTask.taskId(), subTask.id(), 0, 0,
                    eventType, reviewerAgentId, payload);
        } catch (Exception e) {
            // ⚠ 本 catch 不放行失败：调用方事务已被标记 rollback-only，本次审查事务注定回滚。
            //   此处只补一条定位用的日志，便于把「commit 处的 UnexpectedRollbackException」
            //   与真正的根因（事件表写失败）关联起来。
            log.warn("Agent 事件记录失败（本审查事务将被标记 rollback-only，故本次人工审查将整体回滚）:"
                            + " type={}, subTaskId={}, err={}",
                    eventType, subTask.id(), e.getMessage());
        }
    }

    @Override
    public List<ReviewRecord> getBySubTaskId(Long subTaskId) {
        return list(new LambdaQueryWrapper<ReviewRecord>()
                .eq(ReviewRecord::getSubTaskId, subTaskId)
                .orderByAsc(ReviewRecord::getRound));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReviewRecord recordAutoReview(Long subTaskId, Long reviewerAgentId,
                                         ReviewResult result, int score,
                                         String issues, String comment,
                                         List<Map<String, String>> coverage,
                                         Map<String, Object> snapshot) {
        long round = count(new LambdaQueryWrapper<ReviewRecord>()
                .eq(ReviewRecord::getSubTaskId, subTaskId)) + 1;

        ReviewRecord record = new ReviewRecord();
        record.setSubTaskId(subTaskId);
        record.setReviewerAgentId(reviewerAgentId);
        record.setResult(result);
        record.setScore(score);
        record.setIssues(issues);
        record.setComment(comment);
        record.setRound((int) round);
        // `RV-3`：覆盖清单与判定同事务落库（空清单写 NULL，与「该轮没有覆盖清单」同一语义）
        record.setCoverage(coverage == null || coverage.isEmpty() ? null : coverage);
        // `RV-5`：判定快照与判定同事务落库（空快照写 NULL = 无快照）
        record.setSnapshot(snapshot == null || snapshot.isEmpty() ? null : snapshot);
        record.setRemark("AUTO_REVIEW");
        save(record);

        // 反馈回路第 1 层：画像增量维护与 review_record 同事务（失败不阻断核验主链路）。
        // 执行者维度取落库时刻 sub_task.assigned_agent_id 归属
        Long executorAgentId = null;
        SubTaskView subTask = subTaskService.getView(subTaskId);
        if (subTask != null) {
            executorAgentId = subTask.assignedAgentId();
        }
        qualityProfileUpdater.onReviewRecordPersisted(executorAgentId,
                record.getId(), record.getRound(), record.getResult(),
                record.getScore(), record.getIssues());

        log.info("自动核验落库: subTaskId={}, result={}, score={}, round={}",
                subTaskId, result.name(), score, round);
        return record;
    }

    @Override
    public long countRecheckCandidates(OffsetDateTime since) {
        if (since == null) {
            since = OffsetDateTime.now().minusYears(100);
        }
        return reviewRecheckLogMapper.countRecheckCandidates(since);
    }

    @Override
    public List<Long> listRecheckCandidateIds(OffsetDateTime since, int limit) {
        if (since == null) {
            since = OffsetDateTime.now().minusYears(100);
        }
        List<Long> ids = reviewRecheckLogMapper.selectRecheckCandidateIds(since, limit);
        return ids != null ? ids : List.of();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReviewRecheckLog recordRecheck(Long reviewRecordId, Long subTaskId,
                                          ReviewResult originalResult, ReviewResult recheckResult,
                                          boolean discrepancy, Long reviewerAgentId,
                                          Integer score, String issues, String comment) {
        ReviewRecheckLog recheckLog = new ReviewRecheckLog();
        recheckLog.setReviewRecordId(reviewRecordId);
        recheckLog.setSubTaskId(subTaskId);
        recheckLog.setOriginalResult(originalResult);
        recheckLog.setRecheckResult(recheckResult);
        recheckLog.setDiscrepancy(discrepancy ? 1 : 0);
        recheckLog.setReviewerAgent(reviewerAgentId);
        recheckLog.setScore(score != null ? score : 0);
        recheckLog.setIssues(issues);
        recheckLog.setComment(comment);
        // 本 ServiceImpl 泛型为 ReviewRecord，抽检日志经同域 Mapper 直插（同事务）
        reviewRecheckLogMapper.insert(recheckLog);
        log.info("抽检复审落库: reviewRecordId={}, subTaskId={}, original={}, recheck={}, discrepancy={}",
                reviewRecordId, subTaskId, originalResult, recheckResult, discrepancy);
        return recheckLog;
    }

    /**
     * 抽检偏差统计（`RV-6`）：按原判结果分桶，分歧方向由 {@code original_result} 区分。
     *
     * <p>分母只含已落日志的有效复判；跳过路径不写日志，因此不会被算进任何一侧。</p>
     */
    @Override
    public RecheckStats recheckStats(OffsetDateTime since) {
        OffsetDateTime effectiveSince = since != null ? since : OffsetDateTime.now().minusYears(100);
        List<RecheckStats.Row> rows = reviewRecheckLogMapper.selectRecheckStats(effectiveSince);
        long approvedSampled = 0;
        long approvedDivergent = 0;
        long rejectedSampled = 0;
        long rejectedDivergent = 0;
        if (rows != null) {
            for (RecheckStats.Row row : rows) {
                if (row == null || row.originalResult() == null) {
                    continue;
                }
                if (ReviewResult.APPROVED.name().equals(row.originalResult())) {
                    approvedSampled += row.sampled();
                    approvedDivergent += row.divergent();
                } else if (ReviewResult.REJECTED.name().equals(row.originalResult())) {
                    rejectedSampled += row.sampled();
                    rejectedDivergent += row.divergent();
                }
            }
        }
        return new RecheckStats(
                RecheckStats.Bucket.of(approvedSampled, approvedDivergent),
                RecheckStats.Bucket.of(rejectedSampled, rejectedDivergent));
    }

    @Override
    public List<QualityTrendPoint> statsTrendSource(int days) {
        List<QualityTrendPoint> points = baseMapper.selectTrendSource(normalizeDays(days));
        return points != null ? points : List.of();
    }

    @Override
    public List<DefectDistribution> statsDefectDistribution(int days) {
        List<String> issuesList = baseMapper.selectIssuesForStats(normalizeDays(days));
        if (issuesList == null || issuesList.isEmpty()) {
            return List.of();
        }
        // 解析口径与画像增量/rebuild 完全一致（DefectLabelParser），保证看板对账一致
        Map<String, Long> merged = new LinkedHashMap<>();
        for (String issues : issuesList) {
            DefectLabelParser.parse(issues).forEach((label, count) ->
                    merged.merge(label, count.longValue(), Long::sum));
        }
        return merged.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .map(e -> new DefectDistribution(e.getKey(), e.getValue()))
                .toList();
    }

    @Override
    public List<ReworkRoundPoint> statsReworkDistribution(int days) {
        List<ReworkRoundPoint> points = baseMapper.selectReworkDistribution(normalizeDays(days));
        return points != null ? points : List.of();
    }

    @Override
    public List<ReviewerLeniency> statsReviewerLeniency(int days) {
        List<ReviewerLeniency> rows = baseMapper.selectReviewerLeniency(normalizeDays(days));
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        // 审查者补名：批量查 agent 表，缺失（如已删除）显示 ID 字符串
        List<Long> ids = rows.stream().map(ReviewerLeniency::reviewerAgentId).toList();
        Map<Long, String> names = agentService.listProfilesByIds(ids).stream()
                .collect(Collectors.toMap(AgentProfileSnapshot::id, AgentProfileSnapshot::name, (a, b) -> a));
        return rows.stream().map(r -> {
            Long id = r.reviewerAgentId();
            String name = names.get(id);
            return new ReviewerLeniency(id, name != null ? name : String.valueOf(id),
                    r.reviewedCount(), r.approveRate(), r.avgScore());
        }).toList();
    }

    /** 看板统计窗口归一：&lt;=0 按 30 天兜底。 */
    private int normalizeDays(int days) {
        return days > 0 ? days : 30;
    }
}
