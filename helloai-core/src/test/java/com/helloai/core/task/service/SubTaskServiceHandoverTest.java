package com.helloai.core.task.service;

import com.helloai.core.agent.service.RewardService;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.service.AgentExecutionRecordService;
import com.helloai.core.agent.service.HeartbeatService;
import com.helloai.core.agent.service.AgentInboxService;
import com.helloai.core.agent.service.AgentOutboxService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ConcurrencyQuotaService;
import com.helloai.core.agent.session.service.AgentSessionService;
import com.helloai.common.base.BizException;
import com.helloai.common.config.AgentDispatchProperties;
import com.helloai.common.config.WatchdogProperties;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.ReviewResult;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.entity.Uncertainty;
import com.helloai.core.task.mapper.SubTaskMapper;
import com.helloai.core.task.service.DeliveryStateService;
import com.helloai.core.task.service.TaskAgentMemberService;
import com.helloai.core.task.port.ReviewPort;
import com.helloai.core.task.port.ReviewSummary;
import com.helloai.core.task.score.ImplicitScoreCalculator;
import com.helloai.core.task.service.impl.SubTaskNotificationServiceImpl;
import com.helloai.core.task.service.impl.SubTaskQueryServiceImpl;
import com.helloai.core.task.service.impl.SubTaskServiceImpl;
import com.helloai.core.task.service.impl.SubTaskStateMachineServiceImpl;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.task.service.AttachmentService;
import com.helloai.core.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

