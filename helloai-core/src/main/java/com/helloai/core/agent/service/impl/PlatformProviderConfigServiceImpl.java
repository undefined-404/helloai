package com.helloai.core.agent.service.impl;

import com.helloai.core.agent.service.PlatformProviderConfigService;
import com.helloai.core.agent.dto.ApiKeyBatchSaveOutcome;
import com.helloai.core.agent.dto.ApiKeySaveOutcome;
import com.helloai.common.base.BizException;
import com.helloai.common.config.AgentProviderProperties;
import com.helloai.common.constant.CredentialAuditAction;
import com.helloai.common.crypto.CredentialCryptoService;
import com.helloai.core.shared.util.KeyTextSplitter;
import com.helloai.core.shared.util.SecretMask;
import com.helloai.core.system.crypto.CredentialFingerprint;
import com.helloai.core.agent.chat.provider.ProviderChatModelCache;
import com.helloai.core.system.port.CredentialSecret;
import com.helloai.core.system.port.LlmProviderProfile;
import com.helloai.core.system.port.PlatformApiKeyChange;
import com.helloai.core.system.port.PlatformApiKeyView;
import com.helloai.core.system.service.CredentialVaultService;
import com.helloai.core.system.service.LlmProviderQueryService;
import com.helloai.core.system.service.SysConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 平台级 LLM Provider 配置服务（先启动后配置）。
 *
 * <p>目标态：第一次部署只需环境变量 {@code HELLOAI_CREDENTIAL_AES_KEY_BASE64}，
 * LLM Provider 的 API Key / Base URL / 默认模型由管理员登录后在"系统设置"页填写/轮换，
 * 写入 credential_vault（PLATFORM 级，AES-GCM 加密）与 sys_config，实时生效无需重启。</p>
 *
 * <p>数据源优先级（方案B扩展）：</p>
 * <ul>
 *   <li>API Key：vault PLATFORM 级 ACTIVE 凭证（解密明文） &gt; yml {@code helloai.providers.<name>.api-key} &gt; null</li>
 *   <li>Base URL：{@code llm_provider.base_url}（DB）&gt; sys_config {@code llm.provider.<name>.base-url} &gt; yml &gt; null</li>
 *   <li>默认模型：{@code llm_provider.default_model}（DB）&gt; sys_config {@code llm.provider.<name>.default-model} &gt; yml &gt; null</li>
 * </ul>
 *
 * <p>兼容性：老环境（yml 已配 key、vault 无 PLATFORM 记录、llm_provider 表无记录）回退 yml，
 * 行为与现状一致；删除 vault PLATFORM 记录即回到 yml 配置行为。
 * 已迁移到 {@code llm_provider} 表的环境：DB 优先，三段兜底，先到先得。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlatformProviderConfigServiceImpl implements PlatformProviderConfigService {

    /** 平台级 Key 管理动作的操作者标识（复用审计动作常量，避免在本域另造一份口径）。 */
    private static final String OPERATOR_ADMIN = CredentialAuditAction.OPERATOR_ADMIN;

    private final CredentialVaultService credentialVaultService;
    private final CredentialCryptoService credentialCryptoService;
    private final SysConfigService sysConfigService;
    private final AgentProviderProperties providerProperties;
    private final ProviderChatModelCache providerChatModelCache;
    private final LlmProviderQueryService llmProviderQueryService;

    /**
     * 读取 provider 的平台级 API Key 明文：vault PLATFORM 级 ACTIVE 凭证 &gt; yml 兜底。
     *
     * @return 明文；未配置返回 null
     */
    public String getApiKey(String provider) {
        CredentialSecret vault = credentialVaultService.getActivePlatformApiKeySecret(provider);
        if (vault != null) {
            if (vault.secretRef() != null && !vault.secretRef().isBlank()) {
                String env = System.getenv(vault.secretRef());
                if (env == null || env.isBlank()) {
                    log.warn("平台级凭证 secretRef 指向的环境变量为空，回退 yml: provider={}, secretRef={}",
                            provider, vault.secretRef());
                } else {
                    return env;
                }
            } else if (vault.encryptedValue() != null && !vault.encryptedValue().isBlank()) {
                return credentialCryptoService.decryptFromBase64(vault.encryptedValue());
            }
        }
        String ymlKey = providerProperties.getConfig(provider).getApiKey();
        return ymlKey != null && !ymlKey.isBlank() ? ymlKey : null;
    }

    /**
     * 读取 provider 的 Base URL：{@code llm_provider.base_url}（DB）&gt; sys_config &gt; yml &gt; null。
     *
     * <p>DB 路径由 {@link LlmProviderQueryService#findByCode} 提供；若 provider 不在
     * {@code llm_provider} 表（未迁移的老数据），则回退 sys_config + yml 兜底，
     * 保持老环境兼容。</p>
     */
    public String getBaseUrl(String provider) {
        LlmProviderProfile lp = llmProviderQueryService.findProfileByCode(provider).orElse(null);
        if (lp != null && lp.baseUrl() != null && !lp.baseUrl().isBlank()) {
            return lp.baseUrl();
        }
        String sysValue = sysConfigService.getValue(sysConfigKey(provider, "base-url"));
        if (sysValue != null && !sysValue.isBlank()) {
            return sysValue;
        }
        String ymlValue = providerProperties.getConfig(provider).getBaseUrl();
        return ymlValue != null && !ymlValue.isBlank() ? ymlValue : null;
    }

    /**
     * 读取 provider 的默认模型：{@code llm_provider.default_model}（DB）&gt; sys_config &gt; yml &gt; null。
     */
    public String getDefaultModel(String provider) {
        LlmProviderProfile lp = llmProviderQueryService.findProfileByCode(provider).orElse(null);
        if (lp != null && lp.defaultModel() != null && !lp.defaultModel().isBlank()) {
            return lp.defaultModel();
        }
        String sysValue = sysConfigService.getValue(sysConfigKey(provider, "default-model"));
        if (sysValue != null && !sysValue.isBlank()) {
            return sysValue;
        }
        String ymlValue = providerProperties.getConfig(provider).getDefaultModel();
        return ymlValue != null && !ymlValue.isBlank() ? ymlValue : null;
    }

    /**
     * 保存（覆盖）平台级 API Key：AES 加密 → vault PLATFORM 级单行覆盖 → 清空 ChatModel 缓存。
     *
     * <p>`G-064` 起无判重：同一 provider 永远只有一条 ACTIVE，重复保存同一把 Key 也成功
     * （覆盖为同值）；保存另一把即完成轮换，不累积历史行。</p>
     *
     * <p>缓存全清后旧实例不再命中，下次调用按新 key 自动重建；正在执行的调用持有旧实例引用，
     * 完成后无引用即被 GC，可接受。</p>
     *
     * @return 保存结果（本次写入的指纹）
     */
    @Transactional(rollbackFor = Exception.class)
    public ApiKeySaveOutcome saveApiKey(String provider, String apiKey) {
        if (provider == null || provider.isBlank()) {
            throw new BizException("provider 不能为空");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new BizException("apiKey 不能为空");
        }
        String fingerprint = CredentialFingerprint.of(apiKey);
        String encrypted = credentialCryptoService.encryptToBase64(apiKey);
        credentialVaultService.rotatePlatformApiKey(provider, encrypted, null,
                "平台配置动态化（系统设置页写入）", fingerprint);
        providerChatModelCache.clear();
        log.info("平台级 API Key 已覆盖并清理 ChatModel 缓存: provider={}, fingerprint={}",
                provider, fingerprint);
        return ApiKeySaveOutcome.ofSaved(fingerprint);
    }

    /**
     * 批量保存平台级 API Key（`G-064` 收敛为「最后一把为准」）。
     *
     * <p>拆分（{@link KeyTextSplitter}，迁自 magpie {@code SplitKeys}）后只取**最后一把**调用
     * {@link #saveApiKey}；单行覆盖模型下多把没有落库意义，判重 / 备位已退役。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public ApiKeyBatchSaveOutcome saveApiKeys(String provider, String rawText) {
        if (provider == null || provider.isBlank()) {
            throw new BizException("provider 不能为空");
        }
        List<String> keys = KeyTextSplitter.split(rawText);
        if (keys.isEmpty()) {
            throw new BizException("未解析到任何 API Key（支持换行 / 逗号 / 分号 / 空格分隔）");
        }
        String lastKey = keys.get(keys.size() - 1);
        ApiKeySaveOutcome outcome = saveApiKey(provider, lastKey);
        log.info("批量录入收敛为最后一把: provider={}, split={}, fingerprint={}",
                provider, keys.size(), outcome.fingerprint());
        return ApiKeyBatchSaveOutcome.of(keys.size(), outcome.fingerprint());
    }

    // ── 平台级 Key：列表 / 删除（`G-064` 单行覆盖模型）────────────────────

    /**
     * 列出该 provider 的平台级 API Key 条目（正常只有一条 ACTIVE）。只读，不清缓存。
     */
    @Override
    public List<PlatformApiKeyView> listApiKeys(String provider) {
        if (provider == null || provider.isBlank()) {
            throw new BizException("provider 不能为空");
        }
        return credentialVaultService.listPlatformApiKeyViews(provider);
    }

    /**
     * 删除（软删）平台级 Key：清空该 provider 的唯一生效 Key，随后 provider 显示为未配置。
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public PlatformApiKeyChange deleteApiKey(String provider, Long credentialId) {
        requireCredentialId(credentialId);
        requireProvider(provider);
        PlatformApiKeyChange change =
                credentialVaultService.deletePlatformApiKeyCredential(credentialId, provider, OPERATOR_ADMIN);
        clearChatModelCache(provider, "删除平台级 Key");
        return change;
    }

    private static void requireCredentialId(Long credentialId) {
        if (credentialId == null) {
            throw new BizException("credentialId 不能为空");
        }
    }

    private static void requireProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            throw new BizException("provider 不能为空");
        }
    }

    /**
     * 清理 ChatModel 缓存（`M-8`）。
     *
     * <p><b>为何无条件清、而不像 `M-7` 那样「有新增才清」</b>：`M-7` 的新增全部落在
     * **备位**，对启用位无影响，故可省；而 `M-8` 三个操作**都可能改变哪一把 Key 正在被使用**
     * （切换必然；停用 / 删除启用位会顶替），且停用 / 删除会移除一把已存在的 Key ——
     * 「宁可多清一次（代价只是重建一次 ChatModel 实例），不可漏清（代价是继续拿已停用
     * 或已删除的 Key 发请求）」。</p>
     */
    private void clearChatModelCache(String provider, String action) {
        providerChatModelCache.clear();
        log.info("平台级 Key 管理动作完成并清理 ChatModel 缓存: provider={}, action={}", provider, action);
    }

    /**
     * 保存 provider 的 Base URL / 默认模型到 sys_config（传空表示清除覆盖，回到 yml 默认）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void saveSettings(String provider, String baseUrl, String defaultModel) {
        if (provider == null || provider.isBlank()) {
            throw new BizException("provider 不能为空");
        }
        if (baseUrl != null) {
            sysConfigService.setValue(sysConfigKey(provider, "base-url"), baseUrl);
        }
        if (defaultModel != null) {
            sysConfigService.setValue(sysConfigKey(provider, "default-model"), defaultModel);
        }
        log.info("平台级 Provider 设置已保存: provider={}, baseUrl={}, defaultModel={}",
                provider, baseUrl, defaultModel);
    }

    /**
     * 判断 provider 的平台级 API Key 是否已配置（vault 有 ACTIVE 凭证或 yml 有值），
     * 作为目录服务可用性判定的数据源。
     */
    public boolean isApiKeyConfigured(String provider) {
        if (credentialVaultService.hasActivePlatformCredential(provider)) {
            return true;
        }
        return providerProperties.getConfig(provider).hasApiKey();
    }

    /**
     * 脱敏展示平台级 API Key（当前启用位）。
     *
     * <p>`M-8` 起口径统一到 {@link SecretMask}（迁自 magpie {@code provider.go:1501-1506}：
     * 前 4 + {@code …} + 后 4），与「Key 列表」逐行脱敏**共用同一个实现**。原口径为自有的
     * {@code "****" + 尾 4}，与列表口径并存会构成「同一件事两处判据 ⇒ 必分叉」，故一并切换。</p>
     *
     * @return 脱敏串；未配置返回 null
     */
    @Override
    public String maskApiKey(String provider) {
        String plaintext = getApiKey(provider);
        // 与旧口径保持一致的「未配置」语义：null / 空白 ⇒ null（前端据此渲染「未配置」，
        // 而不是把空串渲染成一串点号）。这是「未配置」与「已配置后的脱敏展示」的判别，
        // 不属于脱敏口径本身，故留在调用点。
        if (plaintext == null || plaintext.isBlank()) {
            return null;
        }
        return SecretMask.mask(plaintext);
    }

    /**
     * 当前生效的 API Key 是否来自 vault（PLATFORM 级凭证），供管理端列表标注。
     */
    public boolean isApiKeyFromVault(String provider) {
        return credentialVaultService.hasActivePlatformCredential(provider);
    }

    private String sysConfigKey(String provider, String suffix) {
        return "llm.provider." + provider.toLowerCase() + "." + suffix;
    }
}
