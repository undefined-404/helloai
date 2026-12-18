package com.helloai.core.agent.support;

import com.helloai.common.config.AgentExecutionProperties;
import com.helloai.core.agent.chat.AgentProviderResolver;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.system.port.LlmProviderModelLimits;
import com.helloai.core.system.service.LlmProviderModelQueryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HRD-7：按当前 Agent 的 (provider, model) 路由解析上下文窗口与输出预留。
 *
 * <p>数据源是 {@code llm_provider_model.context_window_tokens / max_output_tokens}
 * （「发现模型」或管理端写入）。解析口径与 {@link AgentProviderResolver} / 模型构建一致：
 * {@code agent.modelType = provider:model}；modelType 未带 model 时取该 provider 的默认模型。
 * 元数据缺失 / 非正 ⇒ 返回 null，由 {@code ContextCompactor} 回落全局配置。</p>
 *
 * <p>降级纪律：查询失败不阻断执行主链路（上下文压缩是可靠性增强）；同一 modelType 只告警一次，
 * 避免每个 Turn 刷日志。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentModelWindowResolver {

    private final LlmProviderModelQueryService llmProviderModelQueryService;
    private final AgentExecutionProperties executionProperties;

    /** 已告警过的 modelType（每进程只一次）。 */
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    /**
     * @return 当前路由模型的限额；无法解析或元数据缺失时返回 null（调用方回落全局配置）
     */
    public LlmProviderModelLimits resolve(Agent agent) {
        if (agent == null || llmProviderModelQueryService == null) {
            return null;
        }
        String provider = AgentProviderResolver.resolveProvider(agent, executionProperties.getProvider());
        String model = AgentProviderResolver.resolveModel(agent, null);
        if (provider == null || provider.isBlank()) {
            return null;
        }
        if (model == null || model.isBlank()) {
            try {
                model = llmProviderModelQueryService.findDefaultModelNameByProviderCode(provider);
            } catch (Exception e) {
                warnOnce(provider + ":<default>", e.getMessage());
                return null;
            }
        }
        if (model == null || model.isBlank()) {
            warnOnce(provider + ":<unknown>", "no model resolved");
            return null;
        }
        String modelType = provider + ":" + model;
        try {
            LlmProviderModelLimits limits = llmProviderModelQueryService.findTokenLimitsByModelType(modelType);
            if (limits == null || (limits.contextWindowTokens() == null && limits.maxOutputTokens() == null)) {
                warnOnce(modelType, "context_window_tokens / max_output_tokens not configured");
                return null;
            }
            return limits;
        } catch (Exception e) {
            warnOnce(modelType, e.getMessage());
            return null;
        }
    }

    private void warnOnce(String modelType, String reason) {
        if (warned.add(modelType)) {
            log.warn("HRD-7: model window metadata missing for {} ({}); fallback to global context-window-tokens={}",
                    modelType, reason, executionProperties.getContextWindowTokens());
        }
    }
}
