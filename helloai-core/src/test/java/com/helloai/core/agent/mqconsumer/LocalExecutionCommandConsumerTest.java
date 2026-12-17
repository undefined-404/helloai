package com.helloai.core.agent.mqconsumer;

import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.ExecutionStatus;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.command.ExecutionResultHandler;
import com.helloai.core.agent.domain.ExecutionCommand;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.entity.AgentExecutionRecord;
import com.helloai.core.agent.runtime.AgentContext;
import com.helloai.core.agent.runtime.AgentExecutionResult;
import com.helloai.core.agent.runtime.AgentRuntime;
import com.helloai.core.agent.runtime.ExecutionEnvironmentProvider;
import com.helloai.core.agent.runtime.LocalProcessEnvironment;
import com.helloai.core.agent.runtime.git.ExecutorCommitCoordinator;
import com.helloai.core.agent.runtime.sandbox.SandboxExecutionService;
import com.helloai.core.agent.service.AgentExecutionRecordService;
import com.helloai.core.agent.service.AgentMcpServerService;
import com.helloai.core.agent.service.AgentRuntimeContextAssembler;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.port.SubTaskCommandPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.port.TaskTimelinePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.same;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link LocalExecutionCommandConsumer} 单测（G-002 单轨分层编排）。
 *
 * <p>覆盖编排：startIfNeeded 状态推进 → record CAS → 消费 timeline → 上下文装配 →
 * 真身 execute + afterTurn 会话推进 → record CAS 终态 → ExecutionResultHandler 回写；
 * 以及三处契约化失败路径（状态推进失败 / 真身 FAILED / 真身抛异常）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("LocalExecutionCommandConsumer")
class LocalExecutionCommandConsumerTest {

    @Mock
    private AgentExecutionRecordService agentExecutionRecordService;

    @Mock
    private TaskTimelinePort taskTimelinePort;

    @Mock
    private SubTaskQueryPort subTaskQueryPort;

    @Mock
    private AgentService agentService;

    /** 启用工具解析（agent_mcp_server），消费侧 agent 域直读注入 ctx.tools。 */
    @Mock
    private AgentMcpServerService agentMcpServerService;

    /** 执行环境解析（agent.accessType），消费侧 agent 域解析注入 ctx.environment。 */
    @Mock
    private ExecutionEnvironmentProvider executionEnvironmentProvider;

    /** G-002 单轨：状态推进（幂等前置）。 */
    @Mock
    private SubTaskCommandPort subTaskCommandPort;

    /** G-002 单轨：Runtime 真身上下文装配（prompt / chatModel / 会话）。 */
    @Mock
    private AgentRuntimeContextAssembler contextAssembler;

    /** G-002 单轨：结果回写（成功 submit → REVIEW / 失败 block）。 */
    @Mock
    private ExecutionResultHandler executionResultHandler;

    @Mock
    private AgentRuntime agentRuntime;

    /** 沙箱执行通道（turn 末工作区释放，`ADR-005`）。 */
    @Mock
    private SandboxExecutionService sandboxExecutionService;

    /** 工作区交付物回读（`SL-9` 起策略独立；本类只决定「要不要换正文」）。 */
    @Mock
    private DeliverableReader deliverableReader;

    /** `GT-4` 代码代提交（判定在协调器；本类只按结论留痕）。 */
    @Mock
    private ExecutorCommitCoordinator commitCoordinator;

    @InjectMocks
    private LocalExecutionCommandConsumer localExecutionCommandConsumer;

