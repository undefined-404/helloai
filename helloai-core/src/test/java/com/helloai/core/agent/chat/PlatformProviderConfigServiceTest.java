package com.helloai.core.agent.chat;

import com.helloai.common.base.BizException;
import com.helloai.common.config.AgentProviderProperties;
import com.helloai.common.constant.CredentialStatus;
import com.helloai.common.crypto.CredentialCryptoService;
import com.helloai.core.system.crypto.CredentialFingerprint;
import com.helloai.core.system.port.CredentialSecret;
import com.helloai.core.system.port.PlatformApiKeyChange;
import com.helloai.core.system.port.PlatformApiKeyView;
import com.helloai.core.system.service.CredentialVaultService;
import com.helloai.core.system.service.LlmProviderQueryService;
import com.helloai.core.system.service.SysConfigService;
import com.helloai.core.agent.dto.ApiKeyBatchSaveOutcome;
import com.helloai.core.agent.dto.ApiKeySaveOutcome;
import com.helloai.core.agent.service.PlatformProviderConfigService;
import com.helloai.core.agent.service.impl.PlatformProviderConfigServiceImpl;
import com.helloai.core.agent.chat.provider.ProviderChatModelCache;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * PlatformProviderConfigService 读写口径单测。
 *
 * <p>锁定平台级「过渡期双活」读取优先级：API Key = vault PLATFORM 级 ACTIVE 凭证
 * （secretRef 环境变量优先、否则解密 encrypted_value）&gt; yml 兜底 &gt; null；
 * vault 记录损坏（secretRef 空环境变量）时回退 yml 而非抛错，保证老环境平滑迁移。</p>
 *
 * <p>写入侧锁定 `G-064` 单行覆盖模型：保存即原地覆盖唯一 ACTIVE 行（无判重、无历史行），
 * 批量粘贴收敛为「最后一把为准」；删除即清空该 provider 的 Key。</p>
 */
@ExtendWith(MockitoExtension.class)
class PlatformProviderConfigServiceTest {

    private static final String PROVIDER = "deepseek";

    @Mock
    private CredentialVaultService credentialVaultService;
    @Mock
    private CredentialCryptoService credentialCryptoService;
    @Mock
    private SysConfigService sysConfigService;
    @Mock
    private AgentProviderProperties providerProperties;
    @Mock
    private ProviderChatModelCache providerChatModelCache;
    @Mock
    private LlmProviderQueryService llmProviderQueryService;

    private PlatformProviderConfigService configService;

    @BeforeEach
    void setUp() {
        configService = new PlatformProviderConfigServiceImpl(
                credentialVaultService, credentialCryptoService, sysConfigService,
                providerProperties, providerChatModelCache, llmProviderQueryService);
    }

    private CredentialSecret platformVault(String secretRef, String encryptedValue) {
        return new CredentialSecret(encryptedValue, secretRef);
    }

    private AgentProviderProperties.ProviderConfig ymlConfig(String apiKey) {
        AgentProviderProperties.ProviderConfig config = new AgentProviderProperties.ProviderConfig();
        config.setApiKey(apiKey);
        return config;
    }

    @Nested
    @DisplayName("getApiKey 过渡期双活优先级")
    class GetApiKey {

        @Test
        @DisplayName("vault 有 encrypted_value 时优先解密返回，不读 yml")
        void shouldPreferVaultEncryptedValueOverYml() {
            when(credentialVaultService.getActivePlatformApiKeySecret(PROVIDER))
                    .thenReturn(platformVault(null, "cipher-vault"));
            when(credentialCryptoService.decryptFromBase64("cipher-vault")).thenReturn("sk-vault");

            assertThat(configService.getApiKey(PROVIDER)).isEqualTo("sk-vault");
        }

        @Test
        @DisplayName("vault 有 secretRef 时环境变量优先（vault 内 secretRef 高于 encrypted_value）")
        void shouldPreferVaultSecretRefEnv() {
            // 用系统必然存在的 PATH 环境变量验证 secretRef 优先语义（Mockito 禁止 mock System 静态方法）
            when(credentialVaultService.getActivePlatformApiKeySecret(PROVIDER))
                    .thenReturn(platformVault("PATH", "cipher-ignored"));

            assertThat(configService.getApiKey(PROVIDER)).isEqualTo(System.getenv("PATH"));
        }

