package com.helloai.api.dto.admin;

import com.helloai.core.agent.service.LlmProviderCatalogService.ProviderPreset;
import lombok.Data;

/**
 * 厂商预设目录项响应（LP-6：「添加模型」弹窗第一步 - 厂商九宫格）。
 *
 * <p>数据源 {@code provider-preset.json}（单源）；本 VO 仅做展示透传，不含任何运行时状态。</p>
 */
@Data
public class LlmProviderPresetResponse {

    private String providerCode;
    private String providerName;
    private String monogram;
    private String brandColor;
    private String tagline;
    private String protocolType;
    private String baseUrl;
    private String defaultModel;
    private String catalogId;
    private String apiKeyUrl;
    private String modelDocsUrl;
    private boolean seeded;
    private boolean discoverable;

    public static LlmProviderPresetResponse from(ProviderPreset preset) {
        LlmProviderPresetResponse r = new LlmProviderPresetResponse();
        r.setProviderCode(preset.providerCode());
        r.setProviderName(preset.providerName());
        r.setMonogram(preset.monogram());
        r.setBrandColor(preset.brandColor());
        r.setTagline(preset.tagline());
        r.setProtocolType(preset.protocolType());
        r.setBaseUrl(preset.baseUrl());
        r.setDefaultModel(preset.defaultModel());
        r.setCatalogId(preset.catalogId());
        r.setApiKeyUrl(preset.apiKeyUrl());
        r.setModelDocsUrl(preset.modelDocsUrl());
        r.setSeeded(preset.seeded());
        r.setDiscoverable(preset.discoverable());
        return r;
    }
}
