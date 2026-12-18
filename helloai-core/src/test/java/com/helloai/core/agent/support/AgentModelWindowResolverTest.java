package com.helloai.core.agent.support;

import com.helloai.common.config.AgentExecutionProperties;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.system.port.LlmProviderModelLimits;
import com.helloai.core.system.service.LlmProviderModelQueryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * HRD-7：按 (provider, model) 路由解析上下文窗口 / 输出预留。
 */
@DisplayName("HRD-7: AgentModelWindowResolver")
class AgentModelWindowResolverTest {

    private final LlmProviderModelQueryService query = mock(LlmProviderModelQueryService.class);
    private final AgentExecutionProperties props = new AgentExecutionProperties();

    private AgentModelWindowResolver resolver() {
        return new AgentModelWindowResolver(query, props);
    }

    private Agent agent(String modelType) {
        Agent a = new Agent();
        a.setId(1L);
        a.setModelType(modelType);
        return a;
    }

    @Test
    @DisplayName("按 agent.modelType=provider:model 查询 llm_provider_model 的窗口与输出预留")
    void resolvesByModelType() {
        when(query.findTokenLimitsByModelType("deepseek:deepseek-flash"))
                .thenReturn(new LlmProviderModelLimits(1048576, 393216));

        LlmProviderModelLimits limits = resolver().resolve(agent("deepseek:deepseek-flash"));

        assertEquals(1048576, limits.contextWindowTokens());
        assertEquals(393216, limits.maxOutputTokens());
    }

    @Test
    @DisplayName("modelType 缺 model 时取 provider 默认模型")
    void fallsBackToProviderDefaultModel() {
        when(query.findDefaultModelNameByProviderCode("deepseek")).thenReturn("deepseek-flash");
        when(query.findTokenLimitsByModelType("deepseek:deepseek-flash"))
                .thenReturn(new LlmProviderModelLimits(128000, 8192));

        LlmProviderModelLimits limits = resolver().resolve(agent("deepseek"));

        assertEquals(128000, limits.contextWindowTokens());
        assertEquals(8192, limits.maxOutputTokens());
    }

    @Test
    @DisplayName("模型元数据缺失 → 返回 null（压缩器回落全局窗口，不崩溃）")
    void missingMetadataReturnsNull() {
        when(query.findTokenLimitsByModelType("deepseek:deepseek-flash"))
                .thenReturn(new LlmProviderModelLimits(null, null));

        assertNull(resolver().resolve(agent("deepseek:deepseek-flash")));
    }

    @Test
    @DisplayName("查询抛错 → 返回 null 降级（不阻断执行主链路）")
    void queryFailureDegradesToNull() {
        when(query.findTokenLimitsByModelType("deepseek:deepseek-flash"))
                .thenThrow(new RuntimeException("db down"));

        assertNull(resolver().resolve(agent("deepseek:deepseek-flash")));
    }

    @Test
    @DisplayName("agent 为空 → null；默认模型解析失败 → null")
    void nullAgentAndDefaultFailureReturnNull() {
        assertNull(resolver().resolve(null));
        when(query.findDefaultModelNameByProviderCode("deepseek")).thenThrow(new RuntimeException("db down"));
        assertNull(resolver().resolve(agent("deepseek")));
        verify(query, org.mockito.Mockito.never()).findTokenLimitsByModelType(org.mockito.ArgumentMatchers.anyString());
    }
}