    /**
     * 默认桩：非 git 任务。
     *
     * <p>多数用例关心的是编排顺序，不关心代提交；不给桩时 {@code commitIfDeclared} 返回 null，
     * 调用点会在 {@code outcome.noteworthy()} 上 NPE——那个 NPE 会被本类自己的 catch 吞掉并记
     * error 日志，用例仍然「绿」，但失败形态与真实缺陷混在一起了。</p>
     */
    @BeforeEach
    void stubCommitCoordinatorAsNonGitTask() {
        AgentExecutionRecord current = new AgentExecutionRecord();
        current.setId(44L);
        current.setStatus(ExecutionStatus.RUNNING);
        lenient().when(agentExecutionRecordService.getById(44L)).thenReturn(current);
        lenient().when(commitCoordinator.commitIfDeclared(any(), any(), any(), any(), any(), any()))
                .thenReturn(new ExecutorCommitCoordinator.Outcome(
                        ExecutorCommitCoordinator.Status.NOT_APPLICABLE, null, null, "非 git 任务"));
    }

    @Nested
    @DisplayName("Runtime 真身分层编排（G-002 单轨唯一执行入口）")
    class RuntimeExecutionPath {

        @Test
        @DisplayName("should run startIfNeeded + assemble + runtime.execute + afterTurn + handleSuccess")
        void shouldExecuteViaRuntimeAndMarkSuccess() {
            setAgentRuntime();
            SubTaskSnapshot subTask = subTask();
            Agent agent = agent();
            agent.setAccessType(AgentAccessType.API_KEY_LLM);
            AgentContext ctx = assembledContext();

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);
            when(agentService.getById(11L)).thenReturn(agent);
            when(agentExecutionRecordService.markRunning(44L)).thenReturn(true);
            // 工具 / 环境由消费侧 agent 域解析注入装配器。
            // L3 P1-1（2026-10-06）：消费侧改调「按接入类型过滤」的 getEnabledToolsForAccess，
            // 本用例 accessType=API_KEY_LLM ⇒ 内部 LLM 执行者，注入清单应为过滤后的可注入集。
            when(agentMcpServerService.getEnabledToolsForAccess(11L, AgentAccessType.API_KEY_LLM))
                    .thenReturn(List.of("submitResult"));
            when(executionEnvironmentProvider.resolve(AgentAccessType.API_KEY_LLM))
                    .thenReturn(new LocalProcessEnvironment());
            // G-002：装配器产出完整上下文，真身 execute 接收同一对象
            when(contextAssembler.assemble(any(), any(), any(), any(), any())).thenReturn(ctx);
            when(agentRuntime.execute(any(AgentContext.class)))
                    .thenReturn(AgentExecutionResult.builder()
                            .status(ExecutionStatus.SUCCESS)
                            .output("out")
                            .finishReason("STOP")
                            .build());

            localExecutionCommandConsumer.consume(baseCommand());

            // 编排：状态推进 → 装配 → 真身执行 → 会话推进
            verify(subTaskCommandPort).startIfNeeded(22L, SubTaskStatus.ASSIGNED);
            verify(contextAssembler).assemble(any(), same(subTask), same(agent), any(), any());
            verify(agentRuntime).execute(same(ctx));
            verify(contextAssembler).afterTurn(same(subTask), same(agent), eq(1), any());
            // record CAS 由消费侧代理执行（先占记录）
            verify(agentExecutionRecordService).markRunning(44L);
            // HIGH-2（2026-10-15）：记录终态化 + 结果回写已合并为**一次原子调用**；
            // 消费侧不再直调 markSuccess / handleSuccess（两者之间的崩溃窗口会静默丢结果）。
            verify(agentExecutionRecordService, never()).markSuccess(any(), any());
            verify(agentExecutionRecordService, never()).markFailed(any(), any(), any());
            verify(executionResultHandler).applyResultAtomically(eq(44L), eq(22L), eq(11L), argThat(r ->
                    r.isSuccess()
                            && "out".equals(r.getOutput())
                            && "STOP".equals(r.getFinishReason())
                            && "RuntimeTurnExecutor".equals(r.getExecutorName())));
            // timeline 观察点（route=agent_runtime 标记契约路径）
            verify(taskTimelinePort).recordEvent(
                    eq(33L), eq(22L), eq("sub_task_execution_command_consume"),
                    eq(AgentRole.EXECUTOR), eq(11L),
                    argThat((Map<String, Object> m) -> "agent_runtime".equals(m.get("route"))));
            verify(taskTimelinePort).recordEvent(
                    33L, 22L, "sub_task_execute_start", AgentRole.EXECUTOR, 11L,
                    Map.of("executor", "agent_runtime"));
        }

