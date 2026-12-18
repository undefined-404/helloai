package com.helloai.core.system.quota;

/**
 * 余额查询上下文。
 *
 * @param providerKey        供应商 key（小写）
 * @param fetchTimeoutMillis 抓取超时（毫秒）
 * @param billingType        接入/计费类型；当前仅支持 API_KEY（按量付费），空白或其他值统一归一为 API_KEY
 */
public record BalanceQueryContext(
        String providerKey,
        int fetchTimeoutMillis,
        String billingType
) {
    public static final String BILLING_TYPE_API_KEY = "API_KEY";

    /** 紧凑构造：只支持 API Key（按量付费），历史调用方传入其他值时不走套餐路由。 */
    public BalanceQueryContext {
        billingType = BILLING_TYPE_API_KEY;
    }

    /** 兼容旧调用（无计费类型）：按默认 API_KEY 处理。 */
    public BalanceQueryContext(String providerKey, int fetchTimeoutMillis) {
        this(providerKey, fetchTimeoutMillis, BILLING_TYPE_API_KEY);
    }
}
