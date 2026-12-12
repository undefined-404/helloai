package com.helloai.core.agent.dto;

/**
 * 「发现模型」候选（P1 模型发现，LP-1）。
 *
 * <p>从 `{baseUrl}/v1/models` 的 `data[].id` 归一出的候选模型，仅内存态展示、
 * 不落库（D1 勾选后才入库）。</p>
 *
 * @param name                模型名（`data[].id`，已去重；空串已丢弃）
 * @param contextWindowTokens 上下文窗口 token 上限（best-effort；provider 未公开时为 null）
 * @param maxOutputTokens     最大输出 token 上限（best-effort；provider 未公开时为 null）
 */
public record DiscoveredModel(String name, Integer contextWindowTokens, Integer maxOutputTokens) {
}