        @Test
        @DisplayName("should discard stale runtime result before side effects when record no longer RUNNING")
        void shouldDiscardStaleResultWhenRecordNotRunning() {
            setAgentRuntime();
            SubTaskSnapshot subTask = subTask();
            Agent agent = agent();
            AgentContext ctx = assembledContext();
            AgentExecutionRecord stale = new AgentExecutionRecord();
            stale.setId(44L);
            stale.setStatus(ExecutionStatus.TIMEOUT);

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);
            when(agentService.getById(11L)).thenReturn(agent);
            when(agentExecutionRecordService.markRunning(44L)).thenReturn(true);
            when(agentExecutionRecordService.getById(44L)).thenReturn(stale);
            when(agentMcpServerService.getEnabledToolsForAccess(11L, AgentAccessType.API_KEY_LLM))
                    .thenReturn(List.of("submitResult"));
            when(executionEnvironmentProvider.resolve(AgentAccessType.API_KEY_LLM))
                    .thenReturn(new LocalProcessEnvironment());
            when(contextAssembler.assemble(any(), any(), any(), any(), any())).thenReturn(ctx);
            when(agentRuntime.execute(any(AgentContext.class)))
                    .thenReturn(AgentExecutionResult.builder()
                            .status(ExecutionStatus.SUCCESS)
                            .output("late result")
                            .build());

            localExecutionCommandConsumer.consume(baseCommand());

