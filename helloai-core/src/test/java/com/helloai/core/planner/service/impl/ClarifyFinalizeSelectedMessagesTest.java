package com.helloai.core.planner.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.core.planner.entity.RequirementMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 转任务消息级选择的口径：null=旧前端全选；空/未知 id 在 CAS 之前就被拒。 */
@DisplayName("转任务消息级选择（G-059）")
class ClarifyFinalizeSelectedMessagesTest {

    private static RequirementMessage message(long id) {
        RequirementMessage m = new RequirementMessage();
        m.setId(id);
        m.setConversationId(9L);
        return m;
    }

    @Test
    @DisplayName("null（旧前端未传）⇒ 返回 null，不落 sourceMessageIds")
    void nullMeansLegacySelectAll() {
        assertThat(ClarifyFinalizeServiceImpl.normalizeSelectedMessageIds(
                List.of(message(1L)), null)).isNull();
    }

    @Test
    @DisplayName("★显式空数组 ⇒ 400（至少选一条）")
    void emptyIsRejected() {
        assertThatThrownBy(() -> ClarifyFinalizeServiceImpl.normalizeSelectedMessageIds(
                List.of(message(1L)), List.of()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("至少选择一条");
    }

    @Test
    @DisplayName("★跨会话 / 不存在的消息 id ⇒ 400（防越权引用）")
    void unknownIdIsRejected() {
        assertThatThrownBy(() -> ClarifyFinalizeServiceImpl.normalizeSelectedMessageIds(
                List.of(message(1L)), List.of(1L, 2L)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不属于当前会话");
    }

    @Test
    @DisplayName("合法选择保序去重")
    void keepsOrderAndDeduplicates() {
        List<Long> result = ClarifyFinalizeServiceImpl.normalizeSelectedMessageIds(
                List.of(message(1L), message(2L), message(3L)),
                List.of(3L, 1L, 3L));
        assertThat(result).containsExactly(3L, 1L);
    }
}