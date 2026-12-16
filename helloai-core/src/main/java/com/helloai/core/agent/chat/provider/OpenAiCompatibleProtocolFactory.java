package com.helloai.core.agent.chat.provider;

import com.helloai.common.base.BizException;
import com.helloai.common.config.AgentProviderProperties;
import com.helloai.core.agent.service.PlatformProviderConfigService;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.system.port.LlmProviderProfile;
import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * OpenAI 兼容协议通用工厂（方案B）。
 *
 * <p>任何 {@code protocol_type=OPENAI_COMPATIBLE} 的 Provider 都通过本工厂创建 ChatClient。
 * 替代原 MoonshotProviderChatClientFactory / DashScopeProviderChatClientFactory，
 * 以及新增的自定义 OpenAI 兼容供应商场景。</p>
 *
 * <p>deepseek 亦经本工厂处理（2026-11-25 起）：官方 SDK（spring-ai-deepseek:1.1.8）
 * {@code DeepSeekChatModel#createRequest} 无 media 分支 ⇒ 图片静默丢弃；改走本工厂后
 * OpenAiChatModel 的 {@code mapToMediaContent} 可正常装配图片（方案 A，见
 * {@link DeepSeekProviderChatClientFactory} 类注释与迁移 V156）。</p>
 */
@Component
@RequiredArgsConstructor
public class OpenAiCompatibleProtocolFactory implements LlmProviderChatClientFactoryRegistry.ProtocolFactory {

    private static final String PROTOCOL_TYPE = "OPENAI_COMPATIBLE";

    private final ToolCallingManager toolCallingManager;
    private final RetryTemplate retryTemplate;
    private final ObservationRegistry observationRegistry;
    private final ProviderChatModelCache cache;
    private final AgentProviderProperties providerProperties;
    private final PlatformProviderConfigService platformProviderConfigService;

    @Override
    public String protocolType() {
        return PROTOCOL_TYPE;
    }

    @Override
    public ChatClient createChatClient(LlmProviderProfile provider, String apiKeyPlaintext, Agent agent, String model) {
        return ChatClient.create(createChatModel(provider, apiKeyPlaintext, agent, model));
    }

    @Override
    public ChatModel createChatModel(LlmProviderProfile provider, String apiKeyPlaintext, Agent agent, String model) {
        if (apiKeyPlaintext == null || apiKeyPlaintext.isBlank()) {
            throw new BizException("apiKey 不能为空");
        }
        String baseUrl = platformProviderConfigService.getBaseUrl(provider.providerCode());
        String completionsPath = ExtraConfigPaths.path(provider.extraConfig(), ExtraConfigPaths.COMPLETIONS_PATH);
        String cacheKey = ProviderChatModelCache.buildKey(
                provider.providerCode(), apiKeyPlaintext, baseUrl, PROTOCOL_TYPE, model, completionsPath);

        return cache.getOrCompute(cacheKey,
                () -> buildChatModel(provider, apiKeyPlaintext, baseUrl, completionsPath, model));
    }

    private ChatModel buildChatModel(LlmProviderProfile provider,
                                     String apiKey,
                                     String baseUrl,
                                     String completionsPath,
                                     String requestedModel) {
        AgentProviderProperties.ProviderConfig config =
                providerProperties.getConfig(provider.providerCode());
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Math.max(config.getConnectTimeoutMs(), 1));
        requestFactory.setReadTimeout(Math.max(config.getReadTimeoutMs(), 1));

        // 流式路径强制 HTTP/1.1：ChatModel 进程级缓存会长期复用同一个 JDK HttpClient 连接池，
        // 而 JDK HTTP/2 连接池无空闲回收，空闲后复用失效连接会被对端 reset；
        // HTTP/1.1 池默认 1200s 回收空闲连接。
        HttpClient streamingHttpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(Math.max(config.getConnectTimeoutMs(), 1)))
                .build();

        String effectiveBaseUrl = baseUrl != null && !baseUrl.isBlank()
                ? baseUrl
                : provider.baseUrl();

        OpenAiApi.Builder apiBuilder = OpenAiApi.builder()
                .apiKey(apiKey)
                .baseUrl(effectiveBaseUrl)
                .restClientBuilder(RestClient.builder().requestFactory(requestFactory))
                .webClientBuilder(WebClient.builder()
                        .clientConnector(new JdkClientHttpConnector(streamingHttpClient)));

        // M-5：extraConfig.completionsPath 覆盖默认 /v1/chat/completions（未配置 ⇒ 不设置，走默认）
        if (completionsPath != null) {
            apiBuilder.completionsPath(completionsPath);
        }
        OpenAiApi openAiApi = apiBuilder.build();

        // defaultModel 优先级：调用方传入 > provider.defaultModel > 兜底
        String effectiveModel = requestedModel != null && !requestedModel.isBlank()
                ? requestedModel
                : (provider.defaultModel() != null && !provider.defaultModel().isBlank()
                        ? provider.defaultModel()
                        : platformProviderConfigService.getDefaultModel(provider.providerCode()));

        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(effectiveModel)
                .build();

        return OpenAiChatModel.builder()
                .openAiApi(openAiApi)
                .defaultOptions(options)
                .toolCallingManager(toolCallingManager)
                .retryTemplate(retryTemplate)
                .observationRegistry(observationRegistry)
                .build();
    }
}
