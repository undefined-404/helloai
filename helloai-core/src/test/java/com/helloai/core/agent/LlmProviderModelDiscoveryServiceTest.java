package com.helloai.core.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.base.BizException;
import com.helloai.core.agent.dto.DiscoveredModel;
import com.helloai.core.agent.service.PlatformProviderConfigService;
import com.helloai.core.agent.service.impl.LlmProviderModelDiscoveryServiceImpl;
import com.helloai.core.system.port.LlmProviderProfile;
import com.helloai.core.system.service.LlmProviderService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;

/**
 * LlmProviderModelDiscoveryService 单测（G-061 / LP-1）。
 *
 * <p>覆盖三类路径：① 本地前置守卫（Provider 不存在 / 未知协议 / Base URL 缺 / API Key 缺）——
 * 不发请求即抛业务错误；② 纯函数（buildEndpoint、requests 形态、parse 去重与 token 兜底）；
 * ③ 真实 HTTP（JDK 内嵌 HttpServer）：2xx 解析、非 2xx 报错、body 超限报错。</p>
 */
@ExtendWith(MockitoExtension.class)
class LlmProviderModelDiscoveryServiceTest {

    private static final Long PROVIDER_ID = 66L;
    private static final String PROVIDER_CODE = "disc-probe";

    @Mock
    private LlmProviderService providerService;
    @Mock
    private PlatformProviderConfigService platformProviderConfigService;

    private LlmProviderModelDiscoveryServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new LlmProviderModelDiscoveryServiceImpl(
                providerService, platformProviderConfigService, new ObjectMapper());
    }

    private LlmProviderProfile provider() {
        return new LlmProviderProfile(PROVIDER_CODE, null, null, "disc-model", "OPENAI_COMPATIBLE", 1, null);
    }

    // ---------- 路径① 本地前置守卫（不发请求） ----------

    @Test
    @DisplayName("discoverModels：Provider 不存在抛业务错误")
    void providerMissing() {
        when(providerService.getProfileById(PROVIDER_ID)).thenReturn(null);

        assertThatThrownBy(() -> service.discoverModels(PROVIDER_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不存在");
    }

    @Test
    @DisplayName("discoverModels：Anthropic 兼容协议允许拉模型列表")
    void protocolNotSupported() {
        when(providerService.getProfileById(PROVIDER_ID))
                .thenReturn(new LlmProviderProfile(PROVIDER_CODE, null, null, "m", "ANTHROPIC_COMPATIBLE", 1, null));

        when(platformProviderConfigService.getBaseUrl(PROVIDER_CODE)).thenReturn("https://api.anthropic.com");

        assertThatThrownBy(() -> service.discoverModels(PROVIDER_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("API Key");
    }

    @Test
    @DisplayName("discoverModels：Base URL 缺失抛业务错误")
    void baseUrlMissing() {
        when(providerService.getProfileById(PROVIDER_ID)).thenReturn(provider());
        when(platformProviderConfigService.getBaseUrl(PROVIDER_CODE)).thenReturn("   ");

        assertThatThrownBy(() -> service.discoverModels(PROVIDER_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("Base URL");
    }

    @Test
    @DisplayName("discoverModels：API Key 未配置抛业务错误")
    void apiKeyMissing() {
        when(providerService.getProfileById(PROVIDER_ID)).thenReturn(provider());
        when(platformProviderConfigService.getBaseUrl(PROVIDER_CODE)).thenReturn("https://probe.example.com/v1");
        when(platformProviderConfigService.isApiKeyConfigured(PROVIDER_CODE)).thenReturn(false);

        assertThatThrownBy(() -> service.discoverModels(PROVIDER_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("API Key");
    }

    @Test
    @DisplayName("normalizeProtocolType：trim + 大写（小写带空格收窄）")
    void normalizeProtocolType_uppercases() {
        assertThat(LlmProviderModelDiscoveryServiceImpl.normalizeProtocolType("   openai_compatible  "))
                .isEqualTo("OPENAI_COMPATIBLE");
        assertThat(LlmProviderModelDiscoveryServiceImpl.normalizeProtocolType(null)).isNull();
    }

    // ---------- 路径② 纯函数 ----------

    @Test
    @DisplayName("buildEndpoint：Base URL 已含 /v1 不重复拼接")
    void buildEndpoint_noDuplicateV1() {
        assertThat(LlmProviderModelDiscoveryServiceImpl.buildEndpoint("https://api.example.com/v1"))
                .isEqualTo("https://api.example.com/v1/models");
        assertThat(LlmProviderModelDiscoveryServiceImpl.buildEndpoint("https://api.example.com/v1/"))
                .isEqualTo("https://api.example.com/v1/models");
        assertThat(LlmProviderModelDiscoveryServiceImpl.buildEndpoint("https://api.example.com"))
                .isEqualTo("https://api.example.com/v1/models");
    }

    @Test
    @DisplayName("buildModelsRequest：GET + Bearer + Accept json")
    void buildModelsRequest_shape() {
        HttpRequest req = service.buildModelsRequest("https://api.example.com", "sk-token");

        assertThat(req.method()).isEqualTo("GET");
        assertThat(req.uri().toString()).isEqualTo("https://api.example.com/v1/models");
        assertThat(req.headers().firstValue("Authorization")).hasValue("Bearer sk-token");
        assertThat(req.headers().firstValue("Accept")).hasValue("application/json");
        assertThat(req.headers().firstValue("x-api-key")).isEmpty();
        assertThat(req.headers().firstValue("anthropic-version")).isEmpty();
    }

    @Test
    @DisplayName("buildAnthropicModelsRequest：GET + x-api-key + anthropic-version + Accept json")
    void buildAnthropicModelsRequest_shape() {
        HttpRequest req = service.buildAnthropicModelsRequest("https://api.anthropic.com", "sk-ant");

        assertThat(req.method()).isEqualTo("GET");
        assertThat(req.uri().toString()).isEqualTo("https://api.anthropic.com/v1/models");
        assertThat(req.headers().firstValue("x-api-key")).hasValue("sk-ant");
        assertThat(req.headers().firstValue("anthropic-version")).hasValue("2023-06-01");
        assertThat(req.headers().firstValue("Accept")).hasValue("application/json");
        assertThat(req.headers().firstValue("Authorization")).isEmpty();
    }

    @Test
    @DisplayName("parse：去重 + 空串跳过 + 上下文/输出 token 分列映射")
    void parse_dedupAndTokenSplit() {
        String body = """
                {"data":[
                  {"id":"gpt-a","context_length":"128000","max_output_tokens":"8192"},
                  {"id":"gpt-a"},
                  {"id":"","context_length":"1"},
                  {"id":"gpt-b","max_model_len":"32768"}
                ]}""";

        List<DiscoveredModel> out = service.parse(body.getBytes(StandardCharsets.UTF_8));

        assertThat(out).hasSize(2);
        assertThat(out.get(0).name()).isEqualTo("gpt-a");
        assertThat(out.get(0).contextWindowTokens()).isEqualTo(128000);
        assertThat(out.get(0).maxOutputTokens()).isEqualTo(8192);
        assertThat(out.get(1).name()).isEqualTo("gpt-b");
        assertThat(out.get(1).contextWindowTokens()).isEqualTo(32768);
        assertThat(out.get(1).maxOutputTokens()).isNull();
    }

    @Test
    @DisplayName("parse：全部缺失 token 时容忍为 null，不抛异常")
    void parse_tokenMissingTolerated() {
        String body = """
                {"data":[{"id":"m1"},{"id":"m2","max_output_tokens":"4000"}]}""";

        List<DiscoveredModel> out = service.parse(body.getBytes(StandardCharsets.UTF_8));

        assertThat(out).hasSize(2);
        assertThat(out.get(0).contextWindowTokens()).isNull();
        assertThat(out.get(0).maxOutputTokens()).isNull();
        assertThat(out.get(1).contextWindowTokens()).isNull();
        assertThat(out.get(1).maxOutputTokens()).isEqualTo(4000);
    }

    @Test
    @DisplayName("parse：非法 token 数字改容为 null")
    void parse_invalidTokenNulled() {
        String body = """
                {"data":[{"id":"m1","context_length":"not-a-number"},{"id":"m2","output_tokens":"2000"}]}""";

        List<DiscoveredModel> out = service.parse(body.getBytes(StandardCharsets.UTF_8));

        assertThat(out.get(0).contextWindowTokens()).isNull();
        assertThat(out.get(1).maxOutputTokens()).isEqualTo(2000);
    }

    // ---------- 路径③ 真实 HTTP（JDK HttpServer） ----------

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.stop(0);
        }
    }

    private HttpServer server;

    private void startServer(Map<String, byte[]> routeToBody, int status) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            byte[] body = routeToBody.getOrDefault(exchange.getRequestURI().getPath(), new byte[0]);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @Test
    @DisplayName("HTTP 真机：2xx 返回并解析模型列表")
    void httpArr2xx_parses() throws Exception {
        startServer(Map.of("/v1/models", """
                {"data":[{"id":"m-x","context_length":"16000"}]}""".getBytes(StandardCharsets.UTF_8)), 200);
        service = withHttp(provider(), baseUrl(), "sk-key", server);

        List<DiscoveredModel> out = service.discoverModels(PROVIDER_ID);

        assertThat(out).hasSize(1);
        assertThat(out.get(0).name()).isEqualTo("m-x");
        assertThat(out.get(0).contextWindowTokens()).isEqualTo(16000);
        assertThat(out.get(0).maxOutputTokens()).isNull();
    }

    @Test
    @DisplayName("HTTP 真机：非 2xx 抛业务错误并携带状态码")
    void httpNon2xx_throws() throws Exception {
        startServer(Map.of(), 401);
        service = withHttp(provider(), baseUrl(), "sk-key", server);

        assertThatThrownBy(() -> service.discoverModels(PROVIDER_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("401");
    }

    @Test
    @DisplayName("HTTP 真机：body 超 2MB 抛业务错误")
    void httpBodyOverLimit_throws() throws Exception {
        byte[] big = new byte[2 * 1024 * 1024 + 1];
        startServer(Map.of("/v1/models", big), 200);
        service = withHttp(provider(), baseUrl(), "sk-key", server);

        Throwable t = catchThrowable(() -> service.discoverModels(PROVIDER_ID));

        assertThat(t).isInstanceOf(BizException.class).hasMessageContaining("2MB");
    }

    private LlmProviderModelDiscoveryServiceImpl withHttp(LlmProviderProfile provider, String baseUrl,
                                                          String apiKey, HttpServer srv) {
        when(providerService.getProfileById(PROVIDER_ID)).thenReturn(provider);
        when(platformProviderConfigService.getBaseUrl(PROVIDER_CODE)).thenReturn(baseUrl);
        when(platformProviderConfigService.isApiKeyConfigured(PROVIDER_CODE)).thenReturn(true);
        when(platformProviderConfigService.getApiKey(PROVIDER_CODE)).thenReturn(apiKey);
        LlmProviderModelDiscoveryServiceImpl impl = new LlmProviderModelDiscoveryServiceImpl(
                providerService, platformProviderConfigService, new ObjectMapper(),
                HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3)).build());
        return impl;
    }
}
