package com.helloai.core.task.service;

import com.helloai.common.base.BizException;
import com.helloai.common.base.NoCandidateAgentException;
import com.helloai.common.config.AgentDispatchProperties;
import com.helloai.common.constant.ManualInterventionReasons;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentOnlineStatus;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.AgentStatus;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.executor.AgentSelector;
import com.helloai.core.agent.executor.DispatchDecisionSnapshot;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.mapper.SubTaskMapper;
import com.helloai.core.task.policy.TaskAgentPolicy;
import com.helloai.core.agent.port.TaskDispatchPort;
import com.helloai.core.agent.runtime.git.GitDispatchPayload;
import com.helloai.core.agent.runtime.git.GitDispatchPreparer;
import com.helloai.core.task.service.impl.SubTaskDispatchServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("SubTaskDispatchService")
class SubTaskDispatchServiceTest {

    @Mock
    private SubTaskService subTaskService;

    @Mock
    private TaskDispatchPort taskDispatchPort;

    @Mock
    private TaskTimelineService taskTimelineService;

    @Mock
    private AgentSelector agentSelector;

    @Mock
    private AgentService agentService;

    @Mock
    private SubTaskMapper subTaskMapper;

    @Mock
    private AgentDispatchProperties agentDispatchProperties;

    @Mock
    private TaskService taskService;

    /** G-015：无可用候选时推送独立告警（mock 后不影响「不消耗重派预算」的断言）。 */
    @Mock
    private com.helloai.core.agent.service.CircuitBreakerAlertService alertService;

    /**
     * GT-4 的 git 派发前置。
     *
     * <p><b>默认桩是「非 git 任务」</b>：本组用例全部与 git 无关，默认桩让它们走原路径。
     * 若不加桩，mock 返回 {@code null} 会让上游 NPE——那看起来像「派发坏了」，
     * 实际只是「忘了告诉测试这条任务不是 git 任务」。</p>
     */
    @Mock
    private GitDispatchPreparer gitDispatchPreparer;

    /**
     * 状态机服务（`GT-5`：派发前置不满足时落 BLOCKED 要经状态机，不直写 status）。
     *
     * <p>缺这个 mock 的症状是 NPE——`@InjectMocks` 只填它能对上的字段，新增字段没配 mock
     * 就一直为 null，而失败点会落在调用它的那一行、看起来像「实现有 bug」。</p>
     */
    @Mock
    private SubTaskStateMachineService subTaskStateMachineService;

    /**
     * 沙箱开关（批次 11 起 {@code hasLocalExecutionCapability} 多了一条「平台代跑」通道）。
     *
     * <p><b>为什么必须显式 mock</b>：{@code @InjectMocks} 只填它能对上的字段——新增依赖没配 mock
     * 就一直是 {@code null}，而失败点落在调用它的那一行（{@code sandboxProperties.isEnabled()}），
     * 看起来像「实现有 bug」。本次就是踩了这个坑：批次 11 加了字段却没同步本夹具
     * （判据 30），{@code shouldSkipFallbackWhenExecutionDenseAndNoLocalCapability}
     * 因此一直 NPE。默认 {@code false} = 沙箱未启用，与改造前行为一致。</p>
     */
    @Mock
    private com.helloai.common.config.OpenSandboxProperties sandboxProperties;

    @InjectMocks
    private SubTaskDispatchServiceImpl subTaskDispatchService;

