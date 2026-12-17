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
 * MiniMax 余额查询（两套账户体系）。
 *
 * <p><b>① 按量付费（API Key，金额型）</b>：有两条路（按优先级）：</p>
 * <ul>
 *   <li>配置了 MiniMax <b>Admin API Key</b> 时走官方 Admin API
 *       {@code GET https://api.minimax.cn/v1/admin/balance}，返回 {@code available_amount} /
 *       {@code currency}（可用总额 = 现金 + 通用代金券 + 授信透支额度 - 欠费）；</li>
 *   <li>普通按量付费密钥以 <b>{@code sk-api-}</b> 开头（MiniMax 官方 CLI 的 same 判据
 *       {@code isSecretApiKey}）→ 走 {@code GET https://api.minimaxi.com/account/query_balance}
 *       （Bearer 同一把 API Key），返回 {@code available_amount}（可用余额，已含抵用/授信扣除，
 *       可为负）/ {@code base_resp.status_code}。本轮修复：此前不看密钥前缀，一律打
 *       {@code /v1/token_plan/remains}，按量付费 Key 也被返回了套餐百分比（用户实测 98%）。</li>
 * </ul>
 * <p>金额型：写 {@code amount}/{@code currency}，不写 {@code quotaPercent}。</p>
 *
 * <p><b>② Token Plan / M Plan（订阅，额度型）</b>：非 {@code sk-api-} 密钥（订阅 Key）保留旧口径
 * {@code GET https://api.minimaxi.com/v1/token_plan/remains}，响应 {@code model_remains[]}，
 * 取 {@code model_name="general"} 项，写 {@code quotaPercent}/{@code rawUnit="Token Plan 百分比"}，
 * 不写 amount。<b>这不是按量付费钱包余额</b>——按量付费用户需要到设置页配置 Admin Key。</p>
 *
 * <p>额度两档：{@code current_interval_remaining_percent}
 * （周期内剩余）+ {@code current_weekly_remaining_percent}（周内剩余）。overview 展示
 * 取更紧张一档（两者取小），更贴合「快没了」判断。</p>
 *
 * <p>状态字段为 {@link #STATUS_UNLIMITED}（不限量）时未知剩余百分比，容错为 100%。</p>
 */
@Slf4j
public class MiniMaxBalanceProvider extends AbstractBalanceProvider {

    static final String BASE_URL = "https://api.minimaxi.com";

    /** MiniMax Admin API（按量付费账户余额）主机：官方文档 Base URL。 */
    static final String ADMIN_BASE_URL = "https://api.minimax.cn";

    /** 官方 Admin API「查询账户余额」端点（按量付费钱包，不含资源包 / M Plan）。 */
    static final String ADMIN_BALANCE_PATH = "/v1/admin/balance";

    /** 普通按量付费密钥前缀（官方 CLI isSecretApiKey 判据）：这类 Key 走账户余额接口。 */
    static final String PAYG_KEY_PREFIX = "sk-api-";

    /** 普通按量付费密钥查询账户余额的端点（官方 CLI accountBalanceEndpoint）。 */
    static final String WALLET_BALANCE_PATH = "/account/query_balance";

    /** 窗口状态码：该时段不限量（真实响应实测值，CODE_STYLE §12.2 禁止裸数字比较）。 */
    private static final int STATUS_UNLIMITED = 3;

    /** 不限量窗口的剩余百分比。 */
    private static final BigDecimal FULL_PERCENT = new BigDecimal("100");

    private final ObjectMapper objectMapper = new ObjectMapper();
    /** MiniMax Admin API Key（与推理用 API Key 分开存储；未配置时走旧 Token Plan 百分比）。 */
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
        // ① 配置了 Admin Key ⇒ 按量付费余额（金额型）
        Optional<String> adminKey = adminKeyStore == null ? Optional.empty() : adminKeyStore.resolve();
        if (adminKey.isPresent()) {
            return fetchAccountBalance(ctx, adminKey.get());
        }
        // ② 未配置 Admin Key ⇒ 沿用 Token Plan / M Plan 百分比（仅订阅套餐有意义）
        Optional<String> keyOpt = credentialResolverRegistry.resolve(key());
        if (keyOpt.isEmpty()) {
            return failed(ctx, missingKeyReason());
        }
        String apiKey = keyOpt.get();
        // 按量付费密钥（sk-api-）→ 账户余额（金额型）；订阅密钥才走 Token Plan 百分比。
        if (apiKey.startsWith(PAYG_KEY_PREFIX)) {
            return fetchWalletBalance(ctx, apiKey);
        }
        return fetchTokenPlan(ctx, apiKey);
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

    /** Token Plan / M Plan（订阅密钥）：窗口剩余百分比。 */
    private BalanceSnapshot fetchTokenPlan(BalanceQueryContext ctx, String apiKey) {
        Optional<String> body = doGet(ctx, BASE_URL + "/v1/token_plan/remains", apiKey);
        if (body.isEmpty()) {
            return failed(ctx, "请求失败或非2xx响应");
        }
        try {
            JsonNode root = objectMapper.readTree(body.get());
            JsonNode remains = root.path("model_remains");
            JsonNode general = findGeneral(remains);
            if (general == null) {
                log.warn("minimax quota: no model_remains.general in body={}", body.get());
                return failed(ctx, "响应缺少model_remains.general");
            }
            BigDecimal interval = windowPercent(general,
                    "current_interval_status", "current_interval_remaining_percent");
            BigDecimal weekly = windowPercent(general,
                    "current_weekly_status", "current_weekly_remaining_percent");
            BigDecimal tighter = min(interval, weekly);
            if (tighter == null) {
                log.warn("minimax quota: no remaining percent in body={}", body.get());
                return failed(ctx, "响应缺少剩余百分比");
            }
            return BalanceSnapshot.live(
                    key(), null, null, tighter, "Token Plan 百分比", Instant.now())
                    .withRaw(rawPayload(objectMapper, root));
        } catch (Exception e) {
            log.warn("minimax quota parse failed: {}", e.getMessage());
            return failed(ctx, "响应解析失败");
        }
    }

    /**
     * 按量付费余额（Admin API）：GET {@code /v1/admin/balance}，Bearer Admin Key。
     * 响应顶层 {@code available_amount}（字符串，可能为负 = 欠费）、{@code currency}。
     *
     * <p>Admin Key 已配置时不回退 Token Plan 百分比：失败就返回 failed，不拿「套餐百分比」
     * 冒充「钱包余额」。</p>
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

    /**
     * 单档剩余百分比：状态字段为 {@link #STATUS_UNLIMITED} 表示该档不限量 → 100%；
     * 否则读 percent 字段。真实状态字段为 {@code current_interval_status} /
     * {@code current_weekly_status}（真机核对，非顶层 {@code status}）。
     */
    private BigDecimal windowPercent(JsonNode general, String statusField, String percentField) {
        if (general.path(statusField).asInt(0) == STATUS_UNLIMITED) {
            return FULL_PERCENT;
        }
        return parsePercent(general.path(percentField));
    }

    private JsonNode findGeneral(JsonNode remains) {
        if (!remains.isArray()) {
            return null;
        }
        for (JsonNode node : remains) {
            if ("general".equals(node.path("model_name").asText())) {
                return node;
            }
        }
        return null;
    }

    private BigDecimal parsePercent(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            return new BigDecimal(node.asText());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private BigDecimal min(BigDecimal a, BigDecimal b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.compareTo(b) <= 0 ? a : b;
    }
}
