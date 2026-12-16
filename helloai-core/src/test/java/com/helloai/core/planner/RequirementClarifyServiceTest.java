package com.helloai.core.planner;

import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.TaskStatus;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.domain.AgentTask;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.skill.AgentSkillSpecService;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.agent.service.ProjectCatalogService;
import com.helloai.core.agent.service.AgentInboxService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.tool.ToolExecutionResult;
import com.helloai.core.agent.tool.ToolExecutor;
import com.helloai.common.config.WebSearchProperties;
import com.helloai.common.constant.SkillExecutionPhase;
import com.helloai.common.constant.SkillExecutionStatus;
import com.helloai.core.planner.clarify.ChatRoundDecisionParser;
import com.helloai.core.planner.clarify.ClarifyReplyParser;
import com.helloai.core.planner.clarify.ClarifyStallGuard;
import com.helloai.core.planner.clarify.ClarifyWebSearchOrchestrator;
import com.helloai.core.planner.clarify.ConfirmCardProtocol;
import com.helloai.core.planner.clarify.RelativeTimeNormalizer;
import com.helloai.core.planner.clarify.SearchGapAssessor;
import com.helloai.core.planner.clarify.SkillDirective;
import com.helloai.core.planner.skill.ConversationSkillRunner;
import com.helloai.core.planner.clarify.SystemTimeContextBuilder;
import com.helloai.core.planner.policy.RequirementPackage;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.policy.TaskContextKeys;
import com.helloai.core.planner.entity.ChatSkillRun;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.entity.RequirementMessage;
import com.helloai.core.planner.mapper.RequirementConversationMapper;
import com.helloai.core.planner.assistant.service.ContextCompactor;
import com.helloai.core.planner.assistant.service.ConversationContextStateService;
import com.helloai.core.planner.memory.service.LongTermMemoryService;
import com.helloai.core.planner.search.BochaRerankService;
import com.helloai.core.planner.search.WebSearchCredentialKeyStore;
import com.helloai.core.planner.service.WebPageFetchService;
import com.helloai.core.planner.service.SearchQueryPlannerService;
import com.helloai.core.planner.picker.PlannerAgentPicker;
import com.helloai.core.planner.skill.SkillExecutionWorker;
import com.helloai.core.planner.service.ChatSkillRunService;
import com.helloai.core.planner.service.RequirementClarifyService;
import com.helloai.core.planner.service.RequirementClarifyService.ClarifyConversationDetail;
import com.helloai.core.planner.service.RequirementClarifyService.ClarifyReply;
import com.helloai.core.planner.attachment.ChatAttachmentPromptRenderer;
import com.helloai.core.planner.service.ChatAttachmentService;
import com.helloai.core.planner.service.impl.ClarifyCommandSearchServiceImpl;
import com.helloai.core.planner.service.impl.ClarifyFinalizeServiceImpl;
import com.helloai.core.planner.service.impl.ClarifyPromptRenderServiceImpl;
import com.helloai.core.planner.service.impl.ClarifyRoundOrchestratorServiceImpl;
import com.helloai.core.planner.service.impl.ClarifyStreamServiceImpl;
import com.helloai.core.planner.service.impl.RequirementClarifyServiceImpl;
import com.helloai.core.planner.service.RequirementConversationService;
import com.helloai.core.planner.service.RequirementMessageService;
import com.helloai.core.shared.util.CurrentUser;
import com.helloai.core.planner.search.WebPageContent;
import com.helloai.core.planner.search.WebSearchResult;
import com.helloai.core.planner.support.ConversationRoundLocker;
import com.helloai.core.task.port.TaskDraft;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * RequirementClarifyService 单元测试（LLM mock）：
 * question/final 双路径 / fence 容错 / 非 JSON 报错 / 轮数上限 /
 * finalize 无终稿拒绝、成功建任务 / 非 ACTIVE 会话拒发 /
 * create 手动指定 Planner / retry 重试上一轮。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RequirementClarifyService")
class RequirementClarifyServiceTest {

    private static final Long CONV_ID = 200L;
    private static final Long WORKSPACE_ID = 9001L;

    @Mock
    private RequirementConversationService conversationService;

    @Mock
    private RequirementMessageService messageService;

    @Mock
    private TaskService taskService;

    @Mock
    private AgentService agentService;

    @Mock
    private PlannerAgentPicker plannerAgentPicker;

    @Mock
    private AgentInboxService agentInboxService;

    @Mock
    private PlatformAgentExecutionService platformAgentExecutionService;

    @Mock
    private TaskTimelineService taskTimelineService;

    @Mock
    private ToolExecutor toolExecutor;

    @Mock
    private WebSearchProperties webSearchProperties;

    /** W-5：重排服务依赖（switch 默认 false ⇒ isAvailable()=false，不读密钥，不影响存量用例）。 */
    @Mock
    private WebSearchCredentialKeyStore webSearchCredentialKeyStore;

    @Mock
    private WebPageFetchService pageFetchService;

    @Mock
    private SearchQueryPlannerService searchQueryPlannerService;

    @Mock
    private com.helloai.core.planner.memory.service.LongTermMemoryService longTermMemoryService;

    @Mock
    private RequirementConversationMapper requirementConversationMapper;

    /** 会话定点更新链式 mock（与 PlannerAnalysisServiceTest 同惯例）：
     *  finalize CAS / task_id 回填仍走 lambdaUpdate（终稿字段定点写已改走 Mapper）。 */
    @SuppressWarnings("unchecked")
    private final LambdaUpdateChainWrapper<RequirementConversation> convUpdateChain =
            mock(LambdaUpdateChainWrapper.class);

    private RequirementClarifyService clarifyService;

    /** ATT-3 回归用：断言「门面 → 流式面」这一跳的入参透传需要拿到装配好的实现类，
     *  故把 4 个装配件提为字段（装配口径与顺序完全不变，仅可见性变化）。 */
    private ClarifyStreamServiceImpl streamService;
    private ClarifyRoundOrchestratorServiceImpl orchestrator;
    private ClarifyFinalizeServiceImpl finalizeService;
    private ClarifyCommandSearchServiceImpl commandSearch;
    /** 纯函数解析器（真实实例）：D10 方案门禁用例直接调用编排落库段。 */
    private ClarifyReplyParser replyParser;
    /** `G-041`：会话删除要硬删附件，门面新增该依赖（默认无附件 ⇒ 返回 0，不影响存量用例）。 */
    private ChatAttachmentService chatAttachmentService;

    /**
     * 对话内技能执行的两个 mock（SKX-13 起技能轮改为「提交即返回 + 后台跑」）：
     * 编排层只负责提交运行记录并投递 worker，真正的执行与产物落库在 worker 里。
     */
    private ChatSkillRunService chatSkillRunService;
    private SkillExecutionWorker skillExecutionWorker;

    /** RC-1：每会话轮次互斥锁。测试态直接 mock：runLocked 无非锁外行为，锁内同步前置段照跑即可。 */
    @Mock
    private ConversationRoundLocker roundLocker;

    @Mock
    private ProjectCatalogService projectCatalogService;

    @BeforeEach
    void setUp() {
        chatAttachmentService = mock(ChatAttachmentService.class);
        // 元词过滤（2026-10-23 附件+联网修复）：本类存量用例走的是「规划器无产出 →
        // 兜底规则截断」这条路径，而兜底前新增了 isRetrievable 判定。这里放行，
        // 保持存量语义不变；元词过滤本身的语义在 SearchQueryPlannerServiceImplTest 覆盖。
        // 用 lenient：多数用例不触达兜底分支，严格模式下会被判为多余 stub。
        lenient().when(searchQueryPlannerService.isRetrievable(any())).thenReturn(true);
        // ObjectMapper 用真实实例（JSON 解析是被测逻辑本身，不 mock）；
        // searchQueryPlannerService 默认 mock 返回空列表 → 走规则截断兜底路径（存量用例行为不变）；
        // 拆分组件 ClarifyReplyParser/ConfirmCardProtocol/ClarifyWebSearchOrchestrator/ChatRoundDecisionParser
        // 用真实实例直连（纯函数/编排可测，无需 mock）；搜索服务 mock 不变。
        // RM9-c：门面委托 5 个职责实现，测试按同一装配口径直连（装配变更，断言语义逐条保留）
        replyParser = new ClarifyReplyParser(new ObjectMapper());
        ConfirmCardProtocol confirmCard = new ConfirmCardProtocol(new ObjectMapper());
        ClarifyWebSearchOrchestrator webSearchOrchestrator = new ClarifyWebSearchOrchestrator(
                toolExecutor, webSearchProperties, pageFetchService, searchQueryPlannerService,
                new RelativeTimeNormalizer(),
                new SearchGapAssessor(platformAgentExecutionService, plannerAgentPicker,
                        new SystemTimeContextBuilder(), new ObjectMapper()),
                new BochaRerankService(webSearchProperties, webSearchCredentialKeyStore, new ObjectMapper()),
                new ObjectMapper());
        commandSearch = new ClarifyCommandSearchServiceImpl(
                webSearchOrchestrator, messageService, confirmCard, conversationService);
        // 会话附件注入（LOG-20261022-014）：渲染器新增一个依赖，测试里给真实实现 + mock 服务
        ChatAttachmentPromptRenderer attachmentPromptRenderer =
                new ChatAttachmentPromptRenderer(mock(ChatAttachmentService.class));
        ClarifyPromptRenderServiceImpl promptRenderService = new ClarifyPromptRenderServiceImpl(
                messageService, conversationService, longTermMemoryService, new SystemTimeContextBuilder(),
                taskTimelineService, platformAgentExecutionService, plannerAgentPicker, replyParser,
                commandSearch, mock(ConversationContextStateService.class), attachmentPromptRenderer);
        // 显式技能（2026-10-26）：解析 / 渲染都依赖技能目录；测试只需「无技能前缀」路径，
        // mock 目录即可（技能正文注入用例见 SkillDirectiveTest）
        SkillDirective skillDirective = new SkillDirective(mock(AgentSkillSpecService.class), new ObjectMapper());
        finalizeService = new ClarifyFinalizeServiceImpl(
                conversationService, messageService, taskService, agentService, agentInboxService,
                taskTimelineService, longTermMemoryService, requirementConversationMapper,
                new ObjectMapper(), commandSearch, skillDirective,
                mock(com.helloai.core.task.service.TaskDerivationService.class),
                // 草案期派生的草案存在性校验（ADR-008 §5）：本类只跑主链，mock 即可
                mock(com.helloai.core.planner.service.PlanDraftService.class));
        chatSkillRunService = mock(ChatSkillRunService.class);
        skillExecutionWorker = mock(SkillExecutionWorker.class);
        orchestrator = new ClarifyRoundOrchestratorServiceImpl(
                commandSearch, promptRenderService, finalizeService, messageService, conversationService,
                plannerAgentPicker, platformAgentExecutionService, mock(ContextCompactor.class),
                replyParser, confirmCard,
                new ChatRoundDecisionParser(new ObjectMapper()), webSearchOrchestrator,
                skillDirective,
                // 对话内技能执行（SKX-13 改异步）：主链回归不触发技能轮，
                // 编排层只负责「提交运行记录 + 投递后台」，两个依赖 mock 即可
                chatSkillRunService,
                skillExecutionWorker,
                // TD-8：stall 守卫（用户信息量判据）接入后新增的构造参数
                new ClarifyStallGuard(new ObjectMapper()), mock(ChatAttachmentService.class),
                // RC-1：每会话轮次互斥锁（mock：锁内同步前置段照跑，锁行为由 ConversationRoundLockerTest 覆盖）
                roundLocker);
        streamService = new ClarifyStreamServiceImpl(
                orchestrator, promptRenderService, commandSearch, messageService, conversationService,
                plannerAgentPicker, platformAgentExecutionService, replyParser, confirmCard,
                roundLocker, skillDirective);
        clarifyService = new RequirementClarifyServiceImpl(
                conversationService, messageService, taskService, plannerAgentPicker,
                orchestrator, streamService, finalizeService, commandSearch,
                projectCatalogService, chatAttachmentService);

        // 会话 lambdaUpdate 链式 stub：默认全部成功；CAS 失败用例在测试内重钉 update() 返回 false。
        // eq/set 用 lenient：非 finalize 路径用例不触发链，避免 UnnecessaryStubbingException
        lenient().when(conversationService.lambdaUpdate()).thenReturn(convUpdateChain);
        lenient().when(convUpdateChain.eq(any(), any())).thenReturn(convUpdateChain);
        lenient().when(convUpdateChain.set(any(), any())).thenReturn(convUpdateChain);
        lenient().when(convUpdateChain.set(anyBoolean(), any(), any())).thenReturn(convUpdateChain);
        lenient().when(convUpdateChain.update()).thenReturn(true);
        // 终稿字段定点写改走 Mapper（jsonb ::jsonb 转换，见 RequirementConversationMapper.xml）
        lenient().when(requirementConversationMapper.updateFinalDraftFields(anyLong(), any(), any(), any()))
                .thenReturn(1);
        // RC-1：锁 mock 直接执行临界区 lambda（锁行为本身由 ConversationRoundLockerTest 覆盖）
        lenient().when(roundLocker.runLocked(anyLong(), any())).thenAnswer(inv -> {
            java.util.function.Supplier<?> section = inv.getArgument(1);
            return section.get();
        });
    }