/**
 * 执行者变更撤销通知单元测试：
 * 换人改派补发 sub_task.reassigned / 回收补发 sub_task.unassigned / 初始分配与原地保留不通知。
 *
 * <p><b>RM9-b 装配口径变更（断言逐条未改）</b>：状态流转已整体迁入
 * {@link SubTaskStateMachineService}，行读取经同域 {@code SubTaskMapper}，
 * 故 {@code getById}/{@code updateById} 桩改设到 mapper 上；本类断言全部落在
 * {@code agentInboxService} / {@code attachmentService} 等<b>出站副作用 mock</b>，
 * 与拆分前逐字一致。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("SubTaskService 执行者变更撤销通知")
class SubTaskServiceHandoverTest {

    private static final long SUB_TASK_ID = 1L;
    private static final long OLD_AGENT = 100L;
    private static final long NEW_AGENT = 200L;

    @Mock private AgentInboxService agentInboxService;
    @Mock private AgentOutboxService agentOutboxService;
    @Mock private ObjectProvider<AgentService> agentServiceProvider;
    @Mock private HeartbeatService heartbeatService;
    @Mock private ReviewPort reviewPort;
    @Mock private ImplicitScoreCalculator implicitScoreCalculator;
    @Mock private RewardService rewardService;
    @Mock private ApplicationEventPublisher applicationEventPublisher;
    @Mock private TaskTimelineService taskTimelineService;
    @Mock private ConcurrencyQuotaService concurrencyQuotaService;
    @Mock private AttachmentService attachmentService;
    @Mock private ObjectProvider<AttachmentService> attachmentServiceProvider;
    // LOG-20260904-009：装箱出口 requiredSkillsOf 懒解析 TaskService（换派用例不触达，防 NPE）
    @Mock private ObjectProvider<TaskService> taskServiceProvider;
    @Mock private AgentEventRecorder agentEventRecorder;
    /** G-006：外部执行 attempt 收口（状态退出时懒取；mock 默认返回 null ⇒ 静默跳过）。 */
    @Mock private ObjectProvider<AgentExecutionRecordService> agentExecutionRecordServiceProvider;
    // 共享预算原子累加 mapper（rework 预算消费 / reworkFresh 清零）
    @Mock private SubTaskMapper subTaskMapper;
    // G-031：成员表实时入队（换派用例断言不覆盖成员写，仅防 NPE）
    @Mock private TaskAgentMemberService taskAgentMemberService;
    @Mock private DeliveryStateService deliveryStateService;
    // 执行会话服务（换派用例不触达，仅防 NPE）
    @Mock private AgentSessionService agentSessionService;

    private SubTaskService subTaskService;

    @BeforeEach
    void setUp() {
        AgentDispatchProperties dispatchProps = new AgentDispatchProperties();
        dispatchProps.setEnforceMaxConcurrent(true);
        SubTaskQueryService queryService = new SubTaskQueryServiceImpl(
                subTaskMapper, taskServiceProvider, reviewPort);
        SubTaskNotificationService notificationService = new SubTaskNotificationServiceImpl(
                agentInboxService, agentServiceProvider, applicationEventPublisher, reviewPort, queryService);
        SubTaskStateMachineService stateMachineService = new SubTaskStateMachineServiceImpl(
                subTaskMapper, notificationService, agentOutboxService, heartbeatService,
                concurrencyQuotaService, dispatchProps,
                // 租约看门狗配置（changeStatus 进 IN_PROGRESS 时会读，默认值即可）
                new WatchdogProperties(), taskTimelineService, agentServiceProvider,
                attachmentServiceProvider, agentEventRecorder, implicitScoreCalculator,
                rewardService, reviewPort, applicationEventPublisher, agentExecutionRecordServiceProvider,
                taskAgentMemberService, deliveryStateService);
        SubTaskLeaseService leaseService = mock(SubTaskLeaseService.class);
        subTaskService = new SubTaskServiceImpl(
                subTaskMapper, queryService, stateMachineService, leaseService,
                mock(TaskDerivationService.class), mock(RuntimeContractGateService.class));
        when(subTaskMapper.updateById(any(SubTask.class))).thenReturn(1);
        // §6.104 打回失效：让 ObjectProvider 返回 mock，便于断言 invalidateBySubTask 被调
        //（类级 @MockitoSettings(strictness = Strictness.LENIENT) 已开启，无需 Mockito.lenient()）
        when(attachmentServiceProvider.getIfAvailable()).thenReturn(attachmentService);
        // LOG-20260903-011：reworkFresh 换派目标必须 EXECUTOR（校验经 agentServiceProvider 懒解析）
        AgentService agentService = mock(AgentService.class);
        AgentProfileSnapshot target = AgentProfileSnapshot.builder()
                .id(NEW_AGENT)
                .name("new-executor")
                .role(AgentRole.EXECUTOR)
                .build();
        when(agentService.getProfileById(NEW_AGENT)).thenReturn(target);
        when(agentServiceProvider.getIfAvailable()).thenReturn(agentService);
    }

    private SubTask subTask(SubTaskStatus status, Long assignedAgentId) {
        SubTask subTask = new SubTask();
        subTask.setId(SUB_TASK_ID);
        subTask.setTitle("测试任务");
        subTask.setStatus(status);
        subTask.setAssignedAgentId(assignedAgentId);
        return subTask;
    }

    /** 桩：状态机行读取（拆分后经同域 mapper，非 MyBatis-Plus 基类方法）。 */
    private void stubSubTask(SubTask subTask) {
        when(subTaskMapper.selectById(SUB_TASK_ID)).thenReturn(subTask);
    }

    private List<String> capturedEventTypes() {
        ArgumentCaptor<String> eventTypeCaptor = ArgumentCaptor.forClass(String.class);
        verify(agentInboxService, times(1)).send(
                anyLong(), anyString(), eventTypeCaptor.capture(),
                anyString(), anyString(), anyString(), anyLong(), anyString());
        return eventTypeCaptor.getAllValues();
    }

    // ══════════════════════════════════════════════════════════════
    //  changeStatus：换人 / 回收 / 初始分配
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("改派双通知：旧执行者收到 sub_task.unassigned，新执行者收到 sub_task.assigned")
    void shouldNotifyOldAgentWhenReassigned() {
        stubSubTask(subTask(SubTaskStatus.ASSIGNED, OLD_AGENT));

        // 真实改派链路：第一步回收（ASSIGNED → PENDING，清空执行者），第二步重新分配（PENDING → ASSIGNED）
        subTaskService.changeStatus(SUB_TASK_ID, SubTaskStatus.PENDING, null);
        subTaskService.changeStatus(SUB_TASK_ID, SubTaskStatus.ASSIGNED, NEW_AGENT);

        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.unassigned"),
                anyString(), anyString(), eq("sub_task"), eq(SUB_TASK_ID), anyString());
        verify(agentInboxService).send(eq(NEW_AGENT), anyString(), eq("sub_task.assigned"),
                anyString(), anyString(), eq("sub_task"), eq(SUB_TASK_ID), anyString());
    }

    @Test
    @DisplayName("执行者回收：旧执行者收到 sub_task.unassigned（回 PENDING 清空执行者）")
    void shouldNotifyOldAgentWhenUnassigned() {
        stubSubTask(subTask(SubTaskStatus.ASSIGNED, OLD_AGENT));

        subTaskService.changeStatus(SUB_TASK_ID, SubTaskStatus.PENDING, null);

        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.unassigned"),
                anyString(), anyString(), eq("sub_task"), eq(SUB_TASK_ID), anyString());
    }

    @Test
    @DisplayName("初始分配：无旧执行者，不发撤销通知（仅新执行者收到 assigned）")
    void shouldNotNotifyOnInitialAssign() {
        stubSubTask(subTask(SubTaskStatus.PENDING, null));

        subTaskService.changeStatus(SUB_TASK_ID, SubTaskStatus.ASSIGNED, NEW_AGENT);

        assertThat(capturedEventTypes()).containsExactly("sub_task.assigned");
    }

    @Test
    @DisplayName("P0 分配通知摘要：验收标准 + 执行约束 + 不确定性逐条正文（不再只给计数）")
    void shouldAppendAcceptanceAndUncertaintyLinesInAssignedSummary() {
        SubTask subTask = subTask(SubTaskStatus.PENDING, null);
        subTask.setDeliverable("运维手册定稿");
        subTask.setAcceptance("运行 verify 脚本输出全 PASS");
        subTask.setConstraints("不得改动对外接口签名");
        Uncertainty assumed = new Uncertainty();
        assumed.setKind(Uncertainty.KIND_ASSUMPTION);
        assumed.setNote("分区口径可自行核验");
        Uncertainty pending = new Uncertainty();
        pending.setKind(Uncertainty.KIND_UNCONFIRMED);
        pending.setNote("归档分区待确认");
        subTask.setUncertainties(List.of(assumed, pending));
        stubSubTask(subTask);

        subTaskService.changeStatus(SUB_TASK_ID, SubTaskStatus.ASSIGNED, NEW_AGENT);

        ArgumentCaptor<String> summaryCaptor = ArgumentCaptor.forClass(String.class);
        verify(agentInboxService).send(eq(NEW_AGENT), anyString(), eq("sub_task.assigned"),
                anyString(), summaryCaptor.capture(), eq("sub_task"), eq(SUB_TASK_ID), anyString());
        String summary = summaryCaptor.getValue();
        assertThat(summary).contains("交付物: 运维手册定稿");
        assertThat(summary).contains("验收标准: 运行 verify 脚本输出全 PASS");
        assertThat(summary).contains("执行约束（不许改的事）: 不得改动对外接口签名");
        assertThat(summary).contains("- [UNCONFIRMED] 归档分区待确认（须先验证再动手，无法验证则 reportBlocked 上报）");
        assertThat(summary).contains("- [ASSUMPTION] 分区口径可自行核验（可自行验证，推翻即上报）");
        assertThat(summary).contains("getSubTaskDetail");
    }

    @Test
    @DisplayName("P0 分配通知摘要：仅 ASSUMPTION 只注入假设行；无申报零注入")
    void shouldRenderOnlyDeclaredUncertaintyKinds() {
        SubTask assumedOnly = subTask(SubTaskStatus.PENDING, null);
        Uncertainty assumed = new Uncertainty();
        assumed.setKind(Uncertainty.KIND_ASSUMPTION);
        assumed.setNote("历史数据可忽略");
        assumedOnly.setUncertainties(List.of(assumed));
        stubSubTask(assumedOnly);

        subTaskService.changeStatus(SUB_TASK_ID, SubTaskStatus.ASSIGNED, NEW_AGENT);

        ArgumentCaptor<String> summaryCaptor = ArgumentCaptor.forClass(String.class);
        verify(agentInboxService).send(eq(NEW_AGENT), anyString(), eq("sub_task.assigned"),
                anyString(), summaryCaptor.capture(), eq("sub_task"), eq(SUB_TASK_ID), anyString());
        assertThat(summaryCaptor.getValue()).contains("[ASSUMPTION] 历史数据可忽略");
        assertThat(summaryCaptor.getValue()).doesNotContain("[UNCONFIRMED]");

        // 无申报：不注入任何不确定性行（零注入）
        SubTask noUncertainty = subTask(SubTaskStatus.PENDING, null);
        stubSubTask(noUncertainty);
        subTaskService.changeStatus(SUB_TASK_ID, SubTaskStatus.ASSIGNED, NEW_AGENT);

        ArgumentCaptor<String> summaryCaptor2 = ArgumentCaptor.forClass(String.class);
        verify(agentInboxService, times(2)).send(eq(NEW_AGENT), anyString(), eq("sub_task.assigned"),
                anyString(), summaryCaptor2.capture(), eq("sub_task"), eq(SUB_TASK_ID), anyString());
        assertThat(summaryCaptor2.getAllValues().get(1)).doesNotContain("[UNCONFIRMED]");
        assertThat(summaryCaptor2.getAllValues().get(1)).doesNotContain("[ASSUMPTION]");
    }

    @Test
    @DisplayName("同一执行者原地保留：不发撤销通知")
    void shouldNotNotifyWhenSameAgentKept() {
        stubSubTask(subTask(SubTaskStatus.REWORK, OLD_AGENT));

        // REWORK → IN_PROGRESS 为合法转换，执行者保持 OLD_AGENT 不变
        subTaskService.changeStatus(SUB_TASK_ID, SubTaskStatus.IN_PROGRESS, OLD_AGENT);

        verify(agentInboxService, never()).send(any(), any(), eq("sub_task.reassigned"),
                any(), any(), any(), any(), any());
        verify(agentInboxService, never()).send(any(), any(), eq("sub_task.unassigned"),
                any(), any(), any(), any(), any());
    }

    // ══════════════════════════════════════════════════════════════
    //  reworkFresh（人工驳回换派） / rework（自动驳回防御性兼容）
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("人工驳回换派（reworkFresh）：旧执行者收到 sub_task.reassigned")
    void shouldNotifyOldAgentWhenReworkFreshSwitchesAgent() {
        stubSubTask(subTask(SubTaskStatus.REVIEW, OLD_AGENT));

        subTaskService.reworkFresh(SUB_TASK_ID, NEW_AGENT);

        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.reassigned"),
                anyString(), anyString(), eq("sub_task"), eq(SUB_TASK_ID), anyString());
        // §6.104 打回失效：reworkFresh 触发附件 ACTIVE → INACTIVE
        verify(attachmentService).invalidateBySubTask(SUB_TASK_ID);
    }

    @Test
    @DisplayName("人工驳回换派目标非 EXECUTOR（PLANNER）→ BizException（LOG-20260903-011 契约）")
    void shouldRejectNonExecutorWhenReworkFreshSwitchesAgent() {
        stubSubTask(subTask(SubTaskStatus.REVIEW, OLD_AGENT));
        // 覆盖 setUp 的 EXECUTOR stub：本次改派目标为 PLANNER
        AgentService agentService = mock(AgentService.class);
        AgentProfileSnapshot planner = AgentProfileSnapshot.builder()
                .id(NEW_AGENT)
                .name("planner-agent")
                .role(AgentRole.PLANNER)
                .build();
        when(agentService.getProfileById(NEW_AGENT)).thenReturn(planner);
        when(agentServiceProvider.getIfAvailable()).thenReturn(agentService);

        assertThatThrownBy(() -> subTaskService.reworkFresh(SUB_TASK_ID, NEW_AGENT))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只支持执行者");
        verify(agentInboxService, never()).send(
                any(), any(), eq("sub_task.reassigned"), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("人工驳回不换派（reworkFresh 保持原执行者）：仅补发 sub_task.rejected 返工通知")
    void shouldNotifyReworkWhenReworkFreshKeepsAgent() {
        stubSubTask(subTask(SubTaskStatus.REVIEW, OLD_AGENT));

        subTaskService.reworkFresh(SUB_TASK_ID, null);

        //  撤销通知：执行者未变不触发
        verify(agentInboxService, never()).send(
                any(), any(), eq("sub_task.reassigned"), any(), any(), any(), any(), any());
        verify(agentInboxService, never()).send(
                any(), any(), eq("sub_task.unassigned"), any(), any(), any(), any(), any());
        //  返工通知：保持原执行者时发给原执行者
        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.rejected"),
                anyString(), anyString(), eq("sub_task"), eq(SUB_TASK_ID), eq("HIGH"));
    }

    @Test
    @DisplayName("人工驳回不换派：无 review 历史时摘要回退默认文案")
    void shouldFallbackSummaryWhenNoReviewHistory() {
        stubSubTask(subTask(SubTaskStatus.REVIEW, OLD_AGENT));

        subTaskService.reworkFresh(SUB_TASK_ID, null);

        ArgumentCaptor<String> summaryCaptor = ArgumentCaptor.forClass(String.class);
        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.rejected"),
                anyString(), summaryCaptor.capture(), eq("sub_task"), eq(SUB_TASK_ID), eq("HIGH"));
        assertThat(summaryCaptor.getValue()).contains("请查审查记录");
    }

    @Test
    @DisplayName("驳回补发通知：从 context.reviewHistory 最新一轮提取评分/评语/问题摘要")
    void shouldExtractReworkSummaryFromReviewHistory() {
        SubTask reviewTask = subTask(SubTaskStatus.REVIEW, OLD_AGENT);
        reviewTask.setContext(Map.of("reviewHistory", List.of(
                Map.of("round", 1, "score", 2, "comment", "实现不完整",
                        "issues", List.of("缺异常处理", "无单测"))
        )));
        stubSubTask(reviewTask);

        subTaskService.rework(SUB_TASK_ID, null);

        ArgumentCaptor<String> summaryCaptor = ArgumentCaptor.forClass(String.class);
        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.rejected"),
                anyString(), summaryCaptor.capture(), eq("sub_task"), eq(SUB_TASK_ID), eq("HIGH"));
        String summary = summaryCaptor.getValue();
        assertThat(summary).contains("审查未通过")
                .contains("评分 2/5")
                .contains("实现不完整")
                .contains("缺异常处理");
    }

    @Test
    @DisplayName("P2-4 驳回补发通知：摘要携带缺失证据清单（验收条目引用 + 缺什么 + 怎样补齐）")
    void shouldRenderMissingEvidenceInReworkSummary() {
        SubTask reviewTask = subTask(SubTaskStatus.REVIEW, OLD_AGENT);
        reviewTask.setContext(Map.of("reviewHistory", List.of(
                Map.of("round", 1, "score", 2, "comment", "实现不完整",
                        "issues", List.of("缺异常处理"),
                        "missingEvidence", List.of(
                                Map.of("acceptanceRef", "覆盖全部端点", "missing", "DELETE 端点无验证",
                                        "howTo", "补 curl 命令与输出"),
                                Map.of("missing", "无单测")))
        )));
        stubSubTask(reviewTask);

        subTaskService.rework(SUB_TASK_ID, null);

        ArgumentCaptor<String> summaryCaptor = ArgumentCaptor.forClass(String.class);
        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.rejected"),
                anyString(), summaryCaptor.capture(), eq("sub_task"), eq(SUB_TASK_ID), eq("HIGH"));
        String summary = summaryCaptor.getValue();
        assertThat(summary).contains("缺失证据清单")
                .contains("「覆盖全部端点」缺: DELETE 端点无验证；补齐: 补 curl 命令与输出")
                .contains("缺: 无单测");
    }

    @Test
    @DisplayName("P2-4 驳回补发通知：missingEvidence 缺失或为空时不追加清单段（零影响）")
    void shouldSkipMissingEvidenceSectionWhenAbsent() {
        SubTask reviewTask = subTask(SubTaskStatus.REVIEW, OLD_AGENT);
        reviewTask.setContext(Map.of("reviewHistory", List.of(
                Map.of("round", 1, "score", 2, "comment", "实现不完整",
                        "issues", List.of("缺异常处理"), "missingEvidence", List.of())
        )));
        stubSubTask(reviewTask);

        subTaskService.rework(SUB_TASK_ID, null);

        ArgumentCaptor<String> summaryCaptor = ArgumentCaptor.forClass(String.class);
        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.rejected"),
                anyString(), summaryCaptor.capture(), eq("sub_task"), eq(SUB_TASK_ID), eq("HIGH"));
        assertThat(summaryCaptor.getValue()).doesNotContain("缺失证据清单");
    }

    @Test
    @DisplayName("自动驳回换人（rework 防御性兼容）：旧执行者收到 sub_task.reassigned，新执行者收到 sub_task.rejected")
    void shouldNotifyOldAgentWhenReworkSwitchesAgent() {
        stubSubTask(subTask(SubTaskStatus.REVIEW, OLD_AGENT));

        subTaskService.rework(SUB_TASK_ID, NEW_AGENT);

        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.reassigned"),
                anyString(), anyString(), eq("sub_task"), eq(SUB_TASK_ID), anyString());
        // 返工通知发给改派后的新执行者（reworkAgentId 非空时）
        verify(agentInboxService).send(eq(NEW_AGENT), anyString(), eq("sub_task.rejected"),
                anyString(), anyString(), eq("sub_task"), eq(SUB_TASK_ID), eq("HIGH"));
    }

    // ══════════════════════════════════════════════════════════════
    //  complete：审查通过补发 sub_task.approved
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("审查通过（complete）：向执行者补发 sub_task.approved，摘要取 review_record 最新一轮评分/评语")
    void shouldNotifyApprovedOnComplete() {
        SubTask done = subTask(SubTaskStatus.REVIEW, OLD_AGENT);
        stubSubTask(done);
        stubImplicitScore();
        // §6.146：最新一轮摘要经 ReviewPort 收口（review 域组装，task 域不依赖实体）
        when(reviewPort.latestReviewSummary(anyLong())).thenReturn(
                new ReviewSummary(ReviewResult.APPROVED, 5, "质量优秀"));

        subTaskService.complete(SUB_TASK_ID);

        ArgumentCaptor<String> summaryCaptor = ArgumentCaptor.forClass(String.class);
        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.approved"),
                anyString(), summaryCaptor.capture(), eq("sub_task"), eq(SUB_TASK_ID), eq("NORMAL"));
        assertThat(summaryCaptor.getValue()).contains("审查通过")
                .contains("评分 5/5")
                .contains("质量优秀");
    }

    @Test
    @DisplayName("审查通过（complete）：无 review_record 时摘要回退默认文案")
    void shouldFallbackApprovedSummaryWhenNoReview() {
        stubSubTask(subTask(SubTaskStatus.REVIEW, OLD_AGENT));
        stubImplicitScore();
        when(reviewPort.latestReviewSummary(anyLong())).thenReturn(null);

        subTaskService.complete(SUB_TASK_ID);

        ArgumentCaptor<String> summaryCaptor = ArgumentCaptor.forClass(String.class);
        verify(agentInboxService).send(eq(OLD_AGENT), anyString(), eq("sub_task.approved"),
                anyString(), summaryCaptor.capture(), eq("sub_task"), eq(SUB_TASK_ID), eq("NORMAL"));
        assertThat(summaryCaptor.getValue()).contains("审查通过，请查看详情");
    }

    /** 桩掉 complete() 内隐式评分（避免 mock 返回 null 触发 NPE 打 ERROR 日志）。 */
    private void stubImplicitScore() {
        when(implicitScoreCalculator.calculate(any(), any(), anyInt(), anyInt())).thenReturn(
                ImplicitScoreCalculator.ScoreResult.builder()
                        .factors(new ImplicitScoreCalculator.ScoreFactors())
                        .compositeScore(80)
                        .grade("B")
                        .rewardDelta(0)
                        .build());
    }
}
