package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.crypto.CredentialCryptoService;
import com.helloai.core.system.service.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 系统设置页的 Git 白名单 / 凭证存储（{@code sys_config} + AES）单测。
 *
 * <p>核心断言是三条安全边界，不是「能读能写」：</p>
 * <ol>
 *   <li><b>设置页白名单非空时只认设置页</b>——并集会让「已从设置页删除的仓库」仍被 yml 放行；</li>
 *   <li><b>凭证只发给白名单内且 host 匹配的仓库</b>——否则 Gitee 令牌会发给白名单里的另一个 host；</li>
 *   <li><b>令牌落库必须加密</b>——{@code enc:} 前缀缺失即视为泄漏路径。</li>
 * </ol>
 */
@DisplayName("Git 白名单与平台凭证存储（设置页）")
class GitRepoConfigStoreTest {

    private static final String REPO = "https://gitee.com/acme/repo";

    private SysConfigService sysConfig;
    private CredentialCryptoService crypto;
    private GitProperties git;
    private GitRepoConfigStore store;

    @BeforeEach
    void setUp() {
        sysConfig = mock(SysConfigService.class);
        crypto = mock(CredentialCryptoService.class);
        git = new GitProperties();
        store = new GitRepoConfigStore(sysConfig, crypto, git);
    }

    @Test
    @DisplayName("设置页白名单非空 ⇒ 只认设置页，不再回落 yml")
    void dbAllowlistWinsWithoutUnion() {
        when(sysConfig.getValue(GitRepoConfigStore.KEY_ALLOWED_REPOSITORIES)).thenReturn(REPO);
        git.setAllowedRepositories(List.of("https://gitee.com/other/"));

        assertThat(store.isAllowed(REPO)).isTrue();
        // yml 放行 other，但设置页非空时不得并集放行
        assertThat(store.isAllowed("https://gitee.com/other/repo")).isFalse();
    }

    @Test
    @DisplayName("设置页白名单为空 ⇒ 回落 yml")
    void emptyDbFallsBackToYml() {
        git.setAllowedRepositories(List.of(REPO));

        assertThat(store.isAllowed(REPO)).isTrue();
    }

    @Test
    @DisplayName("两处都空 ⇒ 全拒（fail-close）")
    void bothEmptyRejectsAll() {
        assertThat(store.isAllowed(REPO)).isFalse();
    }

    @Test
    @DisplayName("凭证只发给白名单内仓库")
    void credentialOnlyForAllowlistedRepo() {
        when(sysConfig.getValue(GitRepoConfigStore.KEY_ALLOWED_REPOSITORIES)).thenReturn(REPO);
        when(sysConfig.getValue(GitRepoConfigStore.KEY_TOKEN)).thenReturn("enc:cipher");
        when(crypto.decryptFromBase64("cipher")).thenReturn("acme:token123");

        GitRepoConfigStore.Credential resolved = store.resolveCredential(REPO);

        assertThat(resolved).isNotNull();
        assertThat(resolved.username()).isEqualTo("acme");
        assertThat(resolved.token()).isEqualTo("token123");
        assertThat(store.resolveCredential("https://evil.example.com/repo")).isNull();
    }

    @Test
    @DisplayName("host 不匹配 ⇒ 不发送凭证（跨站泄露防护）")
    void credentialNotSentToOtherHost() {
        when(sysConfig.getValue(GitRepoConfigStore.KEY_ALLOWED_REPOSITORIES))
                .thenReturn(REPO + " https://gitlab.com/acme/repo");
        when(sysConfig.getValue(GitRepoConfigStore.KEY_TOKEN)).thenReturn("enc:cipher");
        when(sysConfig.getValue(GitRepoConfigStore.KEY_HOST)).thenReturn("gitee.com");
        when(crypto.decryptFromBase64("cipher")).thenReturn("acme:token123");

        assertThat(store.resolveCredential(REPO)).isNotNull();
        assertThat(store.resolveCredential("https://gitlab.com/acme/repo")).isNull();
    }

    @Test
    @DisplayName("保存令牌 ⇒ enc: + AES 密文，用户名 / host 明文")
    void saveTokenEncrypts() {
        when(crypto.encryptToBase64("token123")).thenReturn("cipher");

        store.saveCredential("token123", "acme", "gitee.com");

        verify(sysConfig).setValue(GitRepoConfigStore.KEY_TOKEN, "enc:cipher");
        verify(sysConfig).setValue(GitRepoConfigStore.KEY_USERNAME, "acme");
        verify(sysConfig).setValue(GitRepoConfigStore.KEY_HOST, "gitee.com");
    }

    @Test
    @DisplayName("空白令牌 ⇒ 清除；未传用户名 / host 时不得清空既有值")
    void blankTokenClearsOnlyToken() {
        store.saveCredential("  ", null, null);

        verify(sysConfig).setValue(GitRepoConfigStore.KEY_TOKEN, "");
        verify(sysConfig, never()).setValue(eq(GitRepoConfigStore.KEY_USERNAME), anyString());
        verify(sysConfig, never()).setValue(eq(GitRepoConfigStore.KEY_HOST), anyString());
    }

    @Test
    @DisplayName("解密失败 ⇒ 按未配置处理，不抛异常")
    void decryptFailureFallsBackToAnonymous() {
        when(sysConfig.getValue(GitRepoConfigStore.KEY_ALLOWED_REPOSITORIES)).thenReturn(REPO);
        when(sysConfig.getValue(GitRepoConfigStore.KEY_TOKEN)).thenReturn("enc:bad");
        when(crypto.decryptFromBase64("bad")).thenThrow(new IllegalStateException("tag mismatch"));

        assertThat(store.isConfigured()).isFalse();
        assertThat(store.resolveCredential(REPO)).isNull();
    }
}