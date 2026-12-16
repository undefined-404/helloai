package com.helloai.core.planner.assistant.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.domain.AgentTask;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.port.MediaRef;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.planner.assistant.AssistantPromptBuilder;
import com.helloai.core.planner.assistant.AssistantSearchQueryPlanner;
import com.helloai.core.planner.assistant.AssistantSearchQueryPlanner.AssistantSearchPlan;
import com.helloai.core.planner.assistant.AssistantSkillDirective;
import com.helloai.core.planner.assistant.entity.ConversationContextState;
import com.helloai.core.planner.assistant.service.AssistantChatService;
import com.helloai.core.planner.assistant.service.AssistantProfileService;
import com.helloai.core.planner.assistant.service.AssistantRoundInput;
import com.helloai.core.planner.assistant.service.ContextCompactor;
import com.helloai.core.planner.assistant.service.ConversationContextStateService;
import com.helloai.core.planner.assistant.service.ConversationHistorySearchService;
import com.helloai.core.planner.assistant.service.ConversationHistorySearchService.HistoryHit;
import com.helloai.core.planner.attachment.ChatAttachmentPromptRenderer;
import com.helloai.core.planner.clarify.ClarifyReplyParser;
import com.helloai.core.planner.clarify.ClarifyWebSearchOrchestrator;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.entity.RequirementMessage;
import com.helloai.core.planner.mapper.ChatSkillRunMapper;
import com.helloai.core.planner.mapper.RequirementConversationMapper;
import com.helloai.core.planner.memory.entity.LongTermMemory;
import com.helloai.core.planner.memory.service.LongTermMemoryService;
import com.helloai.core.planner.picker.PlannerAgentPicker;
import com.helloai.core.planner.search.WebSearchOutcome;
import com.helloai.core.planner.service.ChatAttachmentService;
import com.helloai.core.planner.service.RequirementClarifyService;
import com.helloai.core.planner.service.RequirementClarifyService.ChatStreamEvent;
import com.helloai.core.planner.service.RequirementClarifyService.ClarifyConversationDetail;
import com.helloai.core.planner.service.RequirementConversationService;
import com.helloai.core.planner.service.RequirementMessageService;
import com.helloai.core.planner.service.RoundProcess;
import com.helloai.core.planner.support.AssistantRoundLockTtlResolver;
import com.helloai.core.planner.support.ConversationRoundLocker;
import com.helloai.core.planner.support.RoundProgressText;
import com.helloai.core.shared.util.CurrentUser;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link AssistantChatService} 实现（PA-11 步骤2 v1 / PA-11 v2 增补）。
 *
 * <p><b>检索增强预注入</b>：调用 LLM 前先按当前用户检索「最近工作 + 相关历史 + 精选记忆」，
 * 拼进 system prompt（对齐 QwenPaw auto-recall），而非依赖工具绑定层——复用
 * {@link PlatformAgentExecutionService#executeSync}，不新造执行链。</p>
 *
 * <p><b>联网搜索 / 技能 / 附件</b>（v2）：三项能力此前只存在于需求澄清链路，
 * 助理链路一律不支持，界面挂上去的开关无处落地。v2 把它们接进来：联网搜索复用
 * {@link ClarifyWebSearchOrchestrator}（同一套检索编排与降级语义），技能复用
 * {@link AssistantSkillDirective}（产出型技能包正文与澄清链路同源），附件复用
 * {@link ChatAttachmentPromptRenderer}（清单 + 正文按预算注入）。</p>
 *
 * <p><b>并发 / 一致性</b>：整轮（含同步 LLM）持 {@link ConversationRoundLocker} 会话锁，
 * 与澄清链路共用同一键，避免消息交错与 roundCount 竞态；助手消息 + roundCount 在
 * {@link TransactionTemplate} 内原子写入（LLM 调用本身不进 DB 事务）。首轮失败会清理
 * 新建会话；同一句重试不重复落 user 消息（轻量幂等）。</p>
 *
 * <p><b>建任务显式化</b>：{@link #createTaskFromContext} 新建 {@code kind=REQUIREMENT}
 * 会话并写血缘（{@code parent_conversation_id}/{@code forked_from_message_id}），
 * 直接以 {@code mode=CLARIFY} 进入任务成案流程（2026-12-02 F-4 口径：工作台只交接，澄清在新建对话）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssistantChatServiceImpl implements AssistantChatService {

    private static final String ROLE_USER = "user";
    private static final String ROLE_ASSISTANT = "assistant";

    private static final int TITLE_LIMIT = 60;
    private static final int MEMORY_LIMIT = 5;
    private static final int RECENT_LIMIT = 5;
    private static final int HIT_LIMIT = 5;
    private static final int SEED_MESSAGE_LIMIT = 6;
    private static final int SEED_SNIPPET_MAX = 300;

    /** 种子来源（`SP-15`）：显式勾选消息转任务。 */
    private static final String SEED_SOURCE_WORKBENCH_SELECTED = "workbench_selected";

    /** 种子来源（`SP-15`）：未勾选、取最近对话历史。 */
    private static final String SEED_SOURCE_WORKBENCH_HISTORY = "workbench_history";

    private final RequirementConversationService conversationService;
    private final RequirementMessageService messageService;
    private final PlannerAgentPicker plannerAgentPicker;
    private final PlatformAgentExecutionService platformAgentExecutionService;
    private final AssistantProfileService assistantProfileService;
    private final LongTermMemoryService longTermMemoryService;
    private final ConversationHistorySearchService historySearchService;
    private final ContextCompactor contextCompactor;
    private final ConversationContextStateService contextStateService;
    private final ConversationRoundLocker roundLocker;
    private final AssistantRoundLockTtlResolver roundLockTtlResolver;
    private final PlatformTransactionManager transactionManager;
    /** 联网搜索编排（与需求澄清链路同一套检索与降级语义）。 */
    private final ClarifyWebSearchOrchestrator webSearchOrchestrator;
    /** 助理检索决策（历史 + 附件 + 时间 → 独立搜索词 / 附件优先跳过）。 */
    private final AssistantSearchQueryPlanner searchQueryPlanner;
    /** 会话附件 → prompt 文本（清单 + 正文按预算注入）。 */
    private final ChatAttachmentPromptRenderer attachmentPromptRenderer;
    /** 会话附件查询（判断本会话是否挂了附件，避免把占位符塞进 prompt）。 */
    private final ChatAttachmentService chatAttachmentService;
    /** 本轮技能约束渲染（方案整理 / 直接拆解 / 产出型技能包）。 */
    private final AssistantSkillDirective skillDirective;
    /** 消息 payload 构造（webSearch / process），与澄清链路同源，避免两套序列化口径。 */
    private final ClarifyReplyParser replyParser;
    /** `PA-15`：最近任务与子任务概览（只读聚合，本域内服务）。 */
    private final com.helloai.core.planner.assistant.service.WorkbenchQueryService workbenchQueryService;
    /** `PA-15`：工作概览开关与预算（`helloai.assistant.work-brief-*`）。 */
    private final com.helloai.common.config.AssistantChatProperties assistantChatProperties;
    /** `PA-18`：删除事务的会话行锁与派生会话统计。 */
    private final RequirementConversationMapper conversationMapper;
    /** `PA-18`：删除前的活跃技能运行守卫。 */
    private final ChatSkillRunMapper chatSkillRunMapper;

    private TransactionTemplate transactionTemplate;

    @PostConstruct
    void initTransactionTemplate() {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Override
    public ClarifyConversationDetail createConversation(String firstMessage, Long plannerAgentId,
                                                        AssistantRoundInput input) {
        if (firstMessage == null || firstMessage.isBlank()) {
            throw new BizException("消息不能为空");
        }
        AssistantRoundInput roundInput = input == null ? AssistantRoundInput.empty() : input;
        if (plannerAgentId != null) {
            plannerAgentPicker.validateSelectable(plannerAgentId);
        }
        plannerAgentPicker.validateModelUsable(roundInput.modelType());
        Long userId = requireUser();
        String trimmed = firstMessage.trim();
        RequirementConversation conversation = newConversation(trimmed, plannerAgentId, roundInput, userId);
        try {
            return doRound(conversation, trimmed, userId, roundInput);
        } catch (RuntimeException e) {
            // 首轮失败：清理刚建的会话（含已落的 user 消息），不留空/半截会话
            cleanupCreatedConversation(conversation.getId());
            throw e;
        }
    }

    @Override
    public Flux<ChatStreamEvent> streamCreateConversation(String firstMessage, Long plannerAgentId,
                                                          AssistantRoundInput input) {
        return Flux.defer(() -> {
            if (firstMessage == null || firstMessage.isBlank()) {
                throw new BizException("消息不能为空");
            }
            AssistantRoundInput roundInput = input == null ? AssistantRoundInput.empty() : input;
            if (plannerAgentId != null) {
                plannerAgentPicker.validateSelectable(plannerAgentId);
            }
            plannerAgentPicker.validateModelUsable(roundInput.modelType());
            Long userId = requireUser();
            String trimmed = firstMessage.trim();
            RequirementConversation conversation = newConversation(trimmed, plannerAgentId, roundInput, userId);
            // 首帧必须是会话 id：done 后前端据此拉 detail、后续消息才能发到正确会话
            return Flux.concat(
                    Flux.just(ChatStreamEvent.session(String.valueOf(conversation.getId()))),
                    runAssistantRound(conversation, trimmed, userId, roundInput));
        }).onErrorResume(e -> {
            log.warn("助理流式新建会话失败: err={}", e.getMessage());
            return Flux.just(ChatStreamEvent.error(streamErrorMessage(e)));
        });
    }

    @Override
    public ClarifyConversationDetail sendMessage(Long conversationId, String message, AssistantRoundInput input) {
        if (message == null || message.isBlank()) {
            throw new BizException("消息不能为空");
        }
        Long userId = requireUser();
        RequirementConversation conversation = requireAssistantConversation(conversationId, userId);
        AssistantRoundInput roundInput = input == null ? AssistantRoundInput.empty() : input;
        plannerAgentPicker.validateModelUsable(roundInput.modelType());
        applyWebSearchFlag(conversation, roundInput);
        applyModelPin(conversation, roundInput);
        return doRound(conversation, message.trim(), userId, roundInput);
    }

    @Override
    public Flux<ChatStreamEvent> streamSendMessage(Long conversationId, String message, AssistantRoundInput input) {
        return Flux.defer(() -> {
            if (message == null || message.isBlank()) {
                throw new BizException("消息不能为空");
            }
            Long userId = requireUser();
            RequirementConversation conversation = requireAssistantConversation(conversationId, userId);
            AssistantRoundInput roundInput = input == null ? AssistantRoundInput.empty() : input;
            plannerAgentPicker.validateModelUsable(roundInput.modelType());
            applyWebSearchFlag(conversation, roundInput);
            applyModelPin(conversation, roundInput);
            String trimmed = message.trim();
            log.info("助理流式对话轮开始: conversationId={}, round={}, webSearchEnabled={}",
                    conversationId, conversation.getRoundCount(), conversation.getWebSearchEnabled());
            return runAssistantRound(conversation, trimmed, userId, roundInput);
        }).onErrorResume(e -> {
            log.warn("助理流式对话轮失败: conversationId={}, err={}", conversationId, e.getMessage());
            return Flux.just(ChatStreamEvent.error(streamErrorMessage(e)));
        });
    }

    @Override
    public Flux<ChatStreamEvent> streamRegenerate(Long conversationId, AssistantRoundInput input) {
        return Flux.defer(() -> {
            Long userId = requireUser();
            RequirementConversation conversation = requireAssistantConversation(conversationId, userId);
            AssistantRoundInput roundInput = input == null ? AssistantRoundInput.empty() : input;
            plannerAgentPicker.validateModelUsable(roundInput.modelType());
            applyWebSearchFlag(conversation, roundInput);
            applyModelPin(conversation, roundInput);
            List<RequirementMessage> messages = messageService.listByConversation(conversationId);
            RequirementMessage last = messages.isEmpty() ? null : messages.get(messages.size() - 1);
            if (last == null || !ROLE_ASSISTANT.equals(last.getRole())) {
                throw new BizException("没有可重新生成的回复");
            }
            String lastUserContent = null;
            for (int i = messages.size() - 2; i >= 0; i--) {
                if (ROLE_USER.equals(messages.get(i).getRole())) {
                    lastUserContent = messages.get(i).getContent();
                    break;
                }
            }
            if (lastUserContent == null || lastUserContent.isBlank()) {
                throw new BizException("没有可重新生成的用户消息");
            }
            // 逻辑删除原回复：prepareRound 随后看到的末条即该 user 消息（同内容幂等，不会重复落库）
            messageService.removeById(last.getId());
            log.info("助理重新生成: conversationId={}, replacedMessageId={}", conversationId, last.getId());
            return runAssistantRound(conversation, lastUserContent, userId, roundInput, true);
        }).onErrorResume(e -> {
            log.warn("助理重新生成失败: conversationId={}, err={}", conversationId, e.getMessage());
            return Flux.just(ChatStreamEvent.error(streamErrorMessage(e)));
        });
    }

    /** 建会话实体并落库（同步/流式首轮共用），含 clientToken 附件认领。 */
    private RequirementConversation newConversation(String trimmed, Long plannerAgentId,
                                                    AssistantRoundInput roundInput, Long userId) {
        RequirementConversation conversation = new RequirementConversation();
        conversation.setTitle(trimmed.length() <= TITLE_LIMIT ? trimmed : trimmed.substring(0, TITLE_LIMIT));
        conversation.setStatus(RequirementClarifyService.STATUS_ACTIVE);
        conversation.setRoundCount(0);
        conversation.setPlannerAgentId(plannerAgentId);
        // 钉住的模型：请求显式带值时才落库；空 = 沿用 Planner Agent 自身绑定的模型（老数据语义）
        conversation.setModelType(normalizeModelType(roundInput.modelType()));
        // 联网搜索开关：助理侧默认关闭（与设计图一致），请求显式带值时以请求为准
        conversation.setWebSearchEnabled(roundInput.webSearchEnabled() != null
                ? roundInput.webSearchEnabled() : Boolean.FALSE);
        conversation.setMode(RequirementClarifyService.MODE_CHAT);
        conversation.setKind(RequirementClarifyService.KIND_ASSISTANT);
        conversation.setOwnerId(userId);
        applyRequestedWorkspace(conversation, roundInput, conversationService);
        conversationService.save(conversation);
        // 认领新会话首句前上传的临时附件（clientToken → conversationId），必须在建会之后
        if (roundInput.clientToken() != null && !roundInput.clientToken().isBlank()) {
            chatAttachmentService.claimByClientToken(roundInput.clientToken(), conversation.getId());
        }
        log.info("助理会话创建: id={}, title={}, plannerAgentId={}, ownerId={}, webSearchEnabled={}",
                conversation.getId(), conversation.getTitle(), plannerAgentId, userId,
                conversation.getWebSearchEnabled());
        return conversation;
    }

    /**
     * 新建会话落库前应用请求指定的项目工作区：null 表示不绑定且不调校验；
     * 非空先走单源 fail-close 校验，失败时尚未 save（同步无会话行 / 流式仅 error 帧）。
     */
    static void applyRequestedWorkspace(RequirementConversation conversation, AssistantRoundInput input,
                                        RequirementConversationService conversationService) {
        Long workspaceId = input == null ? null : input.workspaceId();
        if (workspaceId != null) {
            conversationService.validateWorkspaceBindable(workspaceId);
            conversation.setWorkspaceId(workspaceId);
        }
    }

    /** 联网搜索开关可中途切换：请求带值时定点回写会话，后续轮次沿用（不整行 updateById，避免覆盖并发自增的轮数）。 */
    private void applyWebSearchFlag(RequirementConversation conversation, AssistantRoundInput input) {
        Boolean enabled = input.webSearchEnabled();
        if (enabled == null || enabled.equals(conversation.getWebSearchEnabled())) {
            return;
        }
        conversationService.lambdaUpdate()
                .set(RequirementConversation::getWebSearchEnabled, enabled)
                .eq(RequirementConversation::getId, conversation.getId())
                .update();
        conversation.setWebSearchEnabled(enabled);
    }

    /**
     * 钉住的模型可中途切换：请求带值时定点回写会话，后续轮次沿用。
     *
     * <p>与 {@link #applyWebSearchFlag} 同模式（定点 set，不整行 updateById——避免覆盖
     * 并发自增的 {@code round_count}）。空值表示「本轮不改」，而不是「清空钉住」：
     * 清空会让「App 端不传该字段」的既有调用方意外丢失用户的选择。</p>
     */
    private void applyModelPin(RequirementConversation conversation, AssistantRoundInput input) {
        String modelType = normalizeModelType(input.modelType());
        if (modelType == null || modelType.equals(conversation.getModelType())) {
            return;
        }
        conversationService.lambdaUpdate()
                .set(RequirementConversation::getModelType, modelType)
                .eq(RequirementConversation::getId, conversation.getId())
                .update();
        conversation.setModelType(modelType);
        log.info("助理会话钉住模型变更: conversationId={}, modelType={}", conversation.getId(), modelType);
    }

    /** 归一 {@code modelType}：空白一律折成 null（DB 侧表示「未钉住」），避免 '' 与 NULL 两套空值。 */
    private static String normalizeModelType(String modelType) {
        return modelType == null || modelType.isBlank() ? null : modelType.trim();
    }

    @Override
    public Long createTaskFromContext(Long conversationId, Long forkedFromMessageId) {
        return createTaskFromContext(conversationId, forkedFromMessageId, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long createTaskFromContext(Long conversationId, Long forkedFromMessageId,
                                      List<Long> selectedMessageIds) {
        Long userId = requireUser();
        RequirementConversation source = requireAssistantConversation(conversationId, userId);
        List<RequirementMessage> messages = messageService.listByConversation(conversationId);
        String seed;
        List<Long> forkedMessageIds = null;
        if (selectedMessageIds == null) {
            seed = buildSeed(messages);
        } else {
            List<RequirementMessage> picked = selectMessagesForSeed(messages, selectedMessageIds);
            seed = buildSeedFromSelected(picked);
            forkedMessageIds = picked.stream().map(RequirementMessage::getId).toList();
        }
        String title = "从助理对话创建：" + (source.getTitle() == null ? "" : source.getTitle());
        RequirementConversation target = new RequirementConversation();
        target.setTitle(title.length() <= TITLE_LIMIT ? title : title.substring(0, TITLE_LIMIT));
        target.setStatus(RequirementClarifyService.STATUS_ACTIVE);
        target.setRoundCount(0);
        target.setPlannerAgentId(source.getPlannerAgentId());
        // F-4：派生即进入任务成案流程——不再先以 CHAT 跑一轮普通回复
        target.setMode(RequirementClarifyService.MODE_CLARIFY);
        target.setKind(RequirementClarifyService.KIND_REQUIREMENT);
        target.setOwnerId(userId);
        // GT-14-F2：项目上下文随行——源会话选中的项目/分支直接带入需求会话
        target.setWorkspaceId(source.getWorkspaceId());
        target.setParentConversationId(conversationId);
        target.setForkedFromMessageId(forkedFromMessageId);
        // G-059：勾选集合落新会话，终稿建任务时搬运到 task.context.sourceMessageIds
        target.setForkedMessageIds(forkedMessageIds == null ? List.of() : forkedMessageIds);
        conversationService.save(target);
        int selectedCount = forkedMessageIds == null ? 0 : forkedMessageIds.size();
        // SP-15：种子来源只作创建时刻审计快照；澄清渲染按会话当前血缘与正文实时推导（编辑后不读旧值）
        String seedPayload = replyParser.buildSeedSourcePayload(
                selectedCount > 0 ? SEED_SOURCE_WORKBENCH_SELECTED : SEED_SOURCE_WORKBENCH_HISTORY,
                selectedCount, seed.length());
        messageService.addMessage(target.getId(), ROLE_USER, seed, seedPayload);
        log.info("从助理对话创建需求会话: sourceId={}, targetId={}, forkedFromMessageId={}, "
                        + "selectedCount={}, seedChars={}",
                conversationId, target.getId(), forkedFromMessageId, selectedCount, seed.length());
        return target.getId();
    }

    /**
     * `PA-18` 删除助理会话。
     *
     * <p>Redis 轮次锁串行化「前置段落 user 消息 / 提交技能」与删除；锁内用
     * {@link TransactionTemplate} 保证事务提交发生在释放锁之前。DB 事务首句取会话行锁，
     * 与流式/同步的 assistant 落库事务串行化（见设计 §4）。</p>
     */
    @Override
    public void deleteConversation(Long conversationId) {
        if (conversationId == null) {
            throw new BizException("缺少会话 id");
        }
        Long userId = requireUser();
        roundLocker.runLocked(conversationId, () -> {
            transactionTemplate.executeWithoutResult(status -> deleteLocked(conversationId, userId));
            return null;
        });
    }

    /** 删除事务体：会话行锁 → kind/owner/活跃技能校验 → 级联（事务提交后由外层释放 Redis 锁）。 */
    private void deleteLocked(Long conversationId, Long userId) {
        Long alive = conversationMapper.selectAliveIdForUpdate(conversationId);
        if (alive == null) {
            log.info("助理会话删除幂等跳过（已删除或不存在）: conversationId={}", conversationId);
            return;
        }
        RequirementConversation conversation = conversationService.getById(conversationId);
        if (conversation == null) {
            log.info("助理会话删除幂等跳过（行锁后不可见）: conversationId={}", conversationId);
            return;
        }
        if (!RequirementClarifyService.KIND_ASSISTANT.equals(conversation.getKind())) {
            throw new BizException(400, "非助理会话，不能使用助理对话删除接口: " + conversationId);
        }
        if (!Objects.equals(conversation.getOwnerId(), userId)) {
            throw new BizException(403, "无权删除该助理会话");
        }
        if (chatSkillRunMapper.countActiveByConversationId(conversationId) > 0) {
            throw new BizException(409, "该会话有技能正在执行，请先取消后再删除");
        }
        // 子会话不级联、不阻断；仅记数便于事后追溯（设计 §5）
        long childCount = conversationMapper.countChildConversations(conversationId);
        int attachments = chatAttachmentService.deleteByConversation(conversationId);
        messageService.removeByConversation(conversationId);
        contextStateService.lambdaUpdate()
                .eq(ConversationContextState::getConversationId, conversationId)
                .remove();
        conversationService.removeById(conversationId);
        log.info("助理会话已删除: conversationId={}, ownerId={}, attachments={}, childConversations={}",
                conversationId, userId, attachments, childCount);
    }

    /** 整轮（含同步 LLM）持会话锁执行，与澄清链路共用同一键。 */
    private ClarifyConversationDetail doRound(RequirementConversation conversation, String message, Long userId,
                                              AssistantRoundInput input) {
        // 租期取「配置下限 vs provider 读超时上界」的较大值（N-1）：锁不得短于其守护的 LLM 调用
        return roundLocker.runLocked(conversation.getId(), roundLockTtlResolver.effectiveTtlSeconds(),
                () -> doRoundLocked(conversation, message, userId, input));
    }

    /** 一轮助理问答：幂等落 user 消息 → 自动压缩 → 检索拼 prompt → LLM → 事务内落 assistant + roundCount。 */
    private ClarifyConversationDetail doRoundLocked(RequirementConversation staleConversation,
                                                    String message, Long userId,
                                                    AssistantRoundInput input) {
        Long conversationId = staleConversation.getId();
        // PA-18：拿到轮次锁后重读会话——若删除先持锁并提交，这里必须被拒，
        // 而不是把 user 消息写进已删会话（设计 §4.1）。
        RequirementConversation conversation = requireAssistantConversation(conversationId, userId);
        RoundSeed seed = prepareRound(conversation, message, userId);
        PromptContext context = loadPromptContext(conversationId, message, userId, input, seed);

        // `G-043`：决策必须早于附件装配——它同时产出「要不要联网」与「本轮作用域是哪几份附件」。
        AssistantSearchPlan searchPlan = resolveSearchPlan(conversation, message, context.hasAttachments());
        if (!searchPlan.attachmentTargets().isEmpty()) {
            // 决策拿到作用域后，按 targets 重新装配一次附件段（清单 + 正文 + 媒体引用）。
            // 不重建的话，上面那次装配是按「未指定」渲染的全量——正好是 G-043 要解决的问题。
            context = context.withAttachment(resolveAttachmentBundle(
                    conversationId, message, input.attachmentIds(), searchPlan.attachmentTargets()));
        }
        String webSearchContext = resolveWebSearchContext(conversation, message, searchPlan);
        String systemPrompt = buildSystemPrompt(context, webSearchContext);
        AgentProfileSnapshot planner = plannerAgentPicker.pick(conversation.getPlannerAgentId());
        AgentTask task = buildAgentTask(conversationId, message, systemPrompt, context.mediaRefs());
        AgentResult result = platformAgentExecutionService.executeSync(planner.id(), task);
        if (result == null || !result.isSuccess()) {
            String reason = result == null ? "空响应" : result.getErrorMessage();
            throw new BizException("助理回复生成失败: " + reason);
        }
        String output = result.getOutput() == null ? "" : result.getOutput().trim();

        // LLM 不进 DB 事务；仅把「助手消息 + roundCount」两个写原子化。
        // PA-18：事务首句取会话行锁——与删除事务串行化；会话已删则整体放弃（不落消息、不自增）。
        List<RequirementMessage> transcript = seed.transcript();
        transactionTemplate.executeWithoutResult(status -> {
            Long alive = conversationMapper.selectAliveIdForUpdate(conversationId);
            if (alive == null) {
                throw new BizException("会话不存在或已删除: " + conversationId);
            }
            transcript.add(messageService.addMessage(conversationId, ROLE_ASSISTANT, output));
            conversation.setRoundCount(
                    (conversation.getRoundCount() == null ? 0 : conversation.getRoundCount()) + 1);
            conversationService.updateById(conversation);
        });
        log.info("助理问答完成: conversationId={}, ownerId={}, recentHits={}, relatedHits={}, memories={}, webSearch={}",
                conversationId, userId, context.recentWork().size(), context.related().size(),
                context.memories().size(),
                webSearchContext == null || webSearchContext.isBlank() ? "未启用" : "已注入");
        return new ClarifyConversationDetail(conversation, transcript);
    }

    /**
     * 流式一轮助理问答：前置段（落 user 消息 / 自动压缩）持会话锁串行化，
     * 解锁后跑检索与 LLM 流——与澄清链路同口径，避免「停止生成」时仍占着会话锁。
     */
    private Flux<ChatStreamEvent> runAssistantRound(RequirementConversation conversation, String message,
                                                    Long userId, AssistantRoundInput input) {
        return runAssistantRound(conversation, message, userId, input, false);
    }

    /** 同 {@link #runAssistantRound(RequirementConversation, String, Long, AssistantRoundInput)}，
     *  {@code regenerate=true} 时不递增 round_count（替换而非新增一轮）。 */
    private Flux<ChatStreamEvent> runAssistantRound(RequirementConversation conversation, String message,
                                                    Long userId, AssistantRoundInput input, boolean regenerate) {
        Long conversationId = conversation.getId();
        // 过程数据随消息 payload 落库：done 后/刷新后仍可回看（对齐澄清链路）
        StringBuilder thinking = new StringBuilder();
        List<String> steps = new ArrayList<>();
        // 先发进度帧，再 defer 执行耗时前置与检索（否则用户要等前置跑完才看到任何反馈）
        return Flux.concat(
                Flux.just(ChatStreamEvent.progress("正在检索历史与记忆…")),
                Flux.defer(() -> {
                    RoundSeed seed = roundLocker.runLocked(conversationId,
                            roundLockTtlResolver.effectiveTtlSeconds(),
                            () -> {
                                // PA-18：与同步段落锁后重读同口径——删除已提交则拒绝落 user 消息。
                                RequirementConversation fresh = requireAssistantConversation(conversationId, userId);
                                return prepareRound(fresh, message, userId);
                            });
                    PromptContext loaded = loadPromptContext(conversationId, message, userId, input, seed);
                    // `G-043`：流式与同步同一条顺序——先决策（拿到附件作用域），再按作用域重装附件段。
                    // 原先这里在 `webSearchEnabled=false` 时直接短路进主回复，连决策都不跑，
                    // 于是「不联网」顺带把「本轮看哪几份附件」也否决掉了。
                    // 用 final 局部变量承接：下面还有一层 Flux.defer lambda 要捕它（重新赋值会让 `context` 失效）。
                    AssistantSearchPlan searchPlan = resolveSearchPlan(conversation, message,
                            loaded.hasAttachments());
                    final PromptContext context = searchPlan.attachmentTargets().isEmpty()
                            ? loaded
                            : loaded.withAttachment(resolveAttachmentBundle(
                                    conversationId, message, input.attachmentIds(),
                                    searchPlan.attachmentTargets()));
                    if (!Boolean.TRUE.equals(conversation.getWebSearchEnabled())) {
                        return runStreamMainReply(conversation, context, null, steps, thinking, regenerate);
                    }
                    if (searchPlan.skipSearch()) {
                        String skipStep = AssistantSearchQueryPlanner.INTERNAL_DATA
                                .equals(searchPlan.attachmentIntent())
                                ? "本轮问题基于平台内数据，跳过联网检索"
                                : "附件内容可回答，本轮跳过联网检索";
                        steps.add(skipStep);
                        return Flux.concat(
                                Flux.just(ChatStreamEvent.progress(skipStep)),
                                runStreamMainReply(conversation, context, null, steps, thinking, regenerate));
                    }
                    // ATT-8：先规划真实检索词，再用它发进度帧；检索阶段复用规划结果（不重跑）
                    List<String> plannedQueries = planSearchQueries(message, searchPlan);
                    String searchStep = RoundProgressText.searching(plannedQueries);
                    steps.add(searchStep);
                    return Flux.concat(
                            Flux.just(ChatStreamEvent.progress(searchStep)),
                            Flux.defer(() -> {
                                WebSearchOutcome outcome = doWebSearch(conversationId, message, searchPlan,
                                        plannedQueries);
                                steps.add(RoundProgressText.searchResult(outcome));
                                return runStreamMainReply(conversation, context, outcome, steps, thinking, regenerate);
                            }));
                }));
    }

    /** 流式主回复段：检索完成后执行 LLM 流，token/reasoning 增量转发，终态落库并 done。 */
    private Flux<ChatStreamEvent> runStreamMainReply(RequirementConversation conversation,
                                                     PromptContext context, WebSearchOutcome outcome,
                                                     List<String> steps, StringBuilder thinking,
                                                     boolean regenerate) {
        Long conversationId = conversation.getId();
        String webSearchContext = outcome == null ? "" : outcome.toContextText();
        String systemPrompt = buildSystemPrompt(context, webSearchContext);
        AgentProfileSnapshot planner = plannerAgentPicker.pick(conversation.getPlannerAgentId());
        AgentTask task = buildAgentTask(conversationId, context.message(), systemPrompt, context.mediaRefs());
        // 检索完成后补发结果步骤（此时 outcome 已确定），再进主回复流
        Flux<ChatStreamEvent> resultSteps = steps.size() > 1
                ? Flux.just(ChatStreamEvent.progress(steps.get(steps.size() - 1)))
                : Flux.empty();
        StringBuilder buffer = new StringBuilder();
        return Flux.concat(resultSteps,
                // 模型钉住：conversation.modelType 非空时覆盖 Planner Agent 自身绑定的模型（V142）
                platformAgentExecutionService.executeStream(planner.id(), conversation.getModelType(), task)
                        .map(chunk -> {
                            // 思考只走 reasoning 帧，不并入正文与落库正文（避免污染最终回复）
                            if (chunk.isReasoning()) {
                                thinking.append(chunk.text());
                                return ChatStreamEvent.reasoning(chunk.text());
                            }
                            buffer.append(chunk.text());
                            return ChatStreamEvent.token(chunk.text());
                        })
                        .concatWith(Flux.defer(() -> {
                            // 停止生成 = 下游 dispose，本 defer 不执行 ⇒ 不落库（user 消息已落库，可重发）
                            persistStreamOutcome(conversationId, buffer.toString(), outcome, thinking, steps, regenerate);
                            return Flux.just(ChatStreamEvent.done());
                        })));
    }

    /** 流式终态落库：assistant 消息（含 webSearch/process payload）+ round_count 原子自增。 */
    private void persistStreamOutcome(Long conversationId, String output, WebSearchOutcome outcome,
                                      StringBuilder thinking, List<String> steps, boolean regenerate) {
        String content = output == null ? "" : output.trim();
        String payload = replyParser.buildWebSearchOnlyPayload(outcome,
                new RoundProcess(thinking.toString(), steps));
        transactionTemplate.executeWithoutResult(status -> {
            // PA-18：流式主回复期间不持 Redis 锁，删除可能已先提交；
            // 行锁后查不到存活会话即丢弃迟到回复（不插消息、不自增 round_count）。
            Long alive = conversationMapper.selectAliveIdForUpdate(conversationId);
            if (alive == null) {
                log.info("会话已删除，丢弃迟到的助理回复: conversationId={}", conversationId);
                return;
            }
            messageService.addMessage(conversationId, ROLE_ASSISTANT, content, payload);
            // 流式轮不持锁跨 LLM，轮数用库内自增，避免基于锁外快照回写覆盖并发轮次；
            // 重新生成是「替换上一轮回复」，不计入新轮次（PA-16）
            if (!regenerate) {
                conversationService.lambdaUpdate()
                        .setSql("round_count = COALESCE(round_count, 0) + 1")
                        .eq(RequirementConversation::getId, conversationId)
                        .update();
            }
        });
        log.info("助理流式轮完成并落库: conversationId={}, thinkingChars={}, steps={}, webSearch={}",
                conversationId, thinking.length(), steps.size(),
                outcome == null ? "未启用" : "已注入");
    }

    /**
     * 同步前置段：幂等落 user 消息 → 自动压缩 → 取上下文状态与最近对话。
     * 调用方负责加锁（同步整轮 / 流式仅前置段）。
     */
    private RoundSeed prepareRound(RequirementConversation conversation, String message, Long userId) {
        Long conversationId = conversation.getId();
        // 一次查询复用：末条同句 user 消息（上轮失败重试）不重复落库，保证轻量幂等
        List<RequirementMessage> transcript = new ArrayList<>(messageService.listByConversation(conversationId));
        RequirementMessage last = transcript.isEmpty() ? null : transcript.get(transcript.size() - 1);
        if (last == null || !ROLE_USER.equals(last.getRole()) || !message.equals(last.getContent())) {
            transcript.add(messageService.addMessage(conversationId, ROLE_USER, message));
        }

        // PA-12：超过阈值时自动压缩（失败不阻断对话）
        try {
            contextCompactor.compact(conversationId, false);
        } catch (Exception e) {
            log.warn("自动上下文压缩失败（不阻断对话）: conversationId={}, err={}", conversationId, e.getMessage());
        }
        ConversationContextState contextState = contextStateService.getOrInit(conversationId, userId);
        List<String> recentConversation = recentConversationLines(transcript, contextState.getCompactedUntilSeq());
        return new RoundSeed(transcript, contextState, recentConversation);
    }

    /** 轮前检索：画像 / 记忆 / 近期工作 / 相关历史 / 附件 / 技能（不含联网搜索，搜索单独控进度）。 */
    private PromptContext loadPromptContext(Long conversationId, String message, Long userId,
                                            AssistantRoundInput input, RoundSeed seed) {
        AssistantProfileService.AssistantSnapshot profile = assistantProfileService.getActiveByUser(userId);
        List<LongTermMemory> memories = longTermMemoryService.searchForRecall(message, MEMORY_LIMIT);
        List<HistoryHit> recentWork = historySearchService.recentWork(userId, RECENT_LIMIT);
        List<HistoryHit> related = historySearchService.search(userId, message, HIT_LIMIT);
        AttachmentBundle attachment = resolveAttachmentBundle(conversationId, message, input.attachmentIds());
        String skillInstruction = skillDirective.render(input.skill());
        // `PA-15`：注入「最近任务与子任务」事实摘要，让「最近在做什么/在测什么」可被回答；
        // 开关关闭或取数失败一律为空串（不阻断对话）。
        String workBrief = "";
        if (assistantChatProperties.isWorkBriefEnabled()) {
            try {
                workBrief = workbenchQueryService.recentWorkBrief(userId);
            } catch (Exception e) {
                log.warn("工作概览装配失败（不阻断本轮）: conversationId={}, err={}",
                        conversationId, e.getMessage());
            }
        }
        return new PromptContext(message, profile, memories, recentWork, related, seed,
                attachment.context(), attachment.present(), skillInstruction, workBrief,
                attachment.mediaRefs());
    }

    private static String buildSystemPrompt(PromptContext context, String webSearchContext) {
        return AssistantPromptBuilder.build(context.profile(), context.memories(), context.recentWork(),
                context.related(), context.seed().contextState().getSummary(),
                context.seed().recentConversation(), context.workBrief(), webSearchContext,
                context.attachmentContext(), context.skillInstruction());
    }

    /**
     * 构造本轮执行任务。
     *
     * <p><b>`VU-9`：媒体引用随任务下发</b>。只带引用（{@code MediaRef}）不带字节——
     * 能力判定与字节读取都在请求装配层（{@code AgentChatClientService}）按<b>实际调用的模型</b>
     * 进行，理由见 {@code AgentTask#mediaRefs} 的 javadoc（不变量 I-2 / I-3）。</p>
     */
    private static AgentTask buildAgentTask(Long conversationId, String message, String systemPrompt,
                                            List<MediaRef> mediaRefs) {
        return AgentTask.builder()
                .systemPrompt(systemPrompt)
                .userPrompt(message)
                .context(Map.of("conversationId", conversationId, "scene", "assistant_chat"))
                .requiredCapabilities(Map.of())
                .mediaRefs(mediaRefs == null ? List.of() : mediaRefs)
                .build();
    }

    /**
     * 联网检索：开关关闭时直接跳过；开启时先做本轮检索决策，LLM 优化词作为优先候选，
     * 规则词兜底。任何失败一律降级为 null（不阻断本轮问答）。
     */
    private WebSearchOutcome doWebSearch(Long conversationId, String message, AssistantSearchPlan plan) {
        return doWebSearch(conversationId, message, plan, null);
    }

    /** 按预规划检索词执行（ATT-8）：{@code plannedQueries} 非 null 时不再重跑规划。 */
    private WebSearchOutcome doWebSearch(Long conversationId, String message, AssistantSearchPlan plan,
                                         List<String> plannedQueries) {
        try {
            return webSearchOrchestrator.doWebSearch(message, priorityQueries(plan), null, plannedQueries);
        } catch (Exception e) {
            log.warn("助理联网搜索失败（降级为不注入资料）: conversationId={}, err={}",
                    conversationId, e.getMessage());
            return null;
        }
    }

    /** ATT-8：检索词预规划（不搜索、不抓页面）；失败降级为空候选，不影响本轮问答。 */
    private List<String> planSearchQueries(String message, AssistantSearchPlan plan) {
        try {
            return webSearchOrchestrator.planCandidates(message, priorityQueries(plan));
        } catch (RuntimeException e) {
            log.warn("助理检索词预规划失败（降级为空候选）: err={}", e.toString());
            return List.of();
        }
    }

    private static List<String> priorityQueries(AssistantSearchPlan plan) {
        return (plan == null || plan.priorityQuery() == null || plan.priorityQuery().isBlank())
                ? null : List.of(plan.priorityQuery());
    }

    private String resolveWebSearchContext(RequirementConversation conversation, String message,
                                           AssistantSearchPlan plan) {
        if (!Boolean.TRUE.equals(conversation.getWebSearchEnabled())) {
            return "";
        }
        if (plan != null && plan.skipSearch()) {
            log.info("助理联网搜索跳过（附件优先）: conversationId={}, attachmentIntent={}",
                    conversation.getId(), plan.attachmentIntent());
            return "";
        }
        WebSearchOutcome outcome = doWebSearch(conversation.getId(), message, plan);
        return outcome == null ? "" : outcome.toContextText();
    }

    /** 本轮检索决策。{@code webSearchEnabled} 只否决「联网」这一个结论，不再否决附件作用域判定。 */
    private AssistantSearchPlan resolveSearchPlan(RequirementConversation conversation, String message,
                                                  boolean hasAttachments) {
        return searchQueryPlanner.plan(conversation, message, hasAttachments,
                Boolean.TRUE.equals(conversation.getWebSearchEnabled()));
    }

    /** 流式错误事件文本：取根因 message（BizException 友好信息），缺失时回落类名。 */
    private static String streamErrorMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null || root.getMessage().isBlank()
                ? root.getClass().getSimpleName() : root.getMessage();
    }

    /** 前置段产物（锁内计算，供后续检索与落库复用）。 */
    private record RoundSeed(List<RequirementMessage> transcript,
                             ConversationContextState contextState,
                             List<String> recentConversation) {
    }

    /** 轮前检索产物（prompt 装配输入）。 */
    private record PromptContext(String message,
                                 AssistantProfileService.AssistantSnapshot profile,
                                 List<LongTermMemory> memories,
                                 List<HistoryHit> recentWork,
                                 List<HistoryHit> related,
                                 RoundSeed seed,
                                 String attachmentContext,
                                 boolean hasAttachments,
                                 String skillInstruction,
                                 String workBrief,
                                 List<MediaRef> mediaRefs) {

        /**
         * `G-043`：换掉附件段，其余字段原样保留。
         *
         * <p>为什么需要它：附件作用域由决策产出，而决策需要先知道「有没有附件」——
         * 这是个先有鸡还是先有蛋的顺序问题。解法是<b>两段式装配</b>：先按「未指定」装一次
         * 供决策判断有无附件，拿到 {@code attachment_targets} 后只替换附件这一段。
         * 与其重跑整个 {@code loadPromptContext}（会重复检索记忆/历史/画像），
         * 不如只换这一段——这也是把附件段单独拆成 {@link AttachmentBundle} 的意义。</p>
         */
        PromptContext withAttachment(AttachmentBundle bundle) {
            return new PromptContext(message, profile, memories, recentWork, related, seed,
                    bundle.context(), bundle.present(), skillInstruction, workBrief, bundle.mediaRefs());
        }
    }

    /** 附件段产物：注入文本 + 会话是否确有附件（后者决定 answerable 能否跳过联网）。 */
    private record AttachmentBundle(String context, boolean present, List<MediaRef> mediaRefs) {

        /** 无附件（含读取失败）时的空产物。 */
        static AttachmentBundle empty(boolean present) {
            return new AttachmentBundle("", present, List.of());
        }
    }

    /**
     * 会话附件段：清单 + 正文一体注入（正文按上下文预算裁剪）。
     *
     * <p>本会话没有附件时不注入任何占位文本——助理的 prompt 以「检索历史 + 记忆」为主，
     * 塞一段「（本轮无附件）」只会稀释注意力。</p>
     *
     * <p>{@code present} 与会话附件存在性同源，供检索决策判断 {@code answerable}
     * 是否真的能跳过联网（渲染失败但附件存在时仍视为有附件）。</p>
     */
    private AttachmentBundle resolveAttachmentBundle(Long conversationId, String message, List<Long> attachmentIds) {
        return resolveAttachmentBundle(conversationId, message, attachmentIds, null);
    }

    /**
     * 会话附件段（`G-043` 起支持模型判定的作用域）。
     *
     * @param attachmentIds 前端勾选（{@code null}=未指定 / {@code []}=明确全排除 / 非空=只这些）
     * @param targets       模型判定的附件序号（1-based）；{@code null}/空 = 不限。
     *                      <b>优先级低于 {@code attachmentIds}</b>——用户点了就是点了
     */
    private AttachmentBundle resolveAttachmentBundle(Long conversationId, String message, List<Long> attachmentIds,
                                                     List<Integer> targets) {
        boolean present;
        try {
            present = !chatAttachmentService.listByConversation(conversationId).isEmpty();
        } catch (Exception e) {
            log.warn("助理附件清单读取失败（降级为无附件）: conversationId={}, err={}",
                    conversationId, e.getMessage());
            return AttachmentBundle.empty(false);
        }
        if (!present) {
            return AttachmentBundle.empty(false);
        }
        try {
            ChatAttachmentPromptRenderer.RenderedWithMedia rendered =
                    attachmentPromptRenderer.renderWithMedia(conversationId, message, attachmentIds, targets);
            return new AttachmentBundle(
                    rendered.rendered().manifest() + "\n" + rendered.rendered().context(),
                    true,
                    rendered.mediaRefs());
        } catch (Exception e) {
            log.warn("助理附件注入失败（降级为不注入附件）: conversationId={}, err={}",
                    conversationId, e.getMessage());
            return AttachmentBundle.empty(true);
        }
    }

    /**
     * 首轮失败清理刚建的会话（附件硬删 + 消息逻辑删 + 会话逻辑删），避免留下空/半截会话。
     *
     * <p><b>`G-041`：附件必须一并清</b>——这条路径建出来的会话从列表消失后**再无任何入口**
     * 能触达它的附件行与对象（会话删除接口按 id 走、且要求 {@code ABANDONED}），
     * 不清就是永久残留。清理顺序与 {@code RequirementClarifyServiceImpl#delete} 一致：
     * 先附件（失败仍可重试），后会话。</p>
     *
     * <p><b>为什么这里不复用 {@code RequirementClarifyServiceImpl#delete}：</b>那条路径有
     * {@code ABANDONED} 前置校验与 kind 守卫（只放行需求会话），而本方法要清的是刚建出来、
     * 还可能停在 {@code ACTIVE} 的<b>助理</b>会话——语义不同，硬复用会把校验逻辑搞成两套特例。</p>
     */
    private void cleanupCreatedConversation(Long conversationId) {
        try {
            int purgedAttachments = chatAttachmentService.deleteByConversation(conversationId);
            messageService.removeByConversation(conversationId);
            conversationService.removeById(conversationId);
            log.warn("助理会话首轮失败，已清理: conversationId={}, attachments={}",
                    conversationId, purgedAttachments);
        } catch (Exception cleanupError) {
            log.warn("助理会话首轮失败且清理失败，需人工核验: conversationId={}, err={}",
                    conversationId, cleanupError.getMessage());
        }
    }

    private RequirementConversation requireAssistantConversation(Long conversationId, Long userId) {
        RequirementConversation conversation = conversationService.getById(conversationId);
        if (conversation == null) {
            throw new BizException("会话不存在: " + conversationId);
        }
        if (!RequirementClarifyService.KIND_ASSISTANT.equals(conversation.getKind())) {
            throw new BizException("非助理会话，不能使用助理对话接口: " + conversationId);
        }
        if (!Objects.equals(conversation.getOwnerId(), userId)) {
            throw new BizException(403, "无权访问该助理会话");
        }
        return conversation;
    }

    private static Long requireUser() {
        Long userId = CurrentUser.userId();
        if (userId == null) {
            throw new BizException(401, "未登录");
        }
        return userId;
    }

    /**
     * 工作台「转任务」的消息勾选：空 / 未知 id 直接 400（比生成一份缺少所选内容的需求更糟——
     * 用户以为带上了，实际没有）。返回按会话顺序（seq 升序）排列的选中消息。
     */
    static List<RequirementMessage> selectMessagesForSeed(List<RequirementMessage> messages,
                                                                  List<Long> selectedMessageIds) {
        if (selectedMessageIds.isEmpty()) {
            throw new BizException("至少选择一条助理对话消息后再转任务");
        }
        Set<Long> existing = new HashSet<>();
        for (RequirementMessage message : messages) {
            existing.add(message.getId());
        }
        Set<Long> wanted = new LinkedHashSet<>();
        for (Long id : selectedMessageIds) {
            if (id == null || !existing.contains(id)) {
                throw new BizException("选中的消息不属于当前助理会话: messageId=" + id);
            }
            wanted.add(id);
        }
        List<RequirementMessage> picked = new ArrayList<>();
        for (RequirementMessage message : messages) {
            if (wanted.contains(message.getId())) {
                picked.add(message);
            }
        }
        return picked;
    }

    /** 显式勾选时的种子：所选每条都带上（不按「最近 N 条」截断），单条内容仍截断控长。 */
    private static String buildSeedFromSelected(List<RequirementMessage> messages) {
        StringBuilder sb = new StringBuilder("以下是我和助理此前的对话（我勾选的部分），请据此帮我创建一个任务需求：\n");
        for (RequirementMessage m : messages) {
            sb.append("- ").append(m.getRole()).append("：")
                    .append(truncate(m.getContent(), SEED_SNIPPET_MAX)).append('\n');
        }
        return sb.toString().trim();
    }

    private static String buildSeed(List<RequirementMessage> messages) {
        StringBuilder sb = new StringBuilder("以下是我和助理此前的对话，请据此帮我创建一个任务需求：\n");
        int start = Math.max(0, messages.size() - SEED_MESSAGE_LIMIT);
        for (int i = start; i < messages.size(); i++) {
            RequirementMessage m = messages.get(i);
            sb.append("- ").append(m.getRole()).append("：")
                    .append(truncate(m.getContent(), SEED_SNIPPET_MAX)).append('\n');
        }
        return sb.toString().trim();
    }

    /** 本会话最近对话（排除当前最后一条用户消息；最多 10 条，供 prompt 多轮上下文）。 */
    private static List<String> recentConversationLines(List<RequirementMessage> messages,
                                                        Integer compactedUntilSeq) {
        int cutoff = compactedUntilSeq == null ? 0 : compactedUntilSeq;
        List<RequirementMessage> live = messages.stream()
                .filter(m -> m.getSeq() != null && m.getSeq() > cutoff)
                .sorted(Comparator.comparing(RequirementMessage::getSeq))
                .toList();
        int end = Math.max(0, live.size() - 1);
        int start = Math.max(0, end - 10);
        List<String> lines = new ArrayList<>();
        for (int i = start; i < end; i++) {
            RequirementMessage m = live.get(i);
            lines.add(m.getRole() + "：" + (m.getContent() == null ? "" : m.getContent()));
        }
        return lines;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}