    /** web_search 工具输出 JSON（provider + results；省略 answer 键 → record 反序列化缺省 null）。
     *  LinkedHashMap 保证键序与 null 值容忍（Map.of 迭代序不定且禁 null，不适合当工具输出）。 */
    private static String webSearchToolJson(String provider, List<WebSearchResult> results) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("provider", provider);
        payload.put("results", results);
        try {
            return new ObjectMapper().writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("web_search 工具测试输出序列化失败", e);
        }
    }

    private RequirementConversation activeConversation() {
        RequirementConversation conversation = new RequirementConversation();
        conversation.setId(CONV_ID);
        conversation.setTitle("做一个报表");
        conversation.setStatus(RequirementClarifyService.STATUS_ACTIVE);
        conversation.setRoundCount(1);
        return conversation;
    }

    /** 模拟 DB 行的复制：并发用例让每次 getById 返回独立对象，避免 Mockito 返回同一实例。 */
    private static RequirementConversation copyConversation(RequirementConversation src) {
        RequirementConversation copy = new RequirementConversation();
        copy.setId(src.getId());
        copy.setTitle(src.getTitle());
        copy.setStatus(src.getStatus());
        copy.setKind(src.getKind());
        copy.setMode(src.getMode());
        copy.setRoundCount(src.getRoundCount());
        copy.setPendingClarifyConfirm(src.getPendingClarifyConfirm());
        copy.setClarifyDeclined(src.getClarifyDeclined());
        return copy;
    }

    /** 把 Mock 的会话服务接成内存单行表：getById 读最新、updateById 整行覆盖。 */
    private void useConversationStore(AtomicReference<RequirementConversation> store) {
        when(conversationService.getById(CONV_ID))
                .thenAnswer(inv -> copyConversation(store.get()));
        doAnswer(inv -> {
            store.set(copyConversation(inv.getArgument(0)));
            return true;
        }).when(conversationService).updateById(any());
    }

    /** 把 Mock 锁换成真正的互斥锁：验证临界区是否真的串行，而不是只断言终态。 */
    private void useSerializedRoundLock() {
        ReentrantLock lock = new ReentrantLock();
        doAnswer(inv -> {
            if (!lock.tryLock(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("并发用例等锁超时");
            }
            try {
                return ((java.util.function.Supplier<?>) inv.getArgument(1)).get();
            } finally {
                lock.unlock();
            }
        }).when(roundLocker).runLocked(eq(CONV_ID), any());
    }

    private AgentProfileSnapshot llmPlanner() {
        return AgentProfileSnapshot.builder()
                .id(9L)
                .name("planner-llm")
                .role(AgentRole.PLANNER)
                .accessType(AgentAccessType.API_KEY_LLM)
                .build();
    }

    private RequirementMessage message(String role, String content, int seq) {
        RequirementMessage msg = new RequirementMessage();
        msg.setConversationId(CONV_ID);
        msg.setRole(role);
        msg.setContent(content);
        msg.setSeq(seq);
        return msg;
    }

    /** 打通一轮 LLM 调用所需的公共 stub（未钉 Planner：自动选择）。 */
    private void stubLlmRound(String rawOutput) {
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "做一个报表", 1)));
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success(rawOutput, "stop", "llm", 100));
    }

    /** 打通一轮 CHAT LLM 调用所需的公共 stub（纯文本输出，不经 parseReply）。 
     *  先注册主回复 any stub 再注册决策 scene stub（Mockito 后注册优先：决策调用命中 scene stub，
     *  主回复调用回退 any stub）——CHAT 轮现在是「决策 + 主回复」两次 executeSync。 */
    private void stubChatLlmRound(String output) {
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "你好", 1)));
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success(output, "stop", "llm", 100));
        stubDecisionRound(DECISION_CHAT_NO_SEARCH);
    }

    /** 联合决策 AgentTask 的 scene 标识（与服务实现常量一致，供 stub/verify 区分决策轮与主回复轮）。 */
    private static final String DECISION_SCENE = "requirement_chat_decision";

    /** 默认决策输出：chat 意图、不搜索（存量 CHAT 用例的决策轮 stub 默认值）。 */
    private static final String DECISION_CHAT_NO_SEARCH = """
            {"intent":"chat","intent_reason":"direct_answer","clarification_question":null,
             "web_search":{"need_search":false,"search_query":null,"reason":"无需搜索"}}
            """;

    /** 构造带搜索的 chat 决策 JSON（LLM 优化词参数化，供搜索断言用例用）。 */
    private static String decisionChatWithSearch(String llmQuery) {
        return "{\"intent\":\"chat\",\"intent_reason\":\"direct_answer\",\"clarification_question\":null,"
                + "\"web_search\":{\"need_search\":true,\"search_query\":\"" + llmQuery
                + "\",\"reason\":\"用户询问时效性信息\"}}";
    }

    /** 决策轮 executeSync stub：按 AgentTask.context.scene=requirement_chat_decision 精确匹配。 */
    private void stubDecisionRound(String decisionJson) {
        when(platformAgentExecutionService.executeSync(anyLong(),
                argThat(task -> task != null
                        && DECISION_SCENE.equals(task.getContext() == null
                        ? null : task.getContext().get("scene")))))
                .thenReturn(AgentResult.success(decisionJson, "stop", "llm", 100));
    }

    // ══════════════════════════════════════════════════════════════
    //  sendMessage：question / final 双路径
    // ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("question 路径：markdown fence 容错解析，assistant 消息落库，round_count+1")
    void shouldHandleQuestionReplyWithFence() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubLlmRound("""
                ```json
                {"type":"question","message":"请问验收标准是什么？"}
                ```
                """);

        RequirementClarifyService.ClarifyConversationDetail detail =
                clarifyService.sendMessage(CONV_ID, "做一个报表");

        assertThat(detail.getConversation().getRoundCount()).isEqualTo(2);
        assertThat(detail.getConversation().getFinalTitle()).isNull();
        verify(messageService).addMessage(CONV_ID, "user", "做一个报表", null);
        verify(messageService).addMessage(CONV_ID, "assistant", "请问验收标准是什么？", null);
        verify(conversationService, org.mockito.Mockito.times(1)).updateById(conversation);
    }

    @Test
    @DisplayName("RC-1 并发轮次：锁内重读最新行再 +1，不用锁外快照（防覆盖并发轮的自增）")
    void sendMessage_incrementsRoundCountFromFreshRowInsideLock() {
        RequirementConversation snapshot = activeConversation();
        RequirementConversation fresh = activeConversation();
        fresh.setRoundCount(5);
        // 第 1 次 = requireActive 的锁外快照（1）；第 2 次 = 锁内重读的最新行（5）
        when(conversationService.getById(CONV_ID)).thenReturn(snapshot, fresh);
        stubLlmRound("""
                {"type":"question","message":"请问验收标准是什么？"}
                """);

        clarifyService.sendMessage(CONV_ID, "做一个报表");

        // 基于最新行 5 → 6；沿用快照会写成 2，把并发那轮的自增覆盖掉
        assertThat(snapshot.getRoundCount()).isEqualTo(6);
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).updateById(captor.capture());
        assertThat(captor.getValue().getRoundCount()).isEqualTo(6);
    }

    @Test
    @DisplayName("structured 追问：校验通过后 payload 落库，content 合成可读文本")
    void shouldHandleStructuredQuestionReply() {
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());
        stubLlmRound("{\"type\":\"question\",\"mode\":\"structured\",\"progress\":40,"
                + "\"message\":\"帮我确认两点\",\"questions\":[{\"id\":\"q1\",\"text\":\"给谁用？\","
                + "\"multiple\":false,\"allowCustom\":true,\"options\":["
                + "{\"label\":\"内部员工\",\"value\":\"opt_a\",\"recommended\":true},"
                + "{\"label\":\"外部客户\",\"value\":\"opt_b\"}]}]}");

        clarifyService.sendMessage(CONV_ID, "做一个报表");

        ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                contentCaptor.capture(), payloadCaptor.capture());
        assertThat(contentCaptor.getValue())
                .contains("帮我确认两点").contains("给谁用？").contains("内部员工");
        assertThat(payloadCaptor.getValue())
                .contains("\"mode\":\"structured\"")
                .contains("\"progress\":40")
                .contains("\"questions\"");
    }

    @Test
    @DisplayName("structured 校验失败（选项为空）：降级 freeform，questions 丢弃")
    void shouldDowngradeInvalidStructuredToFreeform() {
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());
        stubLlmRound("{\"type\":\"question\",\"mode\":\"structured\",\"progress\":30,"
                + "\"message\":\"你的目标是什么？\","
                + "\"questions\":[{\"id\":\"q1\",\"text\":\"目标？\",\"options\":[]}]}");

        clarifyService.sendMessage(CONV_ID, "做一个报表");

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                eq("你的目标是什么？"), payloadCaptor.capture());
        assertThat(payloadCaptor.getValue())
                .contains("\"mode\":\"freeform\"")
                .doesNotContain("questions");
    }

    @Test
    @DisplayName("sendMessage 附选项快照：user 消息 payload 存 selections")
    void shouldPersistSelectionSnapshotOnUserMessage() {
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());
        stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

        RequirementClarifyService.ClarifySelection selection =
                new RequirementClarifyService.ClarifySelection();
        selection.setQuestionId("q1");
        selection.setQuestionText("给谁用？");
        selection.setValues(List.of("opt_a"));
        selection.setLabels(List.of("内部员工"));

        clarifyService.sendMessage(CONV_ID, "给谁用？：内部员工", List.of(selection));

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(messageService).addMessage(eq(CONV_ID), eq("user"),
                eq("给谁用？：内部员工"), payloadCaptor.capture());
        assertThat(payloadCaptor.getValue())
                .contains("\"selections\"").contains("q1").contains("内部员工");
    }

    @Test
    @DisplayName("final 路径：终稿写入 final_title/final_description，assistant 消息为终稿说明")
    void shouldHandleFinalReply() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubLlmRound("{\"type\":\"final\",\"title\":\"搭建日报模块\","
                + "\"description\":\"## 背景\\n做日报\",\"message\":\"需求已清晰\"}");

        clarifyService.sendMessage(CONV_ID, "没有其他要求了");

        assertThat(conversation.getFinalTitle()).isEqualTo("搭建日报模块");
        assertThat(conversation.getFinalDescription()).isEqualTo("## 背景\n做日报");
        verify(messageService).addMessage(CONV_ID, "assistant", "需求已清晰");
        // round_count+1 一次 updateById；终稿字段改走定点字段写入（防长窗口丢失更新），
        // final_package 为 null 时不动列（条件写语义）
        verify(conversationService, org.mockito.Mockito.times(1)).updateById(conversation);
        verify(requirementConversationMapper).updateFinalDraftFields(
                CONV_ID, "搭建日报模块", "## 背景\n做日报", null);
    }

    @Test
    @DisplayName("SP-2 D10：多方案终稿且为推断选择 → 转方案卡并清空旧终稿，不落终稿")
    void shouldForceApproachCardForInferredMultiApproachFinal() {
        RequirementConversation conversation = activeConversation();
        conversation.setFinalTitle("旧终稿");
        conversation.setFinalDescription("旧描述");
        conversation.setFinalPackage(Map.of("goal", "旧目标"));
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "做一个报表", 1)));
        ClarifyReply reply = replyParser.parseReply("{\"type\":\"final\",\"title\":\"报表终稿\","
                + "\"description\":\"## 背景与目标\\n做报表\",\"message\":\"已生成终稿\","
                + "\"package\":{\"approaches\":["
                + "{\"id\":\"A\",\"name\":\"批处理\",\"summary\":\"夜间跑\",\"tradeoffs\":[\"延迟高\"]},"
                + "{\"id\":\"B\",\"name\":\"实时\",\"summary\":\"流式处理\",\"tradeoffs\":[\"成本高\"]}],"
                + "\"selectedApproach\":{\"id\":\"A\",\"source\":\"LLM_INFERRED\",\"reason\":\"实现简单\"}}}");

        orchestrator.persistClarifyOutcome(conversation, reply, null);

        verify(requirementConversationMapper, never()).updateFinalDraftFields(anyLong(), any(), any(), any());
        verify(requirementConversationMapper).clearFinalDraftFields(CONV_ID);
        assertThat(conversation.getFinalTitle()).isNull();
        assertThat(conversation.getFinalDescription()).isNull();
        assertThat(conversation.getFinalPackage()).isNull();
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), content.capture(), payload.capture());
        assertThat(content.getValue()).contains("选哪个方案进入拆解").contains("批处理").contains("实时");
        assertThat(payload.getValue()).contains("\"id\":\"approach\"")
                .contains("\"value\":\"A\"").contains("\"value\":\"B\"");
    }

    @Test
    @DisplayName("SP-2：用户已答方案卡 → 终稿来源确定性归一化为 USER_SELECTED")
    void shouldNormalizeApproachSourceWhenUserSelected() throws Exception {
        RequirementConversation conversation = activeConversation();
        when(messageService.listByConversation(CONV_ID)).thenReturn(List.of(
                messageWithSelections("user", "选 A", 1,
                        "{\"selections\":[{\"questionId\":\"approach\",\"values\":[\"A\"]}]}")));
        ClarifyReply reply = replyParser.parseReply("{\"type\":\"final\",\"title\":\"报表终稿\","
                + "\"description\":\"## 背景\\n（推断，可否决）默认批处理\",\"message\":\"已生成终稿\","
                + "\"package\":{\"approaches\":["
                + "{\"id\":\"A\",\"name\":\"批处理\",\"summary\":\"夜间跑\",\"tradeoffs\":[\"延迟高\"]},"
                + "{\"id\":\"B\",\"name\":\"实时\",\"summary\":\"流式处理\",\"tradeoffs\":[\"成本高\"]}],"
                + "\"selectedApproach\":{\"id\":\"A\",\"source\":\"LLM_INFERRED\","
                + "\"reason\":\"（推断，可否决）实现简单\"}}}");

        orchestrator.persistClarifyOutcome(conversation, reply, null);

        ArgumentCaptor<String> packageJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(requirementConversationMapper).updateFinalDraftFields(
                eq(CONV_ID), eq("报表终稿"),
                argThat((String description) -> description != null
                        && !description.contains("（推断，可否决）")),
                packageJsonCaptor.capture());
        Map<?, ?> packageMap = new ObjectMapper()
                .readValue(packageJsonCaptor.getValue(), Map.class);
        Map<?, ?> selected = (Map<?, ?>) packageMap.get("selectedApproach");
        assertThat(selected.get("id")).isEqualTo("A");
        assertThat(selected.get("source")).isEqualTo(RequirementPackage.SOURCE_USER_SELECTED);
        assertThat((String) selected.get("reason")).isEqualTo("实现简单");
        verify(requirementConversationMapper, never()).clearFinalDraftFields(CONV_ID);
    }

    @Test
    @DisplayName("P1-3：description 缺小节 → 同轮纠偏重试一次，采用补全后的终稿")
    void shouldRetryOnceWhenDescriptionSectionsMissing() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "做一个报表", 1)));
        // 首轮：只有「背景」一节 → 触发纠偏重试；重试轮：四小节齐全
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success(
                        "{\"type\":\"final\",\"title\":\"首轮标题\",\"description\":\"## 背景\\n要一个报表\"}",
                        "stop", "llm", 100))
                .thenReturn(AgentResult.success(
                        "{\"type\":\"final\",\"title\":\"补全标题\",\"description\":\""
                                + "## 背景与目标\\n做报表\\n## 范围与边界\\n只做日报\\n"
                                + "## 交付物\\n脚本\\n## 验收标准\\n运行 X 输出 Y\"}",
                        "stop", "llm", 100));

        clarifyService.sendMessage(CONV_ID, "直接生成吧");

        // 恰好一次重试（不多不少），且采用补全后的终稿
        verify(platformAgentExecutionService, times(2))
                .executeSync(anyLong(), any(AgentTask.class));
        assertThat(conversation.getFinalTitle()).isEqualTo("补全标题");
        verify(messageService).addMessage(CONV_ID, "assistant", "已生成终稿");
        // 补全成功不记缺失审计
        verify(taskTimelineService, never()).recordEvent(isNull(), isNull(),
                eq("requirement_description_section_missing"), any(), any(), anyMap());
    }

    @Test
    @DisplayName("P1-3：重试后仍缺小节 → 放行首轮终稿 + timeline WARN（fail-open 不阻断）")
    void shouldFailOpenWhenSectionsStillMissingAfterRetry() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        // 首轮与重试轮输出一致（仍只有「背景」一节）
        stubLlmRound("{\"type\":\"final\",\"title\":\"标题\",\"description\":\"## 背景\\n描述\"}");

        clarifyService.sendMessage(CONV_ID, "直接生成吧");

        verify(platformAgentExecutionService, times(2))
                .executeSync(anyLong(), any(AgentTask.class));
        // 放行首轮结果：不因小节格式卡死终稿
        assertThat(conversation.getFinalTitle()).isEqualTo("标题");
        verify(messageService).addMessage(CONV_ID, "assistant", "已生成终稿");
        verify(taskTimelineService).recordEvent(isNull(), isNull(),
                eq("requirement_description_section_missing"), eq(AgentRole.PLANNER), isNull(),
                argThat(payload -> "still_missing".equals(payload.get("reason"))
                        && CONV_ID.equals(payload.get("conversationId"))));
    }

    @Test
    @DisplayName("P1-3：description 四小节齐全 → 不触发重试（单次 LLM 调用）")
    void shouldNotRetryWhenAllDescriptionSectionsPresent() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubLlmRound("{\"type\":\"final\",\"title\":\"标题\",\"description\":\""
                + "## 背景与目标\\n做报表\\n## 范围与边界\\n只做日报\\n"
                + "## 交付物\\n脚本\\n## 验收标准\\n运行 X 输出 Y\"}");

        clarifyService.sendMessage(CONV_ID, "直接生成吧");

        verify(platformAgentExecutionService, times(1))
                .executeSync(anyLong(), any(AgentTask.class));
        assertThat(conversation.getFinalTitle()).isEqualTo("标题");
        verify(taskTimelineService, never()).recordEvent(isNull(), isNull(),
                eq("requirement_description_section_missing"), any(), any(), anyMap());
    }

    @Test
    @DisplayName("final 路径：message 为空时 assistant 消息兜底「已生成终稿」")
    void shouldFallbackFinalNoteWhenMessageBlank() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubLlmRound("{\"type\":\"final\",\"title\":\"标题\",\"description\":\"描述\"}");

        clarifyService.sendMessage(CONV_ID, "直接生成吧");

        verify(messageService).addMessage(CONV_ID, "assistant", "已生成终稿");
    }

    @Test
    @DisplayName("final 带 package（G-011 S2）：需求包解析落库，定点写 Mapper 携带 JSON 字符串")
    void shouldHandleFinalReplyWithRequirementPackage() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubLlmRound("{\"type\":\"final\",\"title\":\"搭建日报模块\","
                + "\"description\":\"## 背景\\n做日报\","
                + "\"package\":{\"goal\":\"每日自动出报\",\"scope\":[\"日报生成\",\"推送\"],"
                + "\"outOfScope\":[],\"assumptions\":[\"数据源已就绪（推断）\"],"
                + "\"openQuestions\":[\"推送渠道未确认\"]}}");

        clarifyService.sendMessage(CONV_ID, "没有其他要求了");

        // 解析结果同步到轮内实体视图（落库走定点写 Mapper，见下方捕获断言）
        assertThat(conversation.getFinalPackage())
                .containsEntry("goal", "每日自动出报")
                .containsEntry("scope", List.of("日报生成", "推送"))
                .containsEntry("openQuestions", List.of("推送渠道未确认"));
        // 定点写 Mapper：需求包序列化为 JSON 字符串参数（SQL 内 ::jsonb 转换）
        ArgumentCaptor<String> packageJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(requirementConversationMapper).updateFinalDraftFields(
                eq(CONV_ID), eq("搭建日报模块"), eq("## 背景\n做日报"), packageJsonCaptor.capture());
        assertThat(packageJsonCaptor.getValue())
                .contains("\"goal\":\"每日自动出报\"")
                .contains("\"scope\"")
                .contains("\"openQuestions\":[\"推送渠道未确认\"]");
    }

    @Test
    @DisplayName("final 无 package（G-011 S2）：不落库不初始化，定点写 Mapper 传 null 不动列（行为零变化）")
    void shouldHandleFinalReplyWithoutPackageKeepsNull() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubLlmRound("{\"type\":\"final\",\"title\":\"搭建日报模块\","
                + "\"description\":\"## 背景\\n做日报\"}");

        clarifyService.sendMessage(CONV_ID, "没有其他要求了");

        assertThat(conversation.getFinalPackage()).isNull();
        // 无需求包：JSON 参数为 null，条件写语义不动列（行为零变化）
        verify(requirementConversationMapper).updateFinalDraftFields(
                CONV_ID, "搭建日报模块", "## 背景\n做日报", null);
    }

    @Test
    @DisplayName("final 带非法 package（字符串形态）：防御降级 null，不阻断终稿落库")
    void shouldHandleFinalReplyWithMalformedPackage() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubLlmRound("{\"type\":\"final\",\"title\":\"标题\",\"description\":\"描述\","
                + "\"package\":\"非法形态\"}");

        clarifyService.sendMessage(CONV_ID, "直接生成吧");

        assertThat(conversation.getFinalTitle()).isEqualTo("标题");
        assertThat(conversation.getFinalPackage()).isNull();
    }

    // ══════════════════════════════════════════════════════════════
    //  sendMessage：失败与拒绝路径
    // ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("非 JSON 且不含 type 字样：降级为 freeform 追问落库，不报错")
    void shouldDegradeToFreeformWhenOutputIsNotJson() {
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());
        stubLlmRound("抱歉，我无法帮你澄清。");

        RequirementClarifyService.ClarifyConversationDetail detail =
                clarifyService.sendMessage(CONV_ID, "做一个报表");

        assertThat(detail).isNotNull();
        verify(messageService).addMessage(CONV_ID, "user", "做一个报表", null);
        // 原文作 freeform 追问落库（无 progress → payload null）
        verify(messageService).addMessage(CONV_ID, "assistant", "抱歉，我无法帮你澄清。", null);
    }

    @Test
    @DisplayName("含 type 字样但 JSON 解析失败：仍抛 BizException 走重试链路")
    void shouldFailWhenBrokenJsonContainsType() {
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());
        stubLlmRound("{\"type\":\"question\",\"message\":");

        assertThatThrownBy(() -> clarifyService.sendMessage(CONV_ID, "做一个报表"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("JSON 解析失败");
        // user 消息已落库保留，assistant 消息未落
        verify(messageService).addMessage(CONV_ID, "user", "做一个报表", null);
        verify(messageService, never()).addMessage(eq(CONV_ID), eq("assistant"), anyString(), any());
    }

    @Test
    @DisplayName("type 非法时报错")
    void shouldFailOnUnknownType() {
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());
        stubLlmRound("{\"type\":\"chat\",\"message\":\"你好\"}");

        assertThatThrownBy(() -> clarifyService.sendMessage(CONV_ID, "做一个报表"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("type 非法");
    }

    @Test
    @DisplayName("轮数达到上限时拒发并引导手动创建任务")
    void shouldRejectWhenRoundLimitReached() {
        RequirementConversation conversation = activeConversation();
        conversation.setRoundCount(20);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);

        assertThatThrownBy(() -> clarifyService.sendMessage(CONV_ID, "再改一下"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("轮数已达上限");
        verify(platformAgentExecutionService, never())
                .executeSync(anyLong(), any(AgentTask.class));
        verify(messageService, never()).addMessage(anyLong(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("非 ACTIVE 会话拒发")
    void shouldRejectWhenConversationNotActive() {
        RequirementConversation conversation = activeConversation();
        conversation.setStatus(RequirementClarifyService.STATUS_FINALIZED);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);

        assertThatThrownBy(() -> clarifyService.sendMessage(CONV_ID, "再改一下"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("会话已结束");
    }

    @Test
    @DisplayName("会话不存在时报错")
    void shouldRejectWhenConversationMissing() {
        when(conversationService.getById(CONV_ID)).thenReturn(null);

        assertThatThrownBy(() -> clarifyService.sendMessage(CONV_ID, "你好"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("澄清会话不存在");
    }

    // ══════════════════════════════════════════════════════════════
    //  create
    // ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("create：标题取首条消息截断 50 字，状态 ACTIVE，随即走一轮 CHAT LLM")
    void shouldCreateConversationWithTruncatedTitle() {
        String longMessage = "字".repeat(80);
        when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            c.setId(CONV_ID);
            return true;
        });
        stubChatLlmRound("好的，我们开始。");

        RequirementClarifyService.ClarifyConversationDetail detail =
                clarifyService.create(longMessage, null, null);

        RequirementConversation conversation = detail.getConversation();
        assertThat(conversation.getTitle()).hasSize(50);
        assertThat(conversation.getStatus()).isEqualTo(RequirementClarifyService.STATUS_ACTIVE);
        assertThat(conversation.getRoundCount()).isEqualTo(1);
        verify(messageService).addMessage(CONV_ID, "user", longMessage, null);
        verify(messageService).addMessage(CONV_ID, "assistant", "好的，我们开始。", null);
    }

    @Test
    @DisplayName("create：手动指定 Planner 时严格校验并钉到会话，选人按钉住的 ID 走（显式 CLARIFY）")
    void shouldCreateWithPinnedPlanner() {
        when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            c.setId(CONV_ID);
            return true;
        });
        when(plannerAgentPicker.pick(9L)).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "做一个报表", 1)));
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success(
                        "{\"type\":\"question\",\"message\":\"目标是什么？\"}", "stop", "llm", 100));

        RequirementClarifyService.ClarifyConversationDetail detail =
                clarifyService.create("做一个报表", 9L, null, RequirementClarifyService.MODE_CLARIFY);

        assertThat(detail.getConversation().getPlannerAgentId()).isEqualTo(9L);
        verify(plannerAgentPicker).validateSelectable(9L);
        // 决策轮与主回复轮各 pick 一次（钉住的 Planner 跟随到两轮调用）
        verify(plannerAgentPicker, times(2)).pick(9L);
    }

    // ══════════════════════════════════════════════════════════════
    //  GT-14-F2：workspaceId 新建会话透传
    // ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("orchestrator.createConversation：合法 workspaceId ⇒ 先校验一次再 save 且实体 workspaceId 命中")
    void createConversationValidWorkspaceValidatesBeforeSave() {
        when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            c.setId(CONV_ID);
            return true;
        });

        orchestrator.createConversation("做一个报表", null, null, null, WORKSPACE_ID);

        verify(conversationService).validateWorkspaceBindable(WORKSPACE_ID);
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isEqualTo(WORKSPACE_ID);
    }

    @Test
    @DisplayName("orchestrator.createConversation：null workspaceId ⇒ 不调校验、save 实体为 null")
    void createConversationNullWorkspaceSkipsValidation() {
        when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            c.setId(CONV_ID);
            return true;
        });

        orchestrator.createConversation("做一个报表", null, null, null, null);

        verify(conversationService, never()).validateWorkspaceBindable(any());
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isNull();
    }

    @Test
    @DisplayName("orchestrator.createConversation：非法 workspaceId ⇒ 抛 BizException 且 save 零调用")
    void createConversationInvalidWorkspaceRejectsBeforeSave() {
        doThrow(new BizException(400, "所属项目已下架，请重新选择项目"))
                .when(conversationService).validateWorkspaceBindable(WORKSPACE_ID);

        assertThatThrownBy(() -> orchestrator.createConversation(
                "做一个报表", null, null, null, WORKSPACE_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("所属项目已下架");

        verify(conversationService, never()).save(any());
    }

    @Test
    @DisplayName("createWithClientToken：合法 workspaceId ⇒ 校验一次、save 实体 workspaceId 命中")
    void createWithClientTokenValidWorkspaceSavesBinding() {
        when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            c.setId(CONV_ID);
            return true;
        });
        stubChatLlmRound("你好！");

        clarifyService.createWithClientToken("你好", null, null, null, WORKSPACE_ID);

        verify(conversationService).validateWorkspaceBindable(WORKSPACE_ID);
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isEqualTo(WORKSPACE_ID);
    }

    @Test
    @DisplayName("createWithClientToken：null workspaceId ⇒ 不调校验、save 实体为 null")
    void createWithClientTokenNullWorkspaceSkipsValidation() {
        when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            c.setId(CONV_ID);
            return true;
        });
        stubChatLlmRound("你好！");

        clarifyService.createWithClientToken("你好", null, null, null, null);

        verify(conversationService, never()).validateWorkspaceBindable(any());
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isNull();
    }

    @Test
    @DisplayName("createWithClientToken：非法 workspaceId ⇒ 抛 BizException 且不 save、不进 LLM")
    void createWithClientTokenInvalidWorkspaceRejectsBeforeSave() {
        doThrow(new BizException(403, "无权绑定该项目工作区: projectId=12"))
                .when(conversationService).validateWorkspaceBindable(WORKSPACE_ID);

        assertThatThrownBy(() -> clarifyService.createWithClientToken(
                "你好", null, null, null, WORKSPACE_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权绑定该项目工作区");

        verify(conversationService, never()).save(any());
        verifyNoInteractions(platformAgentExecutionService);
    }

    @Test
    @DisplayName("createClarify：合法 workspaceId ⇒ 校验一次、save 实体 workspaceId 命中并切 CLARIFY")
    void createClarifyValidWorkspaceSavesBinding() {
        when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            c.setId(CONV_ID);
            return true;
        });
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());
        stubLlmRound("{\"type\":\"question\",\"message\":\"目标是什么？\"}");

        clarifyService.createClarify("做一个报表", null, null, null, WORKSPACE_ID);

        verify(conversationService).validateWorkspaceBindable(WORKSPACE_ID);
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isEqualTo(WORKSPACE_ID);
    }

    @Test
    @DisplayName("createClarify：null workspaceId ⇒ 不调校验、save 实体为 null")
    void createClarifyNullWorkspaceSkipsValidation() {
        when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            c.setId(CONV_ID);
            return true;
        });
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());
        stubLlmRound("{\"type\":\"question\",\"message\":\"目标是什么？\"}");

        clarifyService.createClarify("做一个报表", null, null, null, null);

        verify(conversationService, never()).validateWorkspaceBindable(any());
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isNull();
    }

    @Test
    @DisplayName("createClarify：非法 workspaceId ⇒ 抛 BizException、不 save、不切模式")
    void createClarifyInvalidWorkspaceRejectsBeforeSave() {
        doThrow(new BizException(400, "工作区不存在或已下架，请重新选择项目: workspaceId=" + WORKSPACE_ID))
                .when(conversationService).validateWorkspaceBindable(WORKSPACE_ID);

        assertThatThrownBy(() -> clarifyService.createClarify(
                "做一个报表", null, null, null, WORKSPACE_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("工作区不存在或已下架");

        verify(conversationService, never()).save(any());
        verify(conversationService, never()).lambdaUpdate();
    }

    @Test
    @DisplayName("create：指定的 Planner 不可选时拒绝建会，不落库")
    void shouldRejectCreateWhenPinnedPlannerNotSelectable() {
        doThrow(new BizException("外部 Agent 暂不支持对话澄清，请选择平台内 Planner: cli-agent"))
                .when(plannerAgentPicker).validateSelectable(99L);

        assertThatThrownBy(() -> clarifyService.create("做一个报表", 99L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("暂不支持对话澄清");
        verify(conversationService, never()).save(any(RequirementConversation.class));
    }

    // ════════════════════════════════════════════════════════════
    //  retryRound
    // ════════════════════════════════════════════════════════════

    @Test
    @DisplayName("retry：最后一条是 user 消息时重跑一轮 LLM（含联网搜索），不新增 user 消息不加轮数")
    void shouldRetryLlmRoundWithoutNewUserMessage() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
        when(webSearchProperties.getMaxResults()).thenReturn(5);
        when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                        WebSearchResult.builder().title("OpenMaic 官网")
                                .url("https://open.maic.chat/").snippet("OpenMaic 开放平台官网").build()))));
        stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

        clarifyService.retryRound(CONV_ID);

        assertThat(conversation.getRoundCount()).isEqualTo(1);
        verify(messageService, never()).addMessage(eq(CONV_ID), eq("user"), anyString(), any());
        // 重试轮同样触发联网搜索（搜索词 = 最后一条 user 消息，经平台工具 web_search），结果注入 Prompt 与 payload
        verify(toolExecutor).execute(eq("web_search"), contains("做一个报表"));
        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), eq("验收标准是什么？"),
                payloadCaptor.capture());
        assertThat(payloadCaptor.getValue())
                .contains("\"webSearch\"")
                .contains("OpenMaic 官网")
                .contains("\"total\":1");
    }

    @Test
    @DisplayName("retry：会话联网搜索开关关闭时重跑不检索，payload 保持 NULL")
    void shouldRetryWithoutWebSearchWhenDisabled() {
        RequirementConversation conversation = activeConversation();
        conversation.setWebSearchEnabled(false);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

        clarifyService.retryRound(CONV_ID);

        verify(toolExecutor, never()).execute(eq("web_search"), anyString());
        verify(messageService).addMessage(CONV_ID, "assistant", "验收标准是什么？", null);
    }

    @Test
    @DisplayName("retry：最后一条已有助手回复时拒绝重试")
    void shouldRejectRetryWhenLastMessageAnswered() {
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());
        when(messageService.listByConversation(CONV_ID)).thenReturn(List.of(
                message("user", "做一个报表", 1),
                message("assistant", "目标是什么？", 2)));

        assertThatThrownBy(() -> clarifyService.retryRound(CONV_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无需重试");
        verify(platformAgentExecutionService, never())
                .executeSync(anyLong(), any(AgentTask.class));
    }

    @Test
    @DisplayName("retry（CHAT 模式）：重跑 决策 + 搜索（LLM 优化词）+ 主回复，不新增 user 消息不加轮数")
    void shouldRetryChatRoundWithDecisionAndSearch() {
        RequirementConversation conversation = activeConversation();
        conversation.setMode(RequirementClarifyService.MODE_CHAT);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(webSearchProperties.getMaxResults()).thenReturn(5);
        when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                        WebSearchResult.builder().title("行情速递")
                                .url("https://a.example/1").snippet("摘要").build()))));
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "最新行情怎样", 1)));
        // 先注册主回复 any stub，再注册决策轮 stub（retry 同样走 决策 → 搜索 → 主回复）
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success("行情如下：", "stop", "llm", 100));
        stubDecisionRound(decisionChatWithSearch("最新行情"));

        clarifyService.retryRound(CONV_ID);

        // 重试不加用户消息、不加轮数（失败那轮已计入）
        verify(messageService, never()).addMessage(eq(CONV_ID), eq("user"), anyString(), any());
        assertThat(conversation.getRoundCount()).isEqualTo(1);
        // LLM 优化词优先搜索，主回复落库（payload 携带 webSearch 查验键）
        verify(toolExecutor).execute(eq("web_search"), contains("最新行情"));
        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), eq("行情如下："),
                payloadCaptor.capture());
        assertThat(payloadCaptor.getValue()).contains("\"webSearch\"").contains("行情速递");
        // 决策轮与主回复轮各恰一次（§6.166 同语义：retry 与 sendMessage 走同一 runRoundCore）
        verify(platformAgentExecutionService, times(1)).executeSync(anyLong(),
                argThat(task -> task != null
                        && DECISION_SCENE.equals(task.getContext() == null
                        ? null : task.getContext().get("scene"))));
        verify(platformAgentExecutionService, times(1)).executeSync(anyLong(),
                argThat(task -> task != null
                        && "requirement_chat".equals(task.getContext() == null
                        ? null : task.getContext().get("scene"))));
    }

    // ══════════════════════════════════════════════════════════════
    //  finalize / abandon
    // ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("finalize：无终稿时拒绝")
    void shouldRejectFinalizeWithoutFinalDraft() {
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());

        assertThatThrownBy(() -> clarifyService.finalize(CONV_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("尚无终稿");
        verify(taskService, never()).save(any());
    }

    @Test
    @DisplayName("finalize：成功建 PENDING 任务，会话回填 task_id 并 FINALIZED，记 timeline")
    void shouldFinalizeAndCreateTask() {
        RequirementConversation conversation = activeConversation();
        conversation.setFinalTitle("搭建日报模块");
        conversation.setFinalDescription("## 背景\n做日报");
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(taskService.createFromDraft(any(TaskDraft.class))).thenAnswer(inv -> {
            TaskDraft d = inv.getArgument(0);
            return new TaskView(300L, d.title(), d.description(), null, null, null, null, null,
                    d.status(), null, null, d.context(), null, null, null,
                    com.helloai.common.constant.TaskArchetype.parse(d.taskArchetype()));
        });
        when(agentService.listProfilesByRole(AgentRole.PLANNER)).thenReturn(List.of(llmPlanner()));

        TaskView task = clarifyService.finalize(CONV_ID);

        assertThat(task.id()).isEqualTo(300L);
        assertThat(task.title()).isEqualTo("搭建日报模块");
        assertThat(task.status()).isEqualTo(TaskStatus.PENDING);
        // TD-6：context 由「可空」改为恒初始化并写入 conversationId——拆解期上下文快照
        // 据此取会话附件清单（此前无来源）；无需求包时候不写 requirementPackage 键，
        // 故对既有消费方的语义等价于改造前的「无包」
        assertThat(task.context())
                .containsEntry(TaskContextKeys.CONVERSATION_ID, CONV_ID)
                .doesNotContainKey(RequirementPackageParser.CONTEXT_KEY_REQUIREMENT_PACKAGE);
        assertThat(conversation.getTaskId()).isEqualTo(300L);
        assertThat(conversation.getStatus()).isEqualTo(RequirementClarifyService.STATUS_FINALIZED);
        // CAS 推进 + task_id 定点回填各走一次 lambdaUpdate（不再有全字段 updateById）
        verify(conversationService, times(2)).lambdaUpdate();
        verify(conversationService, never()).updateById(any());
        verify(agentInboxService).send(eq(9L), anyString(), eq("task.created"),
                anyString(), anyString(), eq("task"), eq(300L), eq("HIGH"));
        verify(taskTimelineService).recordEvent(
                eq(300L), isNull(), eq("task_created_from_clarify"),
                eq(AgentRole.PLANNER), isNull(), anyMap());
    }

    @Test
    @DisplayName("TD-4 finalize：终稿 package 带 archetype → 建任务 TaskDraft 透传")
    void shouldCarryArchetypeFromFinalPackage() {
        RequirementConversation conversation = activeConversation();
        conversation.setFinalTitle("Q3 竞品分析报告");
        conversation.setFinalDescription("## 背景\n做竞品分析");
        conversation.setFinalPackage(Map.of(
                "goal", "输出竞品分析报告",
                "archetype", "DOCUMENT"));
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(taskService.createFromDraft(any(TaskDraft.class))).thenAnswer(inv -> {
            TaskDraft d = inv.getArgument(0);
            return new TaskView(300L, d.title(), d.description(), null, null, null, null, null,
                    d.status(), null, null, d.context(), null, null, null,
                    com.helloai.common.constant.TaskArchetype.parse(d.taskArchetype()));
        });
        when(agentService.listProfilesByRole(AgentRole.PLANNER)).thenReturn(List.of(llmPlanner()));

        clarifyService.finalize(CONV_ID);

        ArgumentCaptor<TaskDraft> captor = ArgumentCaptor.forClass(TaskDraft.class);
        verify(taskService).createFromDraft(captor.capture());
        // TD-4：package.archetype 透传到 TaskDraft，落 task.task_archetype
        assertThat(captor.getValue().taskArchetype()).isEqualTo("DOCUMENT");
        // context 仍写 conversationId + requirementPackage
        assertThat(captor.getValue().context())
                .containsEntry(TaskContextKeys.CONVERSATION_ID, CONV_ID)
                .containsEntry(RequirementPackageParser.CONTEXT_KEY_REQUIREMENT_PACKAGE,
                        conversation.getFinalPackage());
    }

    @Test
    @DisplayName("TD-4 finalize：终稿无 package / 无 archetype → 回落 BUILD（不做猜测性判定）")
    void shouldFallbackArchetypeToBuildWhenAbsent() {
        // 无 finalPackage（终稿走纯文本路径）
        RequirementConversation conversation = activeConversation();
        conversation.setFinalTitle("搭建日报模块");
        conversation.setFinalDescription("## 背景\n做日报");
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(taskService.createFromDraft(any(TaskDraft.class))).thenAnswer(inv -> {
            TaskDraft d = inv.getArgument(0);
            return new TaskView(300L, d.title(), d.description(), null, null, null, null, null,
                    d.status(), null, null, d.context(), null, null, null,
                    com.helloai.common.constant.TaskArchetype.parse(d.taskArchetype()));
        });
        when(agentService.listProfilesByRole(AgentRole.PLANNER)).thenReturn(List.of(llmPlanner()));

        clarifyService.finalize(CONV_ID);

        ArgumentCaptor<TaskDraft> captor = ArgumentCaptor.forClass(TaskDraft.class);
        verify(taskService).createFromDraft(captor.capture());
        assertThat(captor.getValue().taskArchetype()).isEqualTo("BUILD");
    }

    @Test
    @DisplayName("finalize：CAS 推进失败（并发已终稿）拒绝建任务")
    void shouldRejectFinalizeWhenCasFails() {
        RequirementConversation conversation = activeConversation();
        conversation.setFinalTitle("标题");
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        // 覆盖 setUp 默认链：CAS 条件更新影响行数 0 → 并发一方已推进 FINALIZED
        when(convUpdateChain.update()).thenReturn(false);

        assertThatThrownBy(() -> clarifyService.finalize(CONV_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("会话状态已变化");
        verify(taskService, never()).save(any());
    }

    @Test
    @DisplayName("finalize：会话已关联存活任务时拒绝重复创建（幂等防御）")
    void shouldRejectFinalizeWhenTaskAlreadyLinked() {
        RequirementConversation conversation = activeConversation();
        conversation.setFinalTitle("标题");
        conversation.setTaskId(300L);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(taskService.getView(300L)).thenReturn(new TaskView(300L, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null));

        assertThatThrownBy(() -> clarifyService.finalize(CONV_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请勿重复创建");
        verify(taskService, never()).save(any());
        verify(conversationService, never()).lambdaUpdate();
    }

    @Test
    @DisplayName("finalize：会话终稿需求包双写 task.context.requirementPackage（G-011 S2）")
    void shouldFinalizeAndWriteRequirementPackageToTaskContext() {
        RequirementConversation conversation = activeConversation();
        conversation.setFinalTitle("搭建日报模块");
        conversation.setFinalDescription("## 背景\n做日报");
        Map<String, Object> pkg = new HashMap<>();
        pkg.put("goal", "每日自动出报");
        pkg.put("scope", List.of("日报生成"));
        conversation.setFinalPackage(pkg);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(taskService.createFromDraft(any(TaskDraft.class))).thenAnswer(inv -> {
            TaskDraft d = inv.getArgument(0);
            return new TaskView(300L, d.title(), d.description(), null, null, null, null, null,
                    d.status(), null, null, d.context(), null, null, null, null);
        });
        when(agentService.listProfilesByRole(AgentRole.PLANNER)).thenReturn(List.of(llmPlanner()));

        TaskView task = clarifyService.finalize(CONV_ID);

        // 需求包原样双写，键名与 runningSpec 键空间隔离（拆解链经 RequirementPackageParser 读取）
        assertThat(task.context())
                .containsEntry("requirementPackage", pkg);
        assertThat(task.context().get("requirementPackage"))
                .isSameAs(pkg);
    }

    @Test
    @DisplayName("finalize：通知 PLANNER 失败不阻断建任务")
    void shouldFinalizeEvenWhenInboxNotifyFails() {
        RequirementConversation conversation = activeConversation();
        conversation.setFinalTitle("标题");
        conversation.setFinalDescription("描述");
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(taskService.createFromDraft(any(TaskDraft.class))).thenAnswer(inv -> {
            TaskDraft d = inv.getArgument(0);
            return new TaskView(301L, d.title(), d.description(), null, null, null, null, null,
                    d.status(), null, null, d.context(), null, null, null, null);
        });
        when(agentService.listProfilesByRole(AgentRole.PLANNER)).thenThrow(new RuntimeException("inbox down"));

        TaskView task = clarifyService.finalize(CONV_ID);

        assertThat(task.id()).isEqualTo(301L);
        assertThat(conversation.getStatus()).isEqualTo(RequirementClarifyService.STATUS_FINALIZED);
    }

    @Test
    @DisplayName("regenerate：会话终稿需求包复用双写（原任务已删悬挂重建）")
    void shouldRegenerateAndRewriteRequirementPackage() {
        RequirementConversation conversation = activeConversation();
        conversation.setStatus(RequirementClarifyService.STATUS_FINALIZED);
        conversation.setFinalTitle("搭建日报模块");
        conversation.setFinalDescription("描述");
        conversation.setTaskId(300L);
        Map<String, Object> pkg = new HashMap<>();
        pkg.put("goal", "每日自动出报");
        conversation.setFinalPackage(pkg);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        // 原任务已删除（悬挂软引用）→ 放行重建
        when(taskService.getView(300L)).thenReturn(null);
        when(taskService.createFromDraft(any(TaskDraft.class))).thenAnswer(inv -> {
            TaskDraft d = inv.getArgument(0);
            return new TaskView(301L, d.title(), d.description(), null, null, null, null, null,
                    d.status(), null, null, d.context(), null, null, null, null);
        });
        when(agentService.listProfilesByRole(AgentRole.PLANNER)).thenReturn(List.of(llmPlanner()));

        TaskView task = clarifyService.regenerate(CONV_ID);

        assertThat(task.id()).isEqualTo(301L);
        assertThat(conversation.getTaskId()).isEqualTo(301L);
        // regenerate 复用会话侧需求包（权威存储于会话），不依赖旧任务
        assertThat(task.context()).containsEntry("requirementPackage", pkg);
    }

    @Test
    @DisplayName("abandon：ACTIVE → ABANDONED；非 ACTIVE 拒绝")
    void shouldAbandonActiveConversationOnly() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);

        clarifyService.abandon(CONV_ID);
        assertThat(conversation.getStatus()).isEqualTo(RequirementClarifyService.STATUS_ABANDONED);
        verify(conversationService).updateById(conversation);

        assertThatThrownBy(() -> clarifyService.abandon(CONV_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("会话已结束");
    }

    @Test
    @DisplayName("delete：仅 ABANDONED 放行；附件硬删 + 消息与会话逻辑删除各一次")
    void shouldDeleteAbandonedConversation() {
        RequirementConversation conversation = activeConversation();
        conversation.setStatus(RequirementClarifyService.STATUS_ABANDONED);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(chatAttachmentService.deleteByConversation(CONV_ID)).thenReturn(3);

        clarifyService.delete(CONV_ID);

        // `G-041`：会话删除必须连带硬删附件，否则子任务装配仍能把图送给模型
        verify(chatAttachmentService).deleteByConversation(CONV_ID);
        verify(messageService).removeByConversation(CONV_ID);
        verify(conversationService).removeById(CONV_ID);
    }

    @Test
    @DisplayName("G-041 顺序：附件必须在删会话之前清（先删会话则残留附件再无入口可清）")
    void deleteShouldPurgeAttachmentsBeforeConversation() {
        RequirementConversation conversation = activeConversation();
        conversation.setStatus(RequirementClarifyService.STATUS_ABANDONED);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);

        clarifyService.delete(CONV_ID);

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(
                chatAttachmentService, messageService, conversationService);
        inOrder.verify(chatAttachmentService).deleteByConversation(CONV_ID);
        inOrder.verify(messageService).removeByConversation(CONV_ID);
        inOrder.verify(conversationService).removeById(CONV_ID);
    }

    @Test
    @DisplayName("delete：非 ABANDONED（ACTIVE）拒绝且不删任何数据")
    void shouldRejectDeleteNonAbandonedConversation() {
        when(conversationService.getById(CONV_ID)).thenReturn(activeConversation());

        assertThatThrownBy(() -> clarifyService.delete(CONV_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("仅已放弃的会话可删除");
        // 守卫先于任何写入：附件也不能被提前清掉
        verify(chatAttachmentService, never()).deleteByConversation(anyLong());
        verify(messageService, never()).removeByConversation(anyLong());
        verify(conversationService, never()).removeById(anyLong());
    }

    @Test
    @DisplayName("delete：会话不存在拒绝")
    void shouldRejectDeleteMissingConversation() {
        when(conversationService.getById(CONV_ID)).thenReturn(null);

        assertThatThrownBy(() -> clarifyService.delete(CONV_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("澄清会话不存在");
        verify(chatAttachmentService, never()).deleteByConversation(anyLong());
        verify(messageService, never()).removeByConversation(anyLong());
        verify(conversationService, never()).removeById(anyLong());
    }

    @Test
    @DisplayName("listConversations：按 kind 分流，缺省 REQUIREMENT，显式值原样下推")
    void shouldFilterConversationListByKind() {
        LambdaQueryChainWrapper<RequirementConversation> chain = mock(LambdaQueryChainWrapper.class);
        when(conversationService.lambdaQuery()).thenReturn(chain);
        when(chain.eq(any(), any())).thenReturn(chain);
        when(chain.and(any())).thenReturn(chain);
        // orderByDesc(R) 与 orderByDesc(List<R>) 重载在有参匹配下歧义，显式收窄到单列版本
        when(chain.orderByDesc((SFunction<RequirementConversation, ?>) any())).thenReturn(chain);
        when(chain.last(anyString())).thenReturn(chain);
        when(chain.list()).thenReturn(List.of(activeConversation()));

        try (MockedStatic<CurrentUser> currentUser = mockStatic(CurrentUser.class)) {
            currentUser.when(CurrentUser::userId).thenReturn(7L);
            clarifyService.listConversations(null);
            clarifyService.listConversations("assistant");
        }

        ArgumentCaptor<Object> kinds = ArgumentCaptor.forClass(Object.class);
        verify(chain, times(2)).eq(any(), kinds.capture());
        assertThat(kinds.getAllValues()).containsExactly("REQUIREMENT", "ASSISTANT");
    }

    @Test
    @DisplayName("kind 守卫：助理会话不能借道澄清发送链路写入")
    void shouldRejectAssistantConversationOnClarifySend() {
        RequirementConversation conversation = activeConversation();
        conversation.setKind(RequirementClarifyService.KIND_ASSISTANT);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);

        assertThatThrownBy(() -> clarifyService.sendMessage(CONV_ID, "继续"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("助理对话");
        verify(messageService, never()).addMessage(anyLong(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("kind 守卫：助理会话不能被需求对话删除入口删除")
    void shouldRejectDeletingAssistantConversation() {
        RequirementConversation conversation = activeConversation();
        conversation.setKind(RequirementClarifyService.KIND_ASSISTANT);
        conversation.setStatus(RequirementClarifyService.STATUS_ABANDONED);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);

        assertThatThrownBy(() -> clarifyService.delete(CONV_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("助理对话");
        verify(messageService, never()).removeByConversation(anyLong());
        verify(conversationService, never()).removeById(anyLong());
    }

    // ══════════════════════════════════════════════════════════════
    //  TaskDirect：/task 直达拆解（终稿直出轮，final 自动建任务）
    // ══════════════════════════════════════════════════════════════

    /** 终稿直出轮返回的 final JSON（含 fence，parseReply 容错）。 */
    private static final String DIRECT_FINAL_JSON = """
            ```json
            {"type":"final","progress":100,"title":"搭建电商后台","message":"已整理需求要点，可直接创建任务","description":"## 背景与目标\\n电商后台；## 范围与边界\\n登录/商品/订单；## 交付物\\n可用系统；## 验收标准\\n三模块可用"}
            ```
            """;

    /** 终稿直出轮返回的 structured 追问 JSON（信息严重不足降级路径）。 */
    private static final String DIRECT_QUESTION_JSON = """
            ```json
            {"type":"question","mode":"structured","progress":30,"message":"请补充关键信息：","questions":[{"id":"q1","text":"使用什么技术栈？","multiple":false,"allowCustom":true,"customPlaceholder":"补充说明","options":[{"label":"Spring Boot","value":"sb","recommended":true},{"label":"Vue","value":"vue","recommended":false}]}]}
            ```
            """;

    /** 构造 /task 直达拆解轮的标准 stub：选人 + 历史 + LLM 结果。
     *  联网搜索不 stub（webSearchProperties 未钉 → getQueryKeywordLimit 默认 0 → 候选词截断为空
     *  → 编排器直接返回 null 不触发搜索，与既有 CLARIFY 用例同构，不引入多余 stub）。 */
    private void stubTaskDirectLlmRound(String output, String userContent) {
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(anyLong()))
                .thenReturn(List.of(message("user", userContent, 1)));
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success(output, "stop", "llm", 100));
    }

    /** 建任务 stub：save 回填 id 300L，通知 PLANNER 返回在班 Agent。 */
    private void stubCreateTask() {
        when(taskService.createFromDraft(any(TaskDraft.class))).thenAnswer(inv -> {
            TaskDraft d = inv.getArgument(0);
            return new TaskView(300L, d.title(), d.description(), null, null, null, null, null,
                    d.status(), null, null, d.context(), null, null, null, null);
        });
        when(agentService.listProfilesByRole(AgentRole.PLANNER)).thenReturn(List.of(llmPlanner()));
    }

    @Test
    @DisplayName("/task：附加文本落库切 CLARIFY，产出 final 自动建任务并 FINALIZED")
    void shouldTaskCommandDirectlyFinalizeAndCreateTask() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubTaskDirectLlmRound(DIRECT_FINAL_JSON, "搭建一个电商后台：用户登录、商品管理、订单管理");
        stubCreateTask();

        RequirementClarifyService.ClarifyConversationDetail detail =
                clarifyService.sendMessage(CONV_ID, "/task 搭建一个电商后台：用户登录、商品管理、订单管理");

        assertThat(detail.getConversation().getStatus())
                .isEqualTo(RequirementClarifyService.STATUS_FINALIZED);
        assertThat(detail.getConversation().getTaskId()).isEqualTo(300L);
        assertThat(detail.getConversation().getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
        assertThat(conversation.getFinalTitle()).isEqualTo("搭建电商后台");
        // 命令前缀不落消息，仅附加文本落库，轮数 +1
        verify(messageService).addMessage(eq(CONV_ID), eq("user"),
                eq("搭建一个电商后台：用户登录、商品管理、订单管理"), isNull());
        assertThat(conversation.getRoundCount()).isEqualTo(2);
        verify(taskService).createFromDraft(any(TaskDraft.class));
        verify(taskTimelineService).recordEvent(
                eq(300L), isNull(), eq("task_created_from_clarify_direct"),
                eq(AgentRole.PLANNER), isNull(), anyMap());
    }

    @Test
    @DisplayName("/task：LLM 输出追问（信息不足）降级普通澄清，不建任务不 FINALIZED")
    void shouldTaskCommandDegradeToQuestionWhenInfoInsufficient() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubTaskDirectLlmRound(DIRECT_QUESTION_JSON, "搭建一个电商后台");

        RequirementClarifyService.ClarifyConversationDetail detail =
                clarifyService.sendMessage(CONV_ID, "/task 搭建一个电商后台");

        assertThat(detail.getConversation().getStatus())
                .isEqualTo(RequirementClarifyService.STATUS_ACTIVE);
        assertThat(conversation.getFinalTitle()).isNull();
        assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
        // 追问落库（结构化卡），不触发建任务
        verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), anyString(), any());
        verify(taskService, never()).createFromDraft(any(TaskDraft.class));
    }

    @Test
    @DisplayName("/task 裸命令（无附加文本）：不落 user 消息不加轮数，基于历史直出终稿")
    void shouldTaskCommandWithoutExtraKeepExistingMessages() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubTaskDirectLlmRound(DIRECT_FINAL_JSON, "历史需求描述");
        stubCreateTask();

        clarifyService.sendMessage(CONV_ID, "/task");

        verify(messageService, never()).addMessage(eq(CONV_ID), eq("user"), anyString(), any());
        assertThat(conversation.getRoundCount()).isEqualTo(1);
        verify(taskService).createFromDraft(any(TaskDraft.class));
    }

    @Test
    @DisplayName("/task：澄清轮数已达上限仍放行（逃生通道），直达建任务")
    void shouldTaskCommandBypassRoundLimit() {
        RequirementConversation conversation = activeConversation();
        conversation.setRoundCount(20);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubTaskDirectLlmRound(DIRECT_FINAL_JSON, "搭建一个电商后台");
        stubCreateTask();

        clarifyService.sendMessage(CONV_ID, "/task 搭建一个电商后台");

        verify(taskService).createFromDraft(any(TaskDraft.class));
    }

    @Test
    @DisplayName("create 首条 /task：会话标题取附加文本（命令前缀不落标题）")
    void shouldCreateTitleUseTaskCommandExtra() {
        ArgumentCaptor<RequirementConversation> captor = ArgumentCaptor.forClass(RequirementConversation.class);
        when(conversationService.save(captor.capture())).thenAnswer(inv -> {
            RequirementConversation saved = captor.getValue();
            saved.setId(201L);
            return true;
        });
        stubTaskDirectLlmRound(DIRECT_FINAL_JSON, "帮我建一个博客系统");
        stubCreateTask();

        clarifyService.create("/task 帮我建一个博客系统", null, null);

        assertThat(captor.getValue().getTitle()).isEqualTo("帮我建一个博客系统");
    }

    @Test
    @DisplayName("detail：绑定工作区的项目回显按 workspace.project_id 解析（不靠项目默认 workspace 反查）")
    void detail_resolvesProjectByWorkspaceProjectId() {
        RequirementConversation conversation = activeConversation();
        conversation.setWorkspaceId(77L);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(messageService.listByConversation(CONV_ID)).thenReturn(List.of());
        when(projectCatalogService.describeWorkspace(77L)).thenReturn(
                new ProjectCatalogService.WorkspaceDetails(
                        ProjectCatalogService.WorkspaceStatus.USABLE,
                        77L, 11L, "Alpha", "https://github.com/acme/alpha", "develop"));

        ClarifyConversationDetail view = clarifyService.detail(CONV_ID);

        assertThat(view.getWorkspaceProjectId()).isEqualTo(11L);
        assertThat(view.getWorkspaceProjectName()).isEqualTo("Alpha");
    }

    @Test
    @DisplayName("detail：未绑定工作区不查询项目目录，回显字段为空")
    void detail_unboundWorkspaceSkipsProjectLookup() {
        RequirementConversation conversation = activeConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(messageService.listByConversation(CONV_ID)).thenReturn(List.of());

        ClarifyConversationDetail view = clarifyService.detail(CONV_ID);

        assertThat(view.getWorkspaceProjectId()).isNull();
        assertThat(view.getWorkspaceProjectName()).isNull();
        verify(projectCatalogService, org.mockito.Mockito.never()).describeWorkspace(anyLong());
    }

    // ══════════════════════════════════════════════════════════════
    //  ChatModeAndSwitch：CHAT 自由对话 / CLARIFY 方案澄清双模式
    //  （外层 @BeforeEach 先执行，clarifyService 与全部 @Mock 直接复用）
    // ══════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ChatModeAndSwitch：双模式分派与切换")
    class ChatModeAndSwitch {

        private RequirementConversation chatConversation() {
            RequirementConversation conversation = activeConversation();
            conversation.setMode(RequirementClarifyService.MODE_CHAT);
            return conversation;
        }

        /** 构造确认卡确认选择（selections 快照元素）。 */
        private RequirementClarifyService.ClarifySelection createConfirmSelection(String value) {
            RequirementClarifyService.ClarifySelection selection =
                    new RequirementClarifyService.ClarifySelection();
            selection.setQuestionId(ConfirmCardProtocol.CONFIRM_QUESTION_ID);
            selection.setQuestionText(ConfirmCardProtocol.CONFIRM_QUESTION_TEXT);
            selection.setValues(List.of(value));
            selection.setLabels(List.of(value));
            return selection;
        }

        @Test
        @DisplayName("CHAT 轮未触发搜索：LLM 纯文本直接落库，payload 为 NULL，round_count+1")
        void chatRoundStoresPlainTextWithoutPayload() {
            RequirementConversation conversation = chatConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("你好！请问想了解什么？");

            RequirementClarifyService.ClarifyConversationDetail detail =
                    clarifyService.sendMessage(CONV_ID, "你好");

            assertThat(detail.getConversation().getRoundCount()).isEqualTo(2);
            assertThat(conversation.getFinalTitle()).isNull();
            verify(messageService).addMessage(CONV_ID, "user", "你好", null);
            // payload NULL：纯文本消息，不做 JSON 协议解析
            verify(messageService).addMessage(CONV_ID, "assistant", "你好！请问想了解什么？", null);
            // AUTO 决策 need_search=false：本轮不触发搜索
            verify(toolExecutor, never()).execute(eq("web_search"), anyString());
            verify(conversationService, times(1)).updateById(conversation);
        }

        @Test
        @DisplayName("CHAT 轮：使用通用助手模板（含 AI 助手角色），不含澄清五维度清单")
        void chatRoundUsesChatPromptTemplate() {
            RequirementConversation conversation = chatConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("可以，继续聊。");

            clarifyService.sendMessage(CONV_ID, "你好");

            ArgumentCaptor<AgentTask> taskCaptor = ArgumentCaptor.forClass(AgentTask.class);
            verify(platformAgentExecutionService, times(2)).executeSync(anyLong(), taskCaptor.capture());
            // 第 2 次调用是主回复轮（第 1 次为联合决策轮），取主回复 prompt 断言模板
            assertThat(taskCaptor.getAllValues().get(1).getUserPrompt())
                    .contains("AI 助手")
                    // CHAT 模板新增「输出形态」节（追问时可输出 structured JSON）
                    .contains("输出形态")
                    .doesNotContain("五维度自检清单");
        }

        @Test
        @DisplayName("老数据兼容：mode NULL 视为 CLARIFY——澄清模板 + 首轮联网搜索触发（行为回归）")
        void legacyNullModeTreatedAsClarify() {
            RequirementConversation conversation = activeConversation();
            conversation.setRoundCount(0);
            conversation.setMode(null);
            conversation.setWebSearchEnabled(null); // 默认开启
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of())));
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "做一个报表", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success(
                            "{\"type\":\"question\",\"message\":\"验收标准是什么？\"}", "stop", "llm", 100));

            clarifyService.sendMessage(CONV_ID, "做一个报表");

            verify(toolExecutor).execute(eq("web_search"), anyString());
            ArgumentCaptor<AgentTask> taskCaptor = ArgumentCaptor.forClass(AgentTask.class);
            verify(platformAgentExecutionService).executeSync(anyLong(), taskCaptor.capture());
            assertThat(taskCaptor.getValue().getUserPrompt()).contains("资深需求分析师");
        }

        @Test
        @DisplayName("意图词不再触发正则匹配：LLM auto 意图路由替代，意图词走正常 CHAT LLM 调用")
        void intentPhraseGoesThroughNormalChatLlm() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(3);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("好的，我帮你梳理一下市场分析要点：");

            clarifyService.sendMessage(CONV_ID, "帮我分析一下市场，看看竞品");

            // 意图词不再触发 pendingClarifyConfirm（LLM auto 意图路由替代正则）
            assertThat(conversation.getPendingClarifyConfirm()).isNull();
            // 正常 CHAT 轮：轮数 +1，主回复 LLM 被调用（决策轮之外第二次调用）
            assertThat(conversation.getRoundCount()).isEqualTo(4);
            verify(platformAgentExecutionService).executeSync(anyLong(),
                    argThat(task -> task != null
                            && "requirement_chat".equals(task.getContext() == null
                            ? null : task.getContext().get("scene"))));
        }

        @Test
        @DisplayName("口语化意图词不再触发正则：走正常 CHAT LLM 调用")
        void colloquialIntentPhraseGoesThroughNormalChatLlm() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(3);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("好的，帮你梳理一下方案思路：");

            clarifyService.sendMessage(CONV_ID, "帮我梳理一下方案思路");

            // 意图词不再触发 pendingClarifyConfirm
            assertThat(conversation.getPendingClarifyConfirm()).isNull();
            assertThat(conversation.getRoundCount()).isEqualTo(4);
            verify(platformAgentExecutionService).executeSync(anyLong(),
                    argThat(task -> task != null
                            && "requirement_chat".equals(task.getContext() == null
                            ? null : task.getContext().get("scene"))));
        }

        @Test
        @DisplayName("CHAT 轮 AUTO + LLM 决策搜索：结果注入 CHAT 模板，纯文本回复 payload 携带 webSearch 查验键")
        void chatRoundTriggersWebSearch() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(0);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(webSearchProperties.isUrlFetchEnabled()).thenReturn(false);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                            WebSearchResult.builder().title("OpenMaic 官网")
                                    .url("https://open.maic.chat/").snippet("OpenMaic 开放平台官网").build()))));
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "你好", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success("你好！", "stop", "llm", 100));
            // 联合决策：AUTO 模式下 LLM 决策 need_search=true，优化词优先（与规则词同词，兼容原断言）
            stubDecisionRound(decisionChatWithSearch("你好"));

            clarifyService.sendMessage(CONV_ID, "你好");

            // 优先使用 LLM 优化词搜索（候选词第一位）
            verify(toolExecutor).execute(eq("web_search"), contains("你好"));
            // 联网资料注入 CHAT 通用助手模板（主回复轮 = 第 2 次 executeSync）
            ArgumentCaptor<AgentTask> taskCaptor = ArgumentCaptor.forClass(AgentTask.class);
            verify(platformAgentExecutionService, times(2)).executeSync(anyLong(), taskCaptor.capture());
            assertThat(taskCaptor.getAllValues().get(1).getUserPrompt())
                    .contains("AI 助手")
                    .contains("OpenMaic 官网");
            // 纯文本回复也携带 webSearch 查验键（与终稿轮同形态）
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), eq("你好！"), payloadCaptor.capture());
            assertThat(payloadCaptor.getValue())
                    .contains("\"webSearch\"")
                    .contains("OpenMaic 官网")
                    .contains("\"total\":1");
        }

        @Test
        @DisplayName("CHAT 会话开关关闭：不触发联网搜索，payload 保持 NULL")
        void chatRoundWebSearchDisabled() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(0);
            conversation.setWebSearchEnabled(false);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("你好！");

            clarifyService.sendMessage(CONV_ID, "你好");

            verify(toolExecutor, never()).execute(eq("web_search"), anyString());
            verify(messageService).addMessage(CONV_ID, "assistant", "你好！", null);
        }

        @Test
        @DisplayName("CHAT 轮决策解析失败：降级 chat 意图 + AUTO 规则搜索兜底 + 主回复正常（绝不阻塞）")
        void chatRoundDecisionFailure_degradesToChatWithRuleSearch() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(0);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                            WebSearchResult.builder().title("行情速递")
                                    .url("https://a.example/1").snippet("摘要").build()))));
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "帮我查一下最新行情", 1)));
            // 先注册主回复 any stub，再注册决策轮 stub（后注册优先：决策轮命中坏 JSON → 解析失败降级）
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success("最新行情如下：", "stop", "llm", 100));
            stubDecisionRound("\"这不是合法的决策对象\"");

            clarifyService.sendMessage(CONV_ID, "帮我查一下最新行情");

            // 降级 chat：主回复正常落库，轮数 +1，payload 携带搜索查验键
            assertThat(conversation.getRoundCount()).isEqualTo(1);
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), eq("最新行情如下："),
                    payloadCaptor.capture());
            assertThat(payloadCaptor.getValue())
                    .contains("\"webSearch\"")
                    .contains("行情速递");
            // AUTO 降级 → 规则搜索兜底（决策不可用不丢搜索机会，词=当前轮消息截断）
            verify(toolExecutor).execute(eq("web_search"), contains("帮我查一下最新行情"));
            // 决策轮 + 主回复轮各一次
            verify(platformAgentExecutionService, times(2)).executeSync(anyLong(), any(AgentTask.class));
        }

        @Test
        @DisplayName("CHAT 轮 AUTO + need_search=true：LLM 优化词在候选首位，优先于规划器规则词")
        void chatRoundAuto_llmQueryTakesPriorityOverPlannerQueries() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(0);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(searchQueryPlannerService.planQueries(anyString()))
                    .thenReturn(List.of("规则候选词"));
            when(toolExecutor.execute(eq("web_search"), contains("最新 AI 编程动态"))).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                            WebSearchResult.builder().title("AI 编程最新进展")
                                    .url("https://a.example/1").snippet("摘要").build()))));
            // 规则词「规则候选词」零结果（W-2 并行下两词并发，均需 stub；不 stub 会触发 strict 报错）
            when(toolExecutor.execute(eq("web_search"), contains("规则候选词"))).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of())));
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "你好", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success("最近 AI 编程这么火：", "stop", "llm", 100));
            stubDecisionRound(decisionChatWithSearch("最新 AI 编程动态"));

            clarifyService.sendMessage(CONV_ID, "你好");

            // 多词合并：LLM 优化词 + 规划器规则词都搜索（每词 perQuery=ceil(5/2)=3），URL 去重合并；
            // LLM 词命中 1 条、规则词零结果，total=1
            verify(toolExecutor).execute(eq("web_search"), contains("最新 AI 编程动态"));
            verify(toolExecutor).execute(eq("web_search"), contains("规则候选词"));
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), eq("最近 AI 编程这么火："),
                    payloadCaptor.capture());
            assertThat(payloadCaptor.getValue()).contains("\"webSearch\"").contains("AI 编程最新进展");
        }

        @Test
        @DisplayName("CHAT 轮 ALWAYS_ON（开关 true）：每轮搜索，need_search=false 也搜（LLM 只贡献优化词）")
        void chatRoundAlwaysOn_searchesEveryRound() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(0);
            conversation.setWebSearchEnabled(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                            WebSearchResult.builder().title("行情速递")
                                    .url("https://a.example/1").snippet("摘要").build()))));
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "你好", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success("这是最新行情：", "stop", "llm", 100));
            // ALWAYS_ON 忽略 need_search 的决策结果（false 也搜），仅取 search_query 作优化词
            stubDecisionRound("""
                    {"intent":"chat","intent_reason":"direct_answer","clarification_question":null,
                     "web_search":{"need_search":false,"search_query":"最新行情","reason":"每轮搜索"}}
                    """);

            clarifyService.sendMessage(CONV_ID, "你好");

            verify(toolExecutor).execute(eq("web_search"), contains("最新行情"));
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), eq("这是最新行情："),
                    payloadCaptor.capture());
            assertThat(payloadCaptor.getValue()).contains("\"webSearch\"").contains("行情速递");
        }

        @Test
        @DisplayName("CHAT 轮 URL 分离：直取页面正文注入 CHAT 模板，payload 携带 fetched 查验键")
        void chatRoundWithUrl_fetchesPageAndInjects() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(0);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(webSearchProperties.getMaxSnippetChars()).thenReturn(200);
            when(webSearchProperties.isUrlFetchEnabled()).thenReturn(true);
            when(webSearchProperties.getUrlFetchMaxPages()).thenReturn(2);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of())));
            when(pageFetchService.fetch("https://open.maic.chat/")).thenReturn(WebPageContent.builder()
                    .url("https://open.maic.chat/").ok(true)
                    .title("OpenMaic 官网").text("这里是官网正文内容").build());
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "你好", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success("好的，这是快速上手手册大纲：", "stop", "llm", 100));
            // 联合决策：AUTO 决策 need_search=true，LLM 优化词为剥离 URL 后的语义关键词
            stubDecisionRound(decisionChatWithSearch("快速上手 操作手册"));

            clarifyService.sendMessage(CONV_ID, "给我一份快速上手 https://open.maic.chat/ 的操作手册");

            // 搜索词不含裸 URL：LLM 优化词在候选首位，直取被提取出的 URL
            verify(pageFetchService).fetch("https://open.maic.chat/");
            // 直取正文（第一手资料）注入 CHAT 模板（主回复轮 = 第 2 次 executeSync）
            ArgumentCaptor<AgentTask> taskCaptor = ArgumentCaptor.forClass(AgentTask.class);
            verify(platformAgentExecutionService, times(2)).executeSync(anyLong(), taskCaptor.capture());
            assertThat(taskCaptor.getAllValues().get(1).getUserPrompt()).contains("这里是官网正文内容");
            // 纯文本回复 payload 携带 webSearch + fetched 查验键
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                    eq("好的，这是快速上手手册大纲："), payloadCaptor.capture());
            assertThat(payloadCaptor.getValue())
                    .contains("\"webSearch\"")
                    .contains("\"fetched\"")
                    .contains("OpenMaic 官网");
        }

        @Test
        @DisplayName("CHAT 轮数上限 50：49 轮正常续聊")
        void chatRoundFortyNineAllowed() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(49);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("继续。");

            clarifyService.sendMessage(CONV_ID, "继续");

            assertThat(conversation.getRoundCount()).isEqualTo(50);
        }

        @Test
        @DisplayName("CHAT 轮数上限 50：50 轮拒绝（引导转方案或新会话），不调 LLM 不落消息")
        void chatRoundAtLimitRejected() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(50);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);

            assertThatThrownBy(() -> clarifyService.sendMessage(CONV_ID, "再问一下"))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("自由对话轮数已达上限");
            verify(platformAgentExecutionService, never())
                    .executeSync(anyLong(), any(AgentTask.class));
            verify(messageService, never()).addMessage(anyLong(), anyString(), anyString(), any());
        }

        @Test
        @DisplayName("CHAT 达上限后意图词不再放行：LLM auto 意图路由替代，50 轮上限统一拒绝")
        void intentAtChatLimitNowRejected() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(50);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);

            assertThatThrownBy(() -> clarifyService.sendMessage(CONV_ID, "整理成方案"))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("自由对话轮数已达上限");
        }

        @Test
        @DisplayName("待确认状态确认卡点「确认」→ 转入 CLARIFY 并清标记，该条消息即澄清首轮（澄清模板 LLM）")
        void confirmCardSelectionSwitchesToClarifyRound() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(3);
            conversation.setPendingClarifyConfirm(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "帮我把讨论整理成方案", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success(
                            "{\"type\":\"question\",\"message\":\"验收标准是什么？\"}", "stop", "llm", 100));

            // 确认卡点「确认」：通过 selections 快照通道
            clarifyService.sendMessage(CONV_ID, "确认",
                    List.of(createConfirmSelection("确认")));

            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
            assertThat(conversation.getPendingClarifyConfirm()).isFalse();
            assertThat(conversation.getRoundCount()).isEqualTo(4);
            ArgumentCaptor<String> userPayloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("user"), eq("确认"),
                    userPayloadCaptor.capture());
            assertThat(userPayloadCaptor.getValue()).contains("\"selections\"");
            ArgumentCaptor<AgentTask> taskCaptor = ArgumentCaptor.forClass(AgentTask.class);
            verify(platformAgentExecutionService).executeSync(anyLong(), taskCaptor.capture());
            assertThat(taskCaptor.getValue().getUserPrompt()).contains("资深需求分析师");
        }

        @Test
        @DisplayName("CHAT 达 50 轮上限后确认卡点「确认」仍放行：转 CLARIFY 不被上限挡住")
        void confirmAtChatLimitStillSwitches() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(50);
            conversation.setPendingClarifyConfirm(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "帮我把讨论整理成方案", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success(
                            "{\"type\":\"question\",\"message\":\"验收标准是什么？\"}", "stop", "llm", 100));

            // 确认卡点「确认」（selections 快照通道）：逃生通道，不被 CHAT 50 轮上限挡住
            clarifyService.sendMessage(CONV_ID, "确认",
                    List.of(createConfirmSelection("确认")));

            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
            assertThat(conversation.getPendingClarifyConfirm()).isFalse();
            assertThat(conversation.getRoundCount()).isEqualTo(51);
        }

        @Test
        @DisplayName("待确认状态回复非确认内容 → 清标记继续自由对话（用户放弃转方案）")
        void nonConfirmMessageClearsPendingAndContinuesChat() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(3);
            conversation.setPendingClarifyConfirm(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("可以，继续聊。");

            clarifyService.sendMessage(CONV_ID, "再讲讲单体架构的细节");

            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
            assertThat(conversation.getPendingClarifyConfirm()).isFalse();
            // 走正常 CHAT 轮：纯文本落库、轮数 +1
            assertThat(conversation.getRoundCount()).isEqualTo(4);
            verify(messageService).addMessage(CONV_ID, "assistant", "可以，继续聊。", null);
        }

        @Test
        @DisplayName("待确认状态再次输入意图词 → 不再视为确认，清标记继续 CHAT（确认仅通过确认卡）")
        void intentDuringPendingConfirmClearsAndContinuesChat() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(3);
            conversation.setPendingClarifyConfirm(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("可以，继续聊。");

            clarifyService.sendMessage(CONV_ID, "继续聊聊");

            // 非确认消息：清标记继续 CHAT（LLM auto 意图路由替代），清标记继续 CHAT
            assertThat(conversation.getPendingClarifyConfirm()).isFalse();
            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
            verify(platformAgentExecutionService).executeSync(anyLong(),
                    argThat(task -> task != null
                            && "requirement_chat".equals(task.getContext() == null
                            ? null : task.getContext().get("scene"))));
        }

        @Test
        @DisplayName("create 首条消息含意图词 → 走正常 CHAT LLM 调用（LLM auto 意图路由替代正则）")
        void createIntentPhraseGoesThroughNormalChatLlm() {
            when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
                RequirementConversation c = inv.getArgument(0);
                c.setId(CONV_ID);
                return true;
            });
            stubChatLlmRound("好的，帮你梳理一下周报工具方案：");

            clarifyService.create("帮我梳理一下：做一个周报工具", null);

            ArgumentCaptor<RequirementConversation> convCaptor =
                    ArgumentCaptor.forClass(RequirementConversation.class);
            verify(conversationService).save(convCaptor.capture());
            // 新会话始终 CHAT 模式
            assertThat(convCaptor.getValue().getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
            // 正常调 LLM（决策轮 + 主回复轮各一次，不再走意图词正则拦截）
            verify(platformAgentExecutionService, times(2))
                    .executeSync(anyLong(), any(AgentTask.class));
        }

        @Test
        @DisplayName("create 缺省初始模式为 CHAT（产品决策：新会话默认自由对话）")
        void createDefaultsToChatMode() {
            when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
                RequirementConversation c = inv.getArgument(0);
                c.setId(CONV_ID);
                return true;
            });
            stubChatLlmRound("你好！");

            RequirementClarifyService.ClarifyConversationDetail detail = clarifyService.create("你好", null);

            assertThat(detail.getConversation().getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
            verify(messageService).addMessage(CONV_ID, "assistant", "你好！", null);
        }

        @Test
        @DisplayName("create：initialMode 已废弃忽略（LLM auto 意图路由取代），传非法值仍按 CHAT 建会")
        void createIgnoresDeprecatedInitialMode() {
            when(conversationService.save(any(RequirementConversation.class))).thenAnswer(inv -> {
                RequirementConversation c = inv.getArgument(0);
                c.setId(CONV_ID);
                return true;
            });
            stubChatLlmRound("你好！");

            clarifyService.create("你好", null, null, "BOGUS");

            ArgumentCaptor<RequirementConversation> captor =
                    ArgumentCaptor.forClass(RequirementConversation.class);
            verify(conversationService).save(captor.capture());
            assertThat(captor.getValue().getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
        }

        @Test
        @DisplayName("to-clarify：置位 CLARIFY + 一轮澄清 LLM 基于全量历史产追问（澄清模板），并清除待确认标记")
        void switchToClarifyRunsClarifyRound() {
            RequirementConversation conversation = chatConversation();
            conversation.setPendingClarifyConfirm(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "做一个报表", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success(
                            "{\"type\":\"question\",\"message\":\"验收标准是什么？\"}", "stop", "llm", 100));

            clarifyService.switchToClarify(CONV_ID);

            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
            assertThat(conversation.getPendingClarifyConfirm()).isFalse();
            verify(messageService).addMessage(CONV_ID, "assistant", "验收标准是什么？", null);
            ArgumentCaptor<AgentTask> taskCaptor = ArgumentCaptor.forClass(AgentTask.class);
            verify(platformAgentExecutionService).executeSync(anyLong(), taskCaptor.capture());
            assertThat(taskCaptor.getValue().getUserPrompt()).contains("资深需求分析师");
        }

        @Test
        @DisplayName("to-clarify：LLM 失败时 mode 已持久化 CLARIFY + 抛 BizException（前端可重试）")
        void switchToClarifyPersistsModeEvenOnLlmFailure() {
            RequirementConversation conversation = chatConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "做一个报表", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.failure("llm down", "stop", "llm"));

            assertThatThrownBy(() -> clarifyService.switchToClarify(CONV_ID))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("LLM 调用失败");
            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
        }

        @Test
        @DisplayName("to-clarify 带附加文本（/planner 命令路径）：先落库 user 消息进上下文，再切 CLARIFY 跑澄清轮")
        void switchToClarifyWithExtraMessage() {
            RequirementConversation conversation = chatConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "做一个报表", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success(
                            "{\"type\":\"question\",\"mode\":\"structured\",\"progress\":40,"
                                    + "\"message\":\"需要确认几个关键点\","
                                    + "\"questions\":[{\"text\":\"业务类型？\",\"options\":"
                                    + "[{\"label\":\"企业内部工具\",\"value\":\"opt_a\",\"recommended\":true},"
                                    + "{\"label\":\"SaaS 产品\",\"value\":\"opt_b\",\"recommended\":false}]}]}",
                            "stop", "llm", 100));

            clarifyService.switchToClarify(CONV_ID, "补充：团队 10 人，单体优先");

            // 附加文本先进上下文（user 消息，无 payload），随后模式切换 + 澄清轮
            verify(messageService).addMessage(CONV_ID, "user", "补充：团队 10 人，单体优先", null);
            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
            assertThat(conversation.getPendingClarifyConfirm()).isFalse();
            ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), contentCaptor.capture(),
                    payloadCaptor.capture());
            // content 为可读拼接文本（进 LLM 上下文），payload 为 structured 快照（前端渲染推荐卡片）
            assertThat(contentCaptor.getValue()).contains("业务类型？（选项：企业内部工具 / SaaS 产品）");
            assertThat(payloadCaptor.getValue()).contains("\"mode\":\"structured\"")
                    .contains("\"recommended\":true");
        }

        @Test
        @DisplayName("to-clarify 附加文本为空/空白：不加 user 消息，与既有 switchToClarify 行为一致")
        void switchToClarifyWithBlankExtraEqualsLegacy() {
            RequirementConversation conversation = chatConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "做一个报表", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success(
                            "{\"type\":\"question\",\"message\":\"验收标准是什么？\"}", "stop", "llm", 100));

            clarifyService.switchToClarify(CONV_ID, "   ");

            verify(messageService, never()).addMessage(CONV_ID, "user", "   ", null);
            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
            verify(messageService).addMessage(CONV_ID, "assistant", "验收标准是什么？", null);
        }

        @Test
        @DisplayName("命令别名：/plan 与 /task 前缀（含大写）直接转方案澄清，命令本身不落库")
        void plannerCommandAliasesSwitchToClarify() {
            for (String command : List.of("/plan 做周报", "/task 做周报", "/PLAN 做周报")) {
                RequirementConversation conversation = chatConversation();
                when(conversationService.getById(CONV_ID)).thenReturn(conversation);
                when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
                when(messageService.listByConversation(CONV_ID))
                        .thenReturn(List.of(message("user", "做一个报表", 1)));
                when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                        .thenReturn(AgentResult.success(
                                "{\"type\":\"question\",\"message\":\"验收标准是什么？\"}", "stop", "llm", 100));

                clarifyService.sendMessage(CONV_ID, command);

                // 跳过决策：命令不落库，直接切 CLARIFY（模式断言在循环内；mock 断言汇总在循环外）
                assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
            }
            // 附加文本作为 user 消息进上下文（3 次）；命令本身从不落库
            verify(messageService, times(3)).addMessage(CONV_ID, "user", "做周报", null);
            verify(messageService, never()).addMessage(eq(CONV_ID), eq("user"),
                    argThat(content -> content != null && content.startsWith("/")), any());
            // 3 条命令各触发一次澄清轮（requirements_clarify 澄清模板），全程零决策轮
            verify(platformAgentExecutionService, times(3)).executeSync(anyLong(), any(AgentTask.class));
            verify(platformAgentExecutionService, never()).executeSync(anyLong(),
                    argThat(task -> task != null
                            && DECISION_SCENE.equals(task.getContext() == null
                            ? null : task.getContext().get("scene"))));
        }

        @Test
        @DisplayName("CHAT 容错双模：LLM 输出 structured 追问 → payload 落库出推荐卡片，模式仍 CHAT（未配置搜索参数时不触发搜索）")
        void chatRoundStructuredQuestionStoresPayload() {
            RequirementConversation conversation = chatConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("""
                    ```json
                    {"type":"question","mode":"structured","message":"帮我确认两点：",
                    "questions":[{"id":"q1","text":"业务类型？","multiple":false,"allowCustom":true,
                    "options":[{"label":"企业内部工具","value":"opt_a","recommended":true},
                    {"label":"SaaS 产品","value":"opt_b","recommended":false}]}]}
                    ```
                    """);

            RequirementClarifyService.ClarifyConversationDetail detail =
                    clarifyService.sendMessage(CONV_ID, "帮我做技术选型");

            assertThat(detail.getConversation().getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
            ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), contentCaptor.capture(),
                    payloadCaptor.capture());
            assertThat(contentCaptor.getValue()).contains("业务类型？（选项：企业内部工具 / SaaS 产品）");
            assertThat(payloadCaptor.getValue()).contains("\"mode\":\"structured\"")
                    .contains("\"recommended\":true");
            // 未配置搜索参数（queryKeywordLimit mock 默认 0 → 查询词为空）时不触发联网搜索
            verify(toolExecutor, never()).execute(eq("web_search"), anyString());
        }

        @Test
        @DisplayName("CHAT 容错双模：freeform JSON / 非结构化输出仍按纯文本落库（payload NULL，零破坏）")
        void chatRoundFreeformJsonStillPlain() {
            RequirementConversation conversation = chatConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("{\"type\":\"question\",\"mode\":\"freeform\",\"message\":\"请贴出接口文档\"}");

            clarifyService.sendMessage(CONV_ID, "帮我做技术选型");

            // freeform 在 CHAT 视为普通文本：原文落库、payload NULL
            verify(messageService).addMessage(CONV_ID, "assistant",
                    "{\"type\":\"question\",\"mode\":\"freeform\",\"message\":\"请贴出接口文档\"}", null);
            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
        }

        @Test
        @DisplayName("to-chat：仅置位 CHAT，不调用 LLM")
        void switchToChatFlipsModeOnly() {
            RequirementConversation conversation = activeConversation();
            conversation.setMode(RequirementClarifyService.MODE_CLARIFY);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(messageService.listByConversation(CONV_ID)).thenReturn(List.of());

            clarifyService.switchToChat(CONV_ID);

            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
            verify(platformAgentExecutionService, never())
                    .executeSync(anyLong(), any(AgentTask.class));
        }

        @Test
        @DisplayName("FINALIZED 会话 to-clarify/to-chat 均拒绝")
        void finalizedCannotSwitchMode() {
            RequirementConversation conversation = activeConversation();
            conversation.setStatus(RequirementClarifyService.STATUS_FINALIZED);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);

            assertThatThrownBy(() -> clarifyService.switchToClarify(CONV_ID))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("会话已结束");
            assertThatThrownBy(() -> clarifyService.switchToChat(CONV_ID))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("会话已结束");
            verify(conversationService, never()).updateById(any());
        }

        // ════════════════════════════════════════════════════════
        //  意图词扩充 + 确认卡结构化
        // ════════════════════════════════════════════════════════

        @Test
        @DisplayName("联合决策 clarify 意图：单条确认卡落库（纯确认意图，题面=默认文案，不承载澄清问题），主回复 LLM 不调用")
        void llmClarifyIntentNoLongerBlocksChat() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(3);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "新建个计划吧", 1)));
            stubDecisionRound("""
                    {"intent":"clarify","intent_reason":"task_oriented",
                     "clarification_question":"你希望这套方案覆盖哪些核心场景？",
                     "web_search":{"need_search":false,"search_query":null,"reason":"转入澄清无需搜索"}}
                    """);
            when(platformAgentExecutionService.executeSync(anyLong(),
                    argThat(task -> task != null
                            && "requirement_chat".equals(task.getContext() == null
                            ? null : task.getContext().get("scene")))))
                    .thenReturn(AgentResult.success("好的，先聊聊你想解决什么问题。", "stop", "llm", 100));

            clarifyService.sendMessage(CONV_ID, "新建个计划吧");

            // 自动意图 clarify 只提示不切模式：不落确认卡、pending 保持空，正常 CHAT 回复
            assertThat(conversation.getPendingClarifyConfirm()).isNull();
            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
            assertThat(conversation.getRoundCount()).isEqualTo(4);
            verify(platformAgentExecutionService).executeSync(anyLong(),
                    argThat(task -> task != null
                            && "requirement_chat".equals(task.getContext() == null
                            ? null : task.getContext().get("scene"))));
            verify(messageService).addMessage(CONV_ID, "assistant", "好的，先聊聊你想解决什么问题。", null);
        }

        @Test
        @DisplayName("防误触：含裸词「任务」的普通提问不触发确认，正常走 CHAT 轮")
        void doRound_bareTaskWord_doesNotTriggerConfirm() {
            RequirementConversation conversation = chatConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("2 号任务正在执行中。");

            clarifyService.sendMessage(CONV_ID, "2 号任务进展如何");

            assertThat(conversation.getPendingClarifyConfirm()).isNotEqualTo(Boolean.TRUE);
            assertThat(conversation.getRoundCount()).isEqualTo(2);
            verify(messageService).addMessage(CONV_ID, "assistant", "2 号任务正在执行中。", null);
        }

        @Test
        @DisplayName("确认卡点「确认」：经 selections 快照判定转入 CLARIFY（提交文本非确认词开头也能切换）")
        void doRound_confirmCardAccept_switchesToClarify() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(3);
            conversation.setPendingClarifyConfirm(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "新建个计划吧", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success(
                            "{\"type\":\"question\",\"message\":\"验收标准是什么？\"}", "stop", "llm", 100));

            // 卡片提交文本形如「问题：确认」，不命中 CONFIRM_PHRASE_PATTERN 开头锚定，靠快照判定
            RequirementClarifyService.ClarifySelection selection =
                    new RequirementClarifyService.ClarifySelection();
            selection.setQuestionId("confirm-switch");
            selection.setQuestionText("检测到你想把讨论整理成落地方案，是否切换到方案澄清模式？");
            selection.setValues(List.of("确认"));
            selection.setLabels(List.of("确认"));

            clarifyService.sendMessage(CONV_ID,
                    "检测到你想把讨论整理成落地方案，是否切换到方案澄清模式？：确认", List.of(selection));

            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
            assertThat(conversation.getPendingClarifyConfirm()).isFalse();
            assertThat(conversation.getRoundCount()).isEqualTo(4);
        }

        @Test
        @DisplayName("确认卡点「取消」：清标记继续 CHAT（不调澄清模板）")
        void doRound_confirmCardCancel_continuesChat() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(3);
            conversation.setPendingClarifyConfirm(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            stubChatLlmRound("好的，继续聊。");

            RequirementClarifyService.ClarifySelection selection =
                    new RequirementClarifyService.ClarifySelection();
            selection.setQuestionId("confirm-switch");
            selection.setQuestionText("检测到你想把讨论整理成落地方案，是否切换到方案澄清模式？");
            selection.setValues(List.of("取消"));
            selection.setLabels(List.of("取消"));

            clarifyService.sendMessage(CONV_ID,
                    "检测到你想把讨论整理成落地方案，是否切换到方案澄清模式？：取消", List.of(selection));

            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
            assertThat(conversation.getPendingClarifyConfirm()).isFalse();
            assertThat(conversation.getRoundCount()).isEqualTo(4);
            verify(messageService).addMessage(CONV_ID, "assistant", "好的，继续聊。", null);
        }

        @Test
        @DisplayName("D：取消后（clarifyDeclined=1）下一条消息 LLM 判 clarify → 抑制再弹卡，保持 CHAT 普通回复")
        void doRound_afterCancel_clarifyDecisionSuppressed() {
            // 用户上次点「取消」（resolvePendingClarifyConfirm 已置 clarifyDeclined=true，V127），
            // 本轮消息被 LLM 判 clarify——当前口径：只提示、不切模式、不落卡
            // 抑制（返回 null），退回普通 CHAT 主回复，不再弹确认卡。
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(3);
            conversation.setClarifyDeclined(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(messageService.listByConversation(CONV_ID))
                    .thenReturn(List.of(message("user", "再帮我看看怎么落地", 1)));
            // 决策轮判 clarify（当前口径：仅日志，继续普通 CHAT 流式回复）
            stubDecisionRound("""
                    {"intent":"clarify","intent_reason":"task_oriented",
                     "clarification_question":"你想怎么落地？",
                     "web_search":{"need_search":false,"search_query":null,"reason":"无需搜索"}}
                    """);
            // 主回复轮：被抑制后继续普通 CHAT 回复
            when(platformAgentExecutionService.executeSync(anyLong(),
                    argThat(task -> task != null
                            && "requirement_chat".equals(task.getContext() == null
                            ? null : task.getContext().get("scene")))))
                    .thenReturn(AgentResult.success("好的，先继续聊，需要转方案时再告诉我。", "stop", "llm", 100));

            clarifyService.sendMessage(CONV_ID, "再帮我看看怎么落地");

            // 未被抑制：不落确认卡、不置待确认标记；保持 CHAT 模式
            assertThat(conversation.getPendingClarifyConfirm()).isNotEqualTo(Boolean.TRUE);
            assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
            assertThat(conversation.getRoundCount()).isEqualTo(4);
            // 决策轮恰一次（clarify 判定仍发生），但主回复轮也恰一次（被抑制后继续回复）
            verify(platformAgentExecutionService, times(1)).executeSync(anyLong(),
                    argThat(task -> task != null
                            && DECISION_SCENE.equals(task.getContext() == null
                            ? null : task.getContext().get("scene"))));
            verify(platformAgentExecutionService, times(1)).executeSync(anyLong(),
                    argThat(task -> task != null
                            && "requirement_chat".equals(task.getContext() == null
                            ? null : task.getContext().get("scene"))));
            // 不落确认卡消息：assistant 只有主回复一条
            verify(messageService).addMessage(CONV_ID, "assistant",
                    "好的，先继续聊，需要转方案时再告诉我。", null);
            verify(messageService, never()).addMessage(eq(CONV_ID), eq("assistant"),
                    eq(ConfirmCardProtocol.CONFIRM_ASK_TEXT), any());
        }

        @Test
        @DisplayName("D：显式技能请求（[skill:archify] 前缀）直接走技能轮，不进意图决策、不弹确认卡")
        void doRound_skillCommand_skipsDecisionAndRunsSkillRound() {
            RequirementConversation conversation = chatConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            // SKX-13：技能轮已改为「提交即返回 + 后台跑」——
            // 编排层只落一条运行记录并投递 worker，真正的执行与产物落库在 worker 里
            ChatSkillRun run = new ChatSkillRun();
            run.setId(9001L);
            run.setConversationId(CONV_ID);
            run.setSkillName("archify");
            run.setStatus(SkillExecutionStatus.PENDING.name());
            run.setPhase(SkillExecutionPhase.SPEC.name());
            when(chatSkillRunService.submit(eq(CONV_ID), isNull(), eq("archify"), eq("CHAT")))
                    .thenReturn(run);
            when(messageService.listByConversation(CONV_ID)).thenReturn(List.of());

            ClarifyConversationDetail detail = clarifyService.sendMessage(CONV_ID,
                    "[skill:archify] 画一张支付生命周期图");

            // 不进意图决策（makeRoundDecision 零调用）：不弹确认卡、不置待确认标记
            assertThat(conversation.getPendingClarifyConfirm()).isNotEqualTo(Boolean.TRUE);
            verify(platformAgentExecutionService, never()).executeSync(anyLong(),
                    argThat(task -> task != null
                            && DECISION_SCENE.equals(task.getContext() == null
                            ? null : task.getContext().get("scene"))));
            // 技能轮提交一次并投递后台（不再同步跑 runner）
            verify(chatSkillRunService).submit(eq(CONV_ID), isNull(), eq("archify"), eq("CHAT"));
            verify(skillExecutionWorker).executeAsync(eq(9001L));
            // 响应带运行记录句柄：前端据此轮询，而不是等一个 377s 的同步结果
            assertThat(detail.getSkillRunId()).isEqualTo(9001L);
            assertThat(detail.getSkillRunStatus()).isEqualTo(SkillExecutionStatus.PENDING.name());
            // user 消息带技能名 payload（产物消息由 worker 在后台落）
            verify(messageService).addMessage(eq(CONV_ID), eq("user"), eq("画一张支付生命周期图"),
                    contains("\"skill\":\"archify\""));
            verify(messageService, never()).addMessage(eq(CONV_ID), eq("assistant"),
                    eq(ConfirmCardProtocol.CONFIRM_ASK_TEXT), any());
        }

        // ════════════════════════════════════════════════════════
        //  联网搜索：多轮触发 + payload 查验
        // ════════════════════════════════════════════════════════

        @Test
        @DisplayName("多轮搜索：CLARIFY 第 2 轮也触发搜索，assistant payload 含 webSearch 查验键")
        void doRound_clarifySecondRound_triggersWebSearchAndPayload() {
            // activeConversation：roundCount=1（第 2 轮），mode NULL 按 CLARIFY，webSearchEnabled NULL 默认开启
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                            WebSearchResult.builder().title("报表方案参考")
                                    .url("https://a.example/1").snippet("摘要一").siteName("站点A").build(),
                            WebSearchResult.builder().title("报表工具选型")
                                    .url("https://a.example/2").snippet("摘要二").siteName("站点B").build()))));
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID, "做一个报表");

            // 第 2 轮（roundCount=1）同样触发搜索，查询词取当前轮消息
            verify(toolExecutor).execute(eq("web_search"), contains("做一个报表"));
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                    anyString(), payloadCaptor.capture());
            assertThat(payloadCaptor.getValue())
                    .contains("\"webSearch\"")
                    .contains("\"provider\":\"bocha\"")
                    .contains("\"query\":\"做一个报表\"")
                    .contains("\"total\":2")
                    .contains("报表方案参考")
                    .contains("https://a.example/1");
        }

        @Test
        @DisplayName("修复：确认卡切入方案时搜索词不用卡片提交文本，回退历史主题消息")
        void doRound_confirmCardAccept_searchQueryFallsBackToHistoryTopic() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(3);
            conversation.setPendingClarifyConfirm(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                            WebSearchResult.builder().title("OpenMaaS 介绍")
                                    .url("https://a.example/1").snippet("摘要").build()))));
            // 历史：主题讨论 → 纯意图短句（应被跳过）→ 确认询问（assistant，跳过）
            when(messageService.listByConversation(CONV_ID)).thenReturn(List.of(
                    message("user", "你知道openMaic么？你知道这个怎么使用么？", 1),
                    message("user", "帮我整理成方案", 2),
                    message("assistant", "检测到你想把讨论整理成落地方案，是否切换到方案澄清模式？", 3)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success(
                            "{\"type\":\"question\",\"message\":\"验收标准是什么？\"}", "stop", "llm", 100));

            RequirementClarifyService.ClarifySelection selection =
                    new RequirementClarifyService.ClarifySelection();
            selection.setQuestionId("confirm-switch");
            selection.setQuestionText("检测到你想把讨论整理成落地方案，是否切换到方案澄清模式？");
            selection.setValues(List.of("确认"));
            selection.setLabels(List.of("确认"));

            clarifyService.sendMessage(CONV_ID,
                    "检测到你想把讨论整理成落地方案，是否切换到方案澄清模式？：确认", List.of(selection));

            // 搜索词回退为触发意图前的讨论主题，而非卡片提交文本/纯意图短句
            verify(toolExecutor).execute(eq("web_search"), contains("你知道openMaic么？你知道这个怎么使用么？"));
        }

        @Test
        @DisplayName("修复：确认后历史无可回退主题消息时不发起搜索（不落查验条）")
        void doRound_confirmCardAccept_noMeaningfulHistory_skipsSearch() {
            RequirementConversation conversation = chatConversation();
            conversation.setRoundCount(1);
            conversation.setPendingClarifyConfirm(true);
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            // 历史只有纯意图短句，无可检索主题
            when(messageService.listByConversation(CONV_ID)).thenReturn(List.of(
                    message("user", "帮我生成计划", 1)));
            when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                    .thenReturn(AgentResult.success(
                            "{\"type\":\"question\",\"message\":\"验收标准是什么？\"}", "stop", "llm", 100));

            RequirementClarifyService.ClarifySelection selection =
                    new RequirementClarifyService.ClarifySelection();
            selection.setQuestionId("confirm-switch");
            selection.setQuestionText("检测到你想把讨论整理成落地方案，是否切换到方案澄清模式？");
            selection.setValues(List.of("确认"));
            selection.setLabels(List.of("确认"));

            clarifyService.sendMessage(CONV_ID,
                    "检测到你想把讨论整理成落地方案，是否切换到方案澄清模式？：确认", List.of(selection));

            verify(toolExecutor, never()).execute(eq("web_search"), anyString());
        }

        @Test
        @DisplayName("搜索异常查验：search 抛异常降级 failed=true 落 payload，澄清主流程不阻断")
        void doRound_webSearchThrows_payloadMarksFailedWithoutBlocking() {
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(toolExecutor.execute(eq("web_search"), anyString()))
                    .thenThrow(new RuntimeException("bocha timeout"));
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID, "做一个报表");

            // 主流程不阻断：澄清回复正常落库，payload 携带 failed 查验信息
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                    eq("验收标准是什么？"), payloadCaptor.capture());
            assertThat(payloadCaptor.getValue())
                    .contains("\"webSearch\"")
                    .contains("\"failed\":true")
                    .contains("bocha timeout")
                    .contains("\"total\":0");
        }

        @Test
        @DisplayName("URL 分离：搜索词用剥离 URL 的语义文本，直取页面置顶作来源")
        void doRound_messageWithUrl_separatesUrlAndFetchesPage() {
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(webSearchProperties.getMaxSnippetChars()).thenReturn(200);
            when(webSearchProperties.isUrlFetchEnabled()).thenReturn(true);
            when(webSearchProperties.getUrlFetchMaxPages()).thenReturn(2);
            when(webSearchProperties.isAiSearchAnswer()).thenReturn(true); // W-1：编排器透传 answer 请求
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                            WebSearchResult.builder().title("搜索结果")
                                    .url("https://s.example/1").snippet("搜索摘要").build()))));
            when(pageFetchService.fetch("https://open.maic.chat/")).thenReturn(WebPageContent.builder()
                    .url("https://open.maic.chat/").ok(true)
                    .title("OpenMaic 官网").text("这里是官网正文内容").build());
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID,
                    "给我一份快速上手 https://open.maic.chat/ 的操作手册");

            // 搜索词不含裸 URL，只用剥离后的语义文本
            ArgumentCaptor<String> argsCaptor = ArgumentCaptor.forClass(String.class);
            verify(toolExecutor).execute(eq("web_search"), argsCaptor.capture());
            assertThat(argsCaptor.getValue())
                    .doesNotContain("https://")
                    .contains("快速上手")
                    // W-1：编排器请求 answer（withAnswer=true 随 webSearchProperties.isAiSearchAnswer()）
                    .contains("\"withAnswer\":true");
            // 直取被提取出的 URL
            verify(pageFetchService).fetch("https://open.maic.chat/");
            // payload：直取来源置顶可见 + fetched 直取记录落键
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                    eq("验收标准是什么？"), payloadCaptor.capture());
            String payload = payloadCaptor.getValue();
            assertThat(payload)
                    .contains("\"webSearch\"")
                    .contains("OpenMaic 官网")
                    .contains("\"fetched\"")
                    .contains("\"ok\":true");
            assertThat(payload.indexOf("OpenMaic 官网"))
                    .isLessThan(payload.indexOf("搜索结果"));
        }

        @Test
        @DisplayName("纯 URL 消息：搜索词回退域名，直取照常发起")
        void doRound_bareUrlMessage_queryFallsBackToDomain() {
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(webSearchProperties.getMaxSnippetChars()).thenReturn(200);
            when(webSearchProperties.isUrlFetchEnabled()).thenReturn(true);
            when(webSearchProperties.getUrlFetchMaxPages()).thenReturn(2);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of())));
            when(pageFetchService.fetch("https://open.maic.chat/")).thenReturn(WebPageContent.builder()
                    .url("https://open.maic.chat/").ok(true)
                    .title("OpenMaic").text("正文").build());
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID, "https://open.maic.chat/");

            // 剥离 URL 后无文本 → 回退域名作搜索词
            verify(toolExecutor).execute(eq("web_search"), contains("open.maic.chat"));
            verify(pageFetchService).fetch("https://open.maic.chat/");
        }

        @Test
        @DisplayName("URL 直取失败：不进来源列表，失败记录落 payload 可查验")
        void doRound_pageFetchFailed_recordedButNotInResults() {
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(webSearchProperties.getMaxSnippetChars()).thenReturn(200);
            when(webSearchProperties.isUrlFetchEnabled()).thenReturn(true);
            when(webSearchProperties.getUrlFetchMaxPages()).thenReturn(2);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                            WebSearchResult.builder().title("搜索结果")
                                    .url("https://s.example/1").snippet("搜索摘要").build()))));
            when(pageFetchService.fetch(anyString())).thenReturn(WebPageContent.builder()
                    .url("https://open.maic.chat/").ok(false)
                    .reason("HTTP 403").title("").text("").build());
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID, "介绍下 https://open.maic.chat/ 这个平台");

            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                    eq("验收标准是什么？"), payloadCaptor.capture());
            assertThat(payloadCaptor.getValue())
                    .contains("\"fetched\"")
                    .contains("\"ok\":false")
                    .contains("HTTP 403")
                    .contains("\"total\":1"); // 仅搜索结果一条，失败直取不进来源
        }

        @Test
        @DisplayName("直取全部失败：域名前置增强搜索词（检索站点公开资料）")
        void doRound_pageFetchFailed_queryGetsDomainPrefix() {
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(webSearchProperties.getMaxSnippetChars()).thenReturn(200);
            when(webSearchProperties.isUrlFetchEnabled()).thenReturn(true);
            when(webSearchProperties.getUrlFetchMaxPages()).thenReturn(2);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of())));
            when(pageFetchService.fetch(anyString())).thenReturn(WebPageContent.builder()
                    .url("https://open.maic.chat/").ok(false)
                    .reason("页面正文为空且无元数据").title("").text("").build());
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID, "介绍下 https://open.maic.chat/ 这个平台");

            // 直取失败 → 搜索词前置域名，让搜索引擎检索该站点公开资料
            ArgumentCaptor<String> argsCaptor = ArgumentCaptor.forClass(String.class);
            verify(toolExecutor).execute(eq("web_search"), argsCaptor.capture());
            assertThat(argsCaptor.getValue())
                    .contains("open.maic.chat ")
                    .contains("介绍下");
        }

        @Test
        @DisplayName("SPA 空壳元数据兜底：metaOnly 直取进来源且 payload 落标记")
        void doRound_metaOnlyFetch_mergedAndMarkedInPayload() {
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(webSearchProperties.getMaxSnippetChars()).thenReturn(200);
            when(webSearchProperties.isUrlFetchEnabled()).thenReturn(true);
            when(webSearchProperties.getUrlFetchMaxPages()).thenReturn(2);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of())));
            when(pageFetchService.fetch("https://open.maic.chat/")).thenReturn(WebPageContent.builder()
                    .url("https://open.maic.chat/").ok(true).metaOnly(true)
                    .title("OpenMaic 开放平台")
                    .text("站点名称：OpenMaic 开放平台；站点描述：多智能体协作平台").build());
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID, "介绍下 https://open.maic.chat/ 这个平台");

            // 元数据兜底视为成功直取 → 搜索词不加域名前缀（第一手资料已在手）
            ArgumentCaptor<String> argsCaptor = ArgumentCaptor.forClass(String.class);
            verify(toolExecutor).execute(eq("web_search"), argsCaptor.capture());
            assertThat(argsCaptor.getValue()).doesNotContain("open.maic.chat");
            // payload：metaOnly 直取来源进结果列表 + fetched 记录带 metaOnly 标记
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                    eq("验收标准是什么？"), payloadCaptor.capture());
            assertThat(payloadCaptor.getValue())
                    .contains("OpenMaic 开放平台")
                    .contains("\"metaOnly\":true")
                    .contains("\"total\":1");
        }

        @Test
        @DisplayName("URL 直取开关关闭：不发起抓取，回退纯搜索引擎行为")
        void doRound_urlFetchDisabled_skipsPageFetch() {
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(webSearchProperties.isUrlFetchEnabled()).thenReturn(false);
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of())));
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID, "介绍下 https://open.maic.chat/ 这个平台");

            verify(pageFetchService, never()).fetch(anyString());
            verify(toolExecutor).execute(eq("web_search"), anyString());
        }

        // ════════════════════════════════════════════════════════
        //  联网搜索：查询规划 + 顺序降级
        // ════════════════════════════════════════════════════════

        @Test
        @DisplayName("规划器多候选词：顺序降级首命中即停，payload 落全部已尝试词")
        void doRound_multipleCandidates_sequentialFallbackStopsOnHit() {
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(searchQueryPlannerService.planQueries(anyString()))
                    .thenReturn(List.of("快速学习Python", "Python 项目搭建教程"));
            // 首候选词零结果 → 次词命中；多词合并下两词都搜（每词 perQuery=ceil(5/2)=3）
            when(toolExecutor.execute(eq("web_search"), contains("快速学习Python"))).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of())));
            when(toolExecutor.execute(eq("web_search"), contains("Python 项目搭建教程"))).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                            WebSearchResult.builder().title("Python 实战教程")
                                    .url("https://p.example/1").snippet("摘要").build()))));
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID,
                    "能否给我提供一份快速学习Python + 快速搭建项目的完整方案");

            // 多词合并：两词各搜 perQuery=3 条（共 2 次调用），URL 去重合并，total=1
            verify(toolExecutor, times(2)).execute(eq("web_search"), anyString());
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                    anyString(), payloadCaptor.capture());
            assertThat(payloadCaptor.getValue())
                    .contains("\"webSearch\"")
                    .contains("\"queries\":[\"快速学习Python\",\"Python 项目搭建教程\"]")
                    .contains("\"total\":1")
                    .contains("Python 实战教程");
        }

        @Test
        @DisplayName("候选词全零结果：total=0 不静默放弃，queries 完整落 payload 可查验")
        void doRound_allCandidatesEmpty_totalZeroWithQueriesInPayload() {
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(searchQueryPlannerService.planQueries(anyString()))
                    .thenReturn(List.of("快速学习Python", "Python 项目搭建"));
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of())));
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID,
                    "能否给我提供一份快速学习Python + 快速搭建项目的完整方案");

            // 两个候选词都尝试过（零结果不放弃），结局可查验
            verify(toolExecutor, times(2)).execute(eq("web_search"), anyString());
            ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
            verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                    anyString(), payloadCaptor.capture());
            assertThat(payloadCaptor.getValue())
                    .contains("\"webSearch\"")
                    .contains("\"queries\":[\"快速学习Python\",\"Python 项目搭建\"]")
                    .contains("\"total\":0");
        }

        @Test
        @DisplayName("规划器无产出：兜底规则截断提取搜索词（旧行为不丢）")
        void doRound_plannerEmpty_fallsBackToTruncatedKeyword() {
            RequirementConversation conversation = activeConversation();
            when(conversationService.getById(CONV_ID)).thenReturn(conversation);
            when(webSearchProperties.getQueryKeywordLimit()).thenReturn(40);
            when(webSearchProperties.getMaxResults()).thenReturn(5);
            when(searchQueryPlannerService.planQueries(anyString())).thenReturn(List.of());
            when(toolExecutor.execute(eq("web_search"), anyString())).thenReturn(
                    ToolExecutionResult.success("web_search", webSearchToolJson("bocha", List.of(
                            WebSearchResult.builder().title("报表方案参考")
                                    .url("https://a.example/1").snippet("摘要").build()))));
            stubLlmRound("{\"type\":\"question\",\"message\":\"验收标准是什么？\"}");

            clarifyService.sendMessage(CONV_ID, "做一个报表");

            // 规划器空产出 → 兜底前 40 字截断（与改造前行为一致）
            verify(toolExecutor).execute(eq("web_search"), contains("做一个报表"));
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  streamRound（Chat SSE 流式轮，S1）
    // ══════════════════════════════════════════════════════════════

    /** 顶层版 CHAT 模式会话（流式轮仅支持 CHAT；@Nested ChatModeAndSwitch 内有同名方法）。 */
    private RequirementConversation streamChatConversation() {
        RequirementConversation conversation = activeConversation();
        conversation.setMode(RequirementClarifyService.MODE_CHAT);
        return conversation;
    }

    /** stub 流式轮：决策轮（chat 意图不搜索，经 scene 精确匹配）+ 主回复流式通道分片。 */
    private void stubChatStreamRound(String... tokenChunks) {
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "你好", 1)));
        stubDecisionRound(DECISION_CHAT_NO_SEARCH);
        when(platformAgentExecutionService.executeStream(anyLong(), nullable(String.class), any(AgentTask.class)))
                .thenReturn(Flux.fromArray(tokenChunks)
                        .map(com.helloai.core.agent.chat.LlmStreamChunk::content));
    }

    @Test
    @DisplayName("ATT-3：显式勾选的附件 id 必须透传到流式面（曾在此处静默丢弃）")
    void streamRound_forwardsAttachmentIdsToStreamService() {
        // 本跳曾写成 streamService.streamRound(convId, msg, selections)（3 参）⇒ 勾选被降级成模型判定，
        // 用户点选看起来「没生效」。用 spy 钉死 4 参版本的透传，防再次退化。
        ClarifyStreamServiceImpl spyStream = spy(streamService);
        new RequirementClarifyServiceImpl(conversationService, messageService, taskService,
                plannerAgentPicker, orchestrator, spyStream, finalizeService, commandSearch,
                projectCatalogService, chatAttachmentService)
                .streamRound(CONV_ID, "你好", null, List.of(7L, 9L));

        verify(spyStream).streamRound(CONV_ID, "你好", null, List.of(7L, 9L));
    }

    @Test
    @DisplayName("流式轮：token 增量拼接 == 落库全文，事件序列以 done 收尾")
    void streamRound_tokensJoinedPersistMatchesSyncSemantics() {
        RequirementConversation conversation = streamChatConversation();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        stubChatStreamRound("你好，自由模式的回答", " 分片二", " 分片三");

        List<RequirementClarifyService.ChatStreamEvent> events =
                clarifyService.streamRound(CONV_ID, "你好", null).collectList().block();

        assertThat(events).isNotNull();
        assertThat(events.get(events.size() - 1).type())
                .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.DONE);
        String joined = events.stream()
                .filter(e -> e.type() == RequirementClarifyService.ChatStreamEvent.Type.TOKEN)
                .map(RequirementClarifyService.ChatStreamEvent::data)
                .reduce("", String::concat);
        assertThat(joined).isEqualTo("你好，自由模式的回答 分片二 分片三");
        // 与同步路径同语义：user 消息（payload null）+ assistant 全文一次性落库；
        // 2026-10-18：assistant payload 额外承载 process（思考/检索步骤）⇒ 用 any() 断言
        verify(messageService).addMessage(CONV_ID, "user", "你好", null);
        verify(messageService).addMessage(eq(CONV_ID), eq("assistant"),
                eq("你好，自由模式的回答 分片二 分片三"), argThat(p ->
                        p != null && p.contains("\"process\"") && p.contains("本轮未联网检索（无需外部资料）")));
        verify(conversationService).updateById(conversation);
    }

    @Test
    @DisplayName("流式新建会话：首帧 SESSION 回传新 id + token 增量 + done（新会话不再走同步 create）")
    void streamCreate_emitsSessionThenTokensThenDone() {
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        // mock 的 save 不会像 MyBatis-Plus 那样回填自增 id —— 手动模拟，否则会话 id 为 null
        doAnswer(inv -> {
            ((RequirementConversation) inv.getArgument(0)).setId(CONV_ID);
            return true;
        }).when(conversationService).save(any(RequirementConversation.class));
        stubDecisionRound(DECISION_CHAT_NO_SEARCH);
        when(platformAgentExecutionService.executeStream(anyLong(), nullable(String.class), any(AgentTask.class)))
                .thenReturn(Flux.just(
                        com.helloai.core.agent.chat.LlmStreamChunk.content("最近 AI 新闻："),
                        com.helloai.core.agent.chat.LlmStreamChunk.content("模型密集发布")));

        List<RequirementClarifyService.ChatStreamEvent> events =
                clarifyService.streamCreate("最近的AI技术新闻么？", null, true).collectList().block();

        assertThat(events).isNotNull();
        // 首帧必须是 SESSION（前端据此在 done 后拉 detail / 发后续消息到正确会话）
        assertThat(events.get(0).type())
                .as("事件序列（失败时可据此看 ERROR 载荷）: %s", events)
                .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.SESSION);
        assertThat(events.get(0).data()).matches("\\d+");
        // 末帧 done
        assertThat(events.get(events.size() - 1).type())
                .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.DONE);
        String joined = events.stream()
                .filter(e -> e.type() == RequirementClarifyService.ChatStreamEvent.Type.TOKEN)
                .map(RequirementClarifyService.ChatStreamEvent::data)
                .reduce("", String::concat);
        assertThat(joined).isEqualTo("最近 AI 新闻：模型密集发布");
        // 建会话（save）+ user 消息落库 + assistant 回复落库
        verify(conversationService).save(any(RequirementConversation.class));
        verify(messageService).addMessage(anyLong(), eq("user"), eq("最近的AI技术新闻么？"), isNull());
        verify(messageService).addMessage(anyLong(), eq("assistant"), anyString(), any());
    }

    @Test
    @DisplayName("streamCreateWithClientToken：合法 workspaceId ⇒ 先校验、首帧 SESSION、save 实体 workspaceId 命中")
    void streamCreateWithClientTokenValidWorkspaceEmitsSession() {
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        doAnswer(inv -> {
            ((RequirementConversation) inv.getArgument(0)).setId(CONV_ID);
            return true;
        }).when(conversationService).save(any(RequirementConversation.class));
        stubDecisionRound(DECISION_CHAT_NO_SEARCH);
        when(platformAgentExecutionService.executeStream(anyLong(), nullable(String.class), any(AgentTask.class)))
                .thenReturn(Flux.just(
                        com.helloai.core.agent.chat.LlmStreamChunk.content("回复"),
                        com.helloai.core.agent.chat.LlmStreamChunk.content("内容")));

        List<RequirementClarifyService.ChatStreamEvent> events =
                clarifyService.streamCreateWithClientToken("你好", null, false, null, null, WORKSPACE_ID)
                        .collectList().block();

        assertThat(events).isNotNull();
        assertThat(events.get(0).type())
                .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.SESSION);
        assertThat(events.get(events.size() - 1).type())
                .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.DONE);
        verify(conversationService).validateWorkspaceBindable(WORKSPACE_ID);
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isEqualTo(WORKSPACE_ID);
    }

    @Test
    @DisplayName("streamCreateWithClientToken：null workspaceId ⇒ 不调校验、save 实体为 null")
    void streamCreateWithClientTokenNullWorkspaceSkipsValidation() {
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        doAnswer(inv -> {
            ((RequirementConversation) inv.getArgument(0)).setId(CONV_ID);
            return true;
        }).when(conversationService).save(any(RequirementConversation.class));
        stubDecisionRound(DECISION_CHAT_NO_SEARCH);
        when(platformAgentExecutionService.executeStream(anyLong(), nullable(String.class), any(AgentTask.class)))
                .thenReturn(Flux.just(com.helloai.core.agent.chat.LlmStreamChunk.content("回复")));

        List<RequirementClarifyService.ChatStreamEvent> events =
                clarifyService.streamCreateWithClientToken("你好", null, false, null, null, null)
                        .collectList().block();

        assertThat(events).isNotNull();
        assertThat(events.get(0).type())
                .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.SESSION);
        verify(conversationService, never()).validateWorkspaceBindable(any());
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).save(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isNull();
    }

    @Test
    @DisplayName("streamCreateWithClientToken：非法 workspaceId ⇒ 仅 error 帧、无 save、无 LLM 调用")
    void streamCreateWithClientTokenInvalidWorkspaceEmitsOnlyError() {
        doThrow(new BizException(400, "所属项目已下架，请重新选择项目"))
                .when(conversationService).validateWorkspaceBindable(WORKSPACE_ID);

        List<RequirementClarifyService.ChatStreamEvent> events =
                clarifyService.streamCreateWithClientToken("你好", null, false, null, null, WORKSPACE_ID)
                        .collectList().block();

        assertThat(events).hasSize(1);
        assertThat(events.get(0).type())
                .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.ERROR);
        assertThat(events.get(0).data()).contains("所属项目已下架");
        verify(conversationService, never()).save(any());
        verifyNoInteractions(platformAgentExecutionService, plannerAgentPicker);
    }

    @Test
    @DisplayName("流式轮 CLARIFY 模式：真流式主回复 token 增量 + 追问卡落库 + done")
    void streamRound_clarifyModeStreamsMainReply() {
        RequirementConversation conversation = activeConversation(); // mode=null → CLARIFY
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "你好", 1)));
        // CLARIFY 模式绕过意图决策，主回复真流式：正文分片 + 末尾 JSON 块（与 prompt 输出格式一致）
        when(platformAgentExecutionService.executeStream(anyLong(), nullable(String.class), any(AgentTask.class)))
                .thenReturn(Flux.just(
                        com.helloai.core.agent.chat.LlmStreamChunk.content("先确认一下："),
                        com.helloai.core.agent.chat.LlmStreamChunk.content("目标规模是？"),
                        com.helloai.core.agent.chat.LlmStreamChunk.content(
                                " {\"type\":\"question\",\"mode\":\"freeform\",\"progress\":40,\"message\":\"先确认一下：目标规模是？\"}")));

        List<RequirementClarifyService.ChatStreamEvent> events =
                clarifyService.streamRound(CONV_ID, "你好", null).collectList().block();

        assertThat(events).isNotNull();
        assertThat(events.get(events.size() - 1).type())
                .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.DONE);
        String joined = events.stream()
                .filter(e -> e.type() == RequirementClarifyService.ChatStreamEvent.Type.TOKEN)
                .map(RequirementClarifyService.ChatStreamEvent::data)
                .reduce("", String::concat);
        // 完整 output 含正文与 JSON 块：流式逐段展示，done 后按结构落库
        assertThat(joined).contains("先确认一下：目标规模是？");
        // user 消息落库 + assistant 追问卡落库（persistClarifyOutcome question 分支）
        verify(messageService).addMessage(CONV_ID, "user", "你好", null);
        verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), anyString(), anyString());
    }

    @Test
    @DisplayName("流式轮失败：主回复流异常转 error 事件，user 已落库可重试，assistant 未落")
    void streamRound_errorWhenStreamFails() {
        when(conversationService.getById(CONV_ID)).thenReturn(streamChatConversation());
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "你好", 1)));
        stubDecisionRound(DECISION_CHAT_NO_SEARCH);
        when(platformAgentExecutionService.executeStream(anyLong(), nullable(String.class), any(AgentTask.class)))
                .thenReturn(Flux.error(new RuntimeException("上游 LLM 超时")));

        List<RequirementClarifyService.ChatStreamEvent> events =
                clarifyService.streamRound(CONV_ID, "你好", null).collectList().block();

        // 2026-10-18：失败前会先推送过程帧（「正在理解…」「正在检索…」），
        // 故不再断言「只有 1 个事件」，改为断言「末帧 ERROR + 无正文 token」
        assertThat(events).isNotEmpty();
        RequirementClarifyService.ChatStreamEvent last = events.get(events.size() - 1);
        assertThat(last.type()).isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.ERROR);
        assertThat(last.data()).contains("上游 LLM 超时");
        assertThat(events)
                .as("失败路径不得产出正文 token")
                .noneMatch(e -> e.type() == RequirementClarifyService.ChatStreamEvent.Type.TOKEN);
        verify(messageService).addMessage(CONV_ID, "user", "你好", null);
        verify(messageService, never()).addMessage(eq(CONV_ID), eq("assistant"), anyString(), any());
    }

    @Test
    @DisplayName("RC-1 流式轮：锁内重读最新行再 +1（与同步轮同口径，不覆盖并发自增）")
    void streamRound_incrementsRoundCountFromFreshRowInsideLock() {
        RequirementConversation snapshot = streamChatConversation();
        RequirementConversation fresh = streamChatConversation();
        fresh.setRoundCount(7);
        when(conversationService.getById(CONV_ID)).thenReturn(snapshot, fresh);
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "你好", 1)));
        stubDecisionRound(DECISION_CHAT_NO_SEARCH);
        when(platformAgentExecutionService.executeStream(anyLong(), nullable(String.class), any(AgentTask.class)))
                .thenReturn(Flux.error(new RuntimeException("上游 LLM 超时")));

        clarifyService.streamRound(CONV_ID, "你好", null).collectList().block();

        // 前置段在流段之前完成：基于最新行 7 → 8（回写的是锁内最新行，不是锁外旧快照）
        assertThat(snapshot.getRoundCount()).isEqualTo(8);
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).updateById(captor.capture());
        assertThat(captor.getValue().getRoundCount()).isEqualTo(8);
    }

    @Test
    @DisplayName("流式轮判 clarify → 不弹确认卡，按普通 CHAT 主回复")
    void streamRound_clarifyDecisionContinuesChatWithoutCard() {
        when(conversationService.getById(CONV_ID)).thenReturn(streamChatConversation());
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "你好", 1)));
        stubDecisionRound("""
                {"intent":"clarify","intent_reason":"need_clarification",
                 "clarification_question":"方案的第一期范围怎么定？",
                 "web_search":{"need_search":false,"search_query":null,"reason":"澄清轮不搜"}}
                """);
        when(platformAgentExecutionService.executeStream(anyLong(), nullable(String.class), any(AgentTask.class)))
                .thenReturn(Flux.just(
                        com.helloai.core.agent.chat.LlmStreamChunk.content("先聊聊你想解决什么问题。")));

        List<RequirementClarifyService.ChatStreamEvent> events =
                clarifyService.streamRound(CONV_ID, "你好", null).collectList().block();

        assertThat(events).isNotNull();
        assertThat(events.get(events.size() - 1).type())
                .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.DONE);
        String joined = events.stream()
                .filter(e -> e.type() == RequirementClarifyService.ChatStreamEvent.Type.TOKEN)
                .map(RequirementClarifyService.ChatStreamEvent::data)
                .reduce("", String::concat);
        assertThat(joined).isEqualTo("先聊聊你想解决什么问题。");
        verify(platformAgentExecutionService, times(1))
                .executeStream(anyLong(), nullable(String.class), any(AgentTask.class));
        verify(messageService, never()).addMessage(eq(CONV_ID), eq("assistant"),
                eq(ConfirmCardProtocol.CONFIRM_ASK_TEXT), any());
    }

    @Test
    @DisplayName("D：流式轮取消后（clarifyDeclined=1）判 clarify → 抑制再弹卡，退回普通 CHAT 主回复")
    void streamRound_afterCancel_clarifyDecisionSuppressedAndReplies() {
        RequirementConversation conversation = streamChatConversation();
        conversation.setClarifyDeclined(true);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID))
                .thenReturn(List.of(message("user", "再帮我看看怎么落地", 1)));
        // 决策轮判 clarify：若不被抑制会弹卡直接返回；抑制后走普通 CHAT 流式主回复
        stubDecisionRound("""
                {"intent":"clarify","intent_reason":"task_oriented",
                 "clarification_question":"你想怎么落地？",
                 "web_search":{"need_search":false,"search_query":null,"reason":"无需搜索"}}
                """);
        when(platformAgentExecutionService.executeStream(anyLong(), nullable(String.class), any(AgentTask.class)))
                .thenReturn(Flux.just(
                        com.helloai.core.agent.chat.LlmStreamChunk.content("好的，先继续聊，需要转方案时再告诉我。")));

        List<RequirementClarifyService.ChatStreamEvent> events =
                clarifyService.streamRound(CONV_ID, "再帮我看看怎么落地", null).collectList().block();

        assertThat(events).isNotNull();
        assertThat(events.get(events.size() - 1).type())
                .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.DONE);
        // 播放的是普通 CHAT 主回复，而非确认卡正文
        String joined = events.stream()
                .filter(e -> e.type() == RequirementClarifyService.ChatStreamEvent.Type.TOKEN)
                .map(RequirementClarifyService.ChatStreamEvent::data)
                .reduce("", String::concat);
        assertThat(joined).isEqualTo("好的，先继续聊，需要转方案时再告诉我。");
        // 未弹确认卡、未置待确认标记
        assertThat(conversation.getPendingClarifyConfirm()).isNotEqualTo(Boolean.TRUE);
        assertThat(conversation.getMode()).isEqualTo(RequirementClarifyService.MODE_CHAT);
        // 主回复流式通道恰一次（被抑制后继续回复）；确认卡正文零播放
        verify(platformAgentExecutionService, times(1))
                .executeStream(anyLong(), nullable(String.class), any(AgentTask.class));
        verify(messageService, never()).addMessage(eq(CONV_ID), eq("assistant"),
                eq(ConfirmCardProtocol.CONFIRM_ASK_TEXT), any());
    }

    @Test
    @DisplayName("B4：主回复 Current User Input 独立注入——最新 user 消息从历史抽离单独承载")
    void chatRoundInjectsCurrentUserMessageSeparately() {
        RequirementConversation conversation = activeConversation();
        conversation.setMode(RequirementClarifyService.MODE_CHAT);
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID)).thenReturn(List.of(
                message("user", "需求起点：做一个报表", 1),
                message("assistant", "追问：范围多大？", 2),
                message("user", "本期先做核心报表", 3)));
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success("明白。", "stop", "llm", 100));
        stubDecisionRound(DECISION_CHAT_NO_SEARCH);

        clarifyService.sendMessage(CONV_ID, "本期先做核心报表");

        ArgumentCaptor<AgentTask> taskCaptor = ArgumentCaptor.forClass(AgentTask.class);
        verify(platformAgentExecutionService, times(2)).executeSync(anyLong(), taskCaptor.capture());
        String mainPrompt = taskCaptor.getAllValues().get(1).getUserPrompt();
        // Current User Input 层：最新用户消息独立注入（N-012 Context 分层）
        assertThat(mainPrompt).contains("## 当前用户输入").contains("本期先做核心报表");
        // 历史层不含本轮最新用户消息（已被抽离到 Current User Input 层，避免重复）
        assertThat(mainPrompt).doesNotContain("用户：本期先做核心报表");
        // 历史层保留窗口内消息（含需求起点与助手追问）
        assertThat(mainPrompt).contains("用户：需求起点：做一个报表")
                .contains("助手：追问：范围多大？");
    }

    // ══════════════════════════════════════════════════════════════
    //  TD-8 澄清侧 stall 收敛（用户信息量判据）
    //  ══════════════════════════════════════════════════════════════

    /** TD-8：构造 CLARIFY 模式会话（关闭联网，避免搜索编排干扰本组断言）。 */
    private RequirementConversation clarifyConversationNoSearch() {
        RequirementConversation conversation = activeConversation();
        conversation.setMode(RequirementClarifyService.MODE_CLARIFY);
        conversation.setWebSearchEnabled(false);
        return conversation;
    }

    /** TD-8：用户消息携带 structured selections payload（有信息）辅助构造。 */
    private RequirementMessage messageWithSelections(String role, String content, int seq,
                                                     String selectionsJson) {
        RequirementMessage msg = message(role, content, seq);
        msg.setPayload(selectionsJson);
        return msg;
    }

    /** 有效 selections payload（有信息：values 非空）。 */
    private static String selectionsPayload(String value) {
        return "{\"selections\":[{\"values\":[\"" + value + "\"]}]}";
    }

    /** 空 selections payload（无信息：values 空 + 无 customText）。 */
    private static String emptySelectionsPayload() {
        return "{\"selections\":[{\"values\":[],\"customText\":\"\"}]}";
    }

    @Test
    @DisplayName("TD-8 验收①：连续两轮无信息回答 → 第 3 轮不再追问，走收敛轮出终稿（且不自动建任务）")
    void shouldConvergeToFinalAfterTwoUninformativeRounds() throws Exception {
        RequirementConversation conversation = clarifyConversationNoSearch();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        // 历史：seq=1 需求描述（有信息，首轮保护）→ seq=3 空选择（无信息）→ seq=5 敷衍词（无信息）
        when(messageService.listByConversation(CONV_ID)).thenReturn(List.of(
                message("user", "做一个报表", 1),
                message("assistant", "追问：范围多大？", 2),
                messageWithSelections("user", "范围", 3, emptySelectionsPayload()),
                message("assistant", "追问：验收标准？", 4),
                message("user", "随便", 5)));
        // 第 1 次 executeSync（澄清轮）：LLM 仍出追问 → 触发 stall 判断 → 收敛轮
        // 第 2 次 executeSync（收敛轮 finalize）：LLM 按现有信息出终稿（四小节齐全，不触发描述守卫纠偏）
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success(
                        "{\"type\":\"question\",\"message\":\"还要什么信息？\"}", "stop", "llm", 100),
                        AgentResult.success(
                                "{\"type\":\"final\",\"title\":\"报表终稿\","
                                        + "\"description\":\"## 背景与目标\\n做报表\\n## 范围与边界\\n核心报表"
                                        + "\\n## 交付物\\n报表文件\\n## 验收标准\\n数据正确\","
                                        + "\"message\":\"按现有信息收敛出终稿\","
                                        + "\"package\":{\"goal\":\"输出报表\",\"openQuestions\":[\"数据源未确认\"]}}",
                                "stop", "llm", 100));

        clarifyService.sendMessage(CONV_ID, "嗯");

        // 两次 executeSync：澄清轮（scene=requirement_clarify）+ 收敛轮（scene=requirement_finalize）
        ArgumentCaptor<AgentTask> taskCaptor = ArgumentCaptor.forClass(AgentTask.class);
        verify(platformAgentExecutionService, times(2)).executeSync(anyLong(), taskCaptor.capture());
        // 第 2 次 = 收敛轮：finalize 提示词（scene=requirement_finalize）
        assertThat(taskCaptor.getAllValues().get(1).getContext())
                .containsEntry("scene", "requirement_finalize");
        // 终稿落库（定点写字段）+ 落 assistant 终稿消息（无 webSearch payload，3 参形态）
        verify(requirementConversationMapper).updateFinalDraftFields(eq(CONV_ID), eq("报表终稿"),
                any(), any());
        verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), eq("按现有信息收敛出终稿"));
        // 收敛轮不自动建任务（stall 不代表用户已确认需求）：与 /task 直出轮的差异点
        verify(taskService, never()).createFromDraft(any(TaskDraft.class));
    }

    @Test
    @DisplayName("TD-8 验收②：收敛终稿未决项（openQuestions）非空且完整落库")
    void convergeFinalCarriesOpenQuestions() throws Exception {
        RequirementConversation conversation = clarifyConversationNoSearch();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        when(messageService.listByConversation(CONV_ID)).thenReturn(List.of(
                message("user", "做一个报表", 1),
                message("assistant", "追问：范围多大？", 2),
                message("user", "好的", 3),
                message("assistant", "追问：验收标准？", 4),
                message("user", "行", 5)));
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success(
                        "{\"type\":\"question\",\"message\":\"还要什么信息？\"}", "stop", "llm", 100),
                        AgentResult.success(
                                "{\"type\":\"final\",\"title\":\"报表终稿\","
                                        + "\"description\":\"## 背景与目标\\n做报表\\n## 范围与边界\\n核心报表"
                                        + "\\n## 交付物\\n报表文件\\n## 验收标准\\n数据正确\","
                                        + "\"package\":{\"goal\":\"输出报表\","
                                        + "\"openQuestions\":[\"数据源未确认\",\"报表周期未确认\"]}}",
                                "stop", "llm", 100));

        clarifyService.sendMessage(CONV_ID, "嗯嗯");

        // 终稿 package 定点落库：openQuestions 两条未决项完整保留（参数为 JSON 字符串，解析后断言）
        ArgumentCaptor<String> pkgCaptor = ArgumentCaptor.forClass(String.class);
        verify(requirementConversationMapper).updateFinalDraftFields(eq(CONV_ID), any(), any(),
                pkgCaptor.capture());
        Map<String, Object> pkg = new ObjectMapper().readValue(pkgCaptor.getValue(),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        assertThat(pkg)
                .containsEntry("goal", "输出报表")
                .containsKey("openQuestions");
        // 未决项非空且逐条完整（验收②：出终稿时未决项完整列出）
        @SuppressWarnings("unchecked")
        List<String> openQuestions = (List<String>) pkg.get("openQuestions");
        assertThat(openQuestions)
                .isNotEmpty()
                .containsExactly("数据源未确认", "报表周期未确认");
    }

    @Test
    @DisplayName("TD-8 验收③：每轮回答都携带新信息 → stall 不触发，正常追问路径行为不变")
    void stallNotTriggeredWhenEachRoundCarriesInfo() {
        RequirementConversation conversation = clarifyConversationNoSearch();
        when(conversationService.getById(CONV_ID)).thenReturn(conversation);
        when(plannerAgentPicker.pick(isNull())).thenReturn(llmPlanner());
        // 历史：每轮用户回答都带 selections 信息（values 有内容）
        when(messageService.listByConversation(CONV_ID)).thenReturn(List.of(
                message("user", "做一个报表", 1),
                message("assistant", "追问：范围多大？", 2),
                messageWithSelections("user", "范围", 3, selectionsPayload("核心报表")),
                message("assistant", "追问：验收标准？", 4),
                messageWithSelections("user", "验收", 5, selectionsPayload("数据正确"))));
        // 单次 executeSync：LLM 出追问 → 因最近回答有信息，不触发收敛
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success(
                        "{\"type\":\"question\",\"message\":\"数据源用哪个？\"}", "stop", "llm", 100));

        clarifyService.sendMessage(CONV_ID, "数据源待定");

        // 只调一次 executeSync（无收敛轮）
        verify(platformAgentExecutionService, times(1)).executeSync(anyLong(), any(AgentTask.class));
        // 正常追问落库（question 分支），终稿字段不被写
        verify(messageService).addMessage(eq(CONV_ID), eq("assistant"), eq("数据源用哪个？"), any());
        verify(requirementConversationMapper, never()).updateFinalDraftFields(anyLong(), any(), any(), any());
        verify(taskService, never()).createFromDraft(any(TaskDraft.class));
    }

    @Test
    @DisplayName("CR-2：switchModeToClarify 锁内重读最新行，不回写旧 roundCount")
    void switchModeToClarifyRereadsLatestRoundCount() {
        RequirementConversation latest = activeConversation();
        latest.setMode(RequirementClarifyService.MODE_CHAT);
        latest.setRoundCount(7);
        latest.setPendingClarifyConfirm(true);
        when(conversationService.getById(CONV_ID)).thenReturn(latest);

        RequirementConversation switched = orchestrator.switchModeToClarify(CONV_ID);

        assertThat(switched.getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
        assertThat(switched.getRoundCount()).isEqualTo(7);
        assertThat(switched.getPendingClarifyConfirm()).isFalse();
        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).updateById(captor.capture());
        assertThat(captor.getValue().getRoundCount()).isEqualTo(7);
        assertThat(captor.getValue().getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
    }

    @Test
    @DisplayName("CR-2/CR-4：doRoundPrelude 锁内重读最新轮数，基于并发后的 row 自增")
    void doRoundPreludeRereadsLatestRoundCount() {
        RequirementConversation snapshot = activeConversation();
        snapshot.setRoundCount(1);
        RequirementConversation latest = activeConversation();
        latest.setRoundCount(5);
        when(conversationService.getById(CONV_ID)).thenReturn(latest);

        orchestrator.doRoundPrelude(CONV_ID, snapshot, "继续", null, 0);

        ArgumentCaptor<RequirementConversation> captor =
                ArgumentCaptor.forClass(RequirementConversation.class);
        verify(conversationService).updateById(captor.capture());
        assertThat(captor.getValue().getRoundCount()).isEqualTo(6);
        assertThat(snapshot.getRoundCount()).isEqualTo(6);
        verify(messageService).addMessage(CONV_ID, "user", "继续", null);
    }

    @Test
    @DisplayName("CR-2 并发时序：显式词轮切模式后，普通轮前置段不回退 mode / round_count")
    void explicitSwitchThenStaleOrdinaryPreludeKeepsLatestModeAndCount() {
        RequirementConversation initial = streamChatConversation();
        AtomicReference<RequirementConversation> store = new AtomicReference<>(initial);
        useConversationStore(store);
        useSerializedRoundLock();

        // 两个通道都在显式词轮切模式之前读到 CHAT 快照——普通轮的就是「旧快照」
        RequirementConversation explicitSnapshot = copyConversation(store.get());
        RequirementConversation staleOrdinarySnapshot = copyConversation(store.get());

        orchestrator.doRoundPrelude(CONV_ID, explicitSnapshot, "整理成方案", null, 0);
        orchestrator.switchModeToClarify(CONV_ID);
        assertThat(store.get().getMode()).isEqualTo(RequirementClarifyService.MODE_CLARIFY);
        assertThat(store.get().getRoundCount()).isEqualTo(2);

        // 锁释放后、普通轮写之前插入的并发轮：旧快照整行回写会同时冲掉 round_count 与 mode
        orchestrator.doRoundPrelude(CONV_ID, staleOrdinarySnapshot, "普通消息", null, 0);

        assertThat(store.get().getRoundCount()).isEqualTo(3);
        assertThat(store.get().getMode())
                .as("显式词轮切好的 CLARIFY 不得被旧快照冲回 CHAT")
                .isEqualTo(RequirementClarifyService.MODE_CLARIFY);
        assertThat(staleOrdinarySnapshot.getMode())
                .as("调用方快照也要同步锁内最新 mode，后续路由不得按旧 CHAT 走")
                .isEqualTo(RequirementClarifyService.MODE_CLARIFY);
    }

    @Test
    @DisplayName("CR-4 并发：两轮前置段真的串行，终态 round_count = 两轮之和")
    void concurrentPreludeRoundsDoNotLoseIncrements() throws Exception {
        RequirementConversation initial = streamChatConversation();
        initial.setRoundCount(0);
        AtomicReference<RequirementConversation> store = new AtomicReference<>(initial);
        useConversationStore(store);
        useSerializedRoundLock();

        RequirementConversation snapshotA = copyConversation(store.get());
        RequirementConversation snapshotB = copyConversation(store.get());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> {
                awaitOrAbort(start);
                orchestrator.doRoundPrelude(CONV_ID, snapshotA, "普通消息 A", null, 0);
                return null;
            });
            Future<?> second = pool.submit(() -> {
                awaitOrAbort(start);
                orchestrator.doRoundPrelude(CONV_ID, snapshotB, "普通消息 B", null, 0);
                return null;
            });
            start.countDown();
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(store.get().getRoundCount()).isEqualTo(2);
        verify(roundLocker, times(2)).runLocked(eq(CONV_ID), any());
    }

    @Test
    @DisplayName("CR-4 双通道并发：流式轮与同步轮共用同一把锁，终态 round_count = 两轮之和")
    void concurrentStreamAndPreludeRoundsShareRoundLock() throws Exception {
        RequirementConversation initial = streamChatConversation();
        initial.setRoundCount(0);
        AtomicReference<RequirementConversation> store = new AtomicReference<>(initial);
        useConversationStore(store);
        useSerializedRoundLock();
        stubChatStreamRound("流式回答");

        RequirementConversation syncSnapshot = copyConversation(store.get());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> stream = pool.submit(() -> {
                awaitOrAbort(start);
                clarifyService.streamRound(CONV_ID, "你好", null).collectList().block();
                return null;
            });
            Future<?> sync = pool.submit(() -> {
                awaitOrAbort(start);
                orchestrator.doRoundPrelude(CONV_ID, syncSnapshot, "普通消息", null, 0);
                return null;
            });
            start.countDown();
            stream.get(30, TimeUnit.SECONDS);
            sync.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(store.get().getRoundCount()).isEqualTo(2);
        verify(roundLocker, times(2)).runLocked(eq(CONV_ID), any());
    }

    @Test
    @DisplayName("CR-3 流式：技能前缀与 /task 命令仍拒绝流式（提示走普通发送）")
    void streamRoundRejectsSkillAndTaskCommands() {
        when(conversationService.getById(CONV_ID)).thenReturn(streamChatConversation());
        for (String command : List.of("[skill:archify] 画图", "/task 做登录")) {
            List<RequirementClarifyService.ChatStreamEvent> events =
                    clarifyService.streamRound(CONV_ID, command, null).collectList().block();
            assertThat(events).hasSize(1);
            assertThat(events.get(0).type())
                    .isEqualTo(RequirementClarifyService.ChatStreamEvent.Type.ERROR);
            assertThat(events.get(0).data()).contains("命令与技能暂不支持流式");
        }
    }

    private static void awaitOrAbort(CountDownLatch start) {
        try {
            start.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并发用例启动被中断", e);
        }
    }
}
