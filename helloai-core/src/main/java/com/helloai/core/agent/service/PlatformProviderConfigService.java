package com.helloai.core.agent.service;

import com.helloai.core.agent.dto.ApiKeyBatchSaveOutcome;
import com.helloai.core.agent.dto.ApiKeySaveOutcome;
import com.helloai.core.system.port.PlatformApiKeyChange;
import com.helloai.core.system.port.PlatformApiKeyView;

import java.util.List;

/**
 * Provider 平台级配置服务：API Key / Base URL / 默认模型的读取与保存。
 *
 * <p>读取优先级：{@code llm_provider} 表（DB）&gt; sys_config &gt; yml；API Key 优先走
 * 凭证库（vault）PLATFORM 级 ACTIVE 凭证，回退 yml。</p>
 */
public interface PlatformProviderConfigService {

    /**
     * 读取 provider 的平台级 API Key 明文：vault PLATFORM 级 ACTIVE 凭证 &gt; yml 兜底。
     *
     * @return 明文；未配置返回 null
     */
    String getApiKey(String provider);

    /**
     * 读取 provider 的 Base URL：{@code llm_provider.base_url}（DB）&gt; sys_config &gt; yml &gt; null。
     */
    String getBaseUrl(String provider);

    /**
     * 读取 provider 的默认模型：{@code llm_provider.default_model}（DB）&gt; sys_config &gt; yml &gt; null。
     */
    String getDefaultModel(String provider);

    /**
     * 保存（覆盖）provider 的平台级 API Key（写 vault，落库前加密）。
     *
     * <p>`G-064` 单行覆盖：同一 provider 永远只有一条 ACTIVE，保存即原地覆盖当前行
     * （重复保存同一把也成功），不累积历史行、无判重。</p>
     *
     * @return 保存结果（指纹），供调用方展示
     */
    ApiKeySaveOutcome saveApiKey(String provider, String apiKey);

    /**
     * 批量粘贴平台级 API Key（`G-064` 收敛为「最后一把为准」）。
     *
     * <p>拆分规则来自 {@link com.helloai.core.shared.util.KeyTextSplitter}（支持换行 / 逗号 /
     * 分号 / 空格分隔，两端剥引号，输入内去重且保序）；拆分后**只取最后一把**覆盖当前 Key。
     * 单行模型下多把并存没有落库意义。</p>
     *
     * @param provider LLM Provider
     * @param rawText  粘贴的原始文本（可含多把 Key）
     * @return 解析把数 + 实际保存的指纹
     * @throws com.helloai.common.base.BizException provider 为空，或文本中未解析出任何 Key
     */
    ApiKeyBatchSaveOutcome saveApiKeys(String provider, String rawText);

    // ── 平台级 Key：列表 / 删除（`G-064` 单行覆盖模型）────────────────────

    /**
     * 列出该 provider 的平台级 API Key 条目（正常只有当前一把，不含密文）。
     *
     * <p>只读，无需清理 ChatModel 缓存。</p>
     */
    List<PlatformApiKeyView> listApiKeys(String provider);

    /**
     * **删除**（软删）平台级 Key：清空该 provider 的唯一生效 Key，可重新保存一把。
     */
    PlatformApiKeyChange deleteApiKey(String provider, Long credentialId);

    /**
     * 保存 provider 的 Base URL 与默认模型（写 sys_config）。
     */
    void saveSettings(String provider, String baseUrl, String defaultModel);

    /**
     * 判断 provider 是否已配置平台级 API Key。
     */
    boolean isApiKeyConfigured(String provider);

    /**
     * 返回 provider 平台级 API Key 的脱敏展示值（无配置返回 null）。
     */
    String maskApiKey(String provider);

    /**
     * 判断 provider 的 API Key 是否来自 vault（false=来自 yml 兜底）。
     */
    boolean isApiKeyFromVault(String provider);
}
