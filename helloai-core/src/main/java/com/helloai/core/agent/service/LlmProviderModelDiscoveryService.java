package com.helloai.core.agent.service;

import com.helloai.core.agent.dto.DiscoveredModel;

import java.util.List;

/**
 * LLM Provider 模型发现服务（LP-1）。
 *
 * <p>从 `{baseUrl}/v1/models` 拉取候选模型清单（仅 OPENAI_COMPATIBLE 协议支持，
 * ANTHROPIC 兼容无 `/v1/models` 等价物，降级手工录入）。HTTP 装配对齐
 * {@link com.helloai.core.agent.service.impl.LlmProviderKeyVerifyServiceImpl}。</p>
 *
 * <p>只读、不落库、不缓存（D1 勾选后才入库；人工低频操作）。</p>
 */
public interface LlmProviderModelDiscoveryService {

    /**
     * 发现 Provider 的候选模型。
     *
     * @param providerId Provider ID
     * @return 候选模型清单（已按 `data[].id` 去重、空值丢弃；token 缺失容忍）
     * @throws com.helloai.common.base.BizException 前置不满足 / 拉取失败 / body 超限
     */
    List<DiscoveredModel> discoverModels(Long providerId);
}