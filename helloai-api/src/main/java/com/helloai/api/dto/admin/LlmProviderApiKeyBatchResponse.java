package com.helloai.api.dto.admin;

import com.helloai.core.agent.dto.ApiKeyBatchSaveOutcome;
import lombok.Data;

/**
 * 平台级 API Key 批量粘贴结果（`G-064`：以最后一把为准，单行覆盖）。
 */
@Data
public class LlmProviderApiKeyBatchResponse {

    /** 输入中解析出的 Key 把数（其余被忽略）。 */
    private int parsed;

    /** 实际保存的那把 Key 的指纹（24 字符，不可逆、不暴露明文）。 */
    private String fingerprint;

    /** 可读结论，形如「已保存最后一把（共解析 3 把）」。 */
    private String message;

    public static LlmProviderApiKeyBatchResponse from(ApiKeyBatchSaveOutcome outcome) {
        LlmProviderApiKeyBatchResponse response = new LlmProviderApiKeyBatchResponse();
        response.setParsed(outcome.parsed());
        response.setFingerprint(outcome.fingerprint());
        response.setMessage(outcome.message());
        return response;
    }
}
