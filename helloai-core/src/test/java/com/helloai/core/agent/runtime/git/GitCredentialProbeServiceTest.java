package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.core.agent.runtime.git.RemoteBranchLister.RemoteListException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 凭证预检：本地预检零网络；真实探测才 ls-remote；失败归因与响应结构。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("GitCredentialProbeService")
class GitCredentialProbeServiceTest {

    private static final String REPO = "https://gitee.com/owner/repo";

    @Mock private GitRepoConfigStore store;
    @Mock private GitProperties gitProperties;
    @Mock private GitCredentialsProvider credentialsProvider;
    @Mock private GitLsRemoteBranchLister branchLister;
    @Mock private GitCredentialBindingService bindingService;

    private GitCredentialProbeService service;

    @BeforeEach
    void setUp() {
        service = new GitCredentialProbeService(store, gitProperties, credentialsProvider,
                branchLister, bindingService);
        when(gitProperties.getProbeTimeoutSeconds()).thenReturn(10);
        when(credentialsProvider.resolve(anyString()))
                .thenReturn(new GitCredentialsProvider.Resolved(null, true, "匿名"));
    }

    @Test
    @DisplayName("★白名单外 ⇒ NOT_ALLOWED，一次网络都不发")
    void rejectsOutsideWhitelistWithoutNetwork() throws Exception {
        when(store.isAllowed(REPO)).thenReturn(false);

        Map<String, Object> out = service.probe(REPO);

        assertThat(out.get("success")).isEqualTo(false);
        assertThat(out.get("errorKind")).isEqualTo("NOT_ALLOWED");
        assertThat(out.get("message").toString()).contains("白名单");
        verify(branchLister, never()).listBranchNames(anyString(), anyInt(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("http / 内嵌凭据的地址同样本地拒绝（不把 token 发到明文通道）")
    void rejectsInsecureUrlLocally() throws Exception {
        assertThat(service.probe("http://gitee.com/owner/repo").get("errorKind"))
                .isEqualTo("NOT_ALLOWED");
        assertThat(service.probe("https://user:pwd@gitee.com/owner/repo").get("errorKind"))
                .isEqualTo("NOT_ALLOWED");
        verify(branchLister, never()).listBranchNames(anyString(), anyInt(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("★会话级凭证绑定 ⇒ 放行非平台白名单仓库，authMode=conversation")
    void conversationBindingAuthorizesRepo() throws Exception {
        when(bindingService.resolve(7L, 9L, REPO))
                .thenReturn(new GitCredentialBindingService.Bound("owner", "token", "conversation"));
        when(store.isAllowed(REPO)).thenReturn(false);
        when(branchLister.listBranchNames(eq(REPO), eq(10),
                any(org.eclipse.jgit.transport.CredentialsProvider.class)))
                .thenReturn(Set.of("master"));

        Map<String, Object> out = service.probe(REPO, 7L, 9L);

        assertThat(out.get("success")).isEqualTo(true);
        assertThat(out.get("authMode")).isEqualTo("conversation");
    }

    @Test
    @DisplayName("★已配令牌但 host 不匹配 ⇒ HOST_MISMATCH（凭证不会发给该仓库）")
    void reportsHostMismatch() throws Exception {
        when(store.isAllowed(REPO)).thenReturn(true);
        when(store.isConfigured()).thenReturn(true);
        when(store.resolveCredential(REPO)).thenReturn(null);

        Map<String, Object> out = service.probe(REPO);

        assertThat(out.get("errorKind")).isEqualTo("HOST_MISMATCH");
        verify(branchLister, never()).listBranchNames(anyString(), anyInt(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("本地预检通过 ⇒ ls-remote（带超时）成功，返回分支数与耗时")
    void probesSuccessfully() throws Exception {
        when(store.isAllowed(REPO)).thenReturn(true);
        when(store.isConfigured()).thenReturn(true);
        when(store.resolveCredential(REPO))
                .thenReturn(new GitRepoConfigStore.Credential("owner", "token"));
        when(branchLister.listBranchNames(eq(REPO), eq(10),
                org.mockito.ArgumentMatchers.nullable(org.eclipse.jgit.transport.CredentialsProvider.class)))
                .thenReturn(Set.of("master", "develop", "feature/x"));

        Map<String, Object> out = service.probe(REPO);

        assertThat(out.get("success")).isEqualTo(true);
        assertThat(out.get("branchCount")).isEqualTo(3);
        assertThat(out.get("authMode")).isEqualTo("settings");
        assertThat(out.get("host")).isEqualTo("gitee.com");
        assertThat((Long) out.get("elapsedMs")).isGreaterThanOrEqualTo(0L);
    }

    @Test
    @DisplayName("★ls-remote 抛认证异常 ⇒ AUTH_FAILED（不误记成网络/未知）")
    void classifiesAuthFailure() throws Exception {
        when(store.isAllowed(REPO)).thenReturn(true);
        when(store.isConfigured()).thenReturn(false);
        when(branchLister.listBranchNames(eq(REPO), eq(10),
                org.mockito.ArgumentMatchers.nullable(org.eclipse.jgit.transport.CredentialsProvider.class)))
                .thenThrow(new RemoteListException("boom", new RuntimeException("not authorized")));

        Map<String, Object> out = service.probe(REPO);

        assertThat(out.get("success")).isEqualTo(false);
        assertThat(out.get("errorKind")).isEqualTo("AUTH_FAILED");
        assertThat(out.get("message").toString()).contains("token");
    }

    @Test
    @DisplayName("无可用默认仓库 ⇒ needUrl=true，不猜也不发网络")
    void asksForUrlWhenAmbiguous() throws Exception {
        when(store.allowedRepositories()).thenReturn(List.of("https://a/1", "https://b/2"));

        Map<String, Object> out = service.probe(null);

        assertThat(out.get("needUrl")).isEqualTo(true);
        verify(branchLister, never()).listBranchNames(anyString(), anyInt(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("白名单唯一一条时可作为缺省地址")
    void usesSingleWhitelistEntryAsDefault() throws Exception {
        when(store.allowedRepositories()).thenReturn(List.of(REPO));
        when(store.isAllowed(REPO)).thenReturn(true);
        when(store.isConfigured()).thenReturn(false);
        when(branchLister.listBranchNames(eq(REPO), eq(10),
                org.mockito.ArgumentMatchers.nullable(org.eclipse.jgit.transport.CredentialsProvider.class))).thenReturn(Set.of("master"));

        Map<String, Object> out = service.probe(null);

        assertThat(out.get("success")).isEqualTo(true);
        assertThat(out.get("repoUrl")).isEqualTo(REPO);
    }
}