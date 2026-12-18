package com.helloai.core.system.port;

/**
 * LLM 模型 token 限额只读快照（system 域对外契约）。
 *
 * <p>来源：{@code llm_provider_model.context_window_tokens} / {@code max_output_tokens}
 * （「发现模型」或管理端配置写入）。两项均可空——上游未公开 / 旧数据未回填时消费方
 * 按全局配置回落，不能把 null 当 0。</p>
 *
 * @param contextWindowTokens 模型上下文窗口（输入 + 输出总预算，token），可空
 * @param maxOutputTokens     单次输出上限（token），可空
 */
public record LlmProviderModelLimits(Integer contextWindowTokens, Integer maxOutputTokens) {
}