        @Test
        @DisplayName("vault secretRef 指向的环境变量为空时回退 yml，不抛错")
        void shouldFallbackToYmlWhenVaultSecretRefEnvBlank() {
            when(credentialVaultService.getActivePlatformApiKeySecret(PROVIDER))
                    .thenReturn(platformVault("HELLOAI_EMPTY_ENV", "cipher"));
            when(providerProperties.getConfig(PROVIDER)).thenReturn(ymlConfig("sk-yml"));

            assertThat(configService.getApiKey(PROVIDER)).isEqualTo("sk-yml");
        }

        @Test
        @DisplayName("无 vault 凭证时回退 yml 配置（老环境平滑迁移）")
        void shouldFallbackToYmlWhenNoVault() {
            when(credentialVaultService.getActivePlatformApiKeySecret(PROVIDER)).thenReturn(null);
            when(providerProperties.getConfig(PROVIDER)).thenReturn(ymlConfig("sk-yml"));

            assertThat(configService.getApiKey(PROVIDER)).isEqualTo("sk-yml");
        }

        @Test
        @DisplayName("vault 与 yml 均无配置时返回 null")
        void shouldReturnNullWhenNoVaultAndNoYml() {
            when(credentialVaultService.getActivePlatformApiKeySecret(PROVIDER)).thenReturn(null);
            when(providerProperties.getConfig(PROVIDER)).thenReturn(ymlConfig(null));

            assertThat(configService.getApiKey(PROVIDER)).isNull();
        }
    }

    @Nested
    @DisplayName("可用性判定与脱敏")
    class Availability {

        @Test
        @DisplayName("isApiKeyConfigured：vault 有 ACTIVE 凭证即 true")
        void shouldBeConfiguredWhenVaultHasCredential() {
            when(credentialVaultService.hasActivePlatformCredential(PROVIDER)).thenReturn(true);

            assertThat(configService.isApiKeyConfigured(PROVIDER)).isTrue();
        }

        @Test
        @DisplayName("isApiKeyConfigured：vault 无、yml 有 key 即 true")
        void shouldBeConfiguredWhenYmlHasKey() {
            when(credentialVaultService.hasActivePlatformCredential(PROVIDER)).thenReturn(false);
            when(providerProperties.getConfig(PROVIDER)).thenReturn(ymlConfig("sk-yml"));

            assertThat(configService.isApiKeyConfigured(PROVIDER)).isTrue();
        }

        @Test
        @DisplayName("isApiKeyConfigured：vault 与 yml 均无时 false")
        void shouldNotBeConfiguredWhenBothMissing() {
            when(credentialVaultService.hasActivePlatformCredential(PROVIDER)).thenReturn(false);
            when(providerProperties.getConfig(PROVIDER)).thenReturn(ymlConfig(null));

            assertThat(configService.isApiKeyConfigured(PROVIDER)).isFalse();
        }

        @Test
        @DisplayName("isApiKeyFromVault：以 vault 是否存在 ACTIVE 凭证为准")
        void shouldMarkFromVaultWhenVaultHasCredential() {
            when(credentialVaultService.hasActivePlatformCredential(PROVIDER)).thenReturn(true);

            assertThat(configService.isApiKeyFromVault(PROVIDER)).isTrue();
        }

        @Test
        @DisplayName("maskApiKey：`M-8` 起统一走 SecretMask 口径（前 4 + … + 后 4）")
        void shouldMaskWithUnifiedSecretMaskRule() {
            when(credentialVaultService.getActivePlatformApiKeySecret(PROVIDER))
                    .thenReturn(platformVault(null, "cipher-vault"));
            when(credentialCryptoService.decryptFromBase64("cipher-vault")).thenReturn("sk-abc12345");

            // 旧口径为 "****2345"；`M-8` 与「Key 列表」逐行脱敏共用 SecretMask，改为前 4 + … + 后 4
            assertThat(configService.maskApiKey(PROVIDER)).isEqualTo("sk-a…2345");
        }

        @Test
        @DisplayName("maskApiKey：未配置返回 null")
        void shouldReturnNullMaskWhenUnconfigured() {
            when(credentialVaultService.getActivePlatformApiKeySecret(PROVIDER)).thenReturn(null);
            when(providerProperties.getConfig(PROVIDER)).thenReturn(ymlConfig(null));

            assertThat(configService.maskApiKey(PROVIDER)).isNull();
        }
    }

