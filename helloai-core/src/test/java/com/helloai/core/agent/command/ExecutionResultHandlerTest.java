package com.helloai.core.agent.command;

import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.port.SubTaskCommandPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.port.TaskRunningSpecPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.observability.ExternalAgentFailureTracker;
import com.helloai.core.agent.output.ExecutionOutputParser;
import com.helloai.core.agent.output.ParsedOutput;
import com.helloai.core.agent.session.service.AgentSessionService;
import com.helloai.core.agent.port.TaskTimelinePort;

/**
 * {@code ExecutionResultHandler} 单测。
 *
 * <p><b>2026-10-01 W10 改造</b>：被测类不再直接依赖 {@code task} 域（{@code SubTaskService} /
 * {@code TaskRunningSpecService} / {@code SubTask} 实体），改为依赖 {@code agent.port} 三个端口
 * （{@link SubTaskQueryPort} / {@link SubTaskCommandPort} / {@link TaskRunningSpecPort}）。
 * 断言<b>逐条保留</b>，仅把「mock 服务 + 捕获实体」换成「mock 端口 + 捕获 context Map」——
 * 回写内容（{@code lastExecution} 载荷）与状态推进调用（{@code submit} / {@code block}）口径不变。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ExecutionResultHandler")
class ExecutionResultHandlerTest {

    @Mock
    private SubTaskQueryPort subTaskQueryPort;

    @Mock
    private SubTaskCommandPort subTaskCommandPort;

    @Mock
    private TaskTimelinePort taskTimelinePort;

    @Mock
    private ExternalAgentFailureTracker failureTracker;

    @Mock
    private AgentService agentService;

    @Mock
    private org.springframework.context.ApplicationEventPublisher applicationEventPublisher;

    @Mock
    private com.helloai.core.agent.service.ConversationService conversationService;

    @Mock
    private com.helloai.core.agent.service.ExecutionArtifactService executionArtifactService;

    // §6.93 后 ExecutionResultHandler 构造器新增字段；@InjectMocks 缺 mock 会注入 null 导致 NPE
    @Mock
    private TaskRunningSpecPort taskRunningSpecPort;

    @Mock
    private ExecutionOutputParser executionOutputParser;

    // 执行会话服务（终态 COMPLETED/FAILED；@InjectMocks 缺 mock 会注入 null 导致 NPE）
    @Mock
    private AgentSessionService agentSessionService;

    // 804 归属校验：失败回写前读执行记录状态（@InjectMocks 缺 mock 会注入 null 导致 NPE）
    @Mock
    private com.helloai.core.agent.service.AgentExecutionRecordService agentExecutionRecordService;

    // HIGH-3（2026-10-15）：AGENT_COMPLETED 埋点；失败须 fail-fast（原 try-catch 吞掉）
    @Mock
    private com.helloai.core.agent.event.AgentEventRecorder agentEventRecorder;

    // MA-4（2026-11-19）：交付物登记闸判据组件；仅 EXTERNAL 成功路径调用（@InjectMocks 缺 mock 注入 null）
    @Mock
    private DeliveryEvidenceEvaluator deliveryEvidenceEvaluator;

    // MA-8（2026-11-20）：产物落库前的敏感内容扫描；成功后无条件调用（@InjectMocks 缺 mock 注入 null）。
    // 本类不断言扫描结果（扫描判据由 SensitiveContentScannerTest / SensitiveScanRecorderTest 覆盖）。
    @Mock
    private com.helloai.core.agent.observability.SensitiveScanRecorder sensitiveScanRecorder;

    @InjectMocks
    private ExecutionResultHandler executionResultHandler;

    @BeforeEach
    void setUp() {
        // 方案3 产出物化解析：默认空输出（走原文分支），避免 mock 返回 null 触发 NPE
        lenient().when(executionOutputParser.parse(any(), any())).thenReturn(ParsedOutput.empty());
    }

    private static SubTaskSnapshot snapshot(Long id, Long taskId, SubTaskStatus status) {
        return SubTaskSnapshot.builder()
                .id(id)
                .taskId(taskId)
                .status(status)
                .title("sub-task-" + id)
                .build();
    }

    @Test
    @DisplayName("成功结果回写 context、推进 REVIEW 并记录时间线")
    void shouldHandleSuccess() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));

        AgentResult result = AgentResult.success("done", "stop", "ApiKeyAgentExecutor", 12);

        executionResultHandler.handleSuccess(22L, 11L, result);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(subTaskCommandPort).updateContext(eq(22L), ctxCaptor.capture());
        Map<String, Object> context = ctxCaptor.getValue();
        assertThat(context).containsKey("lastExecution");
        @SuppressWarnings("unchecked")
        Map<String, Object> lastExecution = (Map<String, Object>) context.get("lastExecution");
        assertThat(lastExecution)
                .containsEntry("agentId", 11L)
                .containsEntry("success", true)
                .containsEntry("executor", "ApiKeyAgentExecutor")
                .containsEntry("finishReason", "stop")
                .containsEntry("tokens", 12)
                .containsEntry("output", "done");

        verify(subTaskCommandPort).submit(22L);
        // 执行会话终态 COMPLETED（turn=1+rework+attempt=1）
        verify(agentSessionService).complete(22L, 11L, 1);
        verify(taskTimelinePort).recordEvent(
                eq(33L), eq(22L), eq("sub_task_execute_submit"), eq(AgentRole.EXECUTOR), eq(11L),
                argThat((Map<String, Object> payload) ->
                        Boolean.TRUE.equals(payload.get("success"))
                                && "ApiKeyAgentExecutor".equals(payload.get("executor"))
                                && payload.containsKey("tokens")
                                && "INTERNAL".equals(payload.get("source"))));
    }

    @Test
    @DisplayName("失败结果回写 context、推进 BLOCKED 并记录失败时间线")
    void shouldHandleFailure() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));

        executionResultHandler.handleFailure(22L, 11L, new RuntimeException("boom"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(subTaskCommandPort).updateContext(eq(22L), ctxCaptor.capture());
        Map<String, Object> context = ctxCaptor.getValue();
        assertThat(context).containsKey("lastExecution");
        @SuppressWarnings("unchecked")
        Map<String, Object> lastExecution = (Map<String, Object>) context.get("lastExecution");
        assertThat(lastExecution)
                .containsEntry("agentId", 11L)
                .containsEntry("success", false)
                .containsEntry("error", "boom");

        // W10：block(subTaskId, null, null) 逐字等价于 SubTaskService#block(Long)
        verify(subTaskCommandPort).block(22L, "boom", 11L);
        // 执行会话终态 FAILED（error 摘要；turn=1）
        verify(agentSessionService).fail(22L, 11L, 1, "boom");
        verify(taskTimelinePort).recordEvent(
                eq(33L), eq(22L), eq("sub_task_execute_failed"), eq(AgentRole.EXECUTOR), eq(11L),
                argThat((Map<String, Object> payload) ->
                        Boolean.FALSE.equals(payload.get("success"))
                                && "boom".equals(payload.get("error"))
                                && "INTERNAL".equals(payload.get("source"))));
    }

    @Test
    @DisplayName("B 方案配套：失败回写携带 thinking ⇒ 仍落 sub_task_execute_thinking 对话消息，且失败语义不变（block）")
    void shouldPersistThinkingOnFailure() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));

        executionResultHandler.handleFailure(22L, 11L, "模型的思维链",
                new RuntimeException("agent_runtime_empty_output: 模型返回空正文"));

        // 思维链落同一通道（toolName=sub_task_execute_thinking）
        verify(conversationService).addMessage(eq(22L), eq(11L), eq("assistant"), eq("agent"),
                eq("模型的思维链"), eq("sub_task_execute_thinking"));
        // 失败原因照常落 sub_task_execute_failed
        verify(conversationService).addMessage(eq(22L), eq(11L), eq("assistant"), eq("agent"),
                any(), eq("sub_task_execute_failed"));
        // B 不改变失败语义：仍 block、不 submit；blocked 原因用兜底文本（不再空串）
        verify(subTaskCommandPort).block(eq(22L),
                org.mockito.ArgumentMatchers.contains("agent_runtime_empty_output"), eq(11L));
        verify(subTaskCommandPort, never()).submit(any());
    }

    @Test
    @DisplayName("P2-2: 补偿任务将 subTask 推进到 BLOCKED 后，handleSuccess 不应复活到 REVIEW")
    void shouldNotReviveSubTaskWhenStatusIsBlocked() {
        // 已被补偿任务推进
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.BLOCKED));

        AgentResult result = AgentResult.success("done", "stop", "ApiKeyAgentExecutor", 12);

        executionResultHandler.handleSuccess(22L, 11L, result);

        // 不应推进到 REVIEW
        verify(subTaskCommandPort, never()).submit(22L);
        // 不应覆写 context
        verify(subTaskCommandPort, never()).updateContext(any(), any());
        // 应记录 "结果被丢弃" 事件
        verify(taskTimelinePort).recordEvent(
                eq(33L),
                eq(22L),
                eq("sub_task_execute_result_discarded"),
                eq(AgentRole.EXECUTOR),
                eq(11L),
                anyMap());
    }

    @Test
    @DisplayName("P2-3: handleFailure 对非 IN_PROGRESS 状态的子任务不应调用 block，并丢弃结果记录 timeline")
    void shouldNotBlockWhenStatusIsNotInProgress() {
        // 已经是 BLOCKED
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.BLOCKED));

        executionResultHandler.handleFailure(22L, 11L, new RuntimeException("boom"));

        // 不应再次 block
        verify(subTaskCommandPort, never()).block(any(), any(), any());
        // 不应修改 context
        verify(subTaskCommandPort, never()).updateContext(any(), any());
        // 走 "结果被丢弃" 时间线（后由 handleReport() 统一接管非 IN_PROGRESS 拒绝）
        verify(taskTimelinePort).recordEvent(
                eq(33L), eq(22L), eq("sub_task_execute_result_discarded"), eq(AgentRole.EXECUTOR), eq(11L),
                argThat((Map<String, Object> payload) ->
                        "subtask_status_not_in_progress".equals(payload.get("reason"))
                                && "BLOCKED".equals(payload.get("currentStatus"))
                                && Boolean.FALSE.equals(payload.get("success"))
                                && "INTERNAL".equals(payload.get("source"))));
    }

    @Test
    @DisplayName("804: 失败回写带 recordId 且记录非 RUNNING（双消费输家）→ 不 block，落 skipped 时间线")
    void shouldNotBlockWhenRecordNotOwned() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));
        // 记录已被他路接管/终结（SUCCESS）→ 本轮非持有者，不得据此阻塞赢家
        com.helloai.core.agent.entity.AgentExecutionRecord record =
                new com.helloai.core.agent.entity.AgentExecutionRecord();
        record.setId(44L);
        record.setStatus(com.helloai.common.constant.ExecutionStatus.SUCCESS);
        when(agentExecutionRecordService.getById(44L)).thenReturn(record);

        executionResultHandler.handleFailure(22L, 11L, 44L, new RuntimeException("并发修改，请重试"));

        verify(subTaskCommandPort, never()).block(any(), any(), any());
        verify(taskTimelinePort).recordEvent(
                eq(33L), eq(22L), eq("sub_task_report_blocked_skipped"), eq(AgentRole.EXECUTOR), eq(11L),
                argThat((Map<String, Object> payload) ->
                        "record_not_running_owned_by_other".equals(payload.get("reason"))
                                && Long.valueOf(44L).equals(payload.get("recordId"))));
    }

    @Test
    @DisplayName("804: 失败回写带 recordId 且记录仍 RUNNING（本消费持有）→ 正常 block")
    void shouldBlockWhenRecordStillRunning() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));
        com.helloai.core.agent.entity.AgentExecutionRecord record =
                new com.helloai.core.agent.entity.AgentExecutionRecord();
        record.setId(44L);
        record.setStatus(com.helloai.common.constant.ExecutionStatus.RUNNING);
        when(agentExecutionRecordService.getById(44L)).thenReturn(record);

        executionResultHandler.handleFailure(22L, 11L, 44L, new RuntimeException("boom"));

        verify(subTaskCommandPort).block(22L, "boom", 11L);
    }

    // ================================================================
    // HIGH-2（2026-10-15）：结果原子化落地
    // ================================================================

    @Test
    @DisplayName("HIGH-2: 成功结果 → 同一次调用内【记录终态化 + 结果回写】双到位")
    void applyResultAtomicallyShouldFinalizeRecordAndApplySuccess() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));
        when(agentExecutionRecordService.markSuccess(eq(44L), any())).thenReturn(true);

        AgentResult result = AgentResult.success("done", "stop", "RuntimeTurnExecutor", 12);
        executionResultHandler.applyResultAtomically(44L, 22L, 11L, result);

        // 记录终态化（原第 5 步）
        verify(agentExecutionRecordService).markSuccess(eq(44L), any());
        // 结果回写（原第 6 步）——与上面同一事务，不再有两个提交点之间的窗口
        verify(subTaskCommandPort).submit(22L);
    }

    @Test
    @DisplayName("HIGH-2: 失败结果 → markFailed + block，且不误触 submit")
    void applyResultAtomicallyShouldFinalizeRecordAndBlockOnFailure() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));
        when(agentExecutionRecordService.markFailed(eq(44L), any(), any())).thenReturn(true);

        AgentResult result = AgentResult.failure("boom", "error", "RuntimeTurnExecutor");
        executionResultHandler.applyResultAtomically(44L, 22L, 11L, result);

        verify(agentExecutionRecordService).markFailed(eq(44L), any(), any());
        verify(subTaskCommandPort).block(eq(22L), any(), any());
        verify(subTaskCommandPort, never()).submit(any());
    }

    @Test
    @DisplayName("HIGH-2: recordId 为 null ⇒ 跳过记录终态化，仅做结果回写（原语义保持）")
    void applyResultAtomicallyWithoutRecordIdSkipsRecord() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));

        executionResultHandler.applyResultAtomically(null, 22L, 11L,
                AgentResult.success("done", "stop", "RuntimeTurnExecutor", 1));

        verify(agentExecutionRecordService, never()).markSuccess(any(), any());
        verify(agentExecutionRecordService, never()).markFailed(any(), any(), any());
        verify(subTaskCommandPort).submit(22L);
    }

    @Test
    @DisplayName("HIGH-2: 记录已被超时补偿抢先终态化（mark 返回 false）⇒ 结果 fail-close，不提交")
    void applyResultAtomicallyRejectsWhenRecordAlreadyCompensated() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));
        // 记录已被 ExecutionCompensationTask 终态化 ⇒ CAS 拒绝
        when(agentExecutionRecordService.markSuccess(eq(44L), any())).thenReturn(false);

        executionResultHandler.applyResultAtomically(44L, 22L, 11L,
                AgentResult.success("done", "stop", "RuntimeTurnExecutor", 7));

        // 旧 attempt 的迟到结果不得被新 attempt 的状态放行。
        verify(subTaskCommandPort, never()).submit(22L);
        verify(taskTimelinePort).recordEvent(eq(33L), eq(22L),
                eq(TimelineEventCode.SUB_TASK_EXECUTE_RESULT_DISCARDED.code()),
                eq(AgentRole.EXECUTOR), eq(11L),
                argThat(payload -> "record_not_running".equals(payload.get("reason"))));
    }

    @Test
    @DisplayName("记录仍 RUNNING 但子任务已离开 IN_PROGRESS ⇒ 不写 SUCCESS，标记记录失败且不回写")
    void applyResultAtomicallyRejectsWhenSubTaskNoLongerInProgress() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.REVIEW));
        when(agentExecutionRecordService.markFailed(eq(44L), anyString())).thenReturn(true);

        executionResultHandler.applyResultAtomically(44L, 22L, 11L,
                AgentResult.success("done", "stop", "RuntimeTurnExecutor", 7));

        verify(agentExecutionRecordService, never()).markSuccess(any(), any());
        verify(agentExecutionRecordService).markFailed(eq(44L),
                eq("result discarded: subtask_status_not_in_progress"));
        verify(subTaskCommandPort, never()).submit(22L);
        verify(taskTimelinePort).recordEvent(eq(33L), eq(22L),
                eq(TimelineEventCode.SUB_TASK_EXECUTE_RESULT_DISCARDED.code()),
                eq(AgentRole.EXECUTOR), eq(11L),
                argThat(payload -> "subtask_status_not_in_progress".equals(payload.get("reason"))));
    }

    @Test
    @DisplayName("失败结果到达但记录 CAS 已被终态化 ⇒ 不 block 新 attempt")
    void applyResultAtomicallyRejectsFailureWhenRecordAlreadyCompensated() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));
        when(agentExecutionRecordService.markFailed(eq(44L), any(), any())).thenReturn(false);

        executionResultHandler.applyResultAtomically(44L, 22L, 11L,
                AgentResult.failure("late boom", "error", "RuntimeTurnExecutor"));

        verify(subTaskCommandPort, never()).block(any(), any(), any());
        verify(subTaskCommandPort, never()).submit(any());
    }

    @Test
    @DisplayName("HIGH-2: result 为 null ⇒ 空操作，不触发任何下游（防御式）")
    void applyResultAtomicallyWithNullResultIsNoOp() {
        executionResultHandler.applyResultAtomically(44L, 22L, 11L, null);

        verify(agentExecutionRecordService, never()).markSuccess(any(), any());
        verify(subTaskQueryPort, never()).findById(any());
    }

    // ================================================================
    // G4（2026-10-15）：内部执行幂等键接 recordId
    // ================================================================

    @Test
    @DisplayName("G4: 结果应用写入 record:<recordId> 幂等键（激活原先对内部执行恒 null 的死码分支）")
    void applyResultAtomicallyCarriesRecordIdempotencyKey() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));
        when(agentExecutionRecordService.markSuccess(eq(44L), any())).thenReturn(true);

        executionResultHandler.applyResultAtomically(44L, 22L, 11L,
                AgentResult.success("done", "stop", "RuntimeTurnExecutor", 3));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(subTaskCommandPort).updateContext(eq(22L), ctxCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> lastExecution =
                (Map<String, Object>) ctxCaptor.getValue().get("lastExecution");
        assertThat(lastExecution).containsEntry("idempotencyKey", "record:44");
    }

    @Test
    @DisplayName("G4: recordId 为 null ⇒ 幂等键仍为 null（保持原语义，不造伪键）")
    void applyResultAtomicallyWithoutRecordHasNullKey() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));

        executionResultHandler.applyResultAtomically(null, 22L, 11L,
                AgentResult.success("done", "stop", "RuntimeTurnExecutor", 3));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(subTaskCommandPort).updateContext(eq(22L), ctxCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> lastExecution =
                (Map<String, Object>) ctxCaptor.getValue().get("lastExecution");
        assertThat(lastExecution).containsEntry("idempotencyKey", null);
    }

    @Test
    @DisplayName("G4 ★反证: 同 record 的第二次上报被判 idempotent_duplicate（重复不再二次 apply）")
    void duplicateReportWithSameKeyIsIdempotent() {
        // 第一次：lastExecution 尚无记录 ⇒ 正常 apply
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));
        ExecutionResultHandler.ExecutionResultApplyResult first = executionResultHandler.handleReport(
                reportOf(22L, 44L, "record:44"));
        assertThat(first.isIdempotent()).isFalse();
        assertThat(first.isApplied()).isTrue();

        // 第二次：子任务已带同一 idempotencyKey（模拟第一次已回写 context）⇒ 命中幂等分支
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshotWithLastKey(22L, 33L, SubTaskStatus.IN_PROGRESS, "record:44"));
        ExecutionResultHandler.ExecutionResultApplyResult second = executionResultHandler.handleReport(
                reportOf(22L, 44L, "record:44"));
        assertThat(second.isIdempotent()).isTrue();
        assertThat(second.getStatus()).isEqualTo("idempotent_duplicate");
        // 关键：两次上报合计只 submit 一次 ⇒ 第二次没有二次 apply（幂等生效）
        // （第一次合法提交 1 次；若幂等分支未生效，这里会是 2 次）
        verify(subTaskCommandPort, org.mockito.Mockito.times(1)).submit(22L);
    }

    @Test
    @DisplayName("外部失败回执无 error 文本 ⇒ 用 finishReason 兜底写对话流与 context（不再 unknown_error）")
    void externalFailureWithoutErrorUsesFinishReason() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));
        com.helloai.core.agent.command.ExecutionResultReport report =
                new com.helloai.core.agent.command.ExecutionResultReport();
        report.setSubTaskId(22L);
        report.setAgentId(11L);
        report.setSource("EXTERNAL");
        report.setSuccess(false);
        report.setFinishReason("blocked");

        executionResultHandler.handleReport(report);

        verify(conversationService).addMessage(eq(22L), eq(11L), eq("assistant"), eq("agent"),
                eq("未提交执行结果（blocked）"), eq("sub_task_execute_failed"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(subTaskCommandPort).updateContext(eq(22L), ctxCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> lastExecution =
                (Map<String, Object>) ctxCaptor.getValue().get("lastExecution");
        assertThat(lastExecution).containsEntry("error", "未提交执行结果（blocked）");
        // 同一条兜底文本进时间线事件：blocked 原因与 execute_failed.error 不再写空值
        verify(subTaskCommandPort).block(22L, "未提交执行结果（blocked）", 11L);
        verify(taskTimelinePort).recordEvent(
                eq(33L), eq(22L), eq("sub_task_execute_failed"), eq(AgentRole.EXECUTOR), eq(11L),
                argThat((Map<String, Object> payload) ->
                        "未提交执行结果（blocked）".equals(payload.get("error"))));
    }

    private static com.helloai.core.agent.command.ExecutionResultReport reportOf(
            Long subTaskId, Long agentId, String idempotencyKey) {
        com.helloai.core.agent.command.ExecutionResultReport report =
                new com.helloai.core.agent.command.ExecutionResultReport();
        report.setSubTaskId(subTaskId);
        report.setAgentId(agentId);
        report.setSource("INTERNAL");
        report.setIdempotencyKey(idempotencyKey);
        report.setSuccess(true);
        report.setOutput("done");
        return report;
    }

    private static SubTaskSnapshot snapshotWithLastKey(Long id, Long taskId, SubTaskStatus status, String key) {
        return SubTaskSnapshot.builder()
                .id(id)
                .taskId(taskId)
                .status(status)
                .title("sub-task-" + id)
                .context(Map.of("lastExecution", Map.of("idempotencyKey", key)))
                .build();
    }

    // ================================================================
    // HIGH-3（2026-10-15）：事件写失败必须 fail-fast（不再假装「不阻断」）
    // ================================================================

    @Test
    @DisplayName("HIGH-3: 事件记录失败 ⇒ 直接抛出（原实现 try-catch 吞掉，导致注定回滚的事务继续空转）")
    void eventRecordFailurePropagates() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));
        // record 与本事务合并（REQUIRED）：失败会把事务标记 rollback-only ⇒ 必须让异常现场暴露
        org.mockito.Mockito.doThrow(new RuntimeException("agent_event insert failed"))
                .when(agentEventRecorder).record(any(), any(), any(), anyInt(), anyInt(), any(), any(), anyMap());

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        executionResultHandler.handleSuccess(22L, 11L,
                                AgentResult.success("done", "stop", "RuntimeTurnExecutor", 1)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("agent_event insert failed");
    }

    // ================================================================
    // A-2（ADR-009 §8.6）：parts 单写点装配 + 写侧 64k 截断（保头保尾）
    // ================================================================

    @Test
    @DisplayName("A-2：parts 存在 → 同点写 parts 与 output 投影，output 不再取 report.output")
    void shouldWritePartsAndProjectedOutputAtSinglePoint() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));

        ExecutionPart textPart = new ExecutionPart();
        textPart.setType(ExecutionPart.TYPE_TEXT);
        textPart.setText("正文");
        ExecutionPart dataPart = new ExecutionPart();
        dataPart.setType(ExecutionPart.TYPE_DATA);
        dataPart.setData("{\"k\":1}");

        ExecutionResultReport report = reportOf(22L, 11L, "rid-parts");
        report.setSource("EXTERNAL");
        report.setExecutorName("cli_client");
        report.setOutput("这段自由文本不应成为 output（已给 parts）");
        report.setParts(List.of(textPart, dataPart));

        executionResultHandler.handleReport(report);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(subTaskCommandPort).updateContext(eq(22L), ctxCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> lastExecution = (Map<String, Object>) ctxCaptor.getValue().get("lastExecution");

        assertThat(lastExecution).containsKey("parts");
        assertThat((List<?>) lastExecution.get("parts")).hasSize(2);
        assertThat(lastExecution).containsEntry("output", "正文\n\n```json\n{\"k\":1}\n```");
    }

    @Test
    @DisplayName("A-2：走 parts 且 output 为空 → EXECUTION_RECORD 回填读投影而非空原文")
    void shouldBackfillExecutionRecordFromProjectionWhenPartsOnly() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));

        ExecutionPart textPart = new ExecutionPart();
        textPart.setType(ExecutionPart.TYPE_TEXT);
        textPart.setText("正文\n\nEXECUTION_RECORD:\n{\"files\":[\"a.md\"]}");

        ExecutionResultReport report = reportOf(22L, 11L, "rid-parts-record");
        report.setOutput(null);
        report.setParts(List.of(textPart));

        executionResultHandler.handleReport(report);

        // 若这里仍读 report.getOutput()，parts-only 提交的 EXECUTION_RECORD 会静默丢失
        verify(taskRunningSpecPort).parseAndAppendExecutionRecord(
                eq(33L), eq(22L), anyString(), eq(11L),
                eq("正文\n\nEXECUTION_RECORD:\n{\"files\":[\"a.md\"]}"));
    }

    @Test
    @DisplayName("A-2：无 parts → 不写 parts 键（旧协议零变化）")
    void shouldNotWritePartsKeyWhenAbsent() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));

        executionResultHandler.handleReport(reportOf(22L, 11L, "rid-legacy-out"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(subTaskCommandPort).updateContext(eq(22L), ctxCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> lastExecution = (Map<String, Object>) ctxCaptor.getValue().get("lastExecution");

        assertThat(lastExecution).doesNotContainKey("parts");
        assertThat(lastExecution).containsEntry("output", "done");
    }

    @Test
    @DisplayName("A-2：output 超 64k → 写侧截断仍保留 EXECUTION_RECORD 尾部（只保头会切掉它）")
    void shouldKeepExecutionRecordTailWhenOutputTooLong() {
        when(subTaskQueryPort.findById(22L))
                .thenReturn(snapshot(22L, 33L, SubTaskStatus.IN_PROGRESS));

        String bigOutput = "正文段落行\n".repeat(20000) + "EXECUTION_RECORD:\n{\"files\":[\"a.md\"]}";
        assertThat(bigOutput.length())
                .isGreaterThan(com.helloai.core.shared.util.AttachmentContentPolicy.OUTPUT_SUMMARY_LIMIT);

        ExecutionResultReport report = reportOf(22L, 11L, "rid-big");
        report.setOutput(bigOutput);

        executionResultHandler.handleReport(report);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> ctxCaptor = ArgumentCaptor.forClass(Map.class);
        verify(subTaskCommandPort).updateContext(eq(22L), ctxCaptor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> lastExecution = (Map<String, Object>) ctxCaptor.getValue().get("lastExecution");
        String written = (String) lastExecution.get("output");

        assertThat(written.length())
                .isLessThanOrEqualTo(com.helloai.core.shared.util.AttachmentContentPolicy.OUTPUT_SUMMARY_LIMIT);
        assertThat(written).contains("EXECUTION_RECORD:");
        assertThat(written).contains("中间省略");
    }
}
