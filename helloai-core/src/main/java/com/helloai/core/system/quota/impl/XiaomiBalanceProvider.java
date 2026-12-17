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
 * 小米 MiMo 余额查询（金额型）。
 *
 * <p>端点 {@code GET https://api.xiaomimimo.com/v1/platform/balance}（官方「查询账号余额」文档，
 * 2026-11-03 上线），与聊天共用普通 API Key（{@code sk-}，Bearer 鉴权）。响应
 * {@code balance_infos[]} 取第一项：{@code total_available} 是总可用余额（现金 + 赠金 + 可用授信，
 * 已加回冻结部分），{@code currency} 为币种。</p>
 *
 * <p>{@code is_available=false} 表示账户没有可用余额（余额为 0），是「查询成功的零余额」，
 * 不是查询失败；不因它返回 failed，也不回填伪造数值。</p>
 */
@Slf4j
public class XiaomiBalanceProvider extends AbstractBalanceProvider {

    static final String BASE_URL = "https://api.xiaomimimo.com";

    /** 官方文档「查询账号余额」端点。 */
    static final String BALANCE_PATH = "/v1/platform/balance";

    private final ObjectMapper objectMapper = new ObjectMapper();

    public XiaomiBalanceProvider(BalanceCredentialResolverRegistry resolverRegistry) {
        super(resolverRegistry);
    }

    @Override
    public String key() {
        return "xiaomi";
    }

    @Override
    public boolean supports(BalanceQueryContext ctx) {
        return credentialResolverRegistry.resolve(key()).isPresent();
    }

    @Override
    public BalanceSnapshot fetch(BalanceQueryContext ctx) {
        Optional<String> keyOpt = credentialResolverRegistry.resolve(key());
        if (keyOpt.isEmpty()) {
            return failed(ctx, missingKeyReason());
        }
        Optional<String> body = doGet(ctx, BASE_URL + BALANCE_PATH, keyOpt.get());
        if (body.isEmpty()) {
            return failed(ctx, "请求失败或非2xx响应");
        }
        try {
            JsonNode root = objectMapper.readTree(body.get());
            JsonNode infos = root.path("balance_infos");
            if (!infos.isArray() || infos.size() == 0) {
                log.warn("xiaomi quota: no balance_infos in body={}", body.get());
                return failed(ctx, "响应缺少balance_infos");
            }
            JsonNode first = infos.get(0);
            JsonNode totalNode = first.path("total_available");
            if (totalNode.isMissingNode() || totalNode.isNull() || totalNode.asText("").isBlank()) {
                log.warn("xiaomi quota: no total_available in body={}", body.get());
                return failed(ctx, "响应缺少total_available");
            }
            BigDecimal total = new BigDecimal(totalNode.asText().trim());
            String currency = first.path("currency").asText("");
            if (currency.isBlank()) {
                currency = "CNY";
            }
            return BalanceSnapshot.live(key(), total, currency, null, null, Instant.now())
                    .withRaw(rawPayload(objectMapper, root));
        } catch (Exception e) {
            log.warn("xiaomi quota parse failed: {}", e.getMessage());
            return failed(ctx, "响应解析失败");
        }
    }
}
