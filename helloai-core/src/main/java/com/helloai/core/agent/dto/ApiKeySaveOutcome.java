package com.helloai.core.agent.dto;

/**
 * 平台级 API Key 保存结果。
 *
 * <p>`G-064` 单行覆盖后保存必然生效（重复保存同一把即覆盖为同值），不再有「已存在、未落库」
 * 分支，故只回传指纹与可读结论。</p>
 *
 * @param fingerprint 明文指纹（SHA-256 前缀十六进制串，24 字符）；**不可逆，不暴露明文**
 * @param message     面向调用方的可读结论
 */
public record ApiKeySaveOutcome(String fingerprint, String message) {

    /** 可读结论：已保存（覆盖当前 Key）。 */
    public static final String MSG_SAVED = "API Key 已保存（已覆盖当前 Key）";

    public static ApiKeySaveOutcome ofSaved(String fingerprint) {
        return new ApiKeySaveOutcome(fingerprint, MSG_SAVED);
    }
}
