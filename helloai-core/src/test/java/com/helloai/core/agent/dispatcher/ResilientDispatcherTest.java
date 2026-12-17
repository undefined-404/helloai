package com.helloai.core.agent.dispatcher;

import com.helloai.common.base.AgentUnavailableException;
import com.helloai.common.base.BizException;
import com.helloai.common.config.AgentDispatchProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentOnlineStatus;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.AgentStatus;
import com.helloai.core.agent.entity.Agent;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.helloai.core.agent.executor.AgentSelector;
import com.helloai.core.agent.observability.CircuitBreakerEventRecorder;
import com.helloai.core.agent.port.SubTaskCommandPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.port.TaskTimelinePort;
import com.helloai.core.agent.port.TaskDispatchPort;
import com.helloai.core.agent.service.AgentService;

/**
 * ResilientDispatcher 单元测试。
 *
 * <p>验证熔断保护 + fast-fail + fallback 降级逻辑。
 * 使用真实 Resilience4j CircuitBreakerRegistry（内存模式）测试行为。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ResilientDispatcher")
class ResilientDispatcherTest {

    @Mock
    private SubTaskQueryPort subTaskQueryPort;

    @Mock
    private SubTaskCommandPort subTaskCommandPort;

    @Mock
    private AgentService agentService;

    @Mock
    private AgentSelector agentSelector;

    @Mock
    private CircuitBreakerEventRecorder eventRecorder;

    @Mock
    private AgentDispatchProperties agentDispatchProperties;

    @Mock
    private TaskTimelinePort taskTimelinePort;

    @Mock
    private com.helloai.core.agent.service.AgentExecutionRecordService agentExecutionRecordService;

    /**
     * 沙箱配置用<b>真实实例</b>而不是 {@code @Mock}：{@code §6.52} 执行密集闸的新判据要读
     * {@code isEnabled()}，mock 的 {@code boolean} 默认 {@code false} 会让「有沙箱能力」那条分支
     * 在本类里<b>永远走不到</b>（判据 39 第二形态：有实现、零调用方，测试全绿也看不出）。故显式给实例，
     * 需要「沙箱关」的场景在具体用例内改这个真实对象的开关。
     */
    private final com.helloai.common.config.OpenSandboxProperties sandboxProperties =
            new com.helloai.common.config.OpenSandboxProperties();

    private CircuitBreakerRegistry circuitBreakerRegistry;
    private ResilientDispatcher resilientDispatcher;

    @BeforeEach
    void setUp() {
        circuitBreakerRegistry = CircuitBreakerRegistry.of(
                CircuitBreakerConfig.ofDefaults());
        // 注册 agentDispatch 配置（生产环境由 application.yml 提供）
        circuitBreakerRegistry.addConfiguration("agentDispatch",
                CircuitBreakerConfig.ofDefaults());
        resilientDispatcher = new ResilientDispatcher(
                circuitBreakerRegistry,
                eventRecorder,
                subTaskQueryPort,
                subTaskCommandPort,
                agentService,
                agentSelector,
                agentDispatchProperties,
                taskTimelinePort,
                agentExecutionRecordService,
                sandboxProperties);
        // assignNext fast-fail 段新增心跳新鲜度检查，默认桩为“新鲜”，
        // 心跳陈旧场景在具体用例中单独覆盖
        lenient().when(agentSelector.isHeartbeatFresh(any())).thenReturn(true);
    }

    private Agent onlineAgent(Long id) {
        Agent a = new Agent();
        a.setId(id);
        a.setName("agent-" + id);
        a.setRole(AgentRole.EXECUTOR);
        a.setAccessType(AgentAccessType.CLI_CLIENT);
        a.setOnlineStatus(AgentOnlineStatus.ONLINE);
        a.setStatus(AgentStatus.ACTIVE);
        return a;
    }

    private Agent apiKeyLlmAgent(Long id, boolean supportsMcp) {
        Agent a = new Agent();
        a.setId(id);
        a.setName("api-agent-" + id);
        a.setRole(AgentRole.EXECUTOR);
        a.setAccessType(AgentAccessType.API_KEY_LLM);
        a.setOnlineStatus(AgentOnlineStatus.OFFLINE);
        a.setStatus(AgentStatus.ACTIVE);
        a.setCapabilities(Map.of("supportsMCP", supportsMcp));
        return a;
    }

    private SubTaskSnapshot executionDenseSubTask(Long id) {
        return SubTaskSnapshot.builder()
                .id(id)
                .taskId(id + 1000L)
                .content("编写 verify-order-expire.ps1 脚本并执行验证")
                .acceptance("脚本运行通过")
                .deliverable("verify-order-expire.ps1")
                .build();
    }

    /** `LOG-20261011-007` 事故原型的「需读原始附件」子任务（源侧「源字段」+ 动作侧「逐项标注」）。 */
    private SubTaskSnapshot attachmentReadSubTask(Long id) {
        return SubTaskSnapshot.builder()
                .id(id)
                .taskId(id + 1000L)
                .content("盘点数据文件字段：对实际数据文件逐项标注存在/缺失/命名不一致")
                .acceptance("全部源字段逐项核对完毕（验收标准 1）")
                .deliverable("字段盘点表")
                .build();
    }

    /**
     * 通过反射调用 private assignNextFallback，验证降级逻辑。
     * <p>注：@{@link io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker}
     * 注解依赖 Spring AOP 代理，单元测试（直接 new）不触发拦截。
     * 注解行为应在集成测试（@SpringBootTest）中验证。</p>
     */
    private void invokeFallback(Long agentId, Long subTaskId, Throwable t) {
        try {
            java.lang.reflect.Method fallback = ResilientDispatcher.class
                    .getDeclaredMethod("assignNextFallback", Long.class, Long.class, Throwable.class);
            fallback.setAccessible(true);
            fallback.invoke(resilientDispatcher, agentId, subTaskId, t);
        } catch (java.lang.reflect.InvocationTargetException e) {
            // 原样抛出 fallback 方法中的异常
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ════════════════════════════════════════════════════════════
    //  Tests
    // ════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("fast-fail: AgentUnavailableException")
    class FastFail {

        @Test
        @DisplayName("SLEEPING Agent → 抛 AgentUnavailableException（不计入熔断）")
        void shouldThrowAgentUnavailableForSleeping() {
            Agent sleeping = onlineAgent(1L);
            sleeping.setOnlineStatus(AgentOnlineStatus.SLEEPING);
            when(agentService.getById(1L)).thenReturn(sleeping);

            assertThatThrownBy(() -> resilientDispatcher.assignNext(1L, 100L))
                    .isInstanceOf(AgentUnavailableException.class)
                    .hasMessageContaining("SLEEPING");

            // SLEEPING 不计入熔断，不应该调用 assignNext
            verify(subTaskCommandPort, never()).assignNext(anyLong(), anyLong());
        }

        @Test
        @DisplayName("OFFLINE Agent → 抛 AgentUnavailableException")
        void shouldThrowAgentUnavailableForOffline() {
            Agent offline = onlineAgent(1L);
            offline.setOnlineStatus(AgentOnlineStatus.OFFLINE);
            when(agentService.getById(1L)).thenReturn(offline);

            assertThatThrownBy(() -> resilientDispatcher.assignNext(1L, 100L))
                    .isInstanceOf(AgentUnavailableException.class)
                    .hasMessageContaining("OFFLINE");
        }

        @Test
        @DisplayName("CLI_CLIENT ONLINE 但心跳陈旧 → 抛 AgentUnavailableException（走 fallback）")
        void shouldThrowAgentUnavailableForStaleHeartbeat() {
            Agent stale = onlineAgent(1L);
            when(agentService.getById(1L)).thenReturn(stale);
            // DB online_status 仍 ONLINE，但心跳新鲜度检查判定已失联
            when(agentSelector.isHeartbeatFresh(stale)).thenReturn(false);

            assertThatThrownBy(() -> resilientDispatcher.assignNext(1L, 100L))
                    .isInstanceOf(AgentUnavailableException.class)
                    .hasMessageContaining("心跳已陈旧");

            verify(subTaskCommandPort, never()).assignNext(anyLong(), anyLong());
        }

        @Test
        @DisplayName("API_KEY_LLM 默认 OFFLINE 也允许调度")
        void shouldAllowOfflineApiKeyLlmAgent() {
            Agent apiAgent = onlineAgent(1L);
            apiAgent.setAccessType(AgentAccessType.API_KEY_LLM);
            apiAgent.setOnlineStatus(AgentOnlineStatus.OFFLINE);
            when(agentService.getById(1L)).thenReturn(apiAgent);

            resilientDispatcher.assignNext(1L, 100L);

            verify(subTaskCommandPort).assignNext(eq(1L), eq(100L));
        }
    }

    @Nested
    @DisplayName("派发前置：作废在飞旧执行")
    class ReleaseInFlight {

        @Test
        @DisplayName("直接委派执行记录服务，并原样返回收口条数")
        void shouldDelegateToExecutionRecordService() {
            when(agentExecutionRecordService.closeInFlight(100L, "改派顶替旧执行")).thenReturn(2);

            int closed = resilientDispatcher.releaseInFlightExecution(100L, "改派顶替旧执行");

            assertThat(closed).isEqualTo(2);
            verify(agentExecutionRecordService).closeInFlight(100L, "改派顶替旧执行");
        }
    }

    @Nested
    @DisplayName("正常分配")
    class NormalDispatch {

        @Test
        @DisplayName("ONLINE Agent → 正常分配")
        void shouldDispatchToOnlineAgent() {
            Agent online = onlineAgent(1L);
            when(agentService.getById(1L)).thenReturn(online);

            resilientDispatcher.assignNext(1L, 100L);

            verify(subTaskCommandPort).assignNext(eq(1L), eq(100L));
        }

        @Test
        @DisplayName("人工指定（assignNextManual）：跳过技能/白名单约束，Agent 没声明技能也直接分配")
        void manualAssignSkipsSkillConstraints() {
            Agent online = onlineAgent(1L);
            online.setSkills(List.of("shell"));
            when(agentService.getById(1L)).thenReturn(online);

            assertThatThrownBy(() -> resilientDispatcher.assignNext(1L, 100L,
                    TaskDispatchPort.DispatchConstraints.of(null, List.of("archify"))))
                    .isInstanceOf(AgentUnavailableException.class);
            verify(subTaskCommandPort, never()).assignNext(anyLong(), anyLong());

            resilientDispatcher.assignNextManual(1L, 100L);

            verify(subTaskCommandPort).assignNext(eq(1L), eq(100L));
        }

        @Test
        @DisplayName("人工指定（assignNextManual）：跳过执行密集能力预检，直接派给所选内部 LLM")
        void manualAssignSkipsCapabilityGates() {
            lenient().when(agentDispatchProperties.isFallbackSkipExecutionDense()).thenReturn(true);
            Agent internalLlm = apiKeyLlmAgent(1L, false);
            when(agentService.getById(1L)).thenReturn(internalLlm);
            lenient().when(subTaskQueryPort.findById(100L)).thenReturn(executionDenseSubTask(100L));
            lenient().when(subTaskQueryPort.isExecutionDense(100L)).thenReturn(true);

            resilientDispatcher.assignNextManual(1L, 100L);

            verify(subTaskCommandPort).assignNext(eq(1L), eq(100L));
            verify(subTaskCommandPort, never()).markManualIntervention(anyLong(), anyString(), anyMap());
            verify(subTaskQueryPort, never()).isExecutionDense(anyLong());
        }

        @Test
        @DisplayName("缺少 agentDispatch 模板配置时回退默认配置")
        void shouldFallbackToDefaultRegistryConfigWhenNamedTemplateMissing() {
            CircuitBreakerRegistry registryWithoutNamedConfig = CircuitBreakerRegistry.of(
                    CircuitBreakerConfig.ofDefaults());
            ResilientDispatcher dispatcherWithoutNamedConfig = new ResilientDispatcher(
                    registryWithoutNamedConfig,
                    eventRecorder,
                    subTaskQueryPort,
                    subTaskCommandPort,
                    agentService,
                    agentSelector,
                    agentDispatchProperties,
                    taskTimelinePort,
                    agentExecutionRecordService,
                    sandboxProperties);
            Agent online = onlineAgent(1L);
            when(agentService.getById(1L)).thenReturn(online);

            dispatcherWithoutNamedConfig.assignNext(1L, 100L);

            verify(subTaskCommandPort).assignNext(eq(1L), eq(100L));
        }
    }

    @Nested
    @DisplayName("熔断降级 fallback")
    class CircuitBreakerFallback {

        @Test
        @DisplayName("Agent 不存在 → fallback 选替代 Agent")
        void shouldFallbackWhenAgentNotFound() {
            // fallback 内会再次调用 getById 获取角色
            when(agentService.getById(1L)).thenReturn(null);

            Agent alternative = onlineAgent(2L);
            when(agentSelector.pickAlternative(eq(1L), eq(null), any()))
                    .thenReturn(alternative);

            invokeFallback(1L, 100L, new BizException("Agent 不存在: 1"));

            verify(subTaskCommandPort).assignNext(eq(2L), eq(100L));
        }

        @Test
        @DisplayName("无替代 Agent → 抛 409 + 可读原因 + 落 sub_task_dispatch_no_alternative 时间线（REF-5.1）")
        void shouldThrowReadable409AndRecordNoAlternativeTimeline() {
            when(agentService.getById(1L)).thenReturn(null);
            when(agentSelector.pickAlternative(eq(1L), eq(null), any()))
                    .thenReturn(null);
            when(subTaskQueryPort.findById(100L)).thenReturn(
                    SubTaskSnapshot.builder().id(100L).taskId(1100L).build());

            assertThatThrownBy(() ->
                    invokeFallback(1L, 100L, new BizException("Agent 不存在: 1")))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("无可用替代 Agent")
                    // 裸 500 → 409：调用方拿到的是「冲突 + 可读原因」，不是「服务器错误」
                    .satisfies(e -> assertThat(((BizException) e).getCode()).isEqualTo(409));

            verify(taskTimelinePort).recordEvent(
                    eq(1100L), eq(100L), eq("sub_task_dispatch_no_alternative"), eq(AgentRole.SYSTEM), isNull(),
                    argThat(p -> Long.valueOf(1L).equals(p.get("excludedAgentId"))
                            && "N/A".equals(p.get("role"))
                            && "no_alternative".equals(p.get("reason"))));
        }

        @Test
        @DisplayName("无替代 Agent + 取不到 subTask 快照 → 仍抛 409（时间线 best-effort 不阻断）")
        void shouldStillThrowReadable409WhenSnapshotMissing() {
            when(agentService.getById(1L)).thenReturn(null);
            when(agentSelector.pickAlternative(eq(1L), eq(null), any()))
                    .thenReturn(null);
            when(subTaskQueryPort.findById(100L)).thenReturn(null);

            assertThatThrownBy(() ->
                    invokeFallback(1L, 100L, new BizException("Agent 不存在: 1")))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode()).isEqualTo(409));

            verify(taskTimelinePort, never()).recordEvent(
                    anyLong(), anyLong(), eq("sub_task_dispatch_no_alternative"), any(), any(), anyMap());
        }

        @Test
        @DisplayName("fallback 落 sub_task_dispatch_fallback 时间线（preferred → actual + reason，804 落点可观测）")
        void shouldRecordDispatchFallbackTimeline() {
            when(agentService.getById(1L)).thenReturn(null);
            Agent alternative = onlineAgent(2L);
            when(agentSelector.pickAlternative(eq(1L), eq(null), any()))
                    .thenReturn(alternative);
            // 时间线需要 subTask 快照取 taskId
            when(subTaskQueryPort.findById(100L)).thenReturn(
                    SubTaskSnapshot.builder().id(100L).taskId(1100L).build());

            invokeFallback(1L, 100L, new BizException("Agent 不存在: 1"));

            verify(subTaskCommandPort).assignNext(eq(2L), eq(100L));
            verify(taskTimelinePort).recordEvent(
                    eq(1100L), eq(100L), eq("sub_task_dispatch_fallback"), eq(AgentRole.SYSTEM), eq(2L),
                    argThat(p -> Long.valueOf(1L).equals(p.get("preferredAgentId"))
                            && Long.valueOf(2L).equals(p.get("actualAgentId"))
                            && "dispatch_error".equals(p.get("reason"))));
        }

        @Test
        @DisplayName("fallback 取不到 subTask 快照 → 仍完成分配（时间线 best-effort 不阻断）")
        void shouldStillAssignWhenSnapshotMissing() {
            when(agentService.getById(1L)).thenReturn(null);
            Agent alternative = onlineAgent(2L);
            when(agentSelector.pickAlternative(eq(1L), eq(null), any()))
                    .thenReturn(alternative);
            when(subTaskQueryPort.findById(100L)).thenReturn(null);

            invokeFallback(1L, 100L, new BizException("Agent 不存在: 1"));

            verify(subTaskCommandPort).assignNext(eq(2L), eq(100L));
            verify(taskTimelinePort, never()).recordEvent(
                    anyLong(), anyLong(), eq("sub_task_dispatch_fallback"), any(), any(), anyMap());
        }
    }

    @Nested
    @DisplayName("执行密集能力预检")
    class ExecutionDensePrecheck {

        @Test
        @DisplayName("执行密集任务 + 无本机能力 Agent → 拒绝分配 + 标记人工介入")
        void shouldRejectExecutionDenseToAgentWithoutLocalCapability() {
            when(agentDispatchProperties.isFallbackSkipExecutionDense()).thenReturn(true);
            Agent noCap = apiKeyLlmAgent(1L, false);
            when(agentService.getById(1L)).thenReturn(noCap);
            when(subTaskQueryPort.findById(100L)).thenReturn(executionDenseSubTask(100L));
            when(subTaskQueryPort.isExecutionDense(100L)).thenReturn(true);

            assertThatThrownBy(() -> resilientDispatcher.assignNext(1L, 100L))
                    .isInstanceOf(AgentUnavailableException.class)
                    .hasMessageContaining("执行密集任务不匹配无本机能力 Agent");

            verify(subTaskCommandPort, never()).assignNext(anyLong(), anyLong());
            verify(subTaskCommandPort).markManualIntervention(
                    eq(100L), eq("dispatch_skip_execution_dense"), anyMap());
            verify(taskTimelinePort).recordEvent(
                    eq(1100L), eq(100L), eq("sub_task_dispatch_skip_no_capability"),
                    eq(AgentRole.SYSTEM), eq(1L), anyMap());
        }

        @Test
        @DisplayName("执行密集 + supportsMCP=false 的内部 LLM + 沙箱启用 → 正常分配（判据订正）")
        void shouldAllowExecutionDenseToInternalLlmWhenSandboxEnabled() {
            when(agentDispatchProperties.isFallbackSkipExecutionDense()).thenReturn(true);
            // supportsMCP=false 是内部 LLM 的**事实**（它挂不了 MCP），但沙箱通道给了它执行手段。
            Agent internalLlm = apiKeyLlmAgent(1L, false);
            when(agentService.getById(1L)).thenReturn(internalLlm);
            when(subTaskQueryPort.findById(100L)).thenReturn(executionDenseSubTask(100L));
            when(subTaskQueryPort.isExecutionDense(100L)).thenReturn(true);

            sandboxProperties.setEnabled(true);
            try {
                resilientDispatcher.assignNext(1L, 100L);
            } finally {
                sandboxProperties.setEnabled(false);
            }

            verify(subTaskCommandPort).assignNext(eq(1L), eq(100L));
            verify(subTaskCommandPort, never()).markManualIntervention(anyLong(), anyString(), anyMap());
        }

        @Test
        @DisplayName("同一 Agent：沙箱关 → 仍拒绝（证明放行来自沙箱判据而非别的条件）")
        void shouldStillRejectSameInternalLlmWhenSandboxDisabled() {
            when(agentDispatchProperties.isFallbackSkipExecutionDense()).thenReturn(true);
            Agent internalLlm = apiKeyLlmAgent(1L, false);
            when(agentService.getById(1L)).thenReturn(internalLlm);
            when(subTaskQueryPort.findById(100L)).thenReturn(executionDenseSubTask(100L));
            when(subTaskQueryPort.isExecutionDense(100L)).thenReturn(true);

            assertThatThrownBy(() -> resilientDispatcher.assignNext(1L, 100L))
                    .isInstanceOf(AgentUnavailableException.class)
                    .hasMessageContaining("执行密集任务不匹配无本机能力 Agent");

            verify(subTaskCommandPort, never()).assignNext(anyLong(), anyLong());
        }

        @Test
        @DisplayName("执行密集任务 + supportsMCP=true 的 API_KEY_LLM → 正常分配")
        void shouldAllowExecutionDenseToAgentWithMCPCapability() {
            when(agentDispatchProperties.isFallbackSkipExecutionDense()).thenReturn(true);
            Agent withCap = apiKeyLlmAgent(1L, true);
            when(agentService.getById(1L)).thenReturn(withCap);
            when(subTaskQueryPort.findById(100L)).thenReturn(executionDenseSubTask(100L));
            when(subTaskQueryPort.isExecutionDense(100L)).thenReturn(true);

            resilientDispatcher.assignNext(1L, 100L);

            verify(subTaskCommandPort).assignNext(eq(1L), eq(100L));
            verify(subTaskCommandPort, never()).markManualIntervention(anyLong(), anyString(), anyMap());
        }

        @Test
        @DisplayName("fallback 替代 Agent 无本机能力 → 放弃分配 + 标记人工介入")
        void shouldSkipAlternativeWithoutLocalCapabilityInFallback() {
            when(agentDispatchProperties.isFallbackSkipExecutionDense()).thenReturn(true);
            when(subTaskQueryPort.findById(100L)).thenReturn(executionDenseSubTask(100L));
            when(subTaskQueryPort.isExecutionDense(100L)).thenReturn(true);
            when(agentService.getById(1L)).thenReturn(null);

            Agent alternative = apiKeyLlmAgent(2L, false);
            when(agentSelector.pickAlternative(eq(1L), eq(null), any()))
                    .thenReturn(alternative);

            invokeFallback(1L, 100L, new BizException("Agent 不存在: 1"));

            verify(subTaskCommandPort, never()).assignNext(anyLong(), anyLong());
            verify(subTaskCommandPort).markManualIntervention(
                    eq(100L), eq("dispatch_skip_execution_dense"), anyMap());
        }

        @Test
        @DisplayName("fallback 替代 Agent 有本机能力 → 正常分配")
        void shouldAssignToCapableAlternativeInFallback() {
            when(agentDispatchProperties.isFallbackSkipExecutionDense()).thenReturn(true);
            when(subTaskQueryPort.findById(100L)).thenReturn(executionDenseSubTask(100L));
            when(subTaskQueryPort.isExecutionDense(100L)).thenReturn(true);
            when(agentService.getById(1L)).thenReturn(null);

            Agent alternative = apiKeyLlmAgent(2L, true);
            when(agentSelector.pickAlternative(eq(1L), eq(null), any()))
                    .thenReturn(alternative);

            invokeFallback(1L, 100L, new BizException("Agent 不存在: 1"));

            verify(subTaskCommandPort).assignNext(eq(2L), eq(100L));
        }
    }

    @Nested
    @DisplayName("A 能力闸·需读原始附件预检（LOG-20261011-007）")
    class AttachmentReadPrecheck {

        private static final String REASON = "attachment_read_no_structured_capability";

        @Test
        @DisplayName("需读原始附件 + 无结构化解析能力 Agent → 拒绝分配 + 标记人工介入 + 事件带 reason")
        void shouldRejectAttachmentReadToAgentWithoutCapability() {
            when(agentDispatchProperties.isAttachmentReadSkipEnabled()).thenReturn(true);
            Agent noCap = apiKeyLlmAgent(1L, false);
            when(agentService.getById(1L)).thenReturn(noCap);
            when(subTaskQueryPort.findById(100L)).thenReturn(attachmentReadSubTask(100L));
            when(subTaskQueryPort.requiresOriginalAttachment(100L)).thenReturn(true);

            assertThatThrownBy(() -> resilientDispatcher.assignNext(1L, 100L))
                    .isInstanceOf(AgentUnavailableException.class)
                    .hasMessageContaining("需读原始附件任务不匹配无结构化解析能力 Agent");

            // 红线②判据①：提交点（assignNext）之前拦下 ⇒ 从未提交
            verify(subTaskCommandPort, never()).assignNext(anyLong(), anyLong());
            // 判据④：复用既有事件码与人工介入标记，仅以 payload.reason 区分
            verify(subTaskCommandPort).markManualIntervention(
                    eq(100L), eq("dispatch_skip_execution_dense"),
                    argThat(p -> REASON.equals(p.get("reason"))));
            verify(taskTimelinePort).recordEvent(
                    eq(1100L), eq(100L), eq("sub_task_dispatch_skip_no_capability"),
                    eq(AgentRole.SYSTEM), eq(1L),
                    argThat(p -> REASON.equals(p.get("reason"))));
        }

        @Test
        @DisplayName("需读原始附件 + supportsMCP=true 的 API_KEY_LLM → 正常分配")
        void shouldAllowAttachmentReadToAgentWithStructuredCapability() {
            when(agentDispatchProperties.isAttachmentReadSkipEnabled()).thenReturn(true);
            Agent withCap = apiKeyLlmAgent(1L, true);
            when(agentService.getById(1L)).thenReturn(withCap);
            when(subTaskQueryPort.findById(100L)).thenReturn(attachmentReadSubTask(100L));
            when(subTaskQueryPort.requiresOriginalAttachment(100L)).thenReturn(true);

            resilientDispatcher.assignNext(1L, 100L);

            verify(subTaskCommandPort).assignNext(eq(1L), eq(100L));
            verify(subTaskCommandPort, never()).markManualIntervention(anyLong(), anyString(), anyMap());
        }

        @Test
        @DisplayName("独立开关关闭 → 需读原始附件任务仍正常分配（可与执行密集闸门分别关停）")
        void shouldAllowWhenAttachmentReadSwitchDisabled() {
            // isAttachmentReadSkipEnabled 默认 false（mock 缺省）
            Agent noCap = apiKeyLlmAgent(1L, false);
            when(agentService.getById(1L)).thenReturn(noCap);

            resilientDispatcher.assignNext(1L, 100L);

            verify(subTaskCommandPort).assignNext(eq(1L), eq(100L));
            verify(subTaskCommandPort, never()).markManualIntervention(anyLong(), anyString(), anyMap());
        }

        @Test
        @DisplayName("信号不命中（非「需读原始附件」任务）→ 不拦，正常分配")
        void shouldAllowWhenSignalNotMatched() {
            when(agentDispatchProperties.isAttachmentReadSkipEnabled()).thenReturn(true);
            Agent noCap = apiKeyLlmAgent(1L, false);
            when(agentService.getById(1L)).thenReturn(noCap);
            when(subTaskQueryPort.findById(100L)).thenReturn(
                    SubTaskSnapshot.builder().id(100L).taskId(1100L).content("撰写接口清单摘要").build());
            when(subTaskQueryPort.requiresOriginalAttachment(100L)).thenReturn(false);

            resilientDispatcher.assignNext(1L, 100L);

            verify(subTaskCommandPort).assignNext(eq(1L), eq(100L));
        }

        @Test
        @DisplayName("fallback 替代 Agent 无结构化解析能力 → 放弃分配 + 标记人工介入")
        void shouldSkipAlternativeWithoutStructuredCapabilityInFallback() {
            when(agentDispatchProperties.isAttachmentReadSkipEnabled()).thenReturn(true);
            when(subTaskQueryPort.findById(100L)).thenReturn(attachmentReadSubTask(100L));
            when(subTaskQueryPort.requiresOriginalAttachment(100L)).thenReturn(true);
            when(agentService.getById(1L)).thenReturn(null);

            Agent alternative = apiKeyLlmAgent(2L, false);
            when(agentSelector.pickAlternative(eq(1L), eq(null), any()))
                    .thenReturn(alternative);

            invokeFallback(1L, 100L, new BizException("Agent 不存在: 1"));

            verify(subTaskCommandPort, never()).assignNext(anyLong(), anyLong());
            verify(subTaskCommandPort).markManualIntervention(
                    eq(100L), eq("dispatch_skip_execution_dense"),
                    argThat(p -> REASON.equals(p.get("reason"))));
        }

        @Test
        @DisplayName("fallback 替代 Agent 有结构化解析能力 → 正常分配")
        void shouldAssignToStructuredCapableAlternativeInFallback() {
            when(agentDispatchProperties.isAttachmentReadSkipEnabled()).thenReturn(true);
            when(subTaskQueryPort.findById(100L)).thenReturn(attachmentReadSubTask(100L));
            when(subTaskQueryPort.requiresOriginalAttachment(100L)).thenReturn(true);
            when(agentService.getById(1L)).thenReturn(null);

            Agent alternative = apiKeyLlmAgent(2L, true);
            when(agentSelector.pickAlternative(eq(1L), eq(null), any()))
                    .thenReturn(alternative);

            invokeFallback(1L, 100L, new BizException("Agent 不存在: 1"));

            verify(subTaskCommandPort).assignNext(eq(2L), eq(100L));
        }
    }
}
