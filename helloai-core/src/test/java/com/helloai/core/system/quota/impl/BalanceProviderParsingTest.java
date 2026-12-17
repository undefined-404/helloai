package com.helloai.core.system.quota.impl;

import com.helloai.core.system.quota.BalanceQueryContext;
import com.helloai.core.system.quota.BalanceSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 4 个 provider 的响应解析单测（G-026 Q-9）。
 *
 * <p>冻结设计 §2.1 / §2.2 的真实响应结构与取数口径：金额型写 amount、额度型写
 * quotaPercent（不换算金额）、取不到时返回 {@code failed(reason)} 而非回填 0。
 * 通过子类覆写 {@code doGet} 注入固定响应体，**不触网、确定性纯函数验证**。</p>
 */
@DisplayName("G-026 余额 provider 解析")
class BalanceProviderParsingTest {

    private static final BalanceQueryContext CTX = new BalanceQueryContext("x", 5000);

    /** 所有 key 都解析成功（区分 vault / sys_config 由注册表内部路由，这里两者都通）。 */
    private static BalanceCredentialResolverRegistry resolvable(String value) {
        PlatformApiKeyResolver platformKey = mock(PlatformApiKeyResolver.class);
        WebSearchApiKeyResolver webSearch = mock(WebSearchApiKeyResolver.class);
        when(platformKey.resolve(anyString())).thenReturn(Optional.of(value));
        when(webSearch.resolve(anyString())).thenReturn(Optional.of(value));
        return new BalanceCredentialResolverRegistry(platformKey, webSearch);
    }

    private static BalanceCredentialResolverRegistry missing() {
        PlatformApiKeyResolver platformKey = mock(PlatformApiKeyResolver.class);
        WebSearchApiKeyResolver webSearch = mock(WebSearchApiKeyResolver.class);
        when(platformKey.resolve(anyString())).thenReturn(Optional.empty());
        when(webSearch.resolve(anyString())).thenReturn(Optional.empty());
        return new BalanceCredentialResolverRegistry(platformKey, webSearch);
    }

    /** 覆写 doGet 返回固定响应体（null 表示网络/非2xx 失败）。 */
    static class StubDeepSeek extends DeepSeekBalanceProvider {
        private final String body;
        StubDeepSeek(BalanceCredentialResolverRegistry r, String body) { super(r); this.body = body; }
        @Override protected Optional<String> doGet(BalanceQueryContext ctx, String url, String bearerKey) {
            return Optional.ofNullable(body);
        }
    }

    static class StubMoonshot extends MoonshotBalanceProvider {
        private final String body;
        StubMoonshot(BalanceCredentialResolverRegistry r, String body) { super(r); this.body = body; }
        @Override protected Optional<String> doGet(BalanceQueryContext ctx, String url, String bearerKey) {
            return Optional.ofNullable(body);
        }
    }

    static class StubMiniMax extends MiniMaxBalanceProvider {
        private final String body;
        private final List<String> urls = new ArrayList<>();
        StubMiniMax(BalanceCredentialResolverRegistry r, String body) {
            this(r, body, emptyAdminStore());
        }
        StubMiniMax(BalanceCredentialResolverRegistry r, String body, MiniMaxAdminKeyStore adminStore) {
            super(r, adminStore);
            this.body = body;
        }
        private static MiniMaxAdminKeyStore emptyAdminStore() {
            MiniMaxAdminKeyStore store = mock(MiniMaxAdminKeyStore.class);
            when(store.resolve()).thenReturn(Optional.empty());
            return store;
        }
        @Override protected Optional<String> doGet(BalanceQueryContext ctx, String url, String bearerKey) {
            urls.add(url);
            return Optional.ofNullable(body);
        }
    }

    private static MiniMaxAdminKeyStore adminStore(String key) {
        MiniMaxAdminKeyStore store = mock(MiniMaxAdminKeyStore.class);
        when(store.resolve()).thenReturn(Optional.of(key));
        return store;
    }

    static class StubXiaomi extends XiaomiBalanceProvider {
        private final String body;
        StubXiaomi(BalanceCredentialResolverRegistry r, String body) { super(r); this.body = body; }
        @Override protected Optional<String> doGet(BalanceQueryContext ctx, String url, String bearerKey) {
            return Optional.ofNullable(body);
        }
    }

