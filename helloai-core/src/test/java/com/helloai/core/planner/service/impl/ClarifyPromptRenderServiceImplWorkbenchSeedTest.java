package com.helloai.core.planner.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.planner.assistant.service.ConversationContextStateService;
import com.helloai.core.planner.attachment.ChatAttachmentPromptRenderer;
import com.helloai.core.planner.clarify.ClarifyReplyParser;
import com.helloai.core.planner.clarify.SystemTimeContextBuilder;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.entity.RequirementMessage;
import com.helloai.core.planner.memory.service.LongTermMemoryService;
import com.helloai.core.planner.picker.PlannerAgentPicker;
import com.helloai.core.planner.service.ChatAttachmentService;
import com.helloai.core.planner.service.ClarifyCommandSearchService;
import com.helloai.core.planner.service.RequirementConversationService;
import com.helloai.core.planner.service.RequirementMessageService;
import com.helloai.core.task.service.TaskTimelineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * `SP-15` 工作台转任务充分性分流渲染单测。
 *
 * <p>锁四条判据：①非派生会话渲染「不适用」；②勾选清楚的种子样本首轮提示可直接 final；
 * ③仅 1 条且极短 ⇒ `mustClarify=true` 且禁止 final；④已过首轮不再强制，mustClarify 不得复活。</p>
 */
@DisplayName("ClarifyPromptRenderServiceImpl 工作台转任务分流（SP-15）")
class ClarifyPromptRenderServiceImplWorkbenchSeedTest {

    private static final Long CONVERSATION_ID = 42L;

    private RequirementMessageService messageService;
    private RequirementConversationService conversationService;
    private ChatAttachmentService chatAttachmentService;
    private ClarifyPromptRenderServiceImpl renderService;

    @BeforeEach
    void setUp() {
        messageService = mock(RequirementMessageService.class);
        conversationService = mock(RequirementConversationService.class);
        chatAttachmentService = mock(ChatAttachmentService.class);

        renderService = new ClarifyPromptRenderServiceImpl(
                messageService,
                conversationService,
                mock(LongTermMemoryService.class),
                new SystemTimeContextBuilder(),
                mock(TaskTimelineService.class),
                mock(PlatformAgentExecutionService.class),
                mock(PlannerAgentPicker.class),
                new ClarifyReplyParser(new ObjectMapper()),
                mock(ClarifyCommandSearchService.class),
                mock(ConversationContextStateService.class),
                new ChatAttachmentPromptRenderer(chatAttachmentService));
    }

    @Test
    @DisplayName("① 非派生会话 ⇒ 渲染「不适用」，不出现分流硬约束")
    void nonDerivedConversation_rendersNotApplicable() {
        when(conversationService.getById(CONVERSATION_ID)).thenReturn(null);
        when(messageService.listByConversation(CONVERSATION_ID)).thenReturn(messages(user("普通澄清")));
        when(chatAttachmentService.listByConversation(CONVERSATION_ID)).thenReturn(List.of());

        String prompt = renderService.renderClarifyPrompt(CONVERSATION_ID, null);

        assertThat(prompt).contains("本节分流规则不适用");
        assertThat(prompt).doesNotContain("{{WORKBENCH_SEED_CONTEXT}}");
        assertThat(prompt).doesNotContain("mustClarify=true");
    }

    @Test
    @DisplayName("② 勾选 3 条且种子充分 ⇒ 首轮提示「直接产出 final」，不触发 mustClarify")
    void selectedRichSeed_guidesToFinal() {
        when(conversationService.getById(CONVERSATION_ID)).thenReturn(derived(List.of(11L, 12L, 13L)));
        String seed = "以下是我和助理此前的对话（我勾选的部分），请据此帮我创建一个任务需求：\n"
                + "- user：" + "做一个后台登录页，支持邮箱密码与找回密码，权限只允许内部员工；".repeat(6);
        when(messageService.listByConversation(CONVERSATION_ID)).thenReturn(messages(user(seed)));
        when(chatAttachmentService.listByConversation(CONVERSATION_ID)).thenReturn(List.of());

        String prompt = renderService.renderClarifyPrompt(CONVERSATION_ID, null);

        assertThat(prompt).contains("来源=勾选消息");
        assertThat(prompt).contains("selectedCount=3");
        assertThat(prompt).contains("直接产出 final");
        assertThat(prompt).doesNotContain("mustClarify=true");
    }

    @Test
    @DisplayName("③ 仅勾选 1 条且种子极短 ⇒ mustClarify=true，本轮禁止 final")
    void singleShortSelection_forcesClarify() {
        when(conversationService.getById(CONVERSATION_ID)).thenReturn(derived(List.of(11L)));
        when(messageService.listByConversation(CONVERSATION_ID))
                .thenReturn(messages(user("以下是我和助理此前的对话（我勾选的部分）：\n- user：做个登录页")));
        when(chatAttachmentService.listByConversation(CONVERSATION_ID)).thenReturn(List.of());

        String prompt = renderService.renderClarifyPrompt(CONVERSATION_ID, null);

        assertThat(prompt).contains("selectedCount=1");
        assertThat(prompt).contains("mustClarify=true");
        assertThat(prompt).contains("不得**产出 final");
    }

    @Test
    @DisplayName("④ 已有 assistant 回复（非首轮）⇒ 不再强制，mustClarify 不复活")
    void afterFirstRound_doesNotForceClarify() {
        when(conversationService.getById(CONVERSATION_ID)).thenReturn(derived(List.of(11L)));
        when(messageService.listByConversation(CONVERSATION_ID))
                .thenReturn(messages(user("做个登录页"), assistant("请补充目标用户与范围")));
        when(chatAttachmentService.listByConversation(CONVERSATION_ID)).thenReturn(List.of());

        String prompt = renderService.renderClarifyPrompt(CONVERSATION_ID, null);

        assertThat(prompt).contains("已过首轮");
        assertThat(prompt).doesNotContain("mustClarify=true");
    }

    @Test
    @DisplayName("⑤ 未勾选、取整段历史 ⇒ 来源=最近对话历史，selectedCount=0")
    void historySeed_reportsHistorySource() {
        when(conversationService.getById(CONVERSATION_ID)).thenReturn(derived(List.of()));
        when(messageService.listByConversation(CONVERSATION_ID)).thenReturn(messages(user("最近一段讨论")));
        when(chatAttachmentService.listByConversation(CONVERSATION_ID)).thenReturn(List.of());

        String prompt = renderService.renderClarifyPrompt(CONVERSATION_ID, null);

        assertThat(prompt).contains("来源=最近对话历史");
        assertThat(prompt).contains("selectedCount=0");
    }

    // ---------- 辅助 ----------

    private static RequirementConversation derived(List<Long> forkedMessageIds) {
        RequirementConversation conversation = new RequirementConversation();
        conversation.setId(CONVERSATION_ID);
        conversation.setParentConversationId(7L);
        conversation.setForkedMessageIds(forkedMessageIds);
        return conversation;
    }

    private static RequirementMessage user(String content) {
        return message("user", content, 1);
    }

    private static RequirementMessage assistant(String content) {
        return message("assistant", content, 2);
    }

    private static RequirementMessage message(String role, String content, int seq) {
        RequirementMessage message = new RequirementMessage();
        message.setConversationId(CONVERSATION_ID);
        message.setRole(role);
        message.setContent(content);
        message.setSeq(seq);
        return message;
    }

    private static List<RequirementMessage> messages(RequirementMessage... rows) {
        return new ArrayList<>(List.of(rows));
    }
}