            verify(contextAssembler, never()).afterTurn(any(), any(), anyInt(), any());
            verify(commitCoordinator, never()).commitIfDeclared(any(), any(), any(), any(), any(), any());
            verify(executionResultHandler, never()).applyResultAtomically(any(), any(), any(), any());
            verify(taskTimelinePort).recordEvent(eq(33L), eq(22L),
                    eq("sub_task_execute_result_discarded"), eq(AgentRole.EXECUTOR), eq(11L),
                    argThat((Map<String, Object> m) -> "record_not_running".equals(m.get("reason"))));
        }

        @Test
        @DisplayName("should markFailed + handleFailure when runtime returns FAILED")
        void shouldMarkFailedWhenRuntimeReturnsFailed() {
            setAgentRuntime();
            SubTaskSnapshot subTask = subTask();
            Agent agent = agent();

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);
            when(agentService.getById(11L)).thenReturn(agent);
            when(agentExecutionRecordService.markRunning(44L)).thenReturn(true);
            when(contextAssembler.assemble(any(), any(), any(), any(), any()))
                    .thenReturn(assembledContext());
            when(agentRuntime.execute(any(AgentContext.class)))
                    .thenReturn(AgentExecutionResult.builder()
                            .status(ExecutionStatus.FAILED)
                            .output("run failed")
                            .finishReason("ERROR")
                            .build());

            localExecutionCommandConsumer.consume(baseCommand());

            verify(agentExecutionRecordService).markRunning(44L);
            // HIGH-2（2026-10-15）：记录终态化 + 结果回写已合并为**一次原子调用** ——
            // 消费侧不再分别直调 markFailed / handleFailure（两者之间的崩溃窗口会留下
            // 「记录已终态但子任务未应用」的僵尸态）。故此处改为断言原子入口被调用一次。
            verify(agentExecutionRecordService, never()).markFailed(any(), any(), any());
            verify(agentExecutionRecordService, never()).markSuccess(any(), any());
            verify(executionResultHandler).applyResultAtomically(eq(44L), eq(22L), eq(11L), argThat(r ->
                    !r.isSuccess() && "run failed".equals(r.getErrorMessage())));
            verify(executionResultHandler, never()).handleSuccess(any(), any(), any());
        }

        @Test
        @DisplayName("should markFailed + handleFailure when runtime execute throws (防御违约实现)")
        void shouldMarkFailedWhenRuntimeThrows() {
            setAgentRuntime();
            SubTaskSnapshot subTask = subTask();
            Agent agent = agent();

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);
            when(agentService.getById(11L)).thenReturn(agent);
            when(agentExecutionRecordService.markRunning(44L)).thenReturn(true);
            when(agentExecutionRecordService.markFailed(44L, "boom")).thenReturn(true);
            when(contextAssembler.assemble(any(), any(), any(), any(), any()))
                    .thenReturn(assembledContext());
            when(agentRuntime.execute(any(AgentContext.class)))
                    .thenThrow(new IllegalStateException("boom"));

            localExecutionCommandConsumer.consume(baseCommand());

            verify(agentExecutionRecordService).markRunning(44L);
            verify(agentExecutionRecordService).markFailed(44L, "boom");
            verify(agentExecutionRecordService, never()).markSuccess(any(), any());
            // 真身抛异常路径带 recordId 回写（804 归属校验版四参重载）
            verify(executionResultHandler).handleFailure(eq(22L), eq(11L), eq(44L), any());
        }

        @Test
        @DisplayName("should markFailed + handleFailure when startIfNeeded throws (状态推进失败契约化)")
        void shouldMarkFailedWhenStartIfNeededThrows() {
            setAgentRuntime();
            // 不允许执行：startIfNeeded 抛 BizException
            SubTaskSnapshot subTask = subTaskBuilder().status(SubTaskStatus.REVIEW).build();
            Agent agent = agent();

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);
            when(agentService.getById(11L)).thenReturn(agent);
            // 2026-10-05 顺序契约：record CAS 先于 startIfNeeded，故此处须允许 CAS 通过
            when(agentExecutionRecordService.markRunning(44L)).thenReturn(true);
            when(agentExecutionRecordService.markFailed(44L, "sub task not allowed")).thenReturn(true);
            doThrow(new IllegalStateException("sub task not allowed"))
                    .when(subTaskCommandPort).startIfNeeded(22L, SubTaskStatus.REVIEW);

            localExecutionCommandConsumer.consume(baseCommand());

            // 状态推进失败：不进入执行阶段，回写失败（带 recordId 归属校验）+ record CAS 终态
            verify(agentExecutionRecordService).markRunning(44L);
            verify(agentExecutionRecordService).markFailed(44L, "sub task not allowed");
            verify(agentRuntime, never()).execute(any(AgentContext.class));
            verify(executionResultHandler).handleFailure(eq(22L), eq(11L), eq(44L), any());
        }

        @Test
        @DisplayName("804: record CAS 被拒（双消费输家）→ 软跳过，不推进状态、不回写失败、不 block")
        void shouldSoftSkipWhenRecordCasRejected() {
            setAgentRuntime();
            when(subTaskQueryPort.findById(22L)).thenReturn(subTask());
            when(agentService.getById(11L)).thenReturn(agent());
            // 他路（MQ 主路径 / DB Poller）已把记录推进，本消费 CAS 被拒
            when(agentExecutionRecordService.markRunning(44L)).thenReturn(false);

            localExecutionCommandConsumer.consume(baseCommand());

            verify(agentExecutionRecordService).markRunning(44L);
            // 输家：不推进子任务状态、不起真身、不回写失败、不产生终态（避免假 BLOCKED）
            verify(subTaskCommandPort, never()).startIfNeeded(any(), any());
            verify(agentRuntime, never()).execute(any(AgentContext.class));
            verify(executionResultHandler, never()).handleFailure(any(), any(), any());
            // 4 参重载已分叉为「recordId(Long)」与「thinking(String)」两支，显式限定以消歧义
            verify(executionResultHandler, never()).handleFailure(anyLong(), anyLong(), anyLong(), any());
            verify(executionResultHandler, never()).handleFailure(anyLong(), anyLong(), anyString(), any());
            verify(agentExecutionRecordService, never()).markFailed(any(), any(), any());
            verify(agentExecutionRecordService, never()).markSuccess(any(), any());
        }
    }

    @Nested
    @DisplayName("跳过路径")
    class SkipPath {

        @Test
        @DisplayName("should skip execution when markRunning returns false")
        void shouldSkipExecutionWhenMarkRunningReturnsFalse() {
            setAgentRuntime();
            SubTaskSnapshot subTask = subTaskBuilder().status(SubTaskStatus.IN_PROGRESS).build();
            Agent agent = agent();

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);
            when(agentService.getById(11L)).thenReturn(agent);
            when(agentExecutionRecordService.markRunning(44L)).thenReturn(false);

            localExecutionCommandConsumer.consume(baseCommand());

            // IN_PROGRESS 幂等跳过状态推进；markRunning CAS 失败即放弃，不进入执行
            verify(agentExecutionRecordService).markRunning(44L);
            verify(agentRuntime, never()).execute(any(AgentContext.class));
            verify(agentExecutionRecordService, never()).markSuccess(any(), any());
            verify(agentExecutionRecordService, never()).markFailed(any(), any());
        }

        @Test
        @DisplayName("should skip when no AgentRuntime implementation registered (防御装配异常)")
        void shouldSkipWhenNoAgentRuntime() {
            SubTaskSnapshot subTask = subTask();
            Agent agent = agent();

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);
            when(agentService.getById(11L)).thenReturn(agent);
            // agentRuntimes = null（构造器注入失败场景）与空列表同语义：防御跳过

            localExecutionCommandConsumer.consume(baseCommand());

            verify(agentRuntime, never()).execute(any(AgentContext.class));
            verify(agentExecutionRecordService, never()).markRunning(any());
            verify(agentExecutionRecordService, never()).markSuccess(any(), any());
            verify(agentExecutionRecordService, never()).markFailed(any(), any());
        }

        @Test
        @DisplayName("should skip when subTask does not exist")
        void shouldSkipWhenSubTaskNotExist() {
            when(subTaskQueryPort.findById(22L)).thenReturn(null);

            localExecutionCommandConsumer.consume(baseCommand());

            verify(agentExecutionRecordService, never()).markRunning(any());
            verify(agentRuntime, never()).execute(any(AgentContext.class));
        }

        @Test
        @DisplayName("should skip when agentId does not match assignedAgent")
        void shouldSkipWhenAgentIdMismatch() {
            // 与 command.agentId=11L 不一致
            SubTaskSnapshot subTask = subTaskBuilder().assignedAgentId(99L).build();

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);

            localExecutionCommandConsumer.consume(baseCommand());

            verify(agentExecutionRecordService, never()).markRunning(any());
            verify(agentRuntime, never()).execute(any(AgentContext.class));
        }

        @Test
        @DisplayName("should skip when agent does not exist")
        void shouldSkipWhenAgentNotExist() {
            SubTaskSnapshot subTask = subTask();

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);
            when(agentService.getById(11L)).thenReturn(null);

            localExecutionCommandConsumer.consume(baseCommand());

            verify(agentExecutionRecordService, never()).markRunning(any());
            verify(agentRuntime, never()).execute(any(AgentContext.class));
        }
    }

    @Nested
    @DisplayName("沙箱正文回传（turn 末，`LOG-20261025-010`）")
    class WorkspaceDraftRecovery {

        /** 实测形态：MiniMax 的 604 字节写作过程叙述 + 围栏。 */
        private static final String NARRATIVE = "Only saved 1 char. Let me make real deletions.\n\n"
                + "VERIFICATION:\n- 核实说明：正文不含实质内容\nSTATUS: BLOCKED\nNEXT_STEPS: 继续删减";

        /** 工作区里真正写好的正文。 */
        private static final String WORKSPACE_BODY = """
                # OA 接入 AI 的第一件事：先 RAG，再 MCP

                OA 系统里散落着审批意见、公文、会议纪要，模型看不到这些上下文，接 MCP 只能拿到空壳工具。
                所以顺序是先建 RAG 索引、再做 MCP 工具调用：先让模型读得懂，再让模型动得了。

                1. 建索引：把审批流与公文库抽成 chunks，按部门与密级打标签。
                2. 接检索：在对话入口前挂检索节点，命中即注入上下文。
                3. 上工具：MCP 只暴露写操作与流程跳转，读走 RAG，边界清晰。
                结论：这个顺序由风险控制决定——先解决"读错"，再解决"写错"。
                """;

        private void stubHappyPath(AgentExecutionResult runtimeResult) {
            setAgentRuntime();
            when(subTaskQueryPort.findById(22L)).thenReturn(subTask());
            when(agentService.getById(11L)).thenReturn(agent());
            when(agentExecutionRecordService.markRunning(44L)).thenReturn(true);
            when(contextAssembler.assemble(any(), any(), any(), any(), any())).thenReturn(assembledContext());
            when(agentRuntime.execute(any(AgentContext.class))).thenReturn(runtimeResult);
        }

        @Test
        @DisplayName("对话正文非交付物 + 工作区有真正文 ⇒ 用工作区正文提交（并拼回原围栏）")
        void shouldSubmitWorkspaceDraftWhenConversationBodyIsNotDeliverable() {
            stubHappyPath(AgentExecutionResult.builder()
                    .status(ExecutionStatus.SUCCESS).output(NARRATIVE).finishReason("STOP").build());
            when(deliverableReader.readLatestMarkdown(22L)).thenReturn(WORKSPACE_BODY);

            localExecutionCommandConsumer.consume(baseCommand());

            verify(executionResultHandler).applyResultAtomically(eq(44L), eq(22L), eq(11L), argThat(r ->
                    r.isSuccess()
                            && r.getOutput().startsWith("# OA 接入 AI 的第一件事")
                            // 原对话里的自审围栏要接在末尾，否则评审侧看不到证据声明
                            && r.getOutput().contains("STATUS: BLOCKED")
                            && !r.getOutput().startsWith("Only saved 1 char")));
        }

        @Test
        @DisplayName("对话正文已是交付物 ⇒ 一个字都不动，不触发回读")
        void shouldKeepConversationalBodyWhenDeliverable() {
            String goodBody = "# 说明\n\n" + "正文".repeat(900);
            stubHappyPath(AgentExecutionResult.builder()
                    .status(ExecutionStatus.SUCCESS).output(goodBody).finishReason("STOP").build());

            localExecutionCommandConsumer.consume(baseCommand());

            verify(deliverableReader, never()).readLatestMarkdown(any());
            verify(executionResultHandler).applyResultAtomically(eq(44L), eq(22L), eq(11L),
                    argThat(r -> goodBody.equals(r.getOutput())));
        }

        @Test
        @DisplayName("工作区正文不比对话正文显著更长（短交付类验收）⇒ 不替换")
        void shouldNotReplaceWhenWorkspaceDraftIsNotSubstantiallyLarger() {
            // 350 字合格短答 vs 400 字沙箱草稿：判据「2 倍」拦下，避免合格短答被草稿顶掉
            String shortAnswer = "先说结论：先 RAG 后 MCP。".repeat(30);
            stubHappyPath(AgentExecutionResult.builder()
                    .status(ExecutionStatus.SUCCESS).output(shortAnswer).finishReason("STOP").build());
            when(deliverableReader.readLatestMarkdown(22L))
                    .thenReturn("# 草稿\n\n" + "草稿内容".repeat(90));

            localExecutionCommandConsumer.consume(baseCommand());

            verify(executionResultHandler).applyResultAtomically(eq(44L), eq(22L), eq(11L),
                    argThat(r -> shortAnswer.equals(r.getOutput())));
        }

        @Test
        @DisplayName("回读抛异常 / 工作区无文件 ⇒ 原样提交，不影响执行结果")
        void shouldFallBackSilentlyWhenReadFails() {
            stubHappyPath(AgentExecutionResult.builder()
                    .status(ExecutionStatus.SUCCESS).output(NARRATIVE).finishReason("STOP").build());
            when(deliverableReader.readLatestMarkdown(22L))
                    .thenThrow(new IllegalStateException("sandbox gone"));

            localExecutionCommandConsumer.consume(baseCommand());

            verify(executionResultHandler).applyResultAtomically(eq(44L), eq(22L), eq(11L),
                    argThat(r -> NARRATIVE.equals(r.getOutput())));
        }

        @Test
        @DisplayName("执行失败（非 SUCCESS）⇒ 不做回传")
        void shouldNotRecoverForFailedExecution() {
            stubHappyPath(AgentExecutionResult.builder()
                    .status(ExecutionStatus.FAILED).output("boom").finishReason("ERROR").build());

            localExecutionCommandConsumer.consume(baseCommand());

            verify(deliverableReader, never()).readLatestMarkdown(any());
        }

        // ------------------------------------------------------------ GT-4 代提交调用点

        @Test
        @DisplayName("★ 执行成功后调代提交，并把结论写进时间线（reviewer 侧可见）")
        void shouldInvokeCommitCoordinatorAndRecordEvent() {
            setAgentRuntime();
            SubTaskSnapshot subTask = subTask();
            Agent agent = agent();
            agent.setAccessType(AgentAccessType.API_KEY_LLM);
            AgentContext ctx = assembledContext();

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);
            when(agentService.getById(11L)).thenReturn(agent);
            when(agentExecutionRecordService.markRunning(44L)).thenReturn(true);
            when(agentMcpServerService.getEnabledToolsForAccess(11L, AgentAccessType.API_KEY_LLM))
                    .thenReturn(List.of("submitResult"));
            when(executionEnvironmentProvider.resolve(AgentAccessType.API_KEY_LLM))
                    .thenReturn(new LocalProcessEnvironment());
            when(contextAssembler.assemble(any(), any(), any(), any(), any())).thenReturn(ctx);
            when(agentRuntime.execute(any(AgentContext.class)))
                    .thenReturn(AgentExecutionResult.builder()
                            .status(ExecutionStatus.SUCCESS).output("out").finishReason("STOP").build());
            when(commitCoordinator.commitIfDeclared(eq(33L), eq(22L), eq(11L), any(), any(), eq("out")))
                    .thenReturn(new ExecutorCommitCoordinator.Outcome(
                            ExecutorCommitCoordinator.Status.COMMITTED,
                            "helloai/t33-s22-a1", "abcdef1", "已提交"));

            localExecutionCommandConsumer.consume(baseCommand());

            // 调用点必须带齐三件定位信息：任务（找仓库）/ 子任务（校分支名）/ 执行者（写 trailer）
            verify(commitCoordinator).commitIfDeclared(eq(33L), eq(22L), eq(11L), any(), any(), eq("out"));
            verify(taskTimelinePort).recordEvent(eq(33L), eq(22L),
                    eq(TimelineEventCode.SUB_TASK_CODE_COMMITTED.code()), eq(AgentRole.EXECUTOR), eq(11L),
                    argThat(payload -> payload != null
                            && "COMMITTED".equals(payload.get("outcome"))
                            && "helloai/t33-s22-a1".equals(payload.get("branch"))
                            && "abcdef1".equals(payload.get("sha"))));
        }

        @Test
        @DisplayName("★ 代提交失败不阻断结果回写（FAILED 只留痕，执行仍算成功）")
        void commitFailureShouldNotBlockResultWriteBack() {
            setAgentRuntime();
            SubTaskSnapshot subTask = subTask();
            Agent agent = agent();
            agent.setAccessType(AgentAccessType.API_KEY_LLM);
            AgentContext ctx = assembledContext();

            when(subTaskQueryPort.findById(22L)).thenReturn(subTask);
            when(agentService.getById(11L)).thenReturn(agent);
            when(agentExecutionRecordService.markRunning(44L)).thenReturn(true);
            when(agentMcpServerService.getEnabledToolsForAccess(11L, AgentAccessType.API_KEY_LLM))
                    .thenReturn(List.of("submitResult"));
            when(executionEnvironmentProvider.resolve(AgentAccessType.API_KEY_LLM))
                    .thenReturn(new LocalProcessEnvironment());
            when(contextAssembler.assemble(any(), any(), any(), any(), any())).thenReturn(ctx);
            when(agentRuntime.execute(any(AgentContext.class)))
                    .thenReturn(AgentExecutionResult.builder()
                            .status(ExecutionStatus.SUCCESS).output("out").finishReason("STOP").build());
            when(commitCoordinator.commitIfDeclared(any(), any(), any(), any(), any(), any()))
                    .thenReturn(new ExecutorCommitCoordinator.Outcome(
                            ExecutorCommitCoordinator.Status.FAILED, null, null,
                            "代提交失败: 分支不存在"));

            localExecutionCommandConsumer.consume(baseCommand());

            // 结果照常落地（一次提交失败不能把产出弄丢）
            verify(executionResultHandler).applyResultAtomically(eq(44L), eq(22L), eq(11L), any());
            // 但失败必须留痕，不能伪装成「这次没改动」
            verify(taskTimelinePort).recordEvent(eq(33L), eq(22L),
                    eq(TimelineEventCode.SUB_TASK_CODE_COMMITTED.code()), eq(AgentRole.EXECUTOR), eq(11L),
                    argThat(payload -> payload != null
                            && "FAILED".equals(payload.get("outcome"))
                            && String.valueOf(payload.get("reason")).contains("分支不存在")));
        }
    }

    private void setAgentRuntime() {
        ReflectionTestUtils.setField(localExecutionCommandConsumer, "agentRuntimes", List.of(agentRuntime));
    }

    /** 装配器产出的最小完整上下文（run_id / turn 与 B2 埋点同源：run-{taskId}-1 / turn=1）。 */
    private static AgentContext assembledContext() {
        return AgentContext.builder()
                .runId("run-33-1")
                .taskId(33L)
                .subTaskId(22L)
                .turn(1)
                .step(0)
                .agentId(11L)
                .skills(List.of("eng-code-review", "eng-doc-standard"))
                .tools(List.of("pullTasks", "submitResult"))
                .environment(new LocalProcessEnvironment())
                .accessType(AgentAccessType.API_KEY_LLM)
                .build();
    }

    /** 子任务快照基准（W11 端口化后消费侧只读 SubTaskSnapshot，不再是 task 实体）。 */
    private static SubTaskSnapshot.SubTaskSnapshotBuilder subTaskBuilder() {
        return SubTaskSnapshot.builder()
                .id(22L)
                .taskId(33L)
                .assignedAgentId(11L)
                .status(SubTaskStatus.ASSIGNED);
    }

    private static SubTaskSnapshot subTask() {
        return subTaskBuilder().build();
    }

    private static Agent agent() {
        Agent agent = new Agent();
        agent.setId(11L);
        agent.setName("test-agent");
        return agent;
    }

    /**
     * requiredSkills 由命令装箱（等价于 task.requiredSkills 装箱后的值，
     * 消费侧不再反向查询 task；生产代码由 4 处 createAssignedCommand 调用方装箱）。
     */
    private static ExecutionCommand baseCommand() {
        return ExecutionCommand.builder()
                .recordId(44L)
                .eventId("evt-1")
                .subTaskId(22L)
                .agentId(11L)
                .trigger("assigned")
                .accessType(AgentAccessType.API_KEY_LLM)
                .requiredSkills(List.of("eng-code-review", "eng-doc-standard"))
                .build();
    }
}
