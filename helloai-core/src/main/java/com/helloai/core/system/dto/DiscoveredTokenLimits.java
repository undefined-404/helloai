package com.helloai.core.system.dto;

/**
 * 「发现模型」归一出的模型 token 上限（用于勾选导入时透传落库）。
 *
 * <p>{@code saveProviderModels} 按模型名关联写入 V166 的两列；provider 未公开某侧上限时对应为 null。</p>
 *
 * @param contextWindowTokens 上下文窗口 token 上限
 * @param maxOutputTokens     最大输出 token 上限
 */
public record DiscoveredTokenLimits(Integer contextWindowTokens, Integer maxOutputTokens) {
}