package com.helloai.core.system.quota.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.system.quota.BalanceQueryContext;
import com.helloai.core.system.quota.BalanceSnapshot;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

/**
 * MiniMax 余额查询（仅 API Key 按量付费钱包，金额型）。
 *
 * <p>路由不再看 Key 前缀，也不查套餐：配置了 MiniMax Admin API Key 时走
 * {@code GET https://api.minimax.cn/v1/admin/balance}；否则用同一把按量付费
 * API Key 走 {@code GET https://api.minimaxi.com/account/query_balance}，
 * 取 {@code available_amount}/{@code currency}（可为负），不写 quotaPercent。</p>
 *
 * <p>此前按「Key 是否 sk-api- 开头」推断计费模式、未配 Admin Key 时落到
 * {@code /v1/token_plan/remains}，导致普通按量付费 Key 被误报套餐百分比（98%）。
 * 当前接入/计费只支持 API Key，因此永远不调用套餐接口。</p>
 */
@Slf4j
public class MiniMaxBalanceProvider extends AbstractBalanceProvider {

    static final String BASE_URL = "https://api.minimaxi.com";

    /** MiniMax Admin API（按量付费账户余额）主机：官方文档 Base URL。 */
    static final String ADMIN_BASE_URL = "https://api.minimax.cn";

    /** 官方 Admin API「查询账户余额」端点（按量付费钱包，不含资源包 / M Plan）。 */
    static final String ADMIN_BALANCE_PATH = "/v1/admin/balance";

    /** 普通按量付费密钥查询账户余额的端点（官方 CLI accountBalanceEndpoint）。 */
    static final String WALLET_BALANCE_PATH = "/account/query_balance";

    private final ObjectMapper objectMapper = new ObjectMapper();
    /** MiniMax Admin API Key（与推理用 API Key 分开存储；仅按量付费钱包需要）。 */
    private final MiniMaxAdminKeyStore adminKeyStore;

    public MiniMaxBalanceProvider(BalanceCredentialResolverRegistry resolverRegistry,
                                  MiniMaxAdminKeyStore adminKeyStore) {
        super(resolverRegistry);
        this.adminKeyStore = adminKeyStore;
    }

    @Override
    public String key() {
        return "minimax";
    }

    @Override
    public boolean supports(BalanceQueryContext ctx) {
        return credentialResolverRegistry.resolve(key()).isPresent()
                || (adminKeyStore != null && adminKeyStore.resolve().isPresent());
    }

    @Override
    public BalanceSnapshot fetch(BalanceQueryContext ctx) {
        // 仅 API Key（按量付费）：配了 Admin Key ⇒ Admin API 钱包余额；未配 ⇒ 同一把按量付费 Key 查账户余额。
        Optional<String> adminKey = adminKeyStore == null ? Optional.empty() : adminKeyStore.resolve();
        if (adminKey.isPresent()) {
            return fetchAccountBalance(ctx, adminKey.get());
        }
        Optional<String> keyOpt = credentialResolverRegistry.resolve(key());
        if (keyOpt.isEmpty()) {
            return failed(ctx, missingKeyReason());
        }
        return fetchWalletBalance(ctx, keyOpt.get());
    }

    /**
     * 按量付费账户余额（普通 API Key）：GET {@code /account/query_balance}（Bearer 同一把 Key）。
     *
     * <p>响应 {@code available_amount} 直接使用（不要再加 cash/voucher/credit）；先判
     * {@code base_resp.status_code == 0}，否则 200 也可能是 not authorized。按量付费密钥
     * 只有这个接口能查到余额——它不再返回任何套餐百分比。</p>
     */
    private BalanceSnapshot fetchWalletBalance(BalanceQueryContext ctx, String apiKey) {
        Optional<String> body = doGet(ctx, BASE_URL + WALLET_BALANCE_PATH, apiKey);
        if (body.isEmpty()) {
            return failed(ctx, "请求失败或非2xx响应");
        }
        try {
            JsonNode root = objectMapper.readTree(body.get());
            JsonNode baseResp = root.path("base_resp");
            int statusCode = baseResp.path("status_code").asInt(0);
            if (statusCode != 0) {
                String statusMsg = baseResp.path("status_msg").asText("");
                log.warn("minimax query_balance failed: status_code={}, status_msg={}", statusCode, statusMsg);
                return failed(ctx, "账户余额查询失败(" + statusCode + "): " + statusMsg);
            }
            JsonNode amountNode = root.path("available_amount");
            if (amountNode.isMissingNode() || amountNode.isNull() || amountNode.asText("").isBlank()) {
                log.warn("minimax query_balance: no available_amount in body={}", body.get());
                return failed(ctx, "响应缺少available_amount");
            }
            BigDecimal amount = new BigDecimal(amountNode.asText().trim());
            String currency = root.path("currency").asText("");
            if (currency.isBlank()) {
                // 官方 CLI：api.minimaxi.com（历史中国站）与 api.minimax.cn 为 CNY；api.minimax.io 为 USD
                currency = BASE_URL.contains("minimax.io") ? "USD" : "CNY";
            }
            return BalanceSnapshot.live(key(), amount, currency, null, null, Instant.now())
                    .withRaw(rawPayload(objectMapper, root));
        } catch (Exception e) {
            log.warn("minimax query_balance parse failed: {}", e.getMessage());
            return failed(ctx, "响应解析失败");
        }
    }

    /**
     * 按量付费余额（Admin API）：GET {@code /v1/admin/balance}，Bearer Admin Key。
     * 响应顶层 {@code available_amount}（字符串，可能为负 = 欠费）、{@code currency}。
     *
     * <p>失败就返回 failed，不以套餐百分比冒充钱包余额。</p>
     */
    private BalanceSnapshot fetchAccountBalance(BalanceQueryContext ctx, String adminKey) {
        Optional<String> body = doGet(ctx, ADMIN_BASE_URL + ADMIN_BALANCE_PATH, adminKey);
        if (body.isEmpty()) {
            return failed(ctx, "请求失败或非2xx响应（MiniMax Admin Key 无效或无 Admin API 权限）");
        }
        try {
            JsonNode root = objectMapper.readTree(body.get());
            JsonNode amountNode = root.path("available_amount");
            if (amountNode.isMissingNode() || amountNode.isNull() || amountNode.asText("").isBlank()) {
                log.warn("minimax quota: no available_amount in admin balance body={}", body.get());
                return failed(ctx, "响应缺少available_amount");
            }
            BigDecimal amount = new BigDecimal(amountNode.asText().trim());
            String currency = root.path("currency").asText("");
            if (currency.isBlank()) {
                currency = "CNY";
            }
            return BalanceSnapshot.live(key(), amount, currency, null, null, Instant.now())
                    .withRaw(rawPayload(objectMapper, root));
        } catch (Exception e) {
            log.warn("minimax admin balance parse failed: {}", e.getMessage());
            return failed(ctx, "响应解析失败");
        }
    }

}