    @BeforeEach
    void setUp() {
        // 熔断默认禁用（现有测试不改动行为）
        lenient().when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(0);
        // 默认「非 git 任务」：不建仓库、不建分支、不写载荷
        lenient().when(gitDispatchPreparer.prepare(any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new GitDispatchPreparer.Result(
                        GitDispatchPreparer.Status.NOT_GIT_TASK, null, 0, false, "测试默认：非 git 任务",
                        // 非 git 任务不存在「远端分支就绪」这回事；false 表示不参与该判据
                        false));
    }

    @Test
    @DisplayName("BLOCKED 重分配走统一调度入口")
    void shouldDispatchBlockedSubTaskThroughResilientDispatcher() {
        SubTask subTask = new SubTask();
        subTask.setId(21L);
        subTask.setTaskId(31L);

        when(subTaskService.resetToPendingForDispatch(21L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        subTaskDispatchService.dispatchBlockedSubTask(21L, 11L);

        verify(taskTimelineService).recordEvent(
                31L,
                21L,
                "sub_task_dispatch_prepare",
                AgentRole.PLANNER,
                11L,
                Map.of("trigger", "blocked_reassign", "preferredAgentId", 11L));
        verify(taskDispatchPort).assignNextManual(11L, 21L);
    }

    @Test
    @DisplayName("改派前先作废在飞旧执行，且作废发生在状态重置之前")
    void shouldReleaseInFlightExecutionBeforeResetWhenReassigning() {
        SubTask subTask = new SubTask();
        subTask.setId(21L);
        subTask.setTaskId(31L);

        when(taskDispatchPort.releaseInFlightExecution(eq(21L), any(String.class))).thenReturn(1);
        when(subTaskService.resetToPendingForDispatch(21L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        subTaskDispatchService.dispatchBlockedSubTask(21L, 11L);

        // 顺序契约：先收口旧记录，再改状态 —— 反过来会给「旧记录仍在飞」留出竞态窗口
        InOrder inOrder = inOrder(taskDispatchPort, subTaskService);
        inOrder.verify(taskDispatchPort).releaseInFlightExecution(eq(21L), any(String.class));
        inOrder.verify(subTaskService).resetToPendingForDispatch(21L, Set.of(SubTaskStatus.BLOCKED));
        // 收口成功要留痕（用户在时间线能看到「旧执行已作废」，而不是只看到一次静默改派）
        verify(taskTimelineService).recordEvent(
                31L, 21L, "sub_task_execute_result_discarded", AgentRole.SYSTEM, 11L,
                Map.of("supersededRecords", 1, "cause", "manual"));
        verify(taskDispatchPort).assignNextManual(11L, 21L);
    }

    @Test
    @DisplayName("作废在飞旧执行失败时不阻断改派，也不写作废事件")
    void shouldStillReassignWhenReleaseInFlightFails() {
        SubTask subTask = new SubTask();
        subTask.setId(21L);
        subTask.setTaskId(31L);

        when(taskDispatchPort.releaseInFlightExecution(eq(21L), any(String.class)))
                .thenThrow(new RuntimeException("db down"));
        when(subTaskService.resetToPendingForDispatch(21L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        subTaskDispatchService.dispatchBlockedSubTask(21L, 11L);

        verify(taskTimelineService, never()).recordEvent(
                anyLong(), anyLong(), eq("sub_task_execute_result_discarded"),
                any(AgentRole.class), any(), anyMap());
        verify(taskDispatchPort).assignNextManual(11L, 21L);
    }

    @Test
    @DisplayName("离线任务重分配走弹性调度 fallback")
    void shouldRedispatchOfflineSubTaskThroughResilientDispatcher() {
        SubTask subTask = new SubTask();
        subTask.setId(22L);
        subTask.setTaskId(32L);

        when(subTaskService.resetToPendingForDispatch(22L, Set.of(SubTaskStatus.ASSIGNED, SubTaskStatus.IN_PROGRESS)))
                .thenReturn(subTask);
        // 依赖 ready 守卫 —— 默认依赖就绪才继续重派
        when(subTaskService.isReady(subTask)).thenReturn(true);

        subTaskDispatchService.redispatchOfflineSubTask(22L, 12L);

        // 专属可观测事件：离线改派（先于通用 dispatch_prepare 留痕）
        verify(taskTimelineService).recordEvent(
                32L,
                22L,
                "sub_task_offline_reassign",
                AgentRole.SYSTEM,
                12L,
                Map.of("previousAgentId", 12L));
        verify(taskTimelineService).recordEvent(
                32L,
                22L,
                "sub_task_dispatch_prepare",
                AgentRole.SYSTEM,
                12L,
                Map.of("trigger", "agent_offline", "preferredAgentId", 12L, "previousAgentId", 12L));
        verify(taskDispatchPort).assignNext(12L, 22L, null);
    }

    @Test
    @DisplayName("离线重分配时依赖未就绪 → 不重派保持 PENDING + 记 skip 事件")
    void shouldSkipOfflineRedispatchWhenDependencyNotReady() {
        SubTask subTask = new SubTask();
        subTask.setId(22L);
        subTask.setTaskId(32L);

        when(subTaskService.resetToPendingForDispatch(22L, Set.of(SubTaskStatus.ASSIGNED, SubTaskStatus.IN_PROGRESS)))
                .thenReturn(subTask);
        when(subTaskService.isReady(subTask)).thenReturn(false);

        subTaskDispatchService.redispatchOfflineSubTask(22L, 12L);

        verify(taskTimelineService).recordEvent(
                32L,
                22L,
                "sub_task_dispatch_skip_dependency",
                AgentRole.SYSTEM,
                12L,
                Map.of("trigger", "agent_offline", "reason", "dependency_not_ready",
                        "dependsOn", subTask.dependsOnIdList()));
        // 依赖未就绪未发生改派 → 不记离线改派专属事件
        verify(taskTimelineService, never()).recordEvent(
                anyLong(), anyLong(), eq("sub_task_offline_reassign"), any(), any(), any());
        verify(taskDispatchPort, never()).assignNext(anyLong(), anyLong(), any());
    }

    // ══════════════════════════════════════════════════════════════
    //  BLOCKED 自动重派（plan §10.7.6 方案 b）：巡检接线入口
    // ══════════════════════════════════════════════════════════════

    private SubTask blockedSubTask(long id) {
        SubTask subTask = new SubTask();
        subTask.setId(id);
        subTask.setStatus(SubTaskStatus.BLOCKED);
        return subTask;
    }

    /**
     * 造一份带快照的选人结果（`MA-2`）：只有中选者与一条候选明细，够断言「快照被带到落库侧」。
     */
    private static AgentSelector.Selection selectionOf(Agent agent) {
        DispatchDecisionSnapshot snapshot = DispatchDecisionSnapshot.primary(List.of(
                new DispatchDecisionSnapshot.Candidate(agent.getId(), agent.getName(), "EXECUTOR",
                        agent.getScore(), 3, 4, 1, 0, true)));
        return new AgentSelector.Selection(agent, snapshot);
    }

    @Test
    @DisplayName("MA-2 派单成功 ⇒ context 写 dispatchSnapshot；attempt 取 attempt_total（非内存推算）")
    void shouldRecordDispatchSnapshotAfterDispatch() {
        SubTask subTask = blockedSubTask(28L);
        // 自增后的真实值；写快照时必须读它，而不是在内存上 +1
        subTask.setAttemptTotal(3);
        when(subTaskService.getById(28L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(28L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);
        Agent preferred = new Agent();
        preferred.setId(99L);
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(selectionOf(preferred));

        subTaskDispatchService.dispatchBlockedSubTaskAuto(28L, true);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor =
                ArgumentCaptor.forClass((Class<Map<String, Object>>) (Class<?>) Map.class);
        verify(subTaskService).updateContextInNewTx(eq(28L), captor.capture());
        DispatchDecisionSnapshot snapshot =
                (DispatchDecisionSnapshot) captor.getValue().get(SubTaskContextKeys.DISPATCH_SNAPSHOT);
        assertThat(snapshot).isNotNull();
        assertThat(snapshot.attempt()).isEqualTo(3);
        assertThat(snapshot.path()).isEqualTo(DispatchDecisionSnapshot.PATH_PRIMARY);
        assertThat(snapshot.candidates()).hasSize(1);
        assertThat(snapshot.candidates().get(0).winner()).isTrue();
    }

    @Test
    @DisplayName("MA-2 快照写入抛异常 ⇒ 派单照常完成（best-effort，不把派单打回）")
    void shouldNotFailDispatchWhenSnapshotWriteThrows() {
        SubTask subTask = blockedSubTask(29L);
        when(subTaskService.getById(29L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(29L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);
        Agent preferred = new Agent();
        preferred.setId(99L);
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(selectionOf(preferred));
        org.mockito.Mockito.doThrow(new IllegalStateException("jsonb 写入失败"))
                .when(subTaskService).updateContextInNewTx(eq(29L), anyMap());

        var result = subTaskDispatchService.dispatchBlockedSubTaskAuto(29L, true);

        assertThat(result.applied()).isTrue();
        verify(taskDispatchPort).assignNext(99L, 29L, null);
    }

    @Test
    @DisplayName("自动重派：无人工介入标记 → 走既有调度链并 applied")
    void shouldAutoRedispatchBlockedWhenNoManualIntervention() {
        SubTask subTask = blockedSubTask(21L);
        when(subTaskService.getById(21L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(21L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);
        Agent preferred = new Agent();
        preferred.setId(99L);
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(selectionOf(preferred));

        var result = subTaskDispatchService.dispatchBlockedSubTaskAuto(21L, true);

        assertThat(result.applied()).isTrue();
        verify(taskDispatchPort).assignNext(99L, 21L, null);
        // 非自报阻塞 → 不清理人工介入标记
        verify(subTaskService, never()).clearManualIntervention(anyLong());
    }

    @Test
    @DisplayName("自动重派：已标记人工介入（非自报）→ skip manual_intervention，不选人不改状态")
    void shouldSkipAutoRedispatchWhenManualInterventionMarked() {
        SubTask subTask = blockedSubTask(22L);
        subTask.setContext(Map.of("manualIntervention", Map.of("reason", "rework_budget_exceeded")));
        when(subTaskService.getById(22L)).thenReturn(subTask);

        var result = subTaskDispatchService.dispatchBlockedSubTaskAuto(22L, true);

        assertThat(result.applied()).isFalse();
        assertThat(result.reason()).isEqualTo("manual_intervention");
        verify(agentSelector, never()).pickPreferredWithSnapshot(any(), any());
        verify(subTaskService, never()).resetToPendingForDispatch(anyLong(), any());
    }

    @Test
    @DisplayName("自动重派：自报阻塞 + 开关开启 → 放行，成功后清除人工介入标记")
    void shouldAllowSelfReportedBlockedAndClearMark() {
        SubTask subTask = blockedSubTask(23L);
        subTask.setContext(Map.of("manualIntervention",
                Map.of("reason", ManualInterventionReasons.EXECUTOR_REPORTED_BLOCKED)));
        when(subTaskService.getById(23L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(23L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);
        Agent preferred = new Agent();
        preferred.setId(99L);
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(selectionOf(preferred));

        var result = subTaskDispatchService.dispatchBlockedSubTaskAuto(23L, true);

        assertThat(result.applied()).isTrue();
        verify(taskDispatchPort).assignNext(99L, 23L, null);
        // 平台已接管自报阻塞的处置 → 清除标记，避免与前端「等待人工介入」自相矛盾
        verify(subTaskService).clearManualIntervention(23L);
    }

    @Test
    @DisplayName("自动重派：自报阻塞但开关关闭 → 仍按人工介入跳过")
    void shouldSkipSelfReportedBlockedWhenEligibilityDisabled() {
        SubTask subTask = blockedSubTask(24L);
        subTask.setContext(Map.of("manualIntervention",
                Map.of("reason", ManualInterventionReasons.EXECUTOR_REPORTED_BLOCKED)));
        when(subTaskService.getById(24L)).thenReturn(subTask);

        var result = subTaskDispatchService.dispatchBlockedSubTaskAuto(24L, false);

        assertThat(result.applied()).isFalse();
        assertThat(result.reason()).isEqualTo("manual_intervention");
        verify(agentSelector, never()).pickPreferredWithSnapshot(any(), any());
    }

    @Test
    @DisplayName("自动重派：无候选 → skip no_candidate，不消耗预算、不改状态")
    void shouldSkipAutoRedispatchWhenNoCandidate() {
        SubTask subTask = blockedSubTask(25L);
        when(subTaskService.getById(25L)).thenReturn(subTask);
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(new AgentSelector.Selection(null, null));

        var result = subTaskDispatchService.dispatchBlockedSubTaskAuto(25L, true);

        assertThat(result.applied()).isFalse();
        assertThat(result.reason()).isEqualTo("no_candidate");
        // 关键回归锁：无候选属可自愈等待态 ⇒ 保持 BLOCKED、不消耗重派预算、不派发
        verify(subTaskService, never()).resetToPendingForDispatch(anyLong(), any());
        verify(subTaskMapper, never()).incrementAttemptTotal(anyLong(), any(OffsetDateTime.class));
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("自动重派：非 BLOCKED 状态 → BizException（并发冲突，巡检按 skip 处理）")
    void shouldThrowWhenAutoRedispatchNonBlocked() {
        SubTask subTask = new SubTask();
        subTask.setId(26L);
        subTask.setStatus(SubTaskStatus.PENDING);
        when(subTaskService.getById(26L)).thenReturn(subTask);

        assertThatThrownBy(() -> subTaskDispatchService.dispatchBlockedSubTaskAuto(26L, true))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("BLOCKED");
        verify(agentSelector, never()).pickPreferredWithSnapshot(any(), any());
    }

    @Test
    @DisplayName("自动重派：子任务不存在 → BizException")
    void shouldThrowWhenAutoRedispatchSubTaskNotFound() {
        when(subTaskService.getById(27L)).thenReturn(null);

        assertThatThrownBy(() -> subTaskDispatchService.dispatchBlockedSubTaskAuto(27L, true))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("子任务不存在");
    }

    // ══════════════════════════════════════════════════════════════
    //  N11 阈值回退：redispatchForFallback
    // ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("N11: 找同角色 EXECUTOR 的 API_KEY_LLM Agent 并走 ResilientDispatcher")
    void shouldRedispatchForFallbackToApiKeyLlmAgent() {
        SubTask subTask = new SubTask();
        subTask.setId(41L);
        subTask.setTaskId(51L);

        AgentProfileSnapshot failedAgent = AgentProfileSnapshot.builder()
                .id(11L)
                .role(AgentRole.EXECUTOR)
                .build();

        AgentProfileSnapshot fallbackAgent = AgentProfileSnapshot.builder()
                .id(99L)
                .name("llm-executor")
                .role(AgentRole.EXECUTOR)
                .accessType(AgentAccessType.API_KEY_LLM)
                .status(AgentStatus.ACTIVE)
                .onlineStatus(AgentOnlineStatus.ONLINE)
                .score(100)
                .build();

        when(subTaskService.resetToPendingForDispatch(
                41L, Set.of(SubTaskStatus.ASSIGNED, SubTaskStatus.IN_PROGRESS,
                        SubTaskStatus.BLOCKED, SubTaskStatus.REWORK)))
                .thenReturn(subTask);
        when(agentService.getProfileById(11L)).thenReturn(failedAgent);
        when(agentService.listActiveProfiles()).thenReturn(List.of(fallbackAgent));

        Long newAgentId = subTaskDispatchService.redispatchForFallback(41L, 11L, "consecutive_failure=5");

        assertThat(newAgentId).isEqualTo(99L);
        verify(taskTimelineService).recordEvent(
                51L,
                41L,
                "sub_task_dispatch_prepare",
                AgentRole.SYSTEM,
                99L,
                Map.of(
                        "trigger", "external_fallback",
                        "preferredAgentId", 99L,
                        "previousAgentId", 11L,
                        "reason", "consecutive_failure=5"));
        verify(taskDispatchPort).assignNext(99L, 41L);
    }

    @Test
    @DisplayName("N11: 失败 Agent 的 role 为 null 时回退到 EXECUTOR 选人")
    void shouldFallBackToExecutorWhenFailedAgentRoleNull() {
        SubTask subTask = new SubTask();
        subTask.setId(42L);
        subTask.setTaskId(52L);

        AgentProfileSnapshot failedAgent = AgentProfileSnapshot.builder()
                .id(11L)
                .role(null)
                .build();

        AgentProfileSnapshot fallbackAgent = AgentProfileSnapshot.builder()
                .id(99L)
                .role(AgentRole.EXECUTOR)
                .accessType(AgentAccessType.API_KEY_LLM)
                .status(AgentStatus.ACTIVE)
                .onlineStatus(AgentOnlineStatus.ONLINE)
                .score(100)
                .build();

        when(subTaskService.resetToPendingForDispatch(any(), any())).thenReturn(subTask);
        when(agentService.getProfileById(11L)).thenReturn(failedAgent);
        when(agentService.listActiveProfiles()).thenReturn(List.of(fallbackAgent));

        Long newAgentId = subTaskDispatchService.redispatchForFallback(42L, 11L, "reason");

        assertThat(newAgentId).isEqualTo(99L);
        verify(taskDispatchPort).assignNext(99L, 42L);
    }

    @Test
    @DisplayName("N11: 没有 API_KEY_LLM 候选时抛 BizException，不调 ResilientDispatcher")
    void shouldThrowWhenNoApiKeyLlmCandidate() {
        SubTask subTask = new SubTask();
        subTask.setId(43L);
        subTask.setTaskId(53L);

        AgentProfileSnapshot failedAgent = AgentProfileSnapshot.builder()
                .id(11L)
                .role(AgentRole.EXECUTOR)
                .build();

        when(subTaskService.resetToPendingForDispatch(any(), any())).thenReturn(subTask);
        when(agentService.getProfileById(11L)).thenReturn(failedAgent);
        when(agentService.listActiveProfiles()).thenReturn(List.of());  // 没有 LLM 候选

        assertThatThrownBy(() -> subTaskDispatchService.redispatchForFallback(43L, 11L, "reason"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("API_KEY_LLM");

        verify(taskDispatchPort, never())
                .assignNext(any(), any());
    }

    // ══════════════════════════════════════════════════════════════
    //  §6.52 人工介入：执行密集任务不自动回退给无本机能力的 API_KEY_LLM
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("§6.52: 执行密集任务 + 候选无本机能力 → 跳过回退并标记人工介入")
    void shouldSkipFallbackWhenExecutionDenseAndNoLocalCapability() {
        SubTask subTask = new SubTask();
        subTask.setId(44L);
        subTask.setTaskId(54L);
        subTask.setContent("实现 verify-order-expire.ps1 超时取消校验脚本，需启动服务执行");

        AgentProfileSnapshot failedAgent = AgentProfileSnapshot.builder()
                .id(11L)
                .role(AgentRole.EXECUTOR)
                .build();

        AgentProfileSnapshot fallbackAgent = AgentProfileSnapshot.builder()
                .id(99L)
                .role(AgentRole.EXECUTOR)
                .accessType(AgentAccessType.API_KEY_LLM)
                .status(AgentStatus.ACTIVE)
                .onlineStatus(AgentOnlineStatus.ONLINE)
                .score(100)
                .localExecutionCapable(false)
                .build();

        when(agentDispatchProperties.isFallbackSkipExecutionDense()).thenReturn(true);
        when(subTaskService.resetToPendingForDispatch(any(), any())).thenReturn(subTask);
        when(agentService.getProfileById(11L)).thenReturn(failedAgent);
        when(agentService.listActiveProfiles()).thenReturn(List.of(fallbackAgent));
        // ★这段 mock 是这条用例的**被测前提**（批次 14 补）：`isLocalExecutionCapable` 在快照判
        //   false 之后要按实体重核一次沙箱通道，而 `hasLocalExecutionCapability` 的**首条判据就是
        //   `agent == null ⇒ true`**（「缺失提交者不误拦」）。不 stub 这一行，复核读到的就是 null
        //   ⇒ 恒判「具备本机能力」⇒ 整条用例变成「验证放行」而不是「验证跳过」。
        //   此前它一直靠 NPE 假装失败（sandboxProperties 未注入），谁也没发现判据其实是反的。
        Agent fallbackEntity = new Agent();
        fallbackEntity.setId(99L);
        fallbackEntity.setAccessType(AgentAccessType.API_KEY_LLM);
        fallbackEntity.setCapabilities(new java.util.HashMap<>());   // 未挂 MCP
        when(agentService.getById(99L)).thenReturn(fallbackEntity);
        // 沙箱通道关闭 ⇒ 两条路都不通 ⇒ 无本机执行能力（这是本用例要证的那一格）
        lenient().when(sandboxProperties.isEnabled()).thenReturn(false);

        Long newAgentId = subTaskDispatchService.redispatchForFallback(44L, 11L, "consecutive_failure=5");

        assertThat(newAgentId).isNull();
        verify(taskTimelineService).recordEvent(
                54L, 44L, "sub_task_fallback_skip_need_human", AgentRole.SYSTEM, 99L,
                Map.of("reason", "execution_dense_no_local_capability",
                        "fallbackAgentId", 99L, "previousAgentId", 11L));
        verify(subTaskService).markManualIntervention(
                eq(44L), eq("fallback_skip_execution_dense"), anyMap());
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("§6.52: 执行密集任务但候选 supportsMCP=true → 正常回退")
    void shouldFallbackWhenExecutionDenseButAgentHasMcp() {
        SubTask subTask = new SubTask();
        subTask.setId(45L);
        subTask.setTaskId(55L);
        subTask.setContent("启动服务并执行 .ps1 脚本");

        AgentProfileSnapshot failedAgent = AgentProfileSnapshot.builder()
                .id(11L)
                .role(AgentRole.EXECUTOR)
                .build();

        AgentProfileSnapshot fallbackAgent = AgentProfileSnapshot.builder()
                .id(99L)
                .role(AgentRole.EXECUTOR)
                .accessType(AgentAccessType.API_KEY_LLM)
                .status(AgentStatus.ACTIVE)
                .onlineStatus(AgentOnlineStatus.ONLINE)
                .score(100)
                .localExecutionCapable(true)
                .build();

        when(agentDispatchProperties.isFallbackSkipExecutionDense()).thenReturn(true);
        when(subTaskService.resetToPendingForDispatch(any(), any())).thenReturn(subTask);
        when(agentService.getProfileById(11L)).thenReturn(failedAgent);
        when(agentService.listActiveProfiles()).thenReturn(List.of(fallbackAgent));

        Long newAgentId = subTaskDispatchService.redispatchForFallback(45L, 11L, "reason");

        assertThat(newAgentId).isEqualTo(99L);
        verify(subTaskService, never()).markManualIntervention(any(), any(), any());
        verify(taskDispatchPort).assignNext(99L, 45L);
    }

    @Test
    @DisplayName("§6.52: 非执行密集任务不受预检影响，正常回退")
    void shouldFallbackWhenNotExecutionDense() {
        SubTask subTask = new SubTask();
        subTask.setId(46L);
        subTask.setTaskId(56L);
        subTask.setContent("整理需求文档并输出分析结论");

        AgentProfileSnapshot failedAgent = AgentProfileSnapshot.builder()
                .id(11L)
                .role(AgentRole.EXECUTOR)
                .build();

        AgentProfileSnapshot fallbackAgent = AgentProfileSnapshot.builder()
                .id(99L)
                .role(AgentRole.EXECUTOR)
                .accessType(AgentAccessType.API_KEY_LLM)
                .status(AgentStatus.ACTIVE)
                .onlineStatus(AgentOnlineStatus.ONLINE)
                .score(100)
                .build();

        when(agentDispatchProperties.isFallbackSkipExecutionDense()).thenReturn(true);
        when(subTaskService.resetToPendingForDispatch(any(), any())).thenReturn(subTask);
        when(agentService.getProfileById(11L)).thenReturn(failedAgent);
        when(agentService.listActiveProfiles()).thenReturn(List.of(fallbackAgent));

        Long newAgentId = subTaskDispatchService.redispatchForFallback(46L, 11L, "reason");

        assertThat(newAgentId).isEqualTo(99L);
        verify(subTaskService, never()).markManualIntervention(any(), any(), any());
        verify(taskDispatchPort).assignNext(99L, 46L);
    }

    // ══════════════════════════════════════════════════════════════
    //  AgentHub redispatchAssignedTimeout 必须排除原 Agent
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("ASSIGNED超时: pickAlternative 必须传 originalAgentId 以排除静默原 Agent")
    void shouldExcludeOriginalAgentWhenRedispatchingAssignedTimeout() {
        SubTask subTask = new SubTask();
        subTask.setId(61L);
        subTask.setTaskId(71L);

        Agent newAgent = new Agent();
        newAgent.setId(99L);
        newAgent.setName("replacement-agent");
        newAgent.setRole(AgentRole.EXECUTOR);

        when(subTaskService.resetToPendingForDispatch(61L, Set.of(SubTaskStatus.ASSIGNED)))
                .thenReturn(subTask);
        when(agentSelector.pickAlternativeWithSnapshot(11L, AgentRole.EXECUTOR, null))
                .thenReturn(selectionOf(newAgent));

        subTaskDispatchService.redispatchAssignedTimeout(61L, 11L, AgentRole.EXECUTOR);

        // 必须用 pickAlternative(originalAgentId, role)，而不是 pickPreferred(role)
        verify(agentSelector).pickAlternativeWithSnapshot(11L, AgentRole.EXECUTOR, null);
        verify(agentSelector, never()).pickPreferredWithSnapshot(any(), any());
        verify(taskDispatchPort).assignNext(99L, 61L, null);
        // 关键调度节点：超时未领取改派事件留痕（用户可观测，独立于通用 dispatch_prepare）
        verify(taskTimelineService).recordEvent(
                71L, 61L, "sub_task_unclaimed_timeout_reassign", AgentRole.SYSTEM, 11L,
                Map.of("previousAgentId", 11L, "role", "EXECUTOR"));
    }

    @Test
    @DisplayName("ASSIGNED超时: 无可用替代 Agent 时不调 ResilientDispatcher")
    void shouldNotCallDispatcherWhenNoAlternativeAvailable() {
        SubTask subTask = new SubTask();
        subTask.setId(62L);
        subTask.setTaskId(72L);

        when(subTaskService.resetToPendingForDispatch(62L, Set.of(SubTaskStatus.ASSIGNED)))
                .thenReturn(subTask);
        // pickAlternative 返回 null（只有原 Agent 一个候选）
        when(agentSelector.pickAlternativeWithSnapshot(11L, AgentRole.EXECUTOR, null))
                .thenReturn(new AgentSelector.Selection(null, null));

        subTaskDispatchService.redispatchAssignedTimeout(62L, 11L, AgentRole.EXECUTOR);

        verify(agentSelector).pickAlternativeWithSnapshot(11L, AgentRole.EXECUTOR, null);
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
        // 无候选时超时未领取的调度决策本身仍应留痕（便于后续死信排查）
        verify(taskTimelineService).recordEvent(
                72L, 62L, "sub_task_unclaimed_timeout_reassign", AgentRole.SYSTEM, 11L,
                Map.of("previousAgentId", 11L, "role", "EXECUTOR"));
    }

    // ══════════════════════════════════════════════════════════
    //  死信：熔断达阈值 → DEAD_LETTER；人工兜底 redispatchDeadLetter
    // ══════════════════════════════════════════════════════════

    @Test
    @DisplayName("dispatchPendingSubTaskAuto 达熔断阈值 → 置 DEAD_LETTER 且不再选人")
    void shouldMoveToDeadLetterWhenReassignAttemptsExceeded() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = new SubTask();
        subTask.setId(81L);
        subTask.setTaskId(91L);
        subTask.setStatus(SubTaskStatus.PENDING);
        subTask.setAttemptTotal(5);
        when(subTaskService.getById(81L)).thenReturn(subTask);
        // ready 守卫在熔断检查前，无依赖子任务视为就绪
        when(subTaskService.isReady(subTask)).thenReturn(true);

        Long result = subTaskDispatchService.dispatchPendingSubTaskAuto(81L, AgentRole.EXECUTOR);

        assertThat(result).isNull();
        verify(subTaskService).changeStatus(81L, SubTaskStatus.DEAD_LETTER, null,
                Map.of("dead_letter_reason", "reassign_attempt_exceeded",
                        "attempt_total", "5",
                        "max_reassign_attempts", "5"));
        verify(taskTimelineService).recordEvent(
                91L,
                81L,
                "sub_task_dead_letter",
                AgentRole.SYSTEM,
                null,
                Map.of("reason", "reassign_attempt_exceeded",
                        "attempt_total", 5,
                        "max_reassign_attempts", 5));
        verify(agentSelector, never()).pickPreferredWithSnapshot(any(), any());
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("未达阈值 → 计数累加后正常进入调度链")
    void shouldIncrementCountAndDispatchWhenBelowThreshold() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = new SubTask();
        subTask.setId(82L);
        subTask.setTaskId(92L);
        subTask.setStatus(SubTaskStatus.PENDING);
        subTask.setAttemptTotal(2);
        when(subTaskService.getById(82L)).thenReturn(subTask);
        // ready 守卫在熔断检查前，无依赖子任务视为就绪
        when(subTaskService.isReady(subTask)).thenReturn(true);

        Agent preferred = new Agent();
        preferred.setId(99L);
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(selectionOf(preferred));

        Long result = subTaskDispatchService.dispatchPendingSubTaskAuto(82L, AgentRole.EXECUTOR);

        assertThat(result).isEqualTo(99L);
        verify(subTaskMapper).incrementAttemptTotal(eq(82L), any(OffsetDateTime.class));
        verify(subTaskService, never()).changeStatus(anyLong(), any(), any(), any());
        verify(taskDispatchPort).assignNext(99L, 82L, null);
    }

    @Test
    @DisplayName("P1-1: 无候选 → 抛 NoCandidateAgentException 且不累加 attempt_total（不烧重派预算）")
    void shouldThrowNoCandidateAndNotConsumeReassignBudget() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = new SubTask();
        subTask.setId(86L);
        subTask.setTaskId(96L);
        subTask.setStatus(SubTaskStatus.PENDING);
        subTask.setAttemptTotal(0);
        when(subTaskService.getById(86L)).thenReturn(subTask);
        // ready 守卫在熔断检查前，无依赖子任务视为就绪
        when(subTaskService.isReady(subTask)).thenReturn(true);
        // 选人失败：当前没有任何可用候选
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(new AgentSelector.Selection(null, null));

        assertThatThrownBy(() -> subTaskDispatchService.dispatchPendingSubTaskAuto(86L, AgentRole.EXECUTOR))
                .isInstanceOf(NoCandidateAgentException.class)
                .hasMessageContaining("无可用候选 Agent");

        // 关键回归锁：未派出 ⇒ 不消耗重派预算、不推进退避时钟、不派发、不落 dispatch_prepare
        verify(subTaskMapper, never()).incrementAttemptTotal(anyLong(), any(OffsetDateTime.class));
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
        verify(taskTimelineService, never()).recordEvent(
                any(), any(), eq("sub_task_dispatch_prepare"), any(), any(), any());
    }

    // ══════════════════════════════════════════════════════════════
    //  GT-4：git 派发前置（建执行者分支 + 载荷写入）
    // ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("GT-4: 前置 PREPARED ⇒ 载荷写入 sub_task.context 后照常派发")
    void shouldWriteGitPayloadThenDispatchWhenPrereqPrepared() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        GitDispatchPayload payload = new GitDispatchPayload(
                "https://git.example.com/a.git", "abc1234", "helloai/t92-s82-a1", "fresh");

        SubTask subTask = new SubTask();
        subTask.setId(82L);
        subTask.setTaskId(92L);
        subTask.setStatus(SubTaskStatus.PENDING);
        subTask.setAttemptTotal(0);
        // 写完载荷后才「读得到」的那一行（含 gitDispatch）。
        // 用状态位而不是 thenReturn 的调用序列：派发链里 getById 的调用次数会随实现变化，
        // 数调用次数的桩在别人加一次查询时就会静默错位——而错位的表现是「前置拿到了别人的载荷」。
        SubTask afterWrite = new SubTask();
        afterWrite.setId(82L);
        afterWrite.setTaskId(92L);
        afterWrite.setStatus(SubTaskStatus.PENDING);
        afterWrite.setContext(Map.of(GitDispatchPayload.KEY, payload.toMap()));
        java.util.concurrent.atomic.AtomicBoolean written =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        when(subTaskService.getById(82L))
                .thenAnswer(inv -> written.get() ? afterWrite : subTask);
        doAnswer(inv -> {
            written.set(true);
            return null;
        }).when(subTaskService).updateContextInNewTx(eq(82L), anyMap());
        when(subTaskService.isReady(subTask)).thenReturn(true);
        Agent preferred = new Agent();
        preferred.setId(99L);
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(selectionOf(preferred));
        when(gitDispatchPreparer.prepare(any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new GitDispatchPreparer.Result(
                        // 默认装配（内部 LLM 也走这条路）不要求远端分支就绪 ⇒ remoteBranchReady=true
                        // 只有在显式声明 CLI_CLIENT 时才由 GT-7 判它，见专用用例
                        GitDispatchPreparer.Status.PREPARED, payload, 1, false, "已建 helloai/t92-s82-a1",
                        true));

        Long result = subTaskDispatchService.dispatchPendingSubTaskAuto(82L, AgentRole.EXECUTOR);

        assertThat(result).isEqualTo(99L);
        // 前置拿到的必须是本子任务的身份，且首次派发「没有上一份载荷 / 没有显式起点」
        verify(gitDispatchPreparer).prepare(eq(92L), eq(82L), isNull(), isNull(), isNull(), isNull(), eq(false));
        verify(subTaskService).updateContextInNewTx(82L, Map.of(GitDispatchPayload.KEY, payload.toMap()));
        verify(taskDispatchPort).assignNext(99L, 82L, null);
    }

    @Test
    @DisplayName("人工认领 git 子任务：先写 gitDispatch，再 claim")
    void shouldPrepareGitDispatchBeforeManualClaim() {
        GitDispatchPayload payload = new GitDispatchPayload(
                "https://git.example.com/a.git", "abc1234", "helloai/t92-s82-a1", "fresh");

        SubTask pending = new SubTask();
        pending.setId(82L);
        pending.setTaskId(92L);
        pending.setStatus(SubTaskStatus.PENDING);
        SubTask afterWrite = new SubTask();
        afterWrite.setId(82L);
        afterWrite.setTaskId(92L);
        afterWrite.setStatus(SubTaskStatus.PENDING);
        afterWrite.setContext(Map.of(GitDispatchPayload.KEY, payload.toMap()));
        java.util.concurrent.atomic.AtomicBoolean written =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        when(subTaskService.getById(82L))
                .thenAnswer(inv -> written.get() ? afterWrite : pending);
        doAnswer(inv -> {
            written.set(true);
            return null;
        }).when(subTaskService).updateContextInNewTx(eq(82L), anyMap());
        Agent executor = new Agent();
        executor.setId(99L);
        executor.setAccessType(AgentAccessType.CLI_CLIENT);
        when(agentService.getById(99L)).thenReturn(executor);
        when(gitDispatchPreparer.prepare(any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new GitDispatchPreparer.Result(
                        GitDispatchPreparer.Status.PREPARED, payload, 1, false, "已建 helloai/t92-s82-a1",
                        true));

        subTaskDispatchService.assignPendingSubTask(82L, 99L);

        verify(gitDispatchPreparer).prepare(eq(92L), eq(82L), isNull(), isNull(), isNull(), isNull(), eq(true));
        verify(subTaskService).updateContextInNewTx(82L, Map.of(GitDispatchPayload.KEY, payload.toMap()));
        verify(subTaskService).claim(82L, 99L);
    }

    @Test
    @DisplayName("人工认领 git 子任务：远端任务分支未就绪 ⇒ 拒绝且不改状态")
    void shouldRefuseManualClaimWhenGitPrereqNotReady() {
        GitDispatchPayload payload = new GitDispatchPayload(
                "https://git.example.com/a.git", "abc1234", "helloai/t92-s82-a1", "fresh");
        SubTask pending = new SubTask();
        pending.setId(82L);
        pending.setTaskId(92L);
        pending.setStatus(SubTaskStatus.PENDING);
        when(subTaskService.getById(82L)).thenReturn(pending);
        Agent executor = new Agent();
        executor.setId(99L);
        executor.setAccessType(AgentAccessType.CLI_CLIENT);
        when(agentService.getById(99L)).thenReturn(executor);
        when(gitDispatchPreparer.prepare(any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new GitDispatchPreparer.Result(
                        GitDispatchPreparer.Status.PREPARED, payload, 1, false,
                        "远端任务分支尚未就绪", false));

        assertThatThrownBy(() -> subTaskDispatchService.assignPendingSubTask(82L, 99L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("远端任务分支尚未就绪");

        verify(subTaskService, never()).updateContextInNewTx(anyLong(), anyMap());
        verify(subTaskService, never()).claim(anyLong(), anyLong());
    }

    @Test
    @DisplayName("★GT-4: 前置失败 ⇒ 抛 BizException、不派发、且不消耗重派预算（未派出就不烧预算）")
    void shouldRefuseDispatchAndKeepBudgetWhenGitPrereqFails() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = new SubTask();
        subTask.setId(82L);
        subTask.setTaskId(92L);
        subTask.setStatus(SubTaskStatus.PENDING);
        subTask.setAttemptTotal(0);
        when(subTaskService.getById(82L)).thenReturn(subTask);
        when(subTaskService.isReady(subTask)).thenReturn(true);
        Agent preferred = new Agent();
        preferred.setId(99L);
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(selectionOf(preferred));
        when(gitDispatchPreparer.prepare(any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new GitDispatchPreparer.Result(
                        GitDispatchPreparer.Status.START_POINT_UNDECIDED, null, 0, false,
                        "子任务已有执行者分支（下一次是 a2），但没有声明本次起点", false));

        assertThatThrownBy(() -> subTaskDispatchService.dispatchPendingSubTaskAuto(82L, AgentRole.EXECUTOR))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("git 派发前置未满足")
                .hasMessageContaining("START_POINT_UNDECIDED");

        // 未派出 ⇒ 三条都不得发生：不烧预算、不派发、不写载荷
        verify(subTaskMapper, never()).incrementAttemptTotal(anyLong(), any(OffsetDateTime.class));
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
        verify(subTaskService, never()).updateContextInNewTx(any(), anyMap());
    }

    @Test
    @DisplayName("★GT-4: 载荷回读为空 ⇒ 抛异常不派发（mergeContext 会静默不写，不能默认它写成功了）")
    void shouldRefuseDispatchWhenPayloadReadBackEmpty() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        GitDispatchPayload payload = new GitDispatchPayload(
                "https://git.example.com/a.git", "abc1234", "helloai/t92-s82-a1", "fresh");

        SubTask subTask = new SubTask();
        subTask.setId(82L);
        subTask.setTaskId(92L);
        subTask.setStatus(SubTaskStatus.PENDING);
        subTask.setAttemptTotal(0);
        // 始终返回没有 context 的那一行：模拟「写了个寂寞」
        when(subTaskService.getById(82L)).thenReturn(subTask);
        when(subTaskService.isReady(subTask)).thenReturn(true);
        Agent preferred = new Agent();
        preferred.setId(99L);
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(selectionOf(preferred));
        when(gitDispatchPreparer.prepare(any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new GitDispatchPreparer.Result(
                        GitDispatchPreparer.Status.PREPARED, payload, 1, false, "ok", true));

        assertThatThrownBy(() -> subTaskDispatchService.dispatchPendingSubTaskAuto(82L, AgentRole.EXECUTOR))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("载荷未能写入");

        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
        verify(subTaskMapper, never()).incrementAttemptTotal(anyLong(), any(OffsetDateTime.class));
    }

    @Test
    @DisplayName("redispatchDeadLetter 清零计数并直接指派 ASSIGNED")
    void shouldResetCountAndAssignWhenRedispatchDeadLetter() {
        SubTask subTask = new SubTask();
        subTask.setId(83L);
        subTask.setTaskId(93L);
        subTask.setStatus(SubTaskStatus.DEAD_LETTER);
        when(subTaskService.getById(83L)).thenReturn(subTask);

        AgentProfileSnapshot agent = AgentProfileSnapshot.builder()
                .id(15L)
                .name("manual-agent")
                // LOG-20260903-011：死信重派目标必须 EXECUTOR 角色
                .role(AgentRole.EXECUTOR)
                .build();
        when(agentService.getProfileById(15L)).thenReturn(agent);

        subTaskDispatchService.redispatchDeadLetter(83L, 15L);

        verify(subTaskMapper).resetAttemptTotal(eq(83L), any(OffsetDateTime.class));
        verify(subTaskService).changeStatus(83L, SubTaskStatus.ASSIGNED, 15L);
        verify(taskTimelineService).recordEvent(
                93L,
                83L,
                "sub_task_dead_letter_manual_assign",
                AgentRole.SYSTEM,
                15L,
                Map.of("trigger", "manual_dead_letter_redispatch",
                        "assignedAgentId", 15L,
                        "agentName", "manual-agent",
                        "reworkCountReset", true));
    }

    @Test
    @DisplayName("非 DEAD_LETTER 状态调用 redispatchDeadLetter → BizException")
    void shouldThrowWhenRedispatchNonDeadLetter() {
        SubTask subTask = new SubTask();
        subTask.setId(84L);
        subTask.setTaskId(94L);
        subTask.setStatus(SubTaskStatus.ASSIGNED);
        when(subTaskService.getById(84L)).thenReturn(subTask);

        assertThatThrownBy(() -> subTaskDispatchService.redispatchDeadLetter(84L, 15L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("DEAD_LETTER");

        verify(subTaskMapper, never()).resetAttemptTotal(anyLong(), any());
        verify(subTaskService, never()).changeStatus(anyLong(), any(), anyLong());
    }

    @Test
    @DisplayName("★GT-5: 前置阻塞 ⇒ block() 必须**显式**传 precheck，不能靠 reporterAgentId==null 推导")
    void shouldDeclarePrecheckSourceExplicitlyWhenGitPrereqFails() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = new SubTask();
        subTask.setId(86L);
        subTask.setTaskId(96L);
        subTask.setStatus(SubTaskStatus.PENDING);
        when(subTaskService.getById(86L)).thenReturn(subTask);
        when(subTaskService.isReady(subTask)).thenReturn(true);
        Agent preferred = new Agent();
        preferred.setId(99L);
        when(agentSelector.pickPreferredWithSnapshot(AgentRole.EXECUTOR, null))
                .thenReturn(selectionOf(preferred));
        when(gitDispatchPreparer.prepare(any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new GitDispatchPreparer.Result(
                        GitDispatchPreparer.Status.ENV_UNSUPPORTED, null, 0, false,
                        "沙箱未启用工作区卷（volume-enabled=false）", false));

        assertThatThrownBy(() -> subTaskDispatchService.dispatchPendingSubTaskAuto(86L, AgentRole.EXECUTOR))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("ENV_UNSUPPORTED");

        // ★判据是**第 4 个实参**：必须显式是 precheck。
        // 真机实证缺陷：此前后台只传 (id, reason, null)，由 block() 从「reporterAgentId==null」
        // 推导来源 ⇒ 人工经 API 标记阻塞、超时任务标记阻塞（同样传 null）会被一并标成 precheck，
        // 于是自动重派巡检对它们永久跳过——一个夹具因此恒被跳过，且日志只说「队列前置阻塞」。
        verify(subTaskStateMachineService).block(
                eq(86L), any(), isNull(), eq(ManualInterventionReasons.BLOCKED_SOURCE_PRECHECK));
    }

    @Test
    @DisplayName("★GT-5: 配置类阻塞（blockedSource=precheck）⇒ 自动重派直接跳过，不选人不动状态")
    void shouldSkipAutoRedispatchWhenPrecheckBlocked() {
        SubTask subTask = new SubTask();
        subTask.setId(87L);
        subTask.setTaskId(97L);
        subTask.setStatus(SubTaskStatus.BLOCKED);
        subTask.setContext(new java.util.HashMap<>(
                Map.of(ManualInterventionReasons.KEY_BLOCKED_SOURCE,
                        ManualInterventionReasons.BLOCKED_SOURCE_PRECHECK)));
        when(subTaskService.getById(87L)).thenReturn(subTask);

        SubTaskDispatchService.RedispatchResult result =
                subTaskDispatchService.dispatchBlockedSubTaskAuto(87L, true);

        assertThat(result.applied()).isFalse();
        // 原因串是巡检分桶的依据（precheck_blocked 有独立计数，不再混进 backoff）
        assertThat(result.reason()).isEqualTo("precheck_blocked");
        // 配置不改结果恒定 ⇒ 绝不能走到选人（那会烧预算、也会让日志看起来像「在等重试」）
        verify(agentSelector, never()).pickPreferredWithSnapshot(any(), any());
        verify(subTaskService, never()).resetToPendingForDispatch(anyLong(), any());
    }

    @Test
    @DisplayName("★GT-5: 人工/超时阻塞（无 blockedSource 键）仍可自动重派——缺键不得当 precheck")
    void shouldNotTreatMissingBlockedSourceAsPrecheck() {
        SubTask subTask = new SubTask();
        subTask.setId(88L);
        subTask.setTaskId(98L);
        subTask.setStatus(SubTaskStatus.BLOCKED);
        // 历史数据形态：context 里没有 blockedSource（GT-5 之前建的）
        subTask.setContext(new java.util.HashMap<>());
        when(subTaskService.getById(88L)).thenReturn(subTask);
        // 选不出人 ⇒ 落到 no_candidate，但**必须**先走到选人这一步才说明没被当成 precheck 跳过
        lenient().when(agentSelector.pickPreferredWithSnapshot(any(), any()))
                .thenReturn(new AgentSelector.Selection(null, null));

        SubTaskDispatchService.RedispatchResult result =
                subTaskDispatchService.dispatchBlockedSubTaskAuto(88L, true);

        assertThat(result.reason()).isEqualTo("no_candidate");
        verify(agentSelector).pickPreferredWithSnapshot(any(), any());
    }

    @Test
    @DisplayName("死信重派目标非 EXECUTOR（PLANNER）→ BizException（LOG-20260903-011 契约）")
    void shouldRejectNonExecutorWhenRedispatchDeadLetter() {
        SubTask subTask = new SubTask();
        subTask.setId(85L);
        subTask.setTaskId(95L);
        subTask.setStatus(SubTaskStatus.DEAD_LETTER);
        when(subTaskService.getById(85L)).thenReturn(subTask);

        AgentProfileSnapshot planner = AgentProfileSnapshot.builder()
                .id(16L)
                .name("planner-agent")
                .role(AgentRole.PLANNER)
                .build();
        when(agentService.getProfileById(16L)).thenReturn(planner);

        assertThatThrownBy(() -> subTaskDispatchService.redispatchDeadLetter(85L, 16L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只支持执行者");
        verify(subTaskService, never()).changeStatus(anyLong(), any(), anyLong());
    }

    // ══════════════════════════════════════════════════════════════
    //  §6.58 P1：任务级回退策略约束（fallbackPolicy / difficulty）
    //  ══════════════════════════════════════════════════════════════

    private SubTask subTaskWithTaskId(long subTaskId, long taskId) {
        SubTask subTask = new SubTask();
        subTask.setId(subTaskId);
        subTask.setTaskId(taskId);
        return subTask;
    }

    private AgentProfileSnapshot failedExecutor(long id) {
        return AgentProfileSnapshot.builder()
                .id(id)
                .role(AgentRole.EXECUTOR)
                .build();
    }

    private AgentProfileSnapshot llmExecutor(long id) {
        return AgentProfileSnapshot.builder()
                .id(id)
                .role(AgentRole.EXECUTOR)
                .accessType(AgentAccessType.API_KEY_LLM)
                .status(AgentStatus.ACTIVE)
                .onlineStatus(AgentOnlineStatus.ONLINE)
                .score(100)
                .build();
    }

    @Test
    @DisplayName("fallbackPolicy=NONE → 跳过 N11 回退并标记人工介入，不落 LLM")
    void shouldSkipFallbackWhenPolicyNone() {
        SubTask subTask = subTaskWithTaskId(47L, 57L);
        Task task = new Task();
        task.setId(57L);
        task.setAgentPolicy(TaskAgentPolicy.build(null, null, null,
                TaskAgentPolicy.FallbackPolicy.NONE, null));
        when(taskService.getById(57L)).thenReturn(task);
        when(subTaskService.resetToPendingForDispatch(any(), any())).thenReturn(subTask);
        when(agentService.getProfileById(11L)).thenReturn(failedExecutor(11L));

        Long newAgentId = subTaskDispatchService.redispatchForFallback(47L, 11L, "consecutive_failure=5");

        assertThat(newAgentId).isNull();
        verify(taskTimelineService).recordEvent(
                57L, 47L, "sub_task_fallback_skip_policy", AgentRole.SYSTEM, 11L,
                Map.of("reason", "fallback_policy_forbidden",
                        "fallbackPolicy", "NONE",
                        "difficulty", "MEDIUM",
                        "previousAgentId", 11L));
        verify(subTaskService).markManualIntervention(
                eq(47L), eq("fallback_skip_policy"), anyMap());
        verify(agentService, never()).listActiveProfiles();
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("difficulty=HIGH → 跳过 N11 回退并标记人工介入，不落 LLM")
    void shouldSkipFallbackWhenDifficultyHigh() {
        SubTask subTask = subTaskWithTaskId(48L, 58L);
        Task task = new Task();
        task.setId(58L);
        task.setAgentPolicy(TaskAgentPolicy.build(null, null, null,
                null, TaskAgentPolicy.Difficulty.HIGH));
        when(taskService.getById(58L)).thenReturn(task);
        when(subTaskService.resetToPendingForDispatch(any(), any())).thenReturn(subTask);
        when(agentService.getProfileById(11L)).thenReturn(failedExecutor(11L));

        Long newAgentId = subTaskDispatchService.redispatchForFallback(48L, 11L, "consecutive_failure=5");

        assertThat(newAgentId).isNull();
        verify(subTaskService).markManualIntervention(
                eq(48L), eq("fallback_skip_policy"), anyMap());
        verify(agentService, never()).listActiveProfiles();
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("fallbackPolicy=RESTRICTED 且回退目标不在白名单 → 跳过并标记人工介入")
    void shouldSkipFallbackWhenRestrictedTargetOutsideWhitelist() {
        SubTask subTask = subTaskWithTaskId(49L, 59L);
        Task task = new Task();
        task.setId(59L);
        task.setAgentPolicy(TaskAgentPolicy.build(null, List.of(7L), null,
                TaskAgentPolicy.FallbackPolicy.RESTRICTED, null));
        when(taskService.getById(59L)).thenReturn(task);
        when(subTaskService.resetToPendingForDispatch(any(), any())).thenReturn(subTask);
        when(agentService.getProfileById(11L)).thenReturn(failedExecutor(11L));
        // 同角色 API_KEY_LLM 候选分数最高者为 99L，但不在白名单 [7L] 内
        when(agentService.listActiveProfiles()).thenReturn(List.of(llmExecutor(99L)));

        Long newAgentId = subTaskDispatchService.redispatchForFallback(49L, 11L, "reason");

        assertThat(newAgentId).isNull();
        verify(taskTimelineService).recordEvent(
                59L, 49L, "sub_task_fallback_skip_policy", AgentRole.SYSTEM, 99L,
                Map.of("reason", "fallback_policy_restricted_not_in_whitelist",
                        "fallbackAgentId", 99L, "previousAgentId", 11L));
        verify(subTaskService).markManualIntervention(
                eq(49L), eq("fallback_skip_policy_restricted"), anyMap());
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("fallbackPolicy=RESTRICTED 且回退目标在白名单 → 正常回退")
    void shouldFallbackWhenRestrictedTargetInWhitelist() {
        SubTask subTask = subTaskWithTaskId(50L, 60L);
        Task task = new Task();
        task.setId(60L);
        task.setAgentPolicy(TaskAgentPolicy.build(null, List.of(99L), null,
                TaskAgentPolicy.FallbackPolicy.RESTRICTED, null));
        when(taskService.getById(60L)).thenReturn(task);
        when(subTaskService.resetToPendingForDispatch(any(), any())).thenReturn(subTask);
        when(agentService.getProfileById(11L)).thenReturn(failedExecutor(11L));
        when(agentService.listActiveProfiles()).thenReturn(List.of(llmExecutor(99L)));

        Long newAgentId = subTaskDispatchService.redispatchForFallback(50L, 11L, "reason");

        assertThat(newAgentId).isEqualTo(99L);
        verify(subTaskService, never()).markManualIntervention(any(), any(), any());
        verify(taskDispatchPort).assignNext(99L, 50L);
    }

    @Test
    @DisplayName("执行中卡死改派：先 block 标阻塞再走既有重调度链")
    void shouldRedispatchInProgressBlockThenReschedule() {
        SubTask subTask = subTaskWithTaskId(51L, 61L);
        subTask.setStatus(SubTaskStatus.IN_PROGRESS);
        when(subTaskService.getById(51L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(51L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        subTaskDispatchService.redispatchInProgress(51L, 11L);

        // 第一步：人工阻塞（带原因，走 BLOCKED 收件箱通知 + timeline 审计）
        verify(subTaskService).block(51L, "人工判定执行停滞，改派新执行者", null);
        // 第二步：复用 dispatchBlockedSubTask 的既有调度链（timeline + assignNext）
        verify(taskTimelineService).recordEvent(
                61L, 51L, "sub_task_dispatch_prepare", AgentRole.PLANNER, 11L,
                Map.of("trigger", "blocked_reassign", "preferredAgentId", 11L));
        verify(taskDispatchPort).assignNextManual(11L, 51L);
    }

    @Test
    @DisplayName("人工改派走最高权限 assignNextManual（不走技能约束）；回退时结果带 preferred / actual")
    void shouldExposeActualAgentAndDenialReasonWhenPreferredRejected() {
        SubTask subTask = subTaskWithTaskId(55L, 65L);
        subTask.setStatus(SubTaskStatus.IN_PROGRESS);
        subTask.setRequiredSkills(List.of("archify"));
        when(subTaskService.getById(55L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(55L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);
        // 模拟选中执行者不可达（离线/心跳陈旧）后 fallback 给 22：派发后子任务实际落到 22
        doAnswer(inv -> {
            subTask.setAssignedAgentId(22L);
            return null;
        }).when(taskDispatchPort).assignNextManual(11L, 55L);

        SubTaskDispatchService.RedispatchResult result =
                subTaskDispatchService.redispatchInProgress(55L, 11L);

        assertThat(result.applied()).isTrue();
        assertThat(result.preferredAgentId()).isEqualTo(11L);
        assertThat(result.actualAgentId()).isEqualTo(22L);
        // 人工路径跳过约束，不再计算约束拒绝原因（actual 不同只能来自可达性 fallback）
        assertThat(result.denialReason()).isNull();
        verify(taskDispatchPort).assignNextManual(11L, 55L);
        verify(taskDispatchPort, never()).assignNext(eq(11L), eq(55L), any());
    }

    @Test
    @DisplayName("人工换人：非 ASSIGNED/IN_PROGRESS/PAUSED 状态拒绝且不触发调度")
    void shouldRejectRedispatchInProgressWhenNotInProgressOrPaused() {
        SubTask subTask = subTaskWithTaskId(52L, 62L);
        subTask.setStatus(SubTaskStatus.PENDING);
        when(subTaskService.getById(52L)).thenReturn(subTask);

        assertThatThrownBy(() -> subTaskDispatchService.redispatchInProgress(52L, 11L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只有 ASSIGNED / IN_PROGRESS / PAUSED 状态的子任务才能改派");
        verify(subTaskService, never()).resume(anyLong());
        verify(subTaskService, never()).block(anyLong(), any(), any());
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("已指派未开工（ASSIGNED）换人：不触发 resume，直接 block 再走既有重调度链")
    void shouldRedispatchAssignedWithoutResume() {
        // 2026-10-07：首个分配不当导致子任务卡在 ASSIGNED，此前无任何人工改派入口
        SubTask subTask = subTaskWithTaskId(54L, 64L);
        subTask.setStatus(SubTaskStatus.ASSIGNED);
        when(subTaskService.getById(54L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(54L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        subTaskDispatchService.redispatchInProgress(54L, 11L);

        // ASSIGNED 非 PAUSED，不应触发 resume（resume 仅 PAUSED→IN_PROGRESS 语义）
        verify(subTaskService, never()).resume(anyLong());
        verify(subTaskService).block(54L, "人工判定执行停滞，改派新执行者", null);
        verify(taskTimelineService).recordEvent(
                64L, 54L, "sub_task_dispatch_prepare", AgentRole.PLANNER, 11L,
                Map.of("trigger", "blocked_reassign", "preferredAgentId", 11L));
        verify(taskDispatchPort).assignNextManual(11L, 54L);
    }

    @Test
    @DisplayName("暂停后换人：先恢复 IN_PROGRESS 再 block 标阻塞再走既有重调度链")
    void shouldRedispatchPausedResumeThenBlockAndReschedule() {
        SubTask subTask = subTaskWithTaskId(53L, 63L);
        subTask.setStatus(SubTaskStatus.PAUSED);
        when(subTaskService.getById(53L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(53L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        subTaskDispatchService.redispatchInProgress(53L, 11L);

        // 顺序：先恢复执行权（PAUSED 到 IN_PROGRESS），再人工阻塞，最后走重调度链
        InOrder inOrder = inOrder(subTaskService);
        inOrder.verify(subTaskService).resume(53L);
        inOrder.verify(subTaskService).block(53L, "人工判定执行停滞，改派新执行者", null);
        verify(taskDispatchPort).assignNextManual(11L, 53L);
    }

    // ══════════════════════════════════════════════════════════════
    //  804 修复：退避时钟改绑 last_attempt_time + 闸门拦截可观测 + 换人不被自身时钟拦截
    // ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("退避时钟改绑 last_attempt_time：update_time 新鲜但从未累加 → 放行（不再被 update_time 误拦）")
    void shouldNotBlockWhenUpdateTimeFreshButLastAttemptTimeNull() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = subTaskWithTaskId(71L, 81L);
        subTask.setStatus(SubTaskStatus.BLOCKED);
        subTask.setAttemptTotal(3);
        // block()/changeStatus 会刷新 update_time；若闸门仍读 update_time 会被拦截
        subTask.setUpdateTime(OffsetDateTime.now());
        // 退避时钟为空（从未真正 incrementAttemptTotal）→ 不应拦截
        subTask.setLastAttemptTime(null);
        when(subTaskService.getById(71L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(71L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        var result = subTaskDispatchService.dispatchBlockedSubTask(71L, 11L);

        assertThat(result.applied()).isTrue();
        verify(taskDispatchPort).assignNextManual(11L, 71L);
    }

    @Test
    @DisplayName("★人工换人豁免退避（2026-10-25，7443 事故）：last_attempt_time 新鲜但 MANUAL → 放行并派发")
    void shouldNotBlockManualRedispatchByBackoff() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = subTaskWithTaskId(72L, 82L);
        subTask.setStatus(SubTaskStatus.BLOCKED);
        subTask.setAttemptTotal(1);                       // 第 1 档退避 60s
        subTask.setLastAttemptTime(OffsetDateTime.now()); // 刚被自动重派累加 → AUTO 窗口内
        when(subTaskService.getById(72L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(72L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        // 人工入口：不被「自动路径点着的冷却」拦住
        var result = subTaskDispatchService.dispatchBlockedSubTask(72L, 11L);

        assertThat(result.applied()).isTrue();
        verify(subTaskMapper).incrementAttemptTotal(eq(72L), any(OffsetDateTime.class));
        verify(taskDispatchPort).assignNextManual(11L, 72L);
        // 既然放行就不该落 skipped 时间线
        verify(taskTimelineService, never()).recordEvent(
                anyLong(), anyLong(), eq("sub_task_redispatch_skipped"), any(), any(), anyMap());
    }

    @Test
    @DisplayName("★自动重派仍受退避约束（7443 事故回归锁）：同一 last_attempt_time 下 AUTO 被拦且不消耗预算")
    void shouldStillBlockAutoRedispatchByBackoff() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = subTaskWithTaskId(78L, 88L);
        subTask.setStatus(SubTaskStatus.BLOCKED);
        subTask.setAttemptTotal(4);                       // 第 4 档 1800s（7443 实测档位）
        subTask.setLastAttemptTime(OffsetDateTime.now());
        when(subTaskService.getById(78L)).thenReturn(subTask);

        Agent preferred = new Agent();
        preferred.setId(11L);
        when(agentSelector.pickPreferredWithSnapshot(any(), any())).thenReturn(selectionOf(preferred));

        var result = subTaskDispatchService.dispatchBlockedSubTaskAuto(78L, false);

        assertThat(result.applied()).isFalse();
        assertThat(result.reason()).isEqualTo("backoff");
        assertThat(result.nextAllowed()).isNotNull();
        // 退避不消耗预算、不改状态、不派发
        verify(subTaskMapper, never()).incrementAttemptTotal(anyLong(), any());
        verify(subTaskService, never()).resetToPendingForDispatch(anyLong(), any());
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("换人：退避时钟为空时不被自身刷新的 update_time 拦截（804 主因回归锁）")
    void shouldRedispatchInProgressWithoutBeingBlockedBySelfRefreshedClock() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = subTaskWithTaskId(73L, 83L);
        subTask.setStatus(SubTaskStatus.IN_PROGRESS);
        subTask.setAttemptTotal(3);
        subTask.setUpdateTime(OffsetDateTime.now()); // block() 前置判定：这里若仍读 update_time 必然拦截
        subTask.setLastAttemptTime(null);            // 退避时钟为空 → 放行
        when(subTaskService.getById(73L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(73L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        var result = subTaskDispatchService.redispatchInProgress(73L, 11L);

        assertThat(result.applied()).isTrue();
        verify(subTaskService).block(73L, "人工判定执行停滞，改派新执行者", null);
        verify(taskDispatchPort).assignNextManual(11L, 73L);
    }

    @Test
    @DisplayName("★换人豁免退避（2026-10-25）：确在自动退避窗口内 → MANUAL 仍 block + 派发，不返回 backoff")
    void shouldRedispatchInProgressIgnoreBackoffForManualCommand() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = subTaskWithTaskId(74L, 84L);
        subTask.setStatus(SubTaskStatus.IN_PROGRESS);
        subTask.setAttemptTotal(2);                       // 第 2 档 180s
        subTask.setLastAttemptTime(OffsetDateTime.now()); // 自动路径窗口内
        when(subTaskService.getById(74L)).thenReturn(subTask);
        when(subTaskService.resetToPendingForDispatch(74L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        var result = subTaskDispatchService.redispatchInProgress(74L, 11L);

        assertThat(result.applied()).isTrue();
        verify(subTaskService).block(74L, "人工判定执行停滞，改派新执行者", null);
        verify(taskDispatchPort).assignNextManual(11L, 74L);
    }

    @Test
    @DisplayName("★人工入口命中熔断（2026-10-25）：只拒绝 + 落 skip，**不**把子任务转死信（判定函数无副作用）")
    void shouldRejectManualRedispatchWithoutEscalatingToDeadLetter() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = subTaskWithTaskId(75L, 85L);
        subTask.setStatus(SubTaskStatus.BLOCKED);
        subTask.setAttemptTotal(5);
        when(subTaskService.getById(75L)).thenReturn(subTask);

        var result = subTaskDispatchService.dispatchBlockedSubTask(75L, 11L);

        assertThat(result.applied()).isFalse();
        assertThat(result.reason()).isEqualTo("circuit_open");
        // 用户点「换人」不该实际执行「打进死信池」——交人工决定下一步
        verify(subTaskService, never()).changeStatus(anyLong(), any(), any(), anyMap());
        verify(taskTimelineService).recordEvent(
                eq(85L), eq(75L), eq("sub_task_redispatch_skipped"), eq(AgentRole.SYSTEM), isNull(), anyMap());
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("★自动 BLOCKED 重派命中熔断：仍转 DEAD_LETTER（自动路径原语义不变）")
    void shouldEscalateToDeadLetterWhenAutoRedispatchHitsCircuit() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = subTaskWithTaskId(79L, 89L);
        subTask.setStatus(SubTaskStatus.BLOCKED);
        subTask.setAttemptTotal(5);
        when(subTaskService.getById(79L)).thenReturn(subTask);

        Agent preferred = new Agent();
        preferred.setId(11L);
        when(agentSelector.pickPreferredWithSnapshot(any(), any())).thenReturn(selectionOf(preferred));

        var result = subTaskDispatchService.dispatchBlockedSubTaskAuto(79L, false);

        assertThat(result.applied()).isFalse();
        assertThat(result.reason()).isEqualTo("circuit_open");
        verify(subTaskService).changeStatus(eq(79L), eq(SubTaskStatus.DEAD_LETTER), isNull(), anyMap());
    }

    @Test
    @DisplayName("系统入口（超时回收）走熔断 → 仍落 sub_task_redispatch_skipped（reason=circuit_open，一次性）")
    void shouldRecordSkipOnCircuitOpenFromSystemEntry() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = subTaskWithTaskId(76L, 86L);
        subTask.setStatus(SubTaskStatus.ASSIGNED);
        subTask.setAttemptTotal(5);
        when(subTaskService.getById(76L)).thenReturn(subTask);

        subTaskDispatchService.redispatchAssignedTimeout(76L, 11L, AgentRole.EXECUTOR);

        verify(subTaskService).changeStatus(eq(76L), eq(SubTaskStatus.DEAD_LETTER), isNull(), anyMap());
        verify(taskTimelineService).recordEvent(
                eq(86L), eq(76L), eq("sub_task_redispatch_skipped"), eq(AgentRole.SYSTEM), isNull(), anyMap());
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("系统入口（超时回收）退避窗口内 → 不落 skip 事件（周期巡检防刷屏）")
    void shouldNotRecordSkipOnBackoffFromSystemEntry() {
        when(agentDispatchProperties.getMaxReassignAttempts()).thenReturn(5);

        SubTask subTask = subTaskWithTaskId(77L, 87L);
        subTask.setStatus(SubTaskStatus.ASSIGNED);
        subTask.setAttemptTotal(1);
        subTask.setLastAttemptTime(OffsetDateTime.now());
        when(subTaskService.getById(77L)).thenReturn(subTask);

        subTaskDispatchService.redispatchAssignedTimeout(77L, 11L, AgentRole.EXECUTOR);

        // 退避窗口内：系统入口只静默跳过，不落 skip 事件、不派发、不改状态
        verify(taskTimelineService, never()).recordEvent(
                anyLong(), anyLong(), eq("sub_task_redispatch_skipped"), any(), any(), anyMap());
        verify(subTaskService, never()).resetToPendingForDispatch(anyLong(), any());
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    // ══════════ 批次 14 · C4：人工重派必须摘掉「等人工拍板」标记 ══════════
    //
    // 守的是一个**自锁**：`manualIntervention` 的语义是「等人工拍板，自动链一律不碰」，
    // 而 git 侧三条失败（合并 / 验收 / 发布）全走 markManual 置这个标记。人工点「重新调度」
    // 本来就是那个拍板动作 —— 拍了不摘标记，子任务回到 PENDING 但自动链照样全 skip，
    // 于是每次失败都得人肉点一次，而人肉点的这一下又不清标记 ⇒ 永远爬不起来。

    @Test
    @DisplayName("C4：人工重派成功 ⇒ 清除 manualIntervention 并留痕（否则一次 git 失败即永久失去自愈）")
    void shouldClearManualInterventionOnManualReassign() {
        SubTask subTask = blockedSubTask(41L);
        subTask.setTaskId(51L);
        subTask.setContext(new java.util.HashMap<>(Map.of(
                "manualIntervention", Map.of("reason", "git_merge_failed",
                        "message", "合并失败，需人工确认"))));
        when(subTaskService.resetToPendingForDispatch(41L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        subTaskDispatchService.dispatchBlockedSubTask(41L, 11L);

        // ★断言落在「会因该条件而改变的分支」上（判据 32）：清标记这件事只发生在人工路径，
        //   故这里必须验证它真的被调用，而不是只验证派发成功。
        verify(subTaskService).clearManualIntervention(41L);
        verify(taskTimelineService).recordEvent(
                eq(51L), eq(41L), eq("sub_task_manual_intervention_cleared"),
                any(), any(), anyMap());
        // 派发本身不受影响（清标记是附加动作，不是替代动作）
        verify(taskDispatchPort).assignNextManual(11L, 41L);
    }

    @Test
    @DisplayName("C4 反例：自动重派遇到「非自报阻塞」⇒ 不派发，也不得清除人工介入标记")
    void shouldNotClearManualInterventionOnAutoRedispatch() {
        SubTask subTask = blockedSubTask(42L);
        subTask.setTaskId(52L);
        // reason 不是 executor_reported_blocked ⇒ 属「等人工拍板」，自动链不许碰
        subTask.setContext(new java.util.HashMap<>(Map.of(
                "manualIntervention", Map.of("reason", "git_acceptance_failed"))));
        when(subTaskService.getById(42L)).thenReturn(subTask);

        subTaskDispatchService.dispatchBlockedSubTaskAuto(42L, true);

        // 反例必须落在「你要禁的那条路径」上（判据 35）：不是「没清」，而是「压根没进派发」
        verify(subTaskService, never()).clearManualIntervention(anyLong());
        verify(subTaskService, never()).resetToPendingForDispatch(anyLong(), any());
        verify(taskDispatchPort, never()).assignNext(any(), any(), any());
    }

    @Test
    @DisplayName("C4：无标记时人工重派不产生多余的清除调用（幂等，不留噪音事件）")
    void shouldNotClearWhenNoManualInterventionMark() {
        SubTask subTask = blockedSubTask(43L);
        subTask.setTaskId(53L);
        when(subTaskService.resetToPendingForDispatch(43L, Set.of(SubTaskStatus.BLOCKED)))
                .thenReturn(subTask);

        subTaskDispatchService.dispatchBlockedSubTask(43L, 11L);

        verify(subTaskService, never()).clearManualIntervention(anyLong());
        verify(taskDispatchPort).assignNextManual(11L, 43L);
    }
}
