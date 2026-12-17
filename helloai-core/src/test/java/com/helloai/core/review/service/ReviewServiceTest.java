package com.helloai.core.review.service;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentEventType;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.ReviewResult;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.quality.QualityProfileUpdater;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ExecutionCommandService;
import com.helloai.core.agent.runtime.git.GitBoundarySyncService;
import com.helloai.core.agent.runtime.git.GitMergeCoordinator;
import com.helloai.core.agent.runtime.git.GitTaskLockService;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.service.DeliveryStateService;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.agent.service.RewardService;
import com.helloai.core.task.service.TaskTimelineService;
import com.helloai.core.review.dto.DefectDistribution;
import com.helloai.core.review.dto.QualityTrendPoint;
import com.helloai.core.review.dto.RecheckStats;
import com.helloai.core.review.dto.ReviewerLeniency;
import com.helloai.core.review.dto.ReworkRoundPoint;
import com.helloai.core.review.mapper.ReviewRecordMapper;
import com.helloai.core.review.entity.ReviewRecord;
import com.helloai.core.review.mapper.ReviewRecheckLogMapper;
import com.helloai.core.review.service.impl.ReviewServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.lenient;

/**
 * ReviewService（人工审查入口）单元测试：
 * 人工驳回必须走 reworkFresh 重置返工计数并清除人工介入标记，
 * 否则改派后的新执行者提交时仍命中 skip_max_rework 跳过自动核验、无节点流转。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ReviewService")
class ReviewServiceTest {

    private static final Long SUB_TASK_ID = 1L;
    private static final Long TASK_ID = 10L;
    private static final Long REVIEWER_ID = 2L;
    private static final Long EXECUTOR_ID = 3L;
    private static final Long NEW_AGENT_ID = 4L;

    @Mock
    private SubTaskService subTaskService;

    @Mock
    private RewardService rewardService;

    @Mock
    private ReviewRecordMapper reviewRecordMapper;

    @Mock
    private AgentService agentService;

    @Mock
    private ExecutionCommandService executionCommandService;

    @Mock
    private QualityProfileUpdater qualityProfileUpdater;

    @Mock
    private TaskTimelineService taskTimelineService;

    @Mock
    private ReviewRecheckLogMapper reviewRecheckLogMapper;

    @Mock
    private AgentEventRecorder agentEventRecorder;

    /**
     * `GT-8` + `GT-12B`：人工审核通过后的边界收口（合并 + 发布）。
     *
     * <p>本套件测的是「审核结论与状态流转」，不测 git 搬运（{@code GitBoundarySyncServiceTest}）。
     * 用 mock 而非 null：{@code syncGitBoundary} 里会读返回值 {@code ok()}，
     * 传 null 会变成 NPE 而不是「跳过 git」。默认让它返回「无事可做」——
     * 这才是「非 git 任务」在真实链路上的形态。</p>
     */
    @Mock
    private GitBoundarySyncService gitBoundarySyncService;
    @Mock
    private TaskService taskService;
    @Mock
    private DeliveryStateService deliveryStateService;
    @Mock
    private GitMergeCoordinator mergeCoordinator;
    @Mock
    private PlatformTransactionManager transactionManager;

    private ReviewService reviewService;

    @BeforeEach
    void setUp() {
        reviewService = new ReviewServiceImpl(subTaskService, rewardService, agentService,
                executionCommandService, taskTimelineService, agentEventRecorder,
                qualityProfileUpdater, reviewRecheckLogMapper, gitBoundarySyncService,
                taskService, deliveryStateService, mergeCoordinator, transactionManager);
        // 单测不启 Spring：直接注入直通事务模板（生产由 @PostConstruct 用事务管理器构建）
        ReflectionTestUtils.setField(reviewService, "createReviewTx", new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(new SimpleTransactionStatus());
            }
        });
        // 任务锁默认直通执行（锁语义在 GitTaskLockServiceTest / GitBoundarySyncServiceTest 测）
        lenient().when(mergeCoordinator.withTaskLock(anyLong(), any())).thenAnswer(inv -> {
            Supplier<?> action = inv.getArgument(1);
            return action.get();
        });
        // 默认「非 git 任务」：边界收口什么都不做（真实链路上 task 没声明仓库时就是这个形态）
        lenient().when(gitBoundarySyncService.onSubTaskApproved(any()))
                .thenReturn(new GitBoundarySyncService.Result(
                        GitBoundarySyncService.Outcome.NOT_GIT_TASK, "测试默认：非 git 任务", null, false));
        // createReview 内部 round 计数与 record 落库依赖父类 baseMapper；
        // lenient：校验失败路径（如 issues 为空）在 count 之前就返回，stub 不必然被消费
        ReflectionTestUtils.setField(reviewService, "baseMapper", reviewRecordMapper);
        lenient().when(reviewRecordMapper.selectCount(any())).thenReturn(0L);
    }

    private SubTaskView reviewSubTask(int reworkCount, Map<String, Object> context) {
        return new SubTaskView(SUB_TASK_ID, TASK_ID, SubTaskStatus.REVIEW, EXECUTOR_ID, reworkCount, null, null, null, null, null, context, List.of());
    }

    private Map<String, Object> manualInterventionContext() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("manualIntervention", Map.of("reason", "rework_limit", "reworkCount", 3));
        return ctx;
    }

    @Test
    @DisplayName("§6.57: 人工驳回改派走 reworkFresh（计数归零 + 清标记），新执行者重新计数")
    void shouldResetReworkOnManualRejectWithReassign() {
        SubTaskView subTask = reviewSubTask(3, manualInterventionContext());
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask);

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.REJECTED,
                1, "产出质量不达标", "人工驳回并改派", NEW_AGENT_ID);

        // 核心断言：人工驳回必须走重置链路（而非累加或原样流转）
        verify(subTaskService).reworkFresh(SUB_TASK_ID, NEW_AGENT_ID);
        verify(subTaskService, never()).complete(SUB_TASK_ID);
        // 人工驳回补发 REVIEW_REJECTED（终态投影与自动核验驳回对称）
        verify(agentEventRecorder).record(any(), eq(TASK_ID), eq(SUB_TASK_ID), eq(0), eq(0),
                eq(AgentEventType.REVIEW_REJECTED), eq(REVIEWER_ID), any());
        // 原执行者按评分扣分（与 兼容）
        verify(rewardService).addReward(eq(EXECUTOR_ID), any(), eq(-5), eq(SUB_TASK_ID));
    }

    @Test
    @DisplayName("§6.57: 人工驳回不改派（原执行者重做）同样重置计数")
    void shouldResetReworkOnManualRejectWithoutReassign() {
        SubTaskView subTask = reviewSubTask(3, manualInterventionContext());
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask);

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.REJECTED,
                2, "需补充验收证据", "人工驳回重做", null);

        verify(subTaskService).reworkFresh(SUB_TASK_ID, null);
        verify(subTaskService, never()).complete(SUB_TASK_ID);
    }

    @Test
    @DisplayName("人工驳回：填写的问题进入 reviewHistory / lastAutoReview，供返工执行链与收件箱摘要读取")
    void shouldWriteManualRejectIssuesIntoReviewHistory() {
        SubTaskView subTask = reviewSubTask(3, manualInterventionContext());
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask);

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.REJECTED,
                1, "  请补齐 U1 的环境说明  ", "人工驳回", NEW_AGENT_ID);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> patchCaptor = ArgumentCaptor.forClass(Map.class);
        verify(subTaskService).mergeContextInTx(eq(SUB_TASK_ID), patchCaptor.capture());
        Map<String, Object> patch = patchCaptor.getValue();
        assertThat(patch).containsKeys("reviewHistory", "lastAutoReview");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> history =
                (List<Map<String, Object>>) patch.get("reviewHistory");
        assertThat(history).hasSize(1);
        assertThat(history.get(0))
                .containsEntry("reviewerAgentId", REVIEWER_ID)
                .containsEntry("issues", "请补齐 U1 的环境说明")
                .containsEntry("comment", "人工驳回")
                .containsEntry("score", 1);
        assertThat(patch.get("lastAutoReview")).isSameAs(history.get(0));
    }

    @Test
    @DisplayName("§6.57: 人工通过不受影响，走 complete 且不触发重置")
    void shouldCompleteOnManualApprove() {
        SubTaskView subTask = reviewSubTask(3, manualInterventionContext());
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask);

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.APPROVED,
                4, null, "人工直接通过", null);

        verify(subTaskService).complete(SUB_TASK_ID);
        verify(subTaskService, never()).reworkFresh(anyLong(), any());
        // 人工验收补发 REVIEW_APPROVED（DONE 终态投影一致，Step 2 对账修复）
        verify(agentEventRecorder).record(any(), eq(TASK_ID), eq(SUB_TASK_ID), eq(0), eq(0),
                eq(AgentEventType.REVIEW_APPROVED), eq(REVIEWER_ID), any());
    }

    @Test
    @DisplayName("GT-15 D4: NOTHING_TO_SYNC（执行方未产出）⇒ 交付轴不写 DELIVERY_BLOCKED")
    void nothingToSyncDoesNotBlockDelivery() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(reviewSubTask(0, Map.of()));
        when(gitBoundarySyncService.onSubTaskApproved(SUB_TASK_ID))
                .thenReturn(new GitBoundarySyncService.Result(
                        GitBoundarySyncService.Outcome.NOTHING_TO_SYNC, "执行方未提交任何内容", null, false));

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.APPROVED,
                4, null, "通过", null);
        // B4-2/S2：git 收口在审核事务提交后由非事务入口执行
        reviewService.finalizeApprovedManualReview(SUB_TASK_ID);

        // 「没东西可交付」不是失败：写 BLOCKED 是吸收态，只能改库恢复
        verify(deliveryStateService, never()).moveIfRequired(anyLong(), any(), anyString());
    }

    @Test
    @DisplayName("GT-15 D4 对照: MERGE_FAILED（真失败）⇒ 仍写 DELIVERY_BLOCKED（门禁没有被放宽成永不阻塞）")
    void mergeFailedStillBlocksDelivery() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(reviewSubTask(0, Map.of()));
        when(gitBoundarySyncService.onSubTaskApproved(SUB_TASK_ID))
                .thenReturn(new GitBoundarySyncService.Result(
                        GitBoundarySyncService.Outcome.MERGE_FAILED, "冲突", null, false));

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.APPROVED,
                4, null, "通过", null);
        reviewService.finalizeApprovedManualReview(SUB_TASK_ID);

        verify(deliveryStateService).moveIfRequired(TASK_ID, DeliveryState.DELIVERY_BLOCKED,
                "MERGE_FAILED");
    }

    // ══════════════════════════════════════════════════════════════
    //  B4-2：人工审核路径同样走候选集成（不得无候选直接通过 / 发布）
    // ══════════════════════════════════════════════════════════════

    private SubTaskView gitReviewSubTask() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("gitDispatch", Map.of(
                "repoUrl", "https://gitee.com/acme/repo.git",
                "baseSha", "base-sha",
                "branchName", "helloai/t10-s1-a1",
                "startFrom", "fresh"));
        return reviewSubTask(0, ctx);
    }

    @Test
    @DisplayName("★B4-2/S2: 人工通过前由非事务入口补候选集成 + 验收；通过后才进事务 complete + promote")
    void manualApproveGitTaskPreparesCandidateBeforeApproving() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(gitReviewSubTask());
        when(gitBoundarySyncService.hasPreparedCandidate(SUB_TASK_ID)).thenReturn(false, true);
        when(gitBoundarySyncService.prepareAndVerifyForReview(SUB_TASK_ID))
                .thenReturn(new GitBoundarySyncService.Result(
                        GitBoundarySyncService.Outcome.CANDIDATE_READY, "候选已就绪", "cand-sha", false));

        reviewService.prepareCandidateForManualApproval(SUB_TASK_ID);
        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.APPROVED,
                4, null, "人工通过", null);
        // S2 残留：审核事务内不得触发 git 收口；事务提交后才由非事务入口执行
        verify(gitBoundarySyncService, never()).onSubTaskApproved(SUB_TASK_ID);
        reviewService.finalizeApprovedManualReview(SUB_TASK_ID);

        verify(gitBoundarySyncService).prepareAndVerifyForReview(SUB_TASK_ID);
        verify(gitBoundarySyncService).recordReviewedSha(TASK_ID, SUB_TASK_ID, "cand-sha");
        verify(subTaskService).complete(SUB_TASK_ID);
        verify(gitBoundarySyncService).onSubTaskApproved(SUB_TASK_ID);
    }

    @Test
    @DisplayName("★S2: 非事务候选准备与通过后收口方法均不带 @Transactional")
    void manualCandidatePrepareIsNonTransactional() throws Exception {
        assertThat(ReviewServiceImpl.class
                .getMethod("prepareCandidateForManualApproval", Long.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class))
                .isNull();
        assertThat(ReviewServiceImpl.class
                .getMethod("finalizeApprovedManualReview", Long.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class))
                .isNull();
        assertThat(ReviewServiceImpl.class
                .getMethod("validateManualReviewRequest", Long.class, ReviewResult.class,
                        int.class, String.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class))
                .isNull();
    }

    @Test
    @DisplayName("★S2 残留: createReview(APPROVED) 内不调用 onSubTaskApproved，仅 finalize 触发收口")
    void createReviewApprovedDoesNotFinalizeGitInTransaction() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(reviewSubTask(0, Map.of()));

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.APPROVED,
                4, null, "通过", null);

        verify(gitBoundarySyncService, never()).onSubTaskApproved(anyLong());
        verify(deliveryStateService, never()).moveIfRequired(anyLong(), any(), anyString());

        reviewService.finalizeApprovedManualReview(SUB_TASK_ID);

        verify(gitBoundarySyncService).onSubTaskApproved(SUB_TASK_ID);
    }

    @Test
    @DisplayName("★S3/D4: 人工通过时候选准备返回 NOTHING_TO_SYNC ⇒ 拒绝但不写 DELIVERY_BLOCKED")
    void manualApproveNothingToSyncDoesNotBlockDelivery() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(gitReviewSubTask());
        when(gitBoundarySyncService.hasPreparedCandidate(SUB_TASK_ID)).thenReturn(false);
        when(gitBoundarySyncService.prepareAndVerifyForReview(SUB_TASK_ID))
                .thenReturn(new GitBoundarySyncService.Result(
                        GitBoundarySyncService.Outcome.NOTHING_TO_SYNC, "执行方未提交任何内容", null, false));

        assertThatThrownBy(() -> reviewService.prepareCandidateForManualApproval(SUB_TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("NOTHING_TO_SYNC");

        verify(deliveryStateService, never()).moveIfRequired(anyLong(), any(), anyString());
        verify(gitBoundarySyncService, never()).recordReviewedSha(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("★残留②: 廉价校验先于候选准备——非法评分/非 REVIEW 状态直接拒绝且不触发候选准备")
    void validateManualReviewRequestRejectsInvalidWithoutSideEffects() {
        assertThatThrownBy(() -> reviewService.validateManualReviewRequest(
                SUB_TASK_ID, ReviewResult.APPROVED, 9, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("评分必须 1-5");

        when(subTaskService.getView(SUB_TASK_ID))
                .thenReturn(new SubTaskView(SUB_TASK_ID, TASK_ID, SubTaskStatus.DONE,
                        EXECUTOR_ID, 0, null, null, null, null, null, Map.of(), List.of()));
        assertThatThrownBy(() -> reviewService.validateManualReviewRequest(
                SUB_TASK_ID, ReviewResult.APPROVED, 4, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("REVIEW/DEAD_LETTER");

        verify(gitBoundarySyncService, never()).prepareAndVerifyForReview(anyLong());
        verify(gitBoundarySyncService, never()).recordReviewedSha(anyLong(), anyLong(), any());
        verify(deliveryStateService, never()).moveIfRequired(anyLong(), any(), anyString());
    }

    @Test
    @DisplayName("★B4-2/S2: 候选验收未通过 ⇒ 非事务准备入口抛 BizException 且不写审查记录")
    void manualApproveGitTaskBlocksWhenCandidateNotReady() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(gitReviewSubTask());
        when(gitBoundarySyncService.hasPreparedCandidate(SUB_TASK_ID)).thenReturn(false);
        when(gitBoundarySyncService.prepareAndVerifyForReview(SUB_TASK_ID))
                .thenReturn(new GitBoundarySyncService.Result(
                        GitBoundarySyncService.Outcome.ACCEPTANCE_FAILED, "验收命令退出码 1", null, false));

        assertThatThrownBy(() -> reviewService.prepareCandidateForManualApproval(SUB_TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("候选集成或候选验收未通过")
                .hasMessageContaining("ACCEPTANCE_FAILED");

        verify(deliveryStateService).moveIfRequired(TASK_ID, DeliveryState.DELIVERY_BLOCKED,
                "CANDIDATE_NOT_READY");
        verify(gitBoundarySyncService, never()).recordReviewedSha(anyLong(), anyLong(), any());
        verify(subTaskService, never()).complete(anyLong());
        verify(gitBoundarySyncService, never()).onSubTaskApproved(anyLong());
        verify(reviewRecordMapper, never()).insert(any(com.helloai.core.review.entity.ReviewRecord.class));
    }

    @Test
    @DisplayName("★S2: 事务内只读防御：未先走非事务候选准备就 createReview(APPROVED) ⇒ 拒绝且不落记录")
    void manualApproveWithoutPreparedCandidateFailsClosed() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(gitReviewSubTask());
        when(gitBoundarySyncService.hasPreparedCandidate(SUB_TASK_ID)).thenReturn(false);

        assertThatThrownBy(() -> reviewService.createReview(SUB_TASK_ID, REVIEWER_ID,
                ReviewResult.APPROVED, 4, null, "人工通过", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("候选集成尚未就绪");

        verify(gitBoundarySyncService, never()).prepareAndVerifyForReview(anyLong());
        verify(gitBoundarySyncService, never()).onSubTaskApproved(anyLong());
        verify(subTaskService, never()).complete(anyLong());
        verify(reviewRecordMapper, never()).insert(any(com.helloai.core.review.entity.ReviewRecord.class));
        verify(deliveryStateService, never()).moveIfRequired(anyLong(), any(), anyString());
    }

    @Test
    @DisplayName("★S4: 人工通过时已有就绪候选 ⇒ 不回补候选，仅补记 reviewedSha 后 complete + promote")
    void manualApproveSkipsPrepareWhenCandidateAlreadyPrepared() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(gitReviewSubTask());
        when(gitBoundarySyncService.hasPreparedCandidate(SUB_TASK_ID)).thenReturn(true);
        when(gitBoundarySyncService.candidateSnapshot(TASK_ID))
                .thenReturn(new GitBoundarySyncService.CandidateSnapshot(
                        String.valueOf(SUB_TASK_ID), "base-sha", "cand-sha", "cand-sha",
                        null, null, "helloai/t10-s1-a1", "/workspace/integration/repo",
                        "diff", "PASSED", null));

        reviewService.prepareCandidateForManualApproval(SUB_TASK_ID);
        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.APPROVED,
                4, null, "人工通过", null);
        verify(gitBoundarySyncService, never()).onSubTaskApproved(SUB_TASK_ID);
        reviewService.finalizeApprovedManualReview(SUB_TASK_ID);

        verify(gitBoundarySyncService, never()).prepareAndVerifyForReview(anyLong());
        verify(gitBoundarySyncService).recordReviewedSha(TASK_ID, SUB_TASK_ID, "cand-sha");
        verify(subTaskService).complete(SUB_TASK_ID);
        verify(gitBoundarySyncService).onSubTaskApproved(SUB_TASK_ID);
    }

    @Test
    @DisplayName("★B4-2 并发闭环: approveManualReview 在任务锁内串行完成 校验→候选准备→提交→git 收口")
    void approveManualReviewRunsWholeChainUnderTaskLock() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(gitReviewSubTask());
        when(gitBoundarySyncService.hasPreparedCandidate(SUB_TASK_ID)).thenReturn(false, true);
        when(gitBoundarySyncService.prepareAndVerifyForReview(SUB_TASK_ID))
                .thenReturn(new GitBoundarySyncService.Result(
                        GitBoundarySyncService.Outcome.CANDIDATE_READY, "候选已就绪", "cand-sha", false));

        ReviewRecord record = reviewService.approveManualReview(SUB_TASK_ID, REVIEWER_ID,
                4, null, "人工通过", null);

        assertThat(record).isNotNull();
        verify(mergeCoordinator).withTaskLock(eq(TASK_ID), any());
        verify(gitBoundarySyncService).prepareAndVerifyForReview(SUB_TASK_ID);
        verify(gitBoundarySyncService).recordReviewedSha(TASK_ID, SUB_TASK_ID, "cand-sha");
        verify(subTaskService).complete(SUB_TASK_ID);
        verify(gitBoundarySyncService).onSubTaskApproved(SUB_TASK_ID);
    }

    @Test
    @DisplayName("★B4-2 并发闭环: 拿锁后复查——后到者看到子任务已 DONE 直接拒绝，零副作用")
    void approveManualReviewRejectsLateComerAfterLock() {
        when(subTaskService.getView(SUB_TASK_ID))
                .thenReturn(gitReviewSubTask())
                .thenReturn(new SubTaskView(SUB_TASK_ID, TASK_ID, SubTaskStatus.DONE,
                        EXECUTOR_ID, 0, null, null, null, null, null, Map.of(), List.of()));

        assertThatThrownBy(() -> reviewService.approveManualReview(SUB_TASK_ID, REVIEWER_ID,
                4, null, "人工通过", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("REVIEW/DEAD_LETTER");

        verify(mergeCoordinator).withTaskLock(eq(TASK_ID), any());
        verify(gitBoundarySyncService, never()).prepareAndVerifyForReview(anyLong());
        verify(gitBoundarySyncService, never()).recordReviewedSha(anyLong(), anyLong(), any());
        verify(subTaskService, never()).complete(anyLong());
        verify(gitBoundarySyncService, never()).onSubTaskApproved(anyLong());
        verify(reviewRecordMapper, never()).insert(any(com.helloai.core.review.entity.ReviewRecord.class));
    }

    @Test
    @DisplayName("★B4-2 并发闭环: 审核落库事务提交之后才执行 git 收口（不把 onSubTaskApproved 塞进事务）")
    void approveManualReviewFinalizesGitAfterCreateReviewTransaction() {
        List<String> order = new ArrayList<>();
        ReflectionTestUtils.setField(reviewService, "createReviewTx", new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                order.add("createReviewTx");
                return action.doInTransaction(new SimpleTransactionStatus());
            }
        });
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(gitReviewSubTask());
        when(gitBoundarySyncService.hasPreparedCandidate(SUB_TASK_ID)).thenReturn(true);
        when(gitBoundarySyncService.candidateSnapshot(TASK_ID))
                .thenReturn(new GitBoundarySyncService.CandidateSnapshot(
                        String.valueOf(SUB_TASK_ID), "base-sha", "cand-sha", "cand-sha",
                        null, null, "helloai/t10-s1-a1", "/workspace/integration/repo",
                        "diff", "PASSED", null));
        when(gitBoundarySyncService.onSubTaskApproved(SUB_TASK_ID)).thenAnswer(inv -> {
            order.add("onSubTaskApproved");
            return new GitBoundarySyncService.Result(
                    GitBoundarySyncService.Outcome.NOT_GIT_TASK, "测试默认：非 git 任务", null, false);
        });

        reviewService.approveManualReview(SUB_TASK_ID, REVIEWER_ID, 4, null, "人工通过", null);

        assertThat(order).containsExactly("createReviewTx", "onSubTaskApproved");
        verify(gitBoundarySyncService, never()).prepareAndVerifyForReview(anyLong());
        verify(subTaskService).complete(SUB_TASK_ID);
    }

    @Test
    @DisplayName("★B4-2 并发闭环: 任务锁超时 fail-close → BizException(TASK_LOCK_TIMEOUT)，不准备不落库不发布")
    void approveManualReviewLockTimeoutFailsClosed() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(gitReviewSubTask());
        doThrow(new GitTaskLockService.TaskLockTimeoutException(TASK_ID, "wait timeout"))
                .when(mergeCoordinator).withTaskLock(anyLong(), any());

        assertThatThrownBy(() -> reviewService.approveManualReview(SUB_TASK_ID, REVIEWER_ID,
                4, null, "人工通过", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining(GitTaskLockService.REASON_TASK_LOCK_TIMEOUT);

        verify(gitBoundarySyncService, never()).prepareAndVerifyForReview(anyLong());
        verify(subTaskService, never()).complete(anyLong());
        verify(gitBoundarySyncService, never()).onSubTaskApproved(anyLong());
        verify(reviewRecordMapper, never()).insert(any(com.helloai.core.review.entity.ReviewRecord.class));
    }

    @Test
    @DisplayName("B4-2: 人工驳回 git 子任务 ⇒ 清理候选集成目录")
    void manualRejectCleansCandidate() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(gitReviewSubTask());

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.REJECTED,
                1, "产出不达标", "人工驳回", null);

        verify(gitBoundarySyncService).cleanupCandidate(SUB_TASK_ID);
        verify(gitBoundarySyncService).archiveRejectedAttempt(SUB_TASK_ID);
        verify(subTaskService).reworkFresh(SUB_TASK_ID, null);
        verify(gitBoundarySyncService, never()).prepareAndVerifyForReview(anyLong());
    }

    @Test
    @DisplayName("§6.100: 人工驳回改派 API_KEY_LLM 执行者时补发执行命令（内循环闭合）")    void shouldSendExecutionCommandOnManualRejectToApiKeyAgent() {
        SubTaskView subTask = reviewSubTask(3, manualInterventionContext());
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask);
        AgentProfileSnapshot reworkAgent = AgentProfileSnapshot.builder()
                .id(NEW_AGENT_ID)
                .accessType(AgentAccessType.API_KEY_LLM)
                .build();
        when(agentService.getProfileById(NEW_AGENT_ID)).thenReturn(reworkAgent);

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.REJECTED,
                1, "产出质量不达标", "人工驳回并改派", NEW_AGENT_ID);

        verify(subTaskService).reworkFresh(SUB_TASK_ID, NEW_AGENT_ID);
        verify(executionCommandService).createAssignedCommand(SUB_TASK_ID, NEW_AGENT_ID, "manual-review-rework", List.of());
    }

    @Test
    @DisplayName("§6.100: 人工驳回不改派时对原执行者（API_KEY_LLM）补发执行命令")
    void shouldSendExecutionCommandToOriginalExecutorWhenNoReassign() {
        SubTaskView subTask = reviewSubTask(3, manualInterventionContext());
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask);
        AgentProfileSnapshot executor = AgentProfileSnapshot.builder()
                .id(EXECUTOR_ID)
                .accessType(AgentAccessType.API_KEY_LLM)
                .build();
        when(agentService.getProfileById(EXECUTOR_ID)).thenReturn(executor);

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.REJECTED,
                2, "需补充验收证据", "人工驳回重做", null);

        verify(subTaskService).reworkFresh(SUB_TASK_ID, null);
        verify(executionCommandService).createAssignedCommand(SUB_TASK_ID, EXECUTOR_ID, "manual-review-rework", List.of());
    }

    @Test
    @DisplayName("§6.100: 非 API_KEY_LLM 执行者（CLI_CLIENT）不补发执行命令")
    void shouldNotSendExecutionCommandToCliAgent() {
        SubTaskView subTask = reviewSubTask(3, manualInterventionContext());
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask);
        AgentProfileSnapshot reworkAgent = AgentProfileSnapshot.builder()
                .id(NEW_AGENT_ID)
                .accessType(AgentAccessType.CLI_CLIENT)
                .build();
        when(agentService.getProfileById(NEW_AGENT_ID)).thenReturn(reworkAgent);

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.REJECTED,
                1, "产出质量不达标", "人工驳回并改派", NEW_AGENT_ID);

        verify(subTaskService).reworkFresh(SUB_TASK_ID, NEW_AGENT_ID);
        verify(executionCommandService, never()).createAssignedCommand(anyLong(), any(), any(), any());
    }

    @Test
    @DisplayName("§6.100: 执行命令下发失败仅告警，不阻断人工驳回链路")
    void shouldNotBreakReviewWhenCommandDispatchFails() {
        SubTaskView subTask = reviewSubTask(3, manualInterventionContext());
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask);
        AgentProfileSnapshot reworkAgent = AgentProfileSnapshot.builder()
                .id(NEW_AGENT_ID)
                .accessType(AgentAccessType.API_KEY_LLM)
                .build();
        when(agentService.getProfileById(NEW_AGENT_ID)).thenReturn(reworkAgent);
        when(executionCommandService.createAssignedCommand(SUB_TASK_ID, NEW_AGENT_ID, "manual-review-rework", List.of()))
                .thenThrow(new RuntimeException("MQ 不可用"));

        reviewService.createReview(SUB_TASK_ID, REVIEWER_ID, ReviewResult.REJECTED,
                1, "产出质量不达标", "人工驳回并改派", NEW_AGENT_ID);

        verify(subTaskService).reworkFresh(SUB_TASK_ID, NEW_AGENT_ID);
        verify(rewardService).addReward(eq(EXECUTOR_ID), any(), eq(-5), eq(SUB_TASK_ID));
    }

    @Test
    @DisplayName("§6.57: 驳回必须填写问题描述，否则抛 BizException")
    void shouldRejectBlankIssues() {
        // issues 校验在 getById 之前抛出，无需 stub 子任务
        assertThatThrownBy(() -> reviewService.createReview(SUB_TASK_ID, REVIEWER_ID,
                ReviewResult.REJECTED, 1, "  ", null, NEW_AGENT_ID))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("RV-2: 人工审查入口拒绝 INCONCLUSIVE（该结论仅由自动核验链路产生）")
    void shouldRejectInconclusiveFromManualReview() {
        assertThatThrownBy(() -> reviewService.createReview(SUB_TASK_ID, REVIEWER_ID,
                ReviewResult.INCONCLUSIVE, 5, null, "人工选择不可判定", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("APPROVED / REJECTED");
        verify(subTaskService, never()).complete(anyLong());
        verify(subTaskService, never()).reworkFresh(anyLong(), any());
    }

    @Test
    @DisplayName("RV-2: 人工审查结论为 null 同样被拒（防御性白名单）")
    void shouldRejectNullResultFromManualReview() {
        assertThatThrownBy(() -> reviewService.createReview(SUB_TASK_ID, REVIEWER_ID,
                null, 5, null, "空结论", null))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("§6.147: 质量趋势源透传 Mapper，days<=0 归一 30 天")
    void shouldPassthroughTrendSourceWithNormalizedDays() {
        List<QualityTrendPoint> points = List.of(
                new QualityTrendPoint("2026-08-20", 3, 2, 3.7),
                new QualityTrendPoint("2026-08-21", 5, 4, 4.0));
        when(reviewRecordMapper.selectTrendSource(30)).thenReturn(points);

        assertThat(reviewService.statsTrendSource(0)).isEqualTo(points);
        verify(reviewRecordMapper).selectTrendSource(30);

        // 窗口正常传参直接透传
        List<QualityTrendPoint> empty = new ArrayList<>();
        when(reviewRecordMapper.selectTrendSource(7)).thenReturn(empty);
        assertThat(reviewService.statsTrendSource(7)).isEmpty();
    }

    @Test
    @DisplayName("§6.147: 驳回原因分布复用 DefectLabelParser 聚合，按计数降序")
    void shouldAggregateDefectDistribution() {
        // issues 四元组真实格式：[defect] 描述 [location] 位置 [impact] 影响 [evidence] 依据
        when(reviewRecordMapper.selectIssuesForStats(30)).thenReturn(List.of(
                "产出有误 [defect] 规格缺失 [location] 模块A [impact] 高 [evidence] 复现步骤",
                "[defect] 规格缺失 [location] 模块A [impact] 高 [evidence] 复现步骤" +
                        " [defect] 实现偏差 [location] 模块B [impact] 中 [evidence] 日志",
                "无可复现证据"));

        List<DefectDistribution> result = reviewService.statsDefectDistribution(0);

        assertThat(result).hasSize(2);
        // 降序：规格缺失 2 次 > 实现偏差 1 次
        assertThat(result.get(0).defectTag()).isEqualTo("规格缺失");
        assertThat(result.get(0).count()).isEqualTo(2);
        assertThat(result.get(1).defectTag()).isEqualTo("实现偏差");
        assertThat(result.get(1).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("§6.147: 返工轮次分布透传 Mapper（round 升序由 SQL 保证）")
    void shouldPassthroughReworkDistribution() {
        List<ReworkRoundPoint> points = List.of(
                new ReworkRoundPoint(1, 12),
                new ReworkRoundPoint(2, 5));
        when(reviewRecordMapper.selectReworkDistribution(30)).thenReturn(points);

        assertThat(reviewService.statsReworkDistribution(-1)).isEqualTo(points);
        verify(reviewRecordMapper).selectReworkDistribution(30);
    }

    @Test
    @DisplayName("§6.147: Reviewer 放水率经 AgentService 批量补名，缺失显示 ID 字符串")
    void shouldFillReviewerNameViaAgentService() {
        List<ReviewerLeniency> rows = List.of(
                new ReviewerLeniency(2L, "", 5, 80, 4.2),
                new ReviewerLeniency(9L, "", 3, 33, 3.0));
        when(reviewRecordMapper.selectReviewerLeniency(30)).thenReturn(rows);
        AgentProfileSnapshot reviewer = AgentProfileSnapshot.builder()
                .id(2L)
                .name("审查者A")
                .build();
        when(agentService.listProfilesByIds(List.of(2L, 9L))).thenReturn(List.of(reviewer));

        List<ReviewerLeniency> result = reviewService.statsReviewerLeniency(30);

        assertThat(result).hasSize(2);
        assertThat(result.get(0).reviewerName()).isEqualTo("审查者A");
        // 缺失（9L 不在 agent 表）回退 ID 字符串，其余字段保持 SQL 投影值
        assertThat(result.get(1).reviewerName()).isEqualTo("9");
        assertThat(result.get(1).approveRate()).isEqualTo(33);
    }

    @Test
    @DisplayName("RV-6: 抽检偏差统计按原判结果分桶，未知结果不入桶")
    void shouldGroupRecheckStatsByOriginalResult() {
        when(reviewRecheckLogMapper.selectRecheckStats(any(OffsetDateTime.class))).thenReturn(List.of(
                new RecheckStats.Row("APPROVED", 10, 2),
                new RecheckStats.Row("REJECTED", 5, 1),
                new RecheckStats.Row("INCONCLUSIVE", 3, 3)));

        RecheckStats stats = reviewService.recheckStats(OffsetDateTime.now().minusDays(7));

        assertThat(stats.approved().sampled()).isEqualTo(10);
        assertThat(stats.approved().divergent()).isEqualTo(2);
        assertThat(stats.approved().rate()).isEqualTo(20.0);
        assertThat(stats.rejected().sampled()).isEqualTo(5);
        assertThat(stats.rejected().divergent()).isEqualTo(1);
        assertThat(stats.rejected().rate()).isEqualTo(20.0);
    }

    @Test
    @DisplayName("RV-6: 窗口内无有效复判 ⇒ 两桶为 0 且比率为 0（不出现除零）")
    void shouldReturnZeroRecheckStatsWhenNoSamples() {
        when(reviewRecheckLogMapper.selectRecheckStats(any(OffsetDateTime.class))).thenReturn(List.of());

        RecheckStats stats = reviewService.recheckStats(null);

        assertThat(stats.approved().sampled()).isZero();
        assertThat(stats.approved().rate()).isZero();
        assertThat(stats.rejected().sampled()).isZero();
        assertThat(stats.rejected().rate()).isZero();
    }
}
