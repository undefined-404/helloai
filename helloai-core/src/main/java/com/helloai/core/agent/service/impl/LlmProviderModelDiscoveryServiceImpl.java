package com.helloai.core.agent.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.base.BizException;
import com.helloai.core.agent.dto.DiscoveredModel;
import com.helloai.core.agent.service.LlmProviderModelDiscoveryService;
import com.helloai.core.agent.service.PlatformProviderConfigService;
import com.helloai.core.system.port.LlmProviderProfile;
import com.helloai.core.system.service.LlmProviderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * LLM Provider 模型发现实现（LP-1）。
 *
 * <p>拉取 `GET {baseUrl}/v1/models` 归一候选模型。HTTP client 对齐
 * {@link LlmProviderKeyVerifyServiceImpl}：5s 连接超时 + 20s 请求超时 + body 上限 2MB。
 * 协议白名单：{@code OPENAI_COMPATIBLE}（Bearer）与 {@code ANTHROPIC_COMPATIBLE}
 * （x-api-key + anthropic-version）。供应商不支持或拉取失败时由管理员按厂商 API 文档手动配置。</p>
 */
@Slf4j
@Service
public class LlmProviderModelDiscoveryServiceImpl implements LlmProviderModelDiscoveryService {

    private static final String PROTOCOL_OPENAI = "OPENAI_COMPATIBLE";
    private static final String PROTOCOL_ANTHROPIC = "ANTHROPIC_COMPATIBLE";
    private static final long BODY_LIMIT_BYTES = 2 * 1024 * 1024L;

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);

    private final LlmProviderService providerService;
    private final PlatformProviderConfigService platformProviderConfigService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired
    public LlmProviderModelDiscoveryServiceImpl(LlmProviderService providerService,
                                                PlatformProviderConfigService platformProviderConfigService,
                                                ObjectMapper objectMapper) {
        this.providerService = providerService;
        this.platformProviderConfigService = platformProviderConfigService;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    /** 注入 HttpClient 以便单测覆盖 HTTP 2xx 解析与 body 超限分支。 */
    public LlmProviderModelDiscoveryServiceImpl(LlmProviderService providerService,
                                                PlatformProviderConfigService platformProviderConfigService,
                                                ObjectMapper objectMapper,
                                                HttpClient httpClient) {
        this.providerService = providerService;
        this.platformProviderConfigService = platformProviderConfigService;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    @Override
    public List<DiscoveredModel> discoverModels(Long providerId) {
        LlmProviderProfile provider = providerService.getProfileById(providerId);
        if (provider == null) {
            throw new BizException("Provider 不存在");
        }
        String protocol = normalizeProtocolType(provider.protocolType());
        if (!PROTOCOL_OPENAI.equals(protocol) && !PROTOCOL_ANTHROPIC.equals(protocol)) {
            throw new BizException("该协议不支持模型发现（仅支持 OPENAI_COMPATIBLE / ANTHROPIC_COMPATIBLE）");
        }
        String code = provider.providerCode();
        String baseUrl = platformProviderConfigService.getBaseUrl(code);
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new BizException("尚未配置 Base URL，无法发起模型发现");
        }
        if (!platformProviderConfigService.isApiKeyConfigured(code)) {
            throw new BizException("请先在该 Provider 配置 API Key，再进行模型发现");
        }
        String apiKey = platformProviderConfigService.getApiKey(code);
        try {
            HttpRequest request = PROTOCOL_ANTHROPIC.equals(protocol)
                    ? buildAnthropicModelsRequest(baseUrl, apiKey)
                    : buildModelsRequest(baseUrl, apiKey);
            HttpResponse<byte[]> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() / 100 != 2) {
                String detail = extractErrorMessage(response.body());
                throw new BizException("模型发现失败（HTTP " + response.statusCode() + "）"
                        + (detail.isBlank() ? "" : "：" + detail));
            }
            if (response.body() != null && response.body().length > BODY_LIMIT_BYTES) {
                throw new BizException("模型列表响应超过 2MB 上限，无法解析");
            }
            return parse(response.body());
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("LLM Provider 模型发现异常: provider={}, err={}", code, e.getMessage());
            throw new BizException("模型发现请求失败：" + e.getMessage());
        }
    }

    /** 构造 `GET {baseUrl}/v1/models` 请求。public 供跨包单测直接断言请求形态。 */
    public HttpRequest buildModelsRequest(String baseUrl, String apiKey) {
        String endpoint = buildEndpoint(baseUrl);
        return HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .GET()
                .build();
    }

    /** 构造 Anthropic 兼容 `GET {baseUrl}/v1/models`：x-api-key + anthropic-version 头。 */
    public HttpRequest buildAnthropicModelsRequest(String baseUrl, String apiKey) {
        String endpoint = buildEndpoint(baseUrl);
        return HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(REQUEST_TIMEOUT)
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .header("Accept", "application/json")
                .GET()
                .build();
    }

    /** 拼接探测端点：Base URL 已含 /v1 时不再重复拼接。 */
    public static String buildEndpoint(String baseUrl) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return base.endsWith("/v1") ? base + "/models" : base + "/v1/models";
    }

    /** 解析 `data[]`：`id` 必填、丢弃空串、去重；上下文/输出 token 上限分别 best-effort 读取。public 供单测注入解析。 */
    public List<DiscoveredModel> parse(byte[] body) {
        List<DiscoveredModel> out = new ArrayList<>();
        if (body == null || body.length == 0) {
            return out;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode data = root.path("data");
            if (!data.isArray()) {
                return out;
            }
            Set<String> seen = new LinkedHashSet<>();
            for (JsonNode item : data) {
                String id = textOrNull(item.path("id"));
                if (id == null || id.isBlank()) {
                    continue;
                }
                if (!seen.add(id)) {
                    continue;
                }
                Integer context = readContextTokens(item);
                Integer output = readOutputTokens(item);
                out.add(new DiscoveredModel(id, context, output));
            }
        } catch (Exception e) {
            log.warn("LLM Provider 模型发现响应解析失败: err={}", e.getMessage());
            throw new BizException("模型发现响应解析失败：" + e.getMessage());
        }
        return out;
    }

    /**
     * token 上限 best-effort，字段缺失/非法返回 null（容忍），上下文/输出分开映射两列。
     *
     * <p>provider 间字段名不统一（如 `context_length` / `max_model_len` / `max_tokens_per_response`），
     * 故同时探测几类常见键。字段映射以 deepseek 真机校准为准（设计 §1.1）。</p>
     */
    static Integer readContextTokens(JsonNode item) {
        return intOrNull(firstTextOrNull(item, "context_length", "max_model_len", "max_context_length", "context_window"));
    }

    static Integer readOutputTokens(JsonNode item) {
        return intOrNull(firstTextOrNull(item, "max_output_tokens", "max_tokens_per_response", "output_tokens"));
    }

    private static String firstTextOrNull(JsonNode item, String... keys) {
        for (String key : keys) {
            String v = textOrNull(item.path(key));
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    private static Integer intOrNull(String s) {
        if (s == null) {
            return null;
        }
        try {
            return Integer.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        String s = node.asText();
        return (s == null || s.isBlank()) ? null : s;
    }

    private static String extractErrorMessage(byte[] body) {
        if (body == null || body.length == 0) {
            return "";
        }
        String text = new String(body, StandardCharsets.UTF_8);
        if (text.isBlank()) {
            return "";
        }
        return truncate(text, 120);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 归一协议类型（trim + 大写），对齐 KeyVerify 收窄口径。 */
    public static String normalizeProtocolType(String protocolType) {
        return protocolType == null ? null : protocolType.trim().toUpperCase(Locale.ROOT);
    }
}
