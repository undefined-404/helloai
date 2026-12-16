package com.helloai.core.planner.assistant.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.common.config.AssistantChatProperties;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.domain.AgentTask;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.planner.assistant.AssistantSearchQueryPlanner;
import com.helloai.core.planner.assistant.AssistantSkillDirective;
import com.helloai.core.planner.attachment.ChatAttachmentPromptRenderer;
import com.helloai.core.planner.assistant.entity.ConversationContextState;
import com.helloai.core.planner.assistant.service.AssistantProfileService;
import com.helloai.core.planner.assistant.service.AssistantRoundInput;
import com.helloai.core.planner.assistant.service.ConversationContextStateService;
import com.helloai.core.planner.assistant.service.ConversationHistorySearchService;
import com.helloai.core.planner.assistant.service.ContextCompactor;
import com.helloai.core.planner.assistant.service.WorkbenchQueryService;
import com.helloai.core.planner.clarify.ClarifyReplyParser;
import com.helloai.core.planner.clarify.ClarifyWebSearchOrchestrator;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.entity.RequirementMessage;
import com.helloai.core.planner.mapper.ChatSkillRunMapper;
import com.helloai.core.planner.mapper.RequirementConversationMapper;
import com.helloai.core.planner.memory.service.LongTermMemoryService;
import com.helloai.core.planner.picker.PlannerAgentPicker;
import com.helloai.core.planner.service.ChatAttachmentService;
import com.helloai.core.planner.service.RequirementClarifyService;
import com.helloai.core.planner.service.RequirementConversationService;
import com.helloai.core.planner.service.RequirementMessageService;
import com.helloai.core.planner.support.AssistantRoundLockTtlResolver;
import com.helloai.core.planner.support.ConversationRoundLocker;
import com.helloai.core.shared.util.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** GT-14-F2 A2/A4：助理新建会话绑定工作区与转任务继承。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AssistantChatService 工作区绑定与继承（GT-14-F2）")
class AssistantChatServiceImplWorkspaceTest {

    private static final Long USER_ID = 1001L;
    private static final Long CONV_ID = 501L;
    private static final Long SOURCE_ID = 601L;
    private static final Long WORKSPACE_ID = 9001L;

    @Mock
    private RequirementConversationService conversationService;
    @Mock
    private RequirementMessageService messageService;
    @Mock
    private PlannerAgentPicker plannerAgentPicker;
    @Mock
    private PlatformAgentExecutionService platformAgentExecutionService;
    @Mock
    private ChatAttachmentService chatAttachmentService;
    @Mock
    private RequirementConversationMapper conversationMapper;
    @Mock
    private AssistantProfileService assistantProfileService;
    @Mock
    private LongTermMemoryService longTermMemoryService;
    @Mock
    private ConversationHistorySearchService historySearchService;
    @Mock
    private ContextCompactor contextCompactor;
    @Mock
    private ConversationContextStateService contextStateService;
    @Mock
    private ConversationRoundLocker roundLocker;
    @Mock
    private AssistantRoundLockTtlResolver roundLockTtlResolver;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private ClarifyWebSearchOrchestrator webSearchOrchestrator;
    @Mock
    private AssistantSearchQueryPlanner searchQueryPlanner;
    @Mock
    private ChatAttachmentPromptRenderer attachmentPromptRenderer;
    @Mock
    private AssistantSkillDirective skillDirective;
    @Mock
    private ClarifyReplyParser replyParser;
    @Mock
    private WorkbenchQueryService workbenchQueryService;
    @Mock
    private AssistantChatProperties assistantChatProperties;
    @Mock
    private ChatSkillRunMapper chatSkillRunMapper;

    private final AtomicInteger seq = new AtomicInteger();

    @InjectMocks
    private AssistantChatServiceImpl service;

