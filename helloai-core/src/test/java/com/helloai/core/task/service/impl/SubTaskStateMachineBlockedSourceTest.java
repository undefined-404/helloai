package com.helloai.core.task.service.impl;

import com.helloai.common.config.AgentDispatchProperties;
import com.helloai.common.config.WatchdogProperties;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.ManualInterventionReasons;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.service.AgentExecutionRecordService;
import com.helloai.core.agent.service.AgentOutboxService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ConcurrencyQuotaService;
import com.helloai.core.agent.service.HeartbeatService;
import com.helloai.core.agent.service.RewardService;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.mapper.SubTaskMapper;
import com.helloai.core.task.port.ReviewPort;
import com.helloai.core.task.score.ImplicitScoreCalculator;
import com.helloai.core.task.service.AttachmentService;
import com.helloai.core.task.service.SubTaskNotificationService;
import com.helloai.core.task.service.DeliveryStateService;
import com.helloai.core.task.service.TaskAgentMemberService;
import com.helloai.core.task.service.TaskTimelineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * `GT-5` 阻塞来源（{@code blockedSource}）的写入与归因。
 *
 * <p><b>本类为什么存在</b>：来源字段决定 {@code SubTaskBlockedAutoRedispatchTask} 是否跳过该
 * 子任务。判错的后果分两个方向，且都不报错：</p>
 * <ul>
 *   <li><b>多标</b>：把人工 / 超时阻塞标成 {@code precheck} ⇒ 它们永久失去自动重派机会，
 *       日志只说「派发前置阻塞，等人工改配置」，而实际配置没问题。<b>真机实证过</b>：
 *       上线首版用 {@code reporterAgentId == null} 推导来源，而人工经 API 标记阻塞
 *       （{@code SubTaskController}）与超时任务（{@code SubTaskTimeoutTask}）也都传 {@code null}，
 *       于是一个夹具被标 precheck 后自动重派恒跳过（巡检汇总里还混进「闸门/退避」桶）。</li>
 *   <li><b>漏标</b>：真正的配置类阻塞没被标 ⇒ 每 5 分钟重派一次，把「等人工改配置」
 *       烧成「重派预算耗尽 → DEAD_LETTER」，反而更难放行。</li>
 * </ul>
 * <p>故判据只有一条：<b>来源必须来自显式入参，不来自任何推导</b>。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("子任务状态机 · 阻塞来源归因（GT-5）")
class SubTaskStateMachineBlockedSourceTest {

    private static final long SUB_TASK_ID = 7L;
    private static final long TASK_ID = 8L;
    private static final long AGENT_ID = 300L;

    @Mock private SubTaskMapper subTaskMapper;
    @Mock private SubTaskNotificationService notificationService;
    @Mock private AgentOutboxService agentOutboxService;
    @Mock private HeartbeatService heartbeatService;
    @Mock private ConcurrencyQuotaService concurrencyQuotaService;
    @Mock private TaskTimelineService taskTimelineService;
    @Mock private ObjectProvider<AgentService> agentServiceProvider;
    @Mock private ObjectProvider<AttachmentService> attachmentServiceProvider;
    @Mock private AgentEventRecorder agentEventRecorder;
    @Mock private ImplicitScoreCalculator implicitScoreCalculator;
    @Mock private RewardService rewardService;
    @Mock private ReviewPort reviewPort;
    @Mock private ApplicationEventPublisher applicationEventPublisher;
    @Mock private ObjectProvider<AgentExecutionRecordService> agentExecutionRecordServiceProvider;
    @Mock private TaskAgentMemberService taskAgentMemberService;
    @Mock private DeliveryStateService deliveryStateService;

