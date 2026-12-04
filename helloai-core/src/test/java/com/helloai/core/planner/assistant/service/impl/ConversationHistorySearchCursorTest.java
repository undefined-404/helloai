package com.helloai.core.planner.assistant.service.impl;

import com.helloai.common.base.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PA-18 历史对话检索的纯函数（游标 / 词面转义 / 查询词归一）。
 *
 * <p>游标是分页的唯一定位依据：解码静默退回第一页会让「加载更多」悄悄重放旧数据，
 * 因此非法游标必须显式 400；ILIKE 转义漏一项，用户搜 `%`/`_` 就会变成通配查询。</p>
 */
@DisplayName("PA-18 历史对话检索：游标与 ILIKE 转义")
class ConversationHistorySearchCursorTest {

    @Test
    @DisplayName("游标编解码往返：时间（含纳秒）与 id 不丢失")
    void cursorRoundTripKeepsTimeAndId() {
        OffsetDateTime time = OffsetDateTime.of(2026, 12, 4, 13, 12, 5, 123_456_789, ZoneOffset.UTC);

        String cursor = ConversationHistorySearchServiceImpl.encodeCursor(time, 2128140204493254657L);
        ConversationHistorySearchServiceImpl.Cursor decoded =
                ConversationHistorySearchServiceImpl.decodeCursor(cursor);

        assertThat(decoded.time()).isEqualTo(time);
        assertThat(decoded.id()).isEqualTo(2128140204493254657L);
        // URL 安全字母表：不含 + / =，可直接放进查询串
        assertThat(cursor).doesNotContain("+", "/", "=");
    }

    @Test
    @DisplayName("空游标 = 第一页，不抛错")
    void blankCursorMeansFirstPage() {
        assertThat(ConversationHistorySearchServiceImpl.decodeCursor(null)).isNull();
        assertThat(ConversationHistorySearchServiceImpl.decodeCursor("  ")).isNull();
    }

    @Test
    @DisplayName("非法游标显式 400，绝不静默退回第一页")
    void invalidCursorIsRejected() {
        assertInvalid("not-base64!!");
        assertInvalid(Base64.getUrlEncoder().withoutPadding().encodeToString("no-separator".getBytes()));
        assertInvalid(Base64.getUrlEncoder().withoutPadding().encodeToString("2026-12-04T13:12:05Z|".getBytes()));
        assertInvalid(Base64.getUrlEncoder().withoutPadding().encodeToString("bad-time|123".getBytes()));
        assertInvalid(Base64.getUrlEncoder().withoutPadding().encodeToString("2026-12-04T13:12:05Z|not-a-number".getBytes()));
    }

    private static void assertInvalid(String cursor) {
        assertThatThrownBy(() -> ConversationHistorySearchServiceImpl.decodeCursor(cursor))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getCode()).isEqualTo(400));
    }

    @Test
    @DisplayName("ILIKE 转义：反斜杠先转，% 与 _ 变成字面量")
    void escapeLikeTurnsWildcardsIntoLiterals() {
        assertThat(ConversationHistorySearchServiceImpl.escapeLike("100%"))
                .isEqualTo("100\\%");
        assertThat(ConversationHistorySearchServiceImpl.escapeLike("a_b"))
                .isEqualTo("a\\_b");
        // 输入本身含反斜杠：必须先转义，否则后面的 \% 会被当成「转义已经发生」
        assertThat(ConversationHistorySearchServiceImpl.escapeLike("a\\b%"))
                .isEqualTo("a\\\\b\\%");
    }

    @Test
    @DisplayName("查询词归一：trim 后按 100 码点截断；空/空白 = 最近列表路径")
    void normalizeQueryTrimsAndTruncates() {
        assertThat(ConversationHistorySearchServiceImpl.normalizeQuery(null)).isEmpty();
        assertThat(ConversationHistorySearchServiceImpl.normalizeQuery("   ")).isEmpty();
        assertThat(ConversationHistorySearchServiceImpl.normalizeQuery("  报销  ")).isEqualTo("报销");

        String longQuery = "甲".repeat(150);
        String normalized = ConversationHistorySearchServiceImpl.normalizeQuery(longQuery);
        assertThat(normalized).hasSize(100);
        assertThat(ConversationHistorySearchServiceImpl.normalizeQuery("日志排查")).isEqualTo("日志排查");
    }

    @Test
    @DisplayName("截断按码点：emoji 不会被切成半个代理对")
    void truncateNeverSplitsSurrogatePair() {
        String emoji = "😀"; // 1 码点 / 2 个 UTF-16 单元
        String raw = emoji.repeat(150);

        String truncated = ConversationHistorySearchServiceImpl.truncateByCodePoints(raw, 100);

        assertThat(truncated.codePointCount(0, truncated.length())).isEqualTo(100);
        assertThat(truncated).isEqualTo(emoji.repeat(100)); // 完整保留前 100 个 emoji，而不是 100 个单元
        assertThat(ConversationHistorySearchServiceImpl.normalizeQuery(raw))
                .hasSize(200); // 100 码点 × 2 单元
    }
}