    @BeforeEach
    void setUp() {
        UserContext.set(USER_ID);
        seq.set(0);
        service.initTransactionTemplate();
        lenient().when(plannerAgentPicker.pick(isNull())).thenReturn(
                com.helloai.core.agent.port.AgentProfileSnapshot.builder()
                        .id(9L)
                        .name("assistant-llm")
                        .role(com.helloai.common.constant.AgentRole.PLANNER)
                        .accessType(com.helloai.common.constant.AgentAccessType.API_KEY_LLM)
                        .build());
        lenient().when(roundLockTtlResolver.effectiveTtlSeconds()).thenReturn(60L);
        lenient().when(roundLocker.runLocked(anyLong(), anyLong(), any())).thenAnswer(inv ->
                ((Supplier<?>) inv.getArgument(2)).get());
        lenient().when(roundLocker.runLocked(anyLong(), any())).thenAnswer(inv ->
                ((Supplier<?>) inv.getArgument(1)).get());
        lenient().when(transactionManager.getTransaction(any())).thenReturn(null);
        lenient().when(assistantProfileService.getActiveByUser(any())).thenReturn(AssistantProfileService.DEFAULT);
        lenient().when(longTermMemoryService.searchForRecall(anyString(), anyInt())).thenReturn(List.of());
        lenient().when(historySearchService.recentWork(anyLong(), anyInt())).thenReturn(List.of());
        lenient().when(historySearchService.search(anyLong(), anyString(), anyInt())).thenReturn(List.of());
        lenient().when(chatAttachmentService.listByConversation(anyLong())).thenReturn(List.of());
        lenient().when(skillDirective.render(nullable(String.class))).thenReturn("");
        lenient().when(assistantChatProperties.isWorkBriefEnabled()).thenReturn(false);
        lenient().when(searchQueryPlanner.plan(any(), anyString(), anyBoolean(), anyBoolean()))
                .thenReturn(AssistantSearchQueryPlanner.AssistantSearchPlan.disabledPlan());
        lenient().when(replyParser.buildSeedSourcePayload(anyString(), anyInt(), anyInt())).thenReturn("{}");
        lenient().when(replyParser.buildWebSearchOnlyPayload(any(), any())).thenReturn("{}");
        lenient().when(conversationMapper.selectAliveIdForUpdate(anyLong())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(messageService.listByConversation(anyLong())).thenReturn(List.of());
        lenient().when(messageService.addMessage(anyLong(), anyString(), anyString())).thenAnswer(inv -> {
            RequirementMessage m = new RequirementMessage();
            m.setId((long) seq.incrementAndGet());
            m.setRole(inv.getArgument(1));
            m.setContent(inv.getArgument(2));
            m.setSeq(seq.get());
            return m;
        });
        lenient().when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success("你好！", "stop", "llm", 100));
        ConversationContextState state = org.mockito.Mockito.mock(ConversationContextState.class);
        lenient().when(state.getCompactedUntilSeq()).thenReturn(0);
        lenient().when(state.getSummary()).thenReturn("");
        lenient().when(contextStateService.getOrInit(anyLong(), any())).thenReturn(state);
    }

    @AfterEach
    void clearUser() {
        UserContext.clear();
    }

    @Test
    @DisplayName("applyRequestedWorkspace：合法 workspaceId ⇒ validate 一次并写入实体")
    void applyRequestedWorkspaceValidatesAndSets() {
        RequirementConversation conversation = new RequirementConversation();
        AssistantRoundInput input = new AssistantRoundInput(null, null, null, null, null, WORKSPACE_ID);

        AssistantChatServiceImpl.applyRequestedWorkspace(conversation, input, conversationService);

        verify(conversationService).validateWorkspaceBindable(WORKSPACE_ID);
        assertThat(conversation.getWorkspaceId()).isEqualTo(WORKSPACE_ID);
    }

    @Test
    @DisplayName("applyRequestedWorkspace：校验失败 ⇒ 抛 BizException 且不写实体字段")
    void applyRequestedWorkspaceInvalidPropagates() {
        RequirementConversation conversation = new RequirementConversation();
        AssistantRoundInput input = new AssistantRoundInput(null, null, null, null, null, WORKSPACE_ID);
        doThrow(new BizException(400, "所属项目已下架，请重新选择项目"))
                .when(conversationService).validateWorkspaceBindable(WORKSPACE_ID);

        assertThatThrownBy(() -> AssistantChatServiceImpl.applyRequestedWorkspace(
                conversation, input, conversationService))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("所属项目已下架");
        assertThat(conversation.getWorkspaceId()).isNull();
    }

    @Test
    @DisplayName("applyRequestedWorkspace：null ⇒ 不调校验、不写字段")
    void applyRequestedWorkspaceNullDoesNothing() {
        RequirementConversation conversation = new RequirementConversation();

        AssistantChatServiceImpl.applyRequestedWorkspace(
                conversation, AssistantRoundInput.empty(), conversationService);

        verify(conversationService, never()).validateWorkspaceBindable(any());
        assertThat(conversation.getWorkspaceId()).isNull();
    }

