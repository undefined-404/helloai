package com.helloai.core.agent.dto;

/**
 * 批量粘贴 API Key 的结果（`G-064` 单行模型）。
 *
 * <p>拆分后只取**最后一把**覆盖当前 Key，其余丢弃；本记录回传解析出的把数与最终生效的指纹。</p>
 *
 * @param parsed      输入中解析出的 Key 把数（仅用于告知忽略了几把）
 * @param fingerprint 实际保存（覆盖当前行）的那把 Key 的指纹；**不可逆，不暴露明文**
 */
public record ApiKeyBatchSaveOutcome(int parsed, String fingerprint) {

    public static ApiKeyBatchSaveOutcome of(int parsed, String fingerprint) {
        return new ApiKeyBatchSaveOutcome(parsed, fingerprint);
    }

    /** 验收口径文案：「已保存最后一把（共解析 N 把）」。 */
    public String message() {
        return "已保存最后一把（共解析 " + parsed + " 把）";
    }
}