    /** 按调用次序返回不同响应，用于验证博查主域失败→回落备域。 */
    static class StubBocha extends BochaBalanceProvider {
        private final List<Optional<String>> responses;
        private final List<String> urls = new ArrayList<>();
        private int idx = 0;
        StubBocha(BalanceCredentialResolverRegistry r, Optional<String>... responses) {
            super(r);
            this.responses = List.of(responses);
        }
        @Override protected Optional<String> doGet(BalanceQueryContext ctx, String url, String bearerKey) {
            urls.add(url);
            return responses.get(Math.min(idx++, responses.size() - 1));
        }
    }

    @Nested
    @DisplayName("DeepSeek（金额型，取 total_balance）")
    class DeepSeek {

        @Test
        @DisplayName("正常响应 → 取 total_balance + CNY，不写 quotaPercent")
        void parsesAmount() {
            String json = "{\"is_available\":true,\"balance_infos\":[{\"currency\":\"CNY\","
                    + "\"total_balance\":\"42.63\",\"granted_balance\":\"0.00\",\"topped_up_balance\":\"42.63\"}]}";
            BalanceSnapshot s = new StubDeepSeek(resolvable("sk"), json).fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.amount()).isEqualByComparingTo("42.63");
            assertThat(s.currency()).isEqualTo("CNY");
            assertThat(s.quotaPercent()).isNull();
            assertThat(s.source()).isEqualTo(BalanceSnapshot.Source.LIVE);
        }

        @Test
        @DisplayName("缺 balance_infos → failed，不回填 0")
        void failsWhenNoInfos() {
            BalanceSnapshot s = new StubDeepSeek(resolvable("sk"), "{\"is_available\":true}").fetch(CTX);

            assertThat(s.available()).isFalse();
            assertThat(s.amount()).isNull();
            assertThat(s.error()).contains("balance_infos");
        }

        @Test
        @DisplayName("HTTP 失败（doGet 空）→ failed")
        void failsOnTransportError() {
            BalanceSnapshot s = new StubDeepSeek(resolvable("sk"), null).fetch(CTX);
            assertThat(s.available()).isFalse();
            assertThat(s.error()).contains("请求失败");
        }

