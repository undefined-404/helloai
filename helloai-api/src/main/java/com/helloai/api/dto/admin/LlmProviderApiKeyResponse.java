package com.helloai.api.dto.admin;

import com.helloai.core.agent.dto.ApiKeySaveOutcome;
import lombok.Data;

/**
 * 平台级 API Key 保存结果（`G-064` 单行覆盖：保存即覆盖当前 Key）。
 */
@Data
public class LlmProviderApiKeyResponse {

    /**
     * Key 指纹：明文的 SHA-256 前缀十六进制串（24 字符）。
     * **不可逆、不暴露明文**，供前端展示「当前生效 Key」的指纹。
     */
    private String fingerprint;

    /** 可读结论，如「API Key 已保存（已覆盖当前 Key）」。 */
    private String message;

    public static LlmProviderApiKeyResponse from(ApiKeySaveOutcome outcome) {
        LlmProviderApiKeyResponse response = new LlmProviderApiKeyResponse();
        response.setFingerprint(outcome.fingerprint());
        response.setMessage(outcome.message());
        return response;
    }
}