    @Nested
    @DisplayName("`G-064` saveApiKey 原地覆盖（单行模型）")
    class SaveApiKeyOverwrite {

        @Test
        @DisplayName("保存即轮换覆盖唯一 ACTIVE 行，返回指纹与「已保存」结论，并清 ChatModel 缓存")
        void shouldRotateInPlaceAndClearCache() {
            String fingerprint = CredentialFingerprint.of("sk-new");
            when(credentialCryptoService.encryptToBase64("sk-new")).thenReturn("cipher-new");

            ApiKeySaveOutcome outcome = configService.saveApiKey(PROVIDER, "sk-new");

            assertThat(outcome.fingerprint()).isEqualTo(fingerprint).hasSize(24);
            assertThat(outcome.message()).isEqualTo(ApiKeySaveOutcome.MSG_SAVED);
            verify(credentialVaultService).rotatePlatformApiKey(
                    eq(PROVIDER), eq("cipher-new"), isNull(), anyString(), eq(fingerprint));
            verify(providerChatModelCache).clear();
        }

        @Test
        @DisplayName("无判重：同一把 Key 重复保存每次都走覆盖（覆盖为同值），不清判重分支")
        void shouldAlwaysRotateEvenForSameKey() {
            when(credentialCryptoService.encryptToBase64("sk-same")).thenReturn("cipher-same");

            configService.saveApiKey(PROVIDER, "sk-same");
            configService.saveApiKey(PROVIDER, "sk-same");

            verify(credentialVaultService, times(2)).rotatePlatformApiKey(
                    eq(PROVIDER), eq("cipher-same"), isNull(), anyString(),
                    eq(CredentialFingerprint.of("sk-same")));
            verify(providerChatModelCache, times(2)).clear();
        }

        @Test
        @DisplayName("provider / apiKey 为空仍 fail-close（不加密、不落库、不清缓存）")
        void shouldRejectBlankInputs() {
            assertThatThrownBy(() -> configService.saveApiKey(" ", "sk"))
                    .isInstanceOf(BizException.class).hasMessageContaining("provider");
            assertThatThrownBy(() -> configService.saveApiKey(PROVIDER, " "))
                    .isInstanceOf(BizException.class).hasMessageContaining("apiKey");

            verify(credentialCryptoService, never()).encryptToBase64(anyString());
            verify(providerChatModelCache, never()).clear();
        }
    }

    @Nested
    @DisplayName("`G-064` saveApiKeys 批量粘贴 = 最后一把为准")
    class SaveApiKeysBatch {

        @Test
        @DisplayName("混写分隔符 ⇒ 只加密并覆盖最后一把，其余丢弃")
        void shouldSaveOnlyLastKeyFromMixedText() {
            when(credentialCryptoService.encryptToBase64(anyString()))
                    .thenAnswer(inv -> "cipher-" + inv.getArgument(0, String.class));

            ApiKeyBatchSaveOutcome outcome =
                    configService.saveApiKeys(PROVIDER, "sk-1\nsk-2，sk-3；sk-4 sk-5");

            assertThat(outcome.parsed()).isEqualTo(5);
            assertThat(outcome.fingerprint()).isEqualTo(CredentialFingerprint.of("sk-5"));
            assertThat(outcome.message()).isEqualTo("已保存最后一把（共解析 5 把）");

            verify(credentialCryptoService, times(1)).encryptToBase64("sk-5");
            verify(credentialCryptoService, never()).encryptToBase64("sk-1");
            verify(credentialVaultService, times(1)).rotatePlatformApiKey(
                    eq(PROVIDER), eq("cipher-sk-5"), isNull(), anyString(),
                    eq(CredentialFingerprint.of("sk-5")));
            verify(providerChatModelCache, times(1)).clear();
        }

        @Test
        @DisplayName("输入内重复先去重再取最后一把（拆分器去重保序）")
        void shouldDedupWithinInputBeforePickingLast() {
            when(credentialCryptoService.encryptToBase64(anyString()))
                    .thenAnswer(inv -> "cipher-" + inv.getArgument(0, String.class));

            ApiKeyBatchSaveOutcome outcome = configService.saveApiKeys(PROVIDER, "sk-a sk-b sk-a");

            // 去重后 [sk-a, sk-b]，最后一把是 sk-b
            assertThat(outcome.parsed()).isEqualTo(2);
            assertThat(outcome.fingerprint()).isEqualTo(CredentialFingerprint.of("sk-b"));
            verify(credentialVaultService, times(1)).rotatePlatformApiKey(
                    eq(PROVIDER), eq("cipher-sk-b"), isNull(), anyString(),
                    eq(CredentialFingerprint.of("sk-b")));
        }