        @Test
        @DisplayName("无凭据 → failed(未配置API Key)")
        void failsWhenNoKey() {
            BalanceSnapshot s = new StubDeepSeek(missing(), "{}").fetch(CTX);
            assertThat(s.available()).isFalse();
            assertThat(s.error()).contains("未配置API Key");
        }
    }

    @Nested
    @DisplayName("Moonshot（金额型，取 available_balance）")
    class Moonshot {

        @Test
        @DisplayName("正常响应 → 取 available_balance")
        void parsesAmount() {
            String json = "{\"code\":0,\"scode\":\"0\",\"status\":true,\"data\":{"
                    + "\"available_balance\":14.94,\"voucher_balance\":0,\"cash_balance\":14.94,\"currency\":\"CNY\"}}";
            BalanceSnapshot s = new StubMoonshot(resolvable("sk"), json).fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.amount()).isEqualByComparingTo("14.94");
            assertThat(s.currency()).isEqualTo("CNY");
            assertThat(s.quotaPercent()).isNull();
        }

        @Test
        @DisplayName("空 data → available_balance 缺省 0 → 记为 0 金额（合法零余额）")
        void zeroWhenMissingField() {
            BalanceSnapshot s = new StubMoonshot(resolvable("sk"), "{\"code\":0,\"data\":{}}").fetch(CTX);
            // 字段缺省按 0 解析（该供应商契约 data.available_balance 恒在；缺省即 0 元）
            assertThat(s.available()).isTrue();
            assertThat(s.amount()).isEqualByComparingTo(BigDecimal.ZERO);
        }
    }

    @Nested
    @DisplayName("MiniMax（额度型，百分比不换算金额）")
    class MiniMax {

        @Test
        @DisplayName("general 两项百分比 → 取更紧张一档；amount 恒为 null，rawUnit=百分比")
        void takesTighterPercent() {
            String json = "{\"base_resp\":{\"status_code\":0},\"model_remains\":[{"
                    + "\"model_name\":\"general\","
                    + "\"current_interval_status\":1,"
                    + "\"current_interval_remaining_percent\":80,"
                    + "\"current_weekly_status\":1,"
                    + "\"current_weekly_remaining_percent\":55}]}";
            BalanceSnapshot s = new StubMiniMax(resolvable("sk"), json).fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.amount()).isNull();
            assertThat(s.quotaPercent()).isEqualByComparingTo("55");
            assertThat(s.rawUnit()).isEqualTo("Token Plan 百分比");
        }

        @Test
        @DisplayName("两档 status==3（不限量）→ 100%")
        void unlimitedAsHundred() {
            String json = "{\"model_remains\":[{\"model_name\":\"general\","
                    + "\"current_interval_status\":3,\"current_weekly_status\":3}]}";
            BalanceSnapshot s = new StubMiniMax(resolvable("sk"), json).fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.quotaPercent()).isEqualByComparingTo("100");
        }

        @Test
        @DisplayName("仅周期档不限量(status=3)、周档有百分比 → 取周档真实百分比")
        void unlimitedIntervalUsesWeekly() {
            String json = "{\"model_remains\":[{\"model_name\":\"general\","
                    + "\"current_interval_status\":3,"
                    + "\"current_weekly_status\":1,"
                    + "\"current_weekly_remaining_percent\":40}]}";
            BalanceSnapshot s = new StubMiniMax(resolvable("sk"), json).fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.quotaPercent()).isEqualByComparingTo("40");
        }

        @Test
        @DisplayName("两档均无百分比、也非不限量 → failed（不写 available=true 空值）")
        void failsWhenNoPercent() {
            String json = "{\"model_remains\":[{\"model_name\":\"general\","
                    + "\"current_interval_status\":1,\"current_weekly_status\":1}]}";
            BalanceSnapshot s = new StubMiniMax(resolvable("sk"), json).fetch(CTX);

            assertThat(s.available()).isFalse();
            assertThat(s.error()).contains("剩余百分比");
        }

        @Test
        @DisplayName("缺 general 项 → failed")
        void failsWhenNoGeneral() {
            String json = "{\"model_remains\":[{\"model_name\":\"video\",\"current_interval_status\":1}]}";
            BalanceSnapshot s = new StubMiniMax(resolvable("sk"), json).fetch(CTX);

            assertThat(s.available()).isFalse();
            assertThat(s.error()).contains("model_remains.general");
        }

        @Test
        @DisplayName("配置了 Admin Key ⇒ 走 Admin API 按量付费余额，取 available_amount（金额型，无 quotaPercent）")
        void adminKeyUsesPayAsYouGoBalance() {
            String json = "{\"group_id\":\"1900000000000000001\",\"available_amount\":\"152.35\","
                    + "\"cash_balance\":\"102.35\",\"voucher_balance\":\"20.00\","
                    + "\"overdraft_limit\":\"30.00\",\"owed_amount\":\"0.00\","
                    + "\"currency\":\"CNY\",\"balance_as_of\":1793548800}";
            StubMiniMax p = new StubMiniMax(resolvable("sk"), json, adminStore("admin-key"));

            BalanceSnapshot s = p.fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.amount()).isEqualByComparingTo("152.35");
            assertThat(s.currency()).isEqualTo("CNY");
            assertThat(s.quotaPercent()).isNull();
            assertThat(p.urls).containsExactly("https://api.minimax.cn/v1/admin/balance");
        }

        @Test
        @DisplayName("欠费（available_amount 为负）照实返回，不伪装成 0")
        void adminNegativeBalanceReportedAsIs() {
            String json = "{\"available_amount\":\"-7.30\",\"currency\":\"CNY\"}";
            StubMiniMax p = new StubMiniMax(resolvable("sk"), json, adminStore("admin-key"));

            BalanceSnapshot s = p.fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.amount()).isEqualByComparingTo("-7.30");
        }

        @Test
        @DisplayName("Admin Key 已配置但调用失败 ⇒ failed，不回退 Token Plan 百分比")
        void adminFailureDoesNotFallbackToPercent() {
            StubMiniMax p = new StubMiniMax(resolvable("sk"), null, adminStore("admin-key"));

            BalanceSnapshot s = p.fetch(CTX);

            assertThat(s.available()).isFalse();
            assertThat(s.quotaPercent()).isNull();
            assertThat(s.error()).contains("Admin");
            assertThat(p.urls).containsExactly("https://api.minimax.cn/v1/admin/balance");
        }

        @Test
        @DisplayName("Admin 响应缺 available_amount ⇒ failed，不回填 0")
    void adminMissingAmountFails() {
            StubMiniMax p = new StubMiniMax(resolvable("sk"),
                    "{\"currency\":\"CNY\",\"cash_balance\":\"1.00\"}", adminStore("admin-key"));

            BalanceSnapshot s = p.fetch(CTX);

        assertThat(s.available()).isFalse();
        assertThat(s.error()).contains("available_amount");
    }

    @Test
    @DisplayName("按量付费密钥 sk-api- → 走 /account/query_balance，取 available_amount（金额型，不再显示百分比）")
    void paygApiKeyUsesWalletBalance() {
        String json = "{\"available_amount\":\"12.34\",\"cash_balance\":\"10.00\","
                + "\"voucher_balance\":\"2.34\",\"credit_balance\":\"0.00\",\"owed_amount\":\"0.00\","
                + "\"base_resp\":{\"status_code\":0,\"status_msg\":\"success\"}}";
        StubMiniMax p = new StubMiniMax(resolvable("sk-api-abcdef123456"), json);

        BalanceSnapshot s = p.fetch(CTX);

        assertThat(s.available()).isTrue();
        assertThat(s.amount()).isEqualByComparingTo("12.34");
        assertThat(s.currency()).isEqualTo("CNY");
        assertThat(s.quotaPercent()).isNull();
        assertThat(p.urls).containsExactly("https://api.minimaxi.com/account/query_balance");
    }

    @Test
    @DisplayName("按量付费密钥：负余额（欠费）照实返回，不冒充查询失败")
    void paygNegativeBalanceReportedAsIs() {
        String json = "{\"available_amount\":\"-3.20\",\"base_resp\":{\"status_code\":0}}";
        StubMiniMax p = new StubMiniMax(resolvable("sk-api-abcdef"), json);

        BalanceSnapshot s = p.fetch(CTX);

        assertThat(s.available()).isTrue();
        assertThat(s.amount()).isEqualByComparingTo("-3.20");
        assertThat(s.quotaPercent()).isNull();
    }

    @Test
    @DisplayName("按量付费钱包：base_resp.status_code 非 0（如 1004 not authorized）→ failed，不当作成功")
    void paygNonZeroStatusFails() {
        String json = "{\"base_resp\":{\"status_code\":1004,\"status_msg\":\"not authorized\"}}";
        StubMiniMax p = new StubMiniMax(resolvable("sk-api-abcdef"), json);

        BalanceSnapshot s = p.fetch(CTX);

        assertThat(s.available()).isFalse();
        assertThat(s.error()).contains("1004").contains("not authorized");
    }

    @Test
    @DisplayName("按量付费钱包：缺 available_amount → failed（不回填 0）")
    void paygMissingAmountFails() {
        String json = "{\"cash_balance\":\"1.00\",\"base_resp\":{\"status_code\":0}}";
        StubMiniMax p = new StubMiniMax(resolvable("sk-api-abcdef"), json);

        BalanceSnapshot s = p.fetch(CTX);

        assertThat(s.available()).isFalse();
        assertThat(s.error()).contains("available_amount");
    }
    }

    @Nested
    @DisplayName("博查（金额型，主域失败回落备域）")
    class Bocha {

        @Test
        @DisplayName("主域正常 → 取 data.remaining（单位：元）")
        void parsesAmount() {
            String json = "{\"code\":0,\"data\":{\"remaining\":50.50}}";
            StubBocha p = new StubBocha(resolvable("sk"), Optional.of(json));

            BalanceSnapshot s = p.fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.amount()).isEqualByComparingTo("50.50");
            assertThat(s.quotaPercent()).isNull();
            assertThat(p.urls).hasSize(1);
        }

        @Test
        @DisplayName("主域失败 → 回落备域成功")
        void fallsBackToSecondDomain() {
            String json = "{\"code\":0,\"data\":{\"remaining\":12.00}}";
            StubBocha p = new StubBocha(resolvable("sk"), Optional.empty(), Optional.of(json));

            BalanceSnapshot s = p.fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.amount()).isEqualByComparingTo("12.00");
            assertThat(p.urls).hasSize(2);
            assertThat(p.urls.get(0)).contains("api.bochaai.com");
            assertThat(p.urls.get(1)).contains("api.bocha.cn");
        }

        @Test
        @DisplayName("两域均失败 → failed，不回填 0")
        void failsWhenBothDomainsFail() {
            StubBocha p = new StubBocha(resolvable("sk"), Optional.empty(), Optional.empty());
            BalanceSnapshot s = p.fetch(CTX);

            assertThat(s.available()).isFalse();
            assertThat(s.amount()).isNull();
            assertThat(s.error()).contains("请求失败");
        }

        @Test
        @DisplayName("响应缺 data.remaining → failed")
        void failsWhenNoRemaining() {
            StubBocha p = new StubBocha(resolvable("sk"), Optional.of("{\"code\":0,\"data\":{}}"));
            BalanceSnapshot s = p.fetch(CTX);

            assertThat(s.available()).isFalse();
            assertThat(s.error()).contains("data.remaining");
        }
    }

    @Nested
    @DisplayName("小米 MiMo（金额型，取 total_available）")
    class Xiaomi {

        @Test
        @DisplayName("官方响应 → 取 balance_infos[0].total_available + currency，不写 quotaPercent")
        void parsesAmount() {
            String json = "{\"object\":\"balance\",\"is_available\":true,\"balance_infos\":[{"
                    + "\"currency\":\"CNY\",\"cash_balance\":\"100.50\",\"gift_balance\":\"20.00\","
                    + "\"frozen_balance\":\"0.00\",\"credit_limit\":\"500.00\","
                    + "\"credit_available\":\"380.00\",\"total_available\":\"500.50\"}]}";
            BalanceSnapshot s = new StubXiaomi(resolvable("sk"), json).fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.amount()).isEqualByComparingTo("500.50");
            assertThat(s.currency()).isEqualTo("CNY");
            assertThat(s.quotaPercent()).isNull();
            assertThat(s.source()).isEqualTo(BalanceSnapshot.Source.LIVE);
        }

        @Test
        @DisplayName("total_available=0.00（is_available=false）→ 查询成功的合法零余额，不判失败")
        void zeroBalanceIsValid() {
            String json = "{\"object\":\"balance\",\"is_available\":false,\"balance_infos\":[{"
                    + "\"currency\":\"CNY\",\"total_available\":\"0.00\"}]}";
            BalanceSnapshot s = new StubXiaomi(resolvable("sk"), json).fetch(CTX);

            assertThat(s.available()).isTrue();
            assertThat(s.amount()).isEqualByComparingTo("0.00");
        }

        @Test
        @DisplayName("缺 balance_infos → failed，不回填 0")
        void failsWhenNoInfos() {
            BalanceSnapshot s = new StubXiaomi(resolvable("sk"), "{\"object\":\"balance\"}").fetch(CTX);

            assertThat(s.available()).isFalse();
            assertThat(s.amount()).isNull();
            assertThat(s.error()).contains("balance_infos");
        }

        @Test
        @DisplayName("缺 total_available → failed，不回填 0")
        void failsWhenNoTotal() {
            String json = "{\"balance_infos\":[{\"currency\":\"CNY\",\"cash_balance\":\"1.00\"}]}";
            BalanceSnapshot s = new StubXiaomi(resolvable("sk"), json).fetch(CTX);

            assertThat(s.available()).isFalse();
            assertThat(s.error()).contains("total_available");
        }

        @Test
        @DisplayName("HTTP 失败（doGet 空）→ failed")
        void failsOnTransportError() {
            BalanceSnapshot s = new StubXiaomi(resolvable("sk"), null).fetch(CTX);

            assertThat(s.available()).isFalse();
            assertThat(s.error()).contains("请求失败");
        }

        @Test
        @DisplayName("无凭据 → failed(未配置API Key)")
        void failsWhenNoKey() {
            BalanceSnapshot s = new StubXiaomi(missing(), "{}").fetch(CTX);

            assertThat(s.available()).isFalse();
            assertThat(s.error()).contains("未配置API Key");
        }
    }
}
