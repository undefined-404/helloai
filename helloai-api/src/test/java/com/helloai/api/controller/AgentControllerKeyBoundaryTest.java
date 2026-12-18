package com.helloai.api.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.api.support.AgentBaseUrlResolver;
import com.helloai.common.base.R;
import com.helloai.common.config.AgentConfigProperties;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.LlmProviderCatalogService;
import com.helloai.core.system.crypto.AgentApiKeyCipher;
import com.helloai.core.system.crypto.CredentialFingerprint;
import com.helloai.core.system.service.LlmProviderModelQueryService;
import com.helloai.core.system.service.PromptTemplateService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Agent 读接口凭据边界回归（HRD-1）。
 *
 * <p>回归要点：{@code list / getById / listAssignableExecutors} 走 {@code toResponse} 时，
 * 只返回 apiKeyHash 前 {@link CredentialFingerprint#HEX_LENGTH} 位的不可逆指纹，
 * <b>绝不调用 {@link AgentApiKeyCipher#decrypt(String)}</b>，响应 JSON 中不存在 {@code apiKey} 明文。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("HRD-1 Agent 读接口不回传明文 API Key")
class AgentControllerKeyBoundaryTest {

    private static final String PLAINTEXT_KEY = "hai-secret-plaintext-key-123456";
    private static final String HASH = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Mock
    private AgentService agentService;
    @Mock
    private AgentConfigProperties agentConfig;
    @Mock
    private PromptTemplateService promptTemplateService;
    @Mock
    private LlmProviderCatalogService llmProviderCatalogService;
    @Mock
    private LlmProviderModelQueryService llmProviderModelQueryService;
    @Mock
    private AgentBaseUrlResolver agentBaseUrlResolver;
    @Mock
    private AgentApiKeyCipher agentApiKeyCipher;

    @InjectMocks
    private AgentController controller;

    @Test
    @DisplayName("★ list / getById / listAssignableExecutors：只返回指纹、从不解密、JSON 无 apiKey 字段")
    void readEndpointsNeverReturnPlaintextKey() throws Exception {
        Agent agent = agent();
        when(agentService.list()).thenReturn(List.of(agent));
        when(agentService.getById(7L)).thenReturn(agent);
        when(agentService.listAssignableExecutors()).thenReturn(List.of(agent));

        List<R<List<com.helloai.api.dto.agent.AgentResponse>>> lists =
                List.of(controller.list(), controller.listAssignableExecutors());
        R<com.helloai.api.dto.agent.AgentResponse> single = controller.getById(7L);

        for (R<List<com.helloai.api.dto.agent.AgentResponse>> list : lists) {
            assertThat(list.getData()).hasSize(1);
            assertThat(list.getData().get(0).getApiKeyFingerprint()).isEqualTo(HASH.substring(0, 24));
        }
        assertThat(single.getData().getApiKeyFingerprint()).isEqualTo(HASH.substring(0, 24));
        verify(agentApiKeyCipher, never()).decrypt(anyString());

        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(single.getData());
        assertThat(json).doesNotContain("apiKey\"").doesNotContain(PLAINTEXT_KEY)
                .doesNotContain("enc:");
        assertThat(json).contains("apiKeyFingerprint");
    }

    @Test
    @DisplayName("哈希缺失（历史数据）⇒ 指纹为 null，同样不解密")
    void missingHashYieldsNullFingerprint() {
        Agent agent = agent();
        agent.setApiKeyHash(null);
        when(agentService.getById(7L)).thenReturn(agent);

        R<com.helloai.api.dto.agent.AgentResponse> single = controller.getById(7L);

        assertThat(single.getData().getApiKeyFingerprint()).isNull();
        verify(agentApiKeyCipher, never()).decrypt(anyString());
    }

    private static Agent agent() {
        Agent agent = new Agent();
        agent.setId(7L);
        agent.setName("coder");
        agent.setApiKey(PLAINTEXT_KEY);
        agent.setApiKeyHash(HASH);
        return agent;
    }
}