    private SubTaskStateMachineServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new SubTaskStateMachineServiceImpl(
                subTaskMapper, notificationService, agentOutboxService, heartbeatService,
                concurrencyQuotaService, new AgentDispatchProperties(), new WatchdogProperties(),
                taskTimelineService, agentServiceProvider, attachmentServiceProvider,
                agentEventRecorder, implicitScoreCalculator, rewardService, reviewPort,
                applicationEventPublisher, agentExecutionRecordServiceProvider,
                taskAgentMemberService, deliveryStateService);
        when(subTaskMapper.updateById(any(SubTask.class))).thenReturn(1);
    }

    @Test
    @DisplayName("★状态流转回源读：先清会话 L1 缓存再 selectById，否则旧快照整行回写会静默清掉 gitDispatch")
    void shouldFlushSessionCacheBeforeReadingForStatusChange() {
        when(subTaskMapper.selectById(SUB_TASK_ID))
                .thenReturn(subTask(SubTaskStatus.IN_PROGRESS));

        service.block(SUB_TASK_ID, "回源读校验", null);

        InOrder inOrder = inOrder(subTaskMapper);
        inOrder.verify(subTaskMapper).flushSessionCache();
        inOrder.verify(subTaskMapper).selectById(SUB_TASK_ID);
    }

    @Test
    @DisplayName("★无执行者且未声明来源（人工标记 / 超时任务）⇒ **不写** blockedSource（缺键按非 precheck）")
    void shouldNotWriteBlockedSourceWhenNeitherReporterNorExplicitSource() {
        when(subTaskMapper.selectById(SUB_TASK_ID))
                .thenReturn(subTask(SubTaskStatus.IN_PROGRESS));

        // 人工经 API 标记阻塞的调用形态：reason 有，reporterAgentId 为 null
        service.block(SUB_TASK_ID, "人工判定停滞", null);

        Map<String, Object> patch = capturedContextPatch();
        assertThat(patch)
                .as("缺键 ⇒ isPrecheckBlocked 返回 false ⇒ 仍可自动重派（与 GT-5 之前行为一致）")
                .doesNotContainKey(ManualInterventionReasons.KEY_BLOCKED_SOURCE);
        assertThat(patch).containsEntry("blockedReason", "人工判定停滞");
    }

    @Test
    @DisplayName("有执行者 ⇒ 来源 = executor（执行方自报，值得换人重试）")
    void shouldMarkExecutorWhenReporterPresent() {
        when(subTaskMapper.selectById(SUB_TASK_ID))
                .thenReturn(subTask(SubTaskStatus.IN_PROGRESS));

        service.block(SUB_TASK_ID, "执行器自报无能力", AGENT_ID);

        assertThat(capturedContextPatch())
                .containsEntry(ManualInterventionReasons.KEY_BLOCKED_SOURCE,
                        ManualInterventionReasons.BLOCKED_SOURCE_EXECUTOR);
    }

    @Test
    @DisplayName("★显式声明 precheck ⇒ 来源 = precheck（即便没有执行者）")
    void shouldHonourExplicitPrecheckSource() {
        when(subTaskMapper.selectById(SUB_TASK_ID))
                .thenReturn(subTask(SubTaskStatus.PENDING));

        service.block(SUB_TASK_ID, "沙箱未启用工作区卷", null,
                ManualInterventionReasons.BLOCKED_SOURCE_PRECHECK);

        assertThat(capturedContextPatch())
                .containsEntry(ManualInterventionReasons.KEY_BLOCKED_SOURCE,
                        ManualInterventionReasons.BLOCKED_SOURCE_PRECHECK);
    }

    @Test
    @DisplayName("★precheck 的时间线事件记 SYSTEM + platform_precheck（不能伪装成执行者上报）")
    void shouldRecordPlatformPrecheckAsSystemEvent() {
        when(subTaskMapper.selectById(SUB_TASK_ID))
                .thenReturn(subTask(SubTaskStatus.PENDING));

        service.block(SUB_TASK_ID, "沙箱未启用工作区卷", null,
                ManualInterventionReasons.BLOCKED_SOURCE_PRECHECK);

        // 真机实证缺陷：首版把这条事件记成 (EXECUTOR, agentId=null, source=agent_report)——
        // 角色说「执行者」、身份说「没有」，前端时间线看不出是谁报的，还会误导排障方向。
        verify(taskTimelineService).recordEvent(
                eq(TASK_ID), eq(SUB_TASK_ID), eq("sub_task_report_blocked"),
                eq(AgentRole.SYSTEM), eq(null),
                eq(Map.of("reason", "沙箱未启用工作区卷", "source", "platform_precheck")));
    }

    @Test
    @DisplayName("执行者自报的时间线事件保持 EXECUTOR + agent_report（原有语义不变）")
    void shouldKeepExecutorEventForSelfReport() {
        when(subTaskMapper.selectById(SUB_TASK_ID))
                .thenReturn(subTask(SubTaskStatus.IN_PROGRESS));

        service.block(SUB_TASK_ID, "我做不到", AGENT_ID);

        verify(taskTimelineService).recordEvent(
                eq(TASK_ID), eq(SUB_TASK_ID), eq("sub_task_report_blocked"),
                eq(AgentRole.EXECUTOR), eq(AGENT_ID),
                eq(Map.of("reason", "我做不到", "source", "agent_report")));
    }

    // ---------------------------------------------------------------- 夹具

    /**
     * 取 {@code changeStatus} 实际写下去的 context（block 的写入面）。
     *
     * <p>不从 {@code changeStatus} 的入参抓：block 先拼 patch、再把 patch 合进实体，
     * 直接读落库实体才等于「真正写进去的东西」。</p>
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> capturedContextPatch() {
        ArgumentCaptor<SubTask> entity = ArgumentCaptor.forClass(SubTask.class);
        verify(subTaskMapper, org.mockito.Mockito.atLeastOnce()).updateById(entity.capture());
        SubTask written = entity.getValue();
        return written.getContext() == null ? Map.of() : written.getContext();
    }

    private static SubTask subTask(SubTaskStatus status) {
        SubTask subTask = new SubTask();
        subTask.setId(SUB_TASK_ID);
        subTask.setTaskId(TASK_ID);
        subTask.setStatus(status);
        subTask.setAttemptTotal(0);
        subTask.setReworkCount(0);
        return subTask;
    }
}