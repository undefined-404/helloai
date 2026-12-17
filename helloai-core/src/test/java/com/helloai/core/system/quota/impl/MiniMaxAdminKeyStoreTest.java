package com.helloai.core.system.quota.impl;

import com.helloai.common.crypto.CredentialCryptoService;
import com.helloai.core.system.service.SysConfigService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** MiniMax Admin API Key 存储：加密写 sys_config、读取解密、blank 清除。 */
@DisplayName("MiniMaxAdminKeyStore（按量付费余额专用 Key）")
class MiniMaxAdminKeyStoreTest {

    private static final String CONFIG_KEY = MiniMaxAdminKeyStore.CONFIG_KEY;

    @Test
    @DisplayName("保存：加密后写 sys_config（enc: 前缀，不落明文）")
    void saveEncrypts() {
        SysConfigService config = mock(SysConfigService.class);
        CredentialCryptoService crypto = mock(CredentialCryptoService.class);
        when(crypto.encryptToBase64("sk-admin")).thenReturn("CIPHER");
        MiniMaxAdminKeyStore store = new MiniMaxAdminKeyStore(config, crypto);

        store.save("sk-admin");

        verify(config).setValue(CONFIG_KEY, "enc:CIPHER");
    }

    @Test
    @DisplayName("读取：enc: 值解密；blank 视为清除")
    void resolveDecrypts() {
        SysConfigService config = mock(SysConfigService.class);
        CredentialCryptoService crypto = mock(CredentialCryptoService.class);
        when(config.getValue(CONFIG_KEY)).thenReturn("enc:CIPHER");
        when(crypto.decryptFromBase64("CIPHER")).thenReturn("sk-admin");
        MiniMaxAdminKeyStore store = new MiniMaxAdminKeyStore(config, crypto);

        assertThat(store.resolve()).contains("sk-admin");
        assertThat(store.isConfigured()).isTrue();

        store.save("   ");
        verify(config).setValue(CONFIG_KEY, "");
    }

    @Test
    @DisplayName("未配置 → 空 Optional（不造假值）")
    void missingIsEmpty() {
        SysConfigService config = mock(SysConfigService.class);
        CredentialCryptoService crypto = mock(CredentialCryptoService.class);
        when(config.getValue(CONFIG_KEY)).thenReturn(null);
        MiniMaxAdminKeyStore store = new MiniMaxAdminKeyStore(config, crypto);

        assertThat(store.resolve()).isEqualTo(Optional.empty());
        assertThat(store.masked()).isNull();
    }
}
