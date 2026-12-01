package com.helloai.core.planner.assistant.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.core.planner.entity.RequirementMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 工作台「转任务」勾选：空 / 未知 id 拒绝；命中按会话顺序返回。 */
@DisplayName("工作台转任务消息勾选（G-059）")
class AssistantSeedSelectionTest {

    private static RequirementMessage message(long id, String content) {
        RequirementMessage m = new RequirementMessage();
        m.setId(id);
        m.setRole("user");
        m.setContent(content);
        return m;
    }

    private static final List<RequirementMessage> ALL = List.of(
            message(1L, "第一句"), message(2L, "第二句"), message(3L, "第三句"));

    @Test
    @DisplayName("★显式空数组 ⇒ 400（至少选一条）")
    void emptyIsRejected() {
        assertThatThrownBy(() -> AssistantChatServiceImpl.selectMessagesForSeed(ALL, List.of()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("至少选择");
    }

    @Test
    @DisplayName("★未知 / 跨会话 id ⇒ 400")
    void unknownIsRejected() {
        assertThatThrownBy(() -> AssistantChatServiceImpl.selectMessagesForSeed(ALL, List.of(1L, 9L)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不属于当前助理会话");
    }

    @Test
    @DisplayName("命中按会话顺序返回（请求顺序不影响），且去重")
    void picksInConversationOrder() {
        List<RequirementMessage> picked = AssistantChatServiceImpl.selectMessagesForSeed(
                ALL, List.of(3L, 1L, 3L));
        assertThat(picked).extracting(RequirementMessage::getId).containsExactly(1L, 3L);
    }
}