    @Test
    @DisplayName("流式新建：非法 workspaceId ⇒ 仅 error 帧、无 session 帧、save 零调用")
    void streamCreateInvalidWorkspaceEmitsOnlyErrorAndNoSave() {
        doThrow(new BizException(400, "无权绑定该项目工作区: projectId=12"))
                .when(conversationService).validateWorkspaceBindable(WORKSPACE_ID);

        List<RequirementClarifyService.ChatStreamEvent> events = service.streamCreateConversation(
                        "你好", null,
                        new AssistantRoundInput(null, null, null, null, null, WORKSPACE_ID))
                .collectList().block();

        assertThat(events).hasSize(1);
        assertThat(events.get(0).type()).isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.ERROR);
        assertThat(events.get(0).data()).contains("无权绑定该项目工作区");
        verify(conversationService, never()).save(any());
        verify(platformAgentExecutionService, never()).executeSync(anyLong(), any(AgentTask.class));
        verify(platformAgentExecutionService, never())
                .executeStream(anyLong(), nullable(String.class), any(AgentTask.class));
    }

    @Test
    @DisplayName("同步新建：合法 workspaceId ⇒ validate 一次、save 实体 workspaceId 命中")
    void createConversationValidWorkspaceSavesWorkspaceId() {
        AtomicReference<RequirementConversation> saved = new AtomicReference<>();
        when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            c.setId(CONV_ID);
            saved.set(c);
            return true;
        });
        when(conversationService.getById(CONV_ID)).thenAnswer(inv -> saved.get());

        service.createConversation("你好", null,
                new AssistantRoundInput(null, null, null, null, null, WORKSPACE_ID));

        verify(conversationService).validateWorkspaceBindable(WORKSPACE_ID);
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isEqualTo(WORKSPACE_ID);
    }

    @Test
    @DisplayName("同步新建：非法 workspaceId ⇒ 抛 BizException、save 零调用、无 LLM 调用")
    void createConversationInvalidWorkspaceRejectsBeforeSave() {
        doThrow(new BizException(400, "工作区不存在或已下架，请重新选择项目"))
                .when(conversationService).validateWorkspaceBindable(WORKSPACE_ID);

        assertThatThrownBy(() -> service.createConversation("你好", null,
                new AssistantRoundInput(null, null, null, null, null, WORKSPACE_ID)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("工作区不存在或已下架");

        verify(conversationService, never()).save(any());
        verify(platformAgentExecutionService, never()).executeSync(anyLong(), any(AgentTask.class));
    }

    @Test
    @DisplayName("发送/重新生成：即使入参带 workspaceId 也不校验、不写会话 workspaceId")
    void sendAndRegenerateIgnoreWorkspaceId() {
        RequirementConversation conversation = assistantConversation();
        conversation.setId(CONV_ID);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(messageService.listByConversation(CONV_ID)).thenReturn(List.of(userMessage()));

        service.sendMessage(CONV_ID, "继续",
                new AssistantRoundInput(null, null, null, null, null, WORKSPACE_ID));

        verify(conversationService, never()).validateWorkspaceBindable(any());
        verify(conversationService, never()).save(any());
        assertThat(conversation.getWorkspaceId()).isNull();
    }

    @Test
    @DisplayName("转任务：源会话 workspaceId 非空 ⇒ 目标复制同值且不调校验")
    void createTaskFromContextCopiesSourceWorkspace() {
        RequirementConversation source = assistantConversation();
        source.setWorkspaceId(WORKSPACE_ID);
        when(conversationService.getById(SOURCE_ID)).thenReturn(source);
        when(messageService.listByConversation(SOURCE_ID)).thenReturn(List.of(userMessage()));
        doAnswer(inv -> {
            ((RequirementConversation) inv.getArgument(0)).setId(CONV_ID);
            return true;
        }).when(conversationService).save(any(RequirementConversation.class));

        service.createTaskFromContext(SOURCE_ID, null);

        verify(conversationService, never()).validateWorkspaceBindable(any());
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getKind()).isEqualTo(RequirementClarifyService.KIND_REQUIREMENT);
        assertThat(captor.getValue().getWorkspaceId()).isEqualTo(WORKSPACE_ID);
    }

    @Test
    @DisplayName("转任务：源会话未绑项目 ⇒ 目标 workspaceId 为空（不回落）")
    void createTaskFromContextKeepsNullWorkspace() {
        RequirementConversation source = assistantConversation();
        source.setWorkspaceId(null);
        when(conversationService.getById(SOURCE_ID)).thenReturn(source);
        when(messageService.listByConversation(SOURCE_ID)).thenReturn(List.of(userMessage()));
        doAnswer(inv -> {
            ((RequirementConversation) inv.getArgument(0)).setId(CONV_ID);
            return true;
        }).when(conversationService).save(any(RequirementConversation.class));

        service.createTaskFromContext(SOURCE_ID, null);

        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isNull();
    }

    private static RequirementConversation assistantConversation() {
        RequirementConversation c = new RequirementConversation();
        c.setId(SOURCE_ID);
        c.setKind(RequirementClarifyService.KIND_ASSISTANT);
        c.setOwnerId(USER_ID);
        c.setTitle("历史对话");
        return c;
    }

    private static RequirementMessage userMessage() {
        RequirementMessage m = new RequirementMessage();
        m.setId(1L);
        m.setRole("user");
        m.setContent("帮我看看");
        m.setSeq(1);
        return m;
    }
}
