package com.helloai.core.agent.runtime.loop.impl;

import com.helloai.common.config.AgentExecutionProperties;
import com.helloai.core.agent.runtime.cancel.AgentCancelledException;
import com.helloai.core.agent.runtime.loop.AgentLoopInput;
import com.helloai.core.agent.runtime.loop.AgentLoopResult;
import com.helloai.core.agent.tool.ToolExecutionResult;
import com.helloai.core.agent.tool.ToolExecutor;
import com.helloai.core.agent.tool.ToolInvocationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 模型异常分类与取消直通（HRD-5）。
 *
 * <p>回归要点：仅有确认的上下文溢出才允许「压缩 + 重试」；401 / 429 / 普通网络异常不触发压缩；
 * {@code AgentCancelledException} 任何情况下直接透传，不得被溢出恢复吞掉。</p>
 */
@DisplayName("ChatModelToolLoop 异常分类：只有 overflow 才压缩")
class ExceptionClassificationTest {

    @AfterEach
    void cleanupContext() {
        ToolInvocationContext.unbind();
    }

    @Test
    @DisplayName("★ 401/403 类认证异常不触发压缩（直接上抛，压缩器不被调用）")
    void authenticationErrorIsNotTreatedAsOverflow() {
        HostileChatModel model = new HostileChatModel(new RuntimeException("401 Unauthorized: invalid api key"));
        CountingCompactor compactor = new CountingCompactor();

        assertThatThrownBy(() -> loop(compactor).run(input(model)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("401");
        assertThat(compactor.overflowCalls).isZero();
        assertThat(model.calls).isEqualTo(1);
    }

    @Test
    @DisplayName("429 限流不触发压缩")
    void rateLimitIsNotTreatedAsOverflow() {
        HostileChatModel model = new HostileChatModel(new RuntimeException("429 Too Many Requests"));
        CountingCompactor compactor = new CountingCompactor();

        assertThatThrownBy(() -> loop(compactor).run(input(model)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("429");
        assertThat(compactor.overflowCalls).isZero();
    }

    @Test
    @DisplayName("★ 取消异常直接透传，不压缩、不重试")
    void cancellationPropagatesWithoutCompaction() {
        HostileChatModel model = new HostileChatModel(new AgentCancelledException("cancelled by user"));
        CountingCompactor compactor = new CountingCompactor();

        assertThatThrownBy(() -> loop(compactor).run(input(model)))
                .isInstanceOf(AgentCancelledException.class)
                .hasMessageContaining("cancelled");
        assertThat(compactor.overflowCalls).isZero();
        assertThat(model.calls).isEqualTo(1);
    }

    @Test
    @DisplayName("显式上下文溢出（cause 链带 maximum context）仍走压缩重试路径")
    void contextOverflowStillCompactsAndRetries() {
        HostileChatModel model = new HostileChatModel(
                new RuntimeException("provider error", new IllegalStateException("maximum context length exceeded")));
        CountingCompactor compactor = new CountingCompactor();

        AgentLoopResult result = loop(compactor).run(input(model));

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("done");
        assertThat(compactor.overflowCalls).isEqualTo(1);
        assertThat(model.calls).isEqualTo(2);
    }

    @Test
    @DisplayName("普通网络异常不误判为溢出")
    void networkErrorIsNotOverflow() {
        HostileChatModel model = new HostileChatModel(new RuntimeException("Connection reset by peer"));
        CountingCompactor compactor = new CountingCompactor();

        assertThatThrownBy(() -> loop(compactor).run(input(model)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Connection reset");
        assertThat(compactor.overflowCalls).isZero();
    }

    @Test
    @DisplayName("isContextOverflow 措辞表覆盖主要 provider，未知措辞一律 false")
    void overflowSignTable() {
        assertThat(ChatModelToolLoop.isContextOverflow(
                new RuntimeException("This model's maximum context length is 8192 tokens"))).isTrue();
        assertThat(ChatModelToolLoop.isContextOverflow(new RuntimeException("context_length_exceeded"))).isTrue();
        assertThat(ChatModelToolLoop.isContextOverflow(new RuntimeException("prompt is too long: 210000 tokens"))).isTrue();
        assertThat(ChatModelToolLoop.isContextOverflow(new RuntimeException("rate limit exceeded"))).isFalse();
        assertThat(ChatModelToolLoop.isContextOverflow(new RuntimeException("internal server error"))).isFalse();
        assertThat(ChatModelToolLoop.isContextOverflow(null)).isFalse();
    }

    // ────────────── 夹具 ──────────────

    private ChatModelToolLoop loop(CountingCompactor compactor) {
        return new ChatModelToolLoop(compactor);
    }

    private AgentLoopInput input(ChatModel model) {
        return new AgentLoopInput(model, "sys", "user", NOOP_TOOL, List.of(),
                AgentLoopInput.DEFAULT_MAX_ITERATIONS, "run-1-1", 1L, 10L, 1, 3L, null);
    }

    private static final ToolExecutor NOOP_TOOL = (name, args) -> ToolExecutionResult.success(name, "ok");

    private static ChatResponse text(String content) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(content).build())), null);
    }

    /** 首轮抛异常、之后返回文本的模型 stub。 */
    private static final class HostileChatModel implements ChatModel {
        private final RuntimeException firstError;
        private final List<Prompt> prompts = new java.util.ArrayList<>();
        private int calls = 0;

        HostileChatModel(RuntimeException firstError) {
            this.firstError = firstError;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            prompts.add(prompt);
            calls++;
            if (calls == 1) {
                throw firstError;
            }
            return text("done");
        }
    }

    /** 只统计溢出压缩是否被调用的真实压缩器子类：压力检查恒不动作，溢出压缩报告「已改动一次」。 */
    private static final class CountingCompactor extends ContextCompactor {
        private int overflowCalls = 0;

        CountingCompactor() {
            super(props());
        }

        private static AgentExecutionProperties props() {
            AgentExecutionProperties props = new AgentExecutionProperties();
            props.setContextCompactionEnabled(true);
            props.setContextWindowTokens(100000);
            props.setContextCompactionMaxOverflowRetries(2);
            props.setContextCompactionMaxSummariesPerRun(2);
            props.setContextCompactionThresholdRatio(0.8);
            props.setContextCompactionRetainRatio(0.16);
            return props;
        }

        @Override
        public CompactionOutcome compactIfNeeded(List<Message> messages, ChatModel chatModel, ChatOptions options,
                                                 int summarizationBudget) {
            return null;
        }

        @Override
        public CompactionOutcome compactIfNeeded(List<Message> messages, ChatModel chatModel, ChatOptions options,
                                                 int summarizationBudget, int modelWindowTokens,
                                                 int modelMaxOutputTokens) {
            return null;
        }

        @Override
        public CompactionOutcome compactOnOverflow(List<Message> messages, ChatModel chatModel, ChatOptions options,
                                                    int summarizationBudget) {
            overflowCalls++;
            return new CompactionOutcome("overflow", 1, 0, 100, 50, false);
        }

        @Override
        public CompactionOutcome compactOnOverflow(List<Message> messages, ChatModel chatModel, ChatOptions options,
                                                    int summarizationBudget, int modelWindowTokens,
                                                    int modelMaxOutputTokens) {
            overflowCalls++;
            return new CompactionOutcome("overflow", 1, 0, 100, 50, false);
        }

        @Override
        public int requestBudgetTokens(int modelWindowTokens, Integer modelMaxOutputTokens) {
            // 该测试只验证异常分类，不希望初始超预算守卫拦截请求
            return Integer.MAX_VALUE;
        }
    }
}