        @Test
        @DisplayName("provider 为空 / 文本解析不出任何 Key ⇒ fail-close（不静默空转）")
        void shouldRejectUnparsableInput() {
            assertThatThrownBy(() -> configService.saveApiKeys(" ", "sk-a"))
                    .isInstanceOf(BizException.class).hasMessageContaining("provider");
            assertThatThrownBy(() -> configService.saveApiKeys(PROVIDER, " "))
                    .isInstanceOf(BizException.class).hasMessageContaining("未解析");
            assertThatThrownBy(() -> configService.saveApiKeys(PROVIDER, ",,;;，，"))
                    .isInstanceOf(BizException.class).hasMessageContaining("未解析");
            assertThatThrownBy(() -> configService.saveApiKeys(PROVIDER, null))
                    .isInstanceOf(BizException.class).hasMessageContaining("未解析");

            verify(credentialVaultService, never()).rotatePlatformApiKey(
                    any(), any(), any(), any(), anyString());
            verify(providerChatModelCache, never()).clear();
        }
    }

    @Nested
    @DisplayName("`G-064` 列表 / 删除")
    class KeyManagement {

        @Test
        @DisplayName("listApiKeys：委托 vault 列表；只读操作不清 ChatModel 缓存")
        void shouldDelegateListWithoutClearingCache() {
            PlatformApiKeyView view = new PlatformApiKeyView(1L, CredentialStatus.ACTIVE, "fp-a",
                    "sk-a…1234", OffsetDateTime.now(), null);
            when(credentialVaultService.listPlatformApiKeyViews(PROVIDER)).thenReturn(List.of(view));

            List<PlatformApiKeyView> result = configService.listApiKeys(PROVIDER);

            assertThat(result).hasSize(1);
            assertThat(result.get(0).id()).isEqualTo(1L);
            assertThat(result.get(0).status()).isEqualTo(CredentialStatus.ACTIVE);
            verify(providerChatModelCache, never()).clear();
        }

        @Test
        @DisplayName("★deleteApiKey：删除后必须清缓存（已删除的 Key 不可再被调用）")
        void shouldClearCacheOnDelete() {
            when(credentialVaultService.deletePlatformApiKeyCredential(3L, PROVIDER, "admin"))
                    .thenReturn(new PlatformApiKeyChange(3L, "fp-e", 3L, null));

            configService.deleteApiKey(PROVIDER, 3L);

            verify(providerChatModelCache).clear();
        }

        @Test
        @DisplayName("provider / credentialId 为空 ⇒ fail-close：不触库、不清缓存")
        void shouldRejectInvalidArgumentsBeforeTouchingVault() {
            assertThatThrownBy(() -> configService.deleteApiKey(" ", 1L))
                    .isInstanceOf(BizException.class).hasMessageContaining("provider");
            assertThatThrownBy(() -> configService.deleteApiKey(PROVIDER, null))
                    .isInstanceOf(BizException.class).hasMessageContaining("credentialId");
            assertThatThrownBy(() -> configService.deleteApiKey(null, null))
                    .isInstanceOf(BizException.class).hasMessageContaining("credentialId");
            assertThatThrownBy(() -> configService.listApiKeys(null))
                    .isInstanceOf(BizException.class).hasMessageContaining("provider");

            verify(credentialVaultService, never()).deletePlatformApiKeyCredential(any(), anyString(), anyString());
            verify(providerChatModelCache, never()).clear();
        }

        @Test
        @DisplayName("vault 层拒绝（如凭证不存在/归属不符）⇒ 异常透传，且不清缓存")
        void shouldPropagateVaultRejectionAndKeepCache() {
            when(credentialVaultService.deletePlatformApiKeyCredential(9L, PROVIDER, "admin"))
                    .thenThrow(new BizException("凭证不属于该 provider"));

            assertThatThrownBy(() -> configService.deleteApiKey(PROVIDER, 9L))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("不属于该 provider");

            verify(providerChatModelCache, never()).clear();
        }
    }
}
