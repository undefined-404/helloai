package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.crypto.CredentialCryptoService;
import com.helloai.core.system.service.SysConfigService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 远端凭证解析单测（`GT-7`）。
 *
 * <p><b>本类的核心不是「能拿到凭证」，而是三件「不该发生的事」</b>：</p>
 * <ol>
 *   <li><b>密钥不得进描述串</b>——{@code description} 会进日志，泄漏一条就等于把 token 写进
 *       日志文件，而日志的留存期通常远长于 token 的有效期；</li>
 *   <li><b>白名单与凭证必须同一套匹配规则</b>——两处若分叉，症状是「公开仓库正常、私有仓库
 *       认证失败」，排障时会去查 token 本身（错的方向）；</li>
 *   <li><b>多条命中取最长前缀</b>——否则行为依赖 yml 书写顺序，同一个配置换个顺序结论就变。</li>
 * </ol>
 *
 * <p><b>为什么不用真环境变量</b>：{@code System.getenv} 在测试进程里不可写，故「配了凭证」
 * 的用例只能验证到「找到条目、解析出 secretRef」这一层；「环境变量取值 → 拼
 * UsernamePasswordCredentials」那一段需要真变量，属真机验证范围（见计划 `GT-7` 验收判据）。
 * 本类刻意<b>不</b>用 mock 静态去假装有变量——那会让「取不到变量的分支」永远测不到，
 * 而它恰恰是最容易出错的那条。</p>
 */
@DisplayName("远端凭证解析（GT-7）")
class GitCredentialsProviderTest {

    private static GitProperties propertiesWith(List<GitProperties.Credential> credentials) {
        GitProperties properties = new GitProperties();
        properties.setCredentials(new ArrayList<>(credentials));
        return properties;
    }

    private static GitProperties.Credential credential(String urlPrefix, String secretRef) {
        GitProperties.Credential credential = new GitProperties.Credential();
        credential.setUrlPrefix(urlPrefix);
        credential.setSecretRef(secretRef);
        return credential;
    }

    /** 本组用例只验 yml / 环境变量通道；设置页通道由 GitRepoConfigStoreTest 覆盖。 */
    private static GitCredentialsProvider provider(GitProperties properties) {
        return new GitCredentialsProvider(properties, new GitRepoConfigStore(
                mock(SysConfigService.class), mock(CredentialCryptoService.class), properties));
    }

    @Nested
    @DisplayName("没配凭证 ⇒ 匿名（正常情形，不是错误）")
    class Anonymous {

        @Test
        @DisplayName("空表 ⇒ 匿名，且描述里点明原因")
        void emptyTableIsAnonymous() {
            GitCredentialsProvider provider = provider(propertiesWith(List.of()));

            GitCredentialsProvider.Resolved resolved = provider.resolve("https://gitee.com/acme/repo");

            assertThat(resolved.anonymous()).isTrue();
            assertThat(resolved.provider()).isNull();
            assertThat(resolved.description()).contains("匿名");
        }

        @Test
        @DisplayName("配了别的地址 ⇒ 本地址仍匿名（不得误用别的凭证）")
        void nonMatchingUrlIsAnonymous() {
            GitCredentialsProvider provider = provider(
                    propertiesWith(List.of(credential("https://gitee.com/other/", "GIT_TOKEN_A"))));

            assertThat(provider.resolve("https://gitee.com/acme/repo").anonymous()).isTrue();
        }

        @Test
        @DisplayName("条目缺 secretRef ⇒ 匿名，不 NPE")
        void missingSecretRefIsAnonymous() {
            GitCredentialsProvider provider = provider(
                    propertiesWith(List.of(credential("https://gitee.com/acme/repo", null))));

            assertThat(provider.resolve("https://gitee.com/acme/repo").anonymous()).isTrue();
        }

        @Test
        @DisplayName("环境变量不存在 ⇒ 匿名（不抛异常，私有仓库的失败由远端暴露）")
        void absentEnvVarIsAnonymousNotThrow() {
            GitCredentialsProvider provider = provider(
                    propertiesWith(List.of(credential("https://gitee.com/acme/repo",
                            "HELLOAI_TEST_DEFINITELY_ABSENT_VAR_7F3A"))));

            // 关键：不抛异常。抛了会把「没配」与「配错了」混成一个堆栈，
            // 而真正的失败信息会由远端 TransportException 给出（带本类点名的变量名）
            GitCredentialsProvider.Resolved resolved = provider.resolve("https://gitee.com/acme/repo");

            assertThat(resolved.anonymous()).isTrue();
            assertThat(resolved.description()).contains("HELLOAI_TEST_DEFINITELY_ABSENT_VAR_7F3A");
        }
    }

    @Nested
    @DisplayName("匹配规则与白名单同源")
    class Matching {

        @Test
        @DisplayName("前缀条目命中其下任意仓库")
        void prefixEntryMatchesSubPath() {
            GitProperties properties = propertiesWith(List.of(
                    credential("https://gitee.com/acme/", "TOKEN")));

            assertThat(properties.findCredential("https://gitee.com/acme/helloai")).isNotNull();
            assertThat(properties.findCredential("https://gitee.com/acme/another-repo")).isNotNull();
        }

        @Test
        @DisplayName("前缀条目不得跨出组织边界（acme 不覆盖 acme-evil）")
        void prefixDoesNotCrossOrganizationBoundary() {
            GitProperties properties = propertiesWith(List.of(
                    credential("https://gitee.com/acme/", "TOKEN")));

            // 与白名单同一条判据：这是安全边界，少判一个字符就放行一个不该放行的仓库
            assertThat(properties.findCredential("https://gitee.com/acme-evil/repo")).isNull();
        }

        @Test
        @DisplayName("精确条目只命中自己，不带 .git / 末尾斜杠的写法也命中")
        void exactEntryMatchesBothForms() {
            GitProperties properties = propertiesWith(List.of(
                    credential("https://gitee.com/acme/repo", "TOKEN")));

            assertThat(properties.findCredential("https://gitee.com/acme/repo")).isNotNull();
            assertThat(properties.findCredential("https://gitee.com/acme/repo.git")).isNotNull();
            assertThat(properties.findCredential("https://gitee.com/acme/repo2")).isNull();
        }

        @Test
        @DisplayName("多条命中取最长前缀（不依赖书写顺序）")
        void longestPrefixWinsRegardlessOfOrder() {
            // 组织级在前、仓库级在后
            GitProperties orgFirst = propertiesWith(List.of(
                    credential("https://gitee.com/acme/", "ORG_TOKEN"),
                    credential("https://gitee.com/acme/secret", "REPO_TOKEN")));
            // 仓库级在前、组织级在后（顺序反过来）
            GitProperties repoFirst = propertiesWith(List.of(
                    credential("https://gitee.com/acme/secret", "REPO_TOKEN"),
                    credential("https://gitee.com/acme/", "ORG_TOKEN")));

            // 两个顺序必须给出同一个结论——否则同一个配置换个写法行为就变
            assertThat(orgFirst.findCredential("https://gitee.com/acme/secret").getSecretRef())
                    .isEqualTo("REPO_TOKEN");
            assertThat(repoFirst.findCredential("https://gitee.com/acme/secret").getSecretRef())
                    .isEqualTo("REPO_TOKEN");
            // 另一个仓库仍走组织级
            assertThat(orgFirst.findCredential("https://gitee.com/acme/other").getSecretRef())
                    .isEqualTo("ORG_TOKEN");
        }

        @Test
        @DisplayName("凭证判据与白名单判据同源：放行的地址必能查到同一条凭证")
        void credentialMatchesWheneverAllowlistMatches() {
            List<String> entries = List.of("https://gitee.com/acme/", "https://github.com/me/repo");
            GitProperties properties = new GitProperties();
            properties.setAllowedRepositories(new ArrayList<>(entries));
            properties.setCredentials(new ArrayList<>(List.of(
                    credential("https://gitee.com/acme/", "T1"),
                    credential("https://github.com/me/repo", "T2"))));

            for (String url : List.of("https://gitee.com/acme/a", "https://gitee.com/acme/b/c",
                    "https://github.com/me/repo", "https://github.com/me/repo.git")) {
                assertThat(properties.isAllowed(url))
                        .as("前置：该地址应在白名单内: %s", url).isTrue();
                assertThat(properties.findCredential(url))
                        .as("白名单放行了却查不到凭证（两处规则分叉）: %s", url).isNotNull();
            }
        }
    }

    @Nested
    @DisplayName("不泄漏")
    class NoLeak {

        @Test
        @DisplayName("描述串只含变量名与用户名，绝不含密钥本身")
        void descriptionNeverContainsSecret() {
            // 环境变量必然取不到 ⇒ 走匿名分支，但描述里仍应带变量名
            GitCredentialsProvider provider = provider(
                    propertiesWith(List.of(credential("https://gitee.com/acme/", "GT7_ABSENT_TOKEN"))));

            String description = provider.resolve("https://gitee.com/acme/repo").description();

            assertThat(description).contains("GT7_ABSENT_TOKEN");
            // 变量名是可行的（它不是密钥），但值绝不出现——这里用「不含 token 前缀形态」兜一层
            assertThat(description).doesNotContain("ghp_").doesNotContain("glpat-");
        }
    }

    @Nested
    @DisplayName("认证失败可辨认（GT-5 分级用）")
    class AuthFailureDetection {

        @Test
        @DisplayName("TransportException 含 authentication is required ⇒ 认得出来")
        void detectsAuthenticationRequired() {
            var error = new org.eclipse.jgit.api.errors.TransportException(
                    "https://gitee.com/acme/private.git: Authentication is required but no CredentialsProvider has been registered");

            assertThat(GitCredentialsProvider.isAuthenticationFailure(error)).isTrue();
        }

        @Test
        @DisplayName("普通网络错误 ⇒ 不误判为认证失败（否则会被当成不可重试）")
        void doesNotMistakeNetworkErrorForAuth() {
            var error = new org.eclipse.jgit.api.errors.TransportException(
                    "Connection timed out after 120000ms");

            // 误判的后果很重：网络问题被标成「配置类不可自愈」⇒ 该重试的不重试
            assertThat(GitCredentialsProvider.isAuthenticationFailure(error)).isFalse();
        }

        @Test
        @DisplayName("包装在 cause 里也认得出来")
        void detectsNestedCause() {
            var root = new org.eclipse.jgit.api.errors.TransportException(
                    "not authorized: 401 Unauthorized");
            var wrapper = new RuntimeException("clone failed", root);

            assertThat(GitCredentialsProvider.isAuthenticationFailure(wrapper)).isTrue();
        }

        @Test
        @DisplayName("null ⇒ false，不 NPE")
        void nullIsFalse() {
            assertThat(GitCredentialsProvider.isAuthenticationFailure(null)).isFalse();
        }
    }
}