package com.helloai.core.planner.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.core.planner.assistant.service.ContextCompactor;
import com.helloai.core.shared.util.CurrentUser;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.domain.AgentTask;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.planner.clarify.ChatRoundDecisionParser;
import com.helloai.core.planner.clarify.ClarifyReplyParser;
import com.helloai.core.planner.clarify.ClarifyStallGuard;
import com.helloai.core.planner.clarify.ClarifyWebSearchOrchestrator;
import com.helloai.core.planner.clarify.ChatRoundRouter;
import com.helloai.core.planner.clarify.ConfirmCardProtocol;
import com.helloai.core.planner.clarify.SkillDirective;
import com.helloai.core.planner.entity.ChatSkillRun;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.entity.RequirementMessage;
import com.helloai.core.planner.picker.PlannerAgentPicker;
import com.helloai.core.planner.policy.ApproachCardPolicy;
import com.helloai.core.planner.policy.ApproachSelectionNormalizer;
import com.helloai.core.planner.policy.RequirementPackage;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.search.WebSearchOutcome;
import com.helloai.core.planner.skill.SkillExecutionWorker;
import com.helloai.core.planner.service.ChatAttachmentService;
import com.helloai.core.planner.service.ChatSkillRunService;
import com.helloai.core.planner.service.ClarifyCommandSearchService;
import com.helloai.core.planner.service.ClarifyFinalizeService;
import com.helloai.core.planner.service.ClarifyPromptRenderService;
import com.helloai.core.planner.service.ClarifyRoundOrchestratorService;
import com.helloai.core.planner.service.RequirementClarifyService;
import com.helloai.core.planner.service.RequirementClarifyService.ClarifyConversationDetail;
import com.helloai.core.planner.service.RequirementClarifyService.ClarifyReply;
import com.helloai.core.planner.service.RequirementClarifyService.ClarifySelection;
import com.helloai.core.planner.service.RoundProcess;
import com.helloai.core.planner.service.RequirementConversationService;
import com.helloai.core.planner.service.RequirementMessageService;
import com.helloai.core.planner.support.ConversationRoundLocker;
import com.helloai.core.task.port.TaskView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * {@link ClarifyRoundOrchestratorService} 实现：澄清会话的<b>轮次编排主链</b>
 * （RM9-c 从 {@link RequirementClarifyServiceImpl} 抽出的编排簇，风险最高的一簇）。
 *
 * <p>承接 {@code doRound} / {@code runRoundCore} <b>重载对整组迁移</b>、CHAT 联合决策、
 * 主回复落库半段（{@code persistClarifyOutcome} / {@code persistChatOutcome}，同步与流式共用），
 * 以及 {@code enterClarify}（模式切换进入澄清轮）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ClarifyRoundOrchestratorServiceImpl implements ClarifyRoundOrchestratorService {

    /** 用户消息轮数硬上限（Prompt 侧引导尽早出终稿，服务端只做兜底）。 */
    static final int MAX_ROUNDS = 20;

    /** CHAT 自由对话轮数硬上限（独立于 CLARIFY 的 MAX_ROUNDS；达上限引导转方案或新会话）。 */
    static final int MAX_CHAT_ROUNDS = 50;

    /** 会话标题长度上限（原门面 TITLE_LIMIT，随「只建会话」一并迁入）。 */
    private static final int TITLE_LIMIT = 50;

    /** 联合决策 AgentTask 的 scene 标识（测试 stub 与日志可观测区分决策轮/主回复轮）。 */
    private static final String DECISION_SCENE = "requirement_chat_decision";

    private final ClarifyCommandSearchService commandSearch;
    private final ClarifyPromptRenderService promptRenderService;
    private final ClarifyFinalizeService finalizeService;
    private final RequirementMessageService messageService;
    private final RequirementConversationService conversationService;
    private final PlannerAgentPicker plannerAgentPicker;
    private final PlatformAgentExecutionService platformAgentExecutionService;
    /** PA-12 v1.1：轮次开始时尝试自动压缩（失败不阻断本轮）。 */
    private final ContextCompactor contextCompactor;
    private final ClarifyReplyParser replyParser;
    private final ConfirmCardProtocol confirmCardProtocol;
    private final ChatRoundDecisionParser decisionParser;
    private final ClarifyWebSearchOrchestrator webSearchOrchestrator;

    /** 显式技能指令：「＋→技能」里选中的产出型技能包，解析 / 渲染 / 落 required_skills。 */
    private final SkillDirective skillDirective;

    /**
     * 对话内技能执行：选技能即当场跑 CLI 出文件，产物落成会话附件。
     *
     * <p><b>改为异步（SKX-13）</b>：本类不再直接执行技能，只负责「提交运行记录 +
     * 投递后台 + 返回句柄」；真正的执行在 {@link SkillExecutionWorker}。</p>
     */
    private final ChatSkillRunService chatSkillRunService;

    /** 技能执行 worker（SKX-13）：后台线程里跑技能、推进阶段、落产物消息。 */
    private final SkillExecutionWorker skillExecutionWorker;

    /** TD-8 澄清侧 stall 守卫（用户信息量判据，纯函数）。 */
    private final ClarifyStallGuard stallGuard;

    /** TD-8 收敛阈值：连续无信息用户回答 ≥ 本值即强制收敛出终稿（首期 2，可配置）。 */
    @Value("${helloai.planner.clarify.stall-converge-rounds:2}")
    private int stallConvergeRounds;

    /** {@link #stallConvergeRounds} 的读取封装（null 安全 + 非法值兜底 2）。 */
    int stallConvergeRounds() {
        return stallConvergeRounds > 0 ? stallConvergeRounds : 2;
    }

    /** 会话附件认领（新建会话时把 clientToken 下的临时附件挂到会话上）。 */
    private final ChatAttachmentService chatAttachmentService;

    /** 每会话轮次互斥锁（RC-1）：同步轮 + 内部 round 出口的前置段持锁，与流式共用同一把锁。 */
    private final ConversationRoundLocker roundLocker;

    // ══════════════════════════════════════════════════════════════
    //  对外轮次入口
    // ══════════════════════════════════════════════════════════════

    /**
     * 只新建会话（不跑 LLM）：同步 create 与流式 streamCreate 共用（抽取）。
     *
     * <p>口径与原门面 {@code create} 的建会话段逐字一致，仅把「跑一轮」留给调用方。</p>
     */
    @Override
    public RequirementConversation createConversation(String firstMessage, Long plannerAgentId,
                                                     Boolean webSearchEnabled) {
        return createConversation(firstMessage, plannerAgentId, webSearchEnabled, null, null);
    }

    @Override
    public RequirementConversation createConversation(String firstMessage, Long plannerAgentId,
                                                     Boolean webSearchEnabled, String clientToken,
                                                     Long workspaceId) {
        if (firstMessage == null || firstMessage.isBlank()) {
            throw new BizException("首条消息不能为空");
        }
        if (plannerAgentId != null) {
            plannerAgentPicker.validateSelectable(plannerAgentId);
        }
        String trimmed = firstMessage.trim();
        // /task 直达命令的会话标题取附加文本（命令前缀不落标题）
        String title = trimmed;
        if (commandSearch.isTaskCommand(trimmed)) {
            title = commandSearch.taskCommandExtra(trimmed);
            if (title.isEmpty()) {
                title = "/task";
            }
        }
        RequirementConversation conversation = new RequirementConversation();
        conversation.setTitle(title.length() <= TITLE_LIMIT ? title : title.substring(0, TITLE_LIMIT));
        conversation.setStatus(RequirementClarifyService.STATUS_ACTIVE);
        conversation.setRoundCount(0);
        conversation.setPlannerAgentId(plannerAgentId);
        // NULL 落库为 NULL（兼容老数据默认开启语义由读取侧判定），false/true 严格落库
        conversation.setWebSearchEnabled(webSearchEnabled);
        // 新会话始终 CHAT 自由对话（auto 意图路由 + /planner 命令触发转方案）
        conversation.setMode(RequirementClarifyService.MODE_CHAT);
        // PA-11：本入口创建的是需求澄清会话；助理对话入口后续按 kind 分流
        conversation.setKind(RequirementClarifyService.KIND_REQUIREMENT);
        // PA-1：同步创建线程写真实登录用户；流式异步线程（chatStreamExecutor）取不到时为 NULL，
        // 查询按「owner == 当前用户 OR owner IS NULL」宽松并入，老数据不受影响。
        conversation.setOwnerId(CurrentUser.userId());
        // GT-14-F2：新会话绑定项目工作区（null = 不绑定，不调校验；非空单源校验后才写）
        if (workspaceId != null) {
            conversationService.validateWorkspaceBindable(workspaceId);
            conversation.setWorkspaceId(workspaceId);
        }
        conversationService.save(conversation);
        // 认领新会话首句前上传的临时附件（clientToken → conversationId）。
        // 必须在 save 之后：claim 的 WHERE 条件是 conversation_id IS NULL，需要有会话 id 才写得进去。
        if (clientToken != null && !clientToken.isBlank()) {
            chatAttachmentService.claimByClientToken(clientToken, conversation.getId());
        }
        log.info("澄清会话创建（仅建会话，轮次由调用方执行）: id={}, title={}, plannerAgentId={}, "
                        + "webSearchEnabled={}, mode={}, kind={}, workspaceId={}",
                conversation.getId(), conversation.getTitle(), plannerAgentId, webSearchEnabled,
                RequirementClarifyService.MODE_CHAT, conversation.getKind(), workspaceId);
        return conversation;
    }

    @Override
    public ClarifyConversationDetail sendMessage(Long conversationId, String message) {
        return sendMessage(conversationId, message, null);

    }

    @Override
    public ClarifyConversationDetail sendMessage(Long conversationId, String message,
                                                 List<ClarifySelection> selections) {
        return sendMessage(conversationId, message, selections, null);
    }

    @Override
    public ClarifyConversationDetail sendMessage(Long conversationId, String message,
                                                 List<ClarifySelection> selections, List<Long> selectedIds) {
        if (message == null || message.isBlank()) {
            throw new BizException("消息不能为空");
        }
        RequirementConversation conversation = commandSearch.requireActive(conversationId);
        String trimmed = message.trim();
        int rounds = conversation.getRoundCount() != null ? conversation.getRoundCount() : 0;
        // 确认卡待确认状态处理（LLM auto 意图路由触发）：
        //   确认卡点「确认」（selections 快照）→ 切 CLARIFY 并清标记
        //   其他消息 → 清标记继续自由对话
        boolean pendingConfirm = commandSearch.isChatMode(conversation)
                && Boolean.TRUE.equals(conversation.getPendingClarifyConfirm());
        boolean confirmAccepted = pendingConfirm && confirmCardProtocol.isAcceptSelected(selections);
        // 逃生通道（不被轮数上限挡住）：斜杠命令（/planner|/plan 转澄清、/task 直达拆解）、确认卡点「确认」
        // —— 上限提示语本身引导用户输 /planner 转方案，命令/确认必须放行
        boolean anyCommand = commandSearch.isPlannerCommand(trimmed) || commandSearch.isTaskCommand(trimmed);
        if (!confirmAccepted && !anyCommand) {
            // 轮数上限按模式分派：CHAT 用独立上限；CLARIFY（含 NULL 老数据）沿用既有 20 轮上限
            if (commandSearch.isChatMode(conversation) && rounds >= MAX_CHAT_ROUNDS) {
                throw new BizException("自由对话轮数已达上限 " + MAX_CHAT_ROUNDS
                        + "，可输入 /planner 转为方案模式，或新建会话");
            } else if (commandSearch.isClarifyMode(conversation) && rounds >= MAX_ROUNDS) {
                throw new BizException("澄清轮数已达上限 " + MAX_ROUNDS
                        + "，请放弃本会话并在任务管理中手动创建任务");
            }
        }
        // 确认卡状态处理（抽为共享方法 resolvePendingClarifyConfirm，与流式同一口径）：
        // 确认 ⇒ 切 CLARIFY + 清标记；其他消息 ⇒ 清标记继续自由对话
        resolvePendingClarifyConfirm(conversation, selections);
        return doRound(conversation, trimmed, replyParser.buildSelectionPayload(selections), selectedIds);
    }

    /**
     * 确认卡前置处理（同步与流式共用）：确认 ⇒ 切 CLARIFY + 清标记；其他 ⇒ 清标记继续对话。
     *
     * <p>从 {@code runLlmRound} 抽出：流式路径此前直接拒绝待确认卡场景
     * （抛「请使用普通发送回答确认卡」），而结构化卡提交改走流式后该守卫会误拦确认操作。
     * 抽成单一方法后两条路径共用同一口径，不再各写一套。</p>
     *
     * <p><b>拒绝记忆（V127）</b>：取消分支额外置 {@code clarifyDeclined=true}——
     * 用户明确拒绝转入方案澄清后，后续轮次即使 LLM 再次判 clarify 也不再弹确认卡
     * （防「取消 → 下一条又被判 clarify → 再弹卡」死循环）。确认分支同时重置该记忆。</p>
     */
    @Override
    public boolean resolvePendingClarifyConfirm(RequirementConversation conversation,
                                                List<RequirementClarifyService.ClarifySelection> selections) {
        boolean pendingConfirm = commandSearch.isChatMode(conversation)
                && Boolean.TRUE.equals(conversation.getPendingClarifyConfirm());
        if (!pendingConfirm) {
            return false;
        }
        boolean confirmAccepted = confirmCardProtocol.isAcceptSelected(selections);
        if (confirmAccepted) {
            conversation.setMode(RequirementClarifyService.MODE_CLARIFY);
            conversation.setClarifyDeclined(false);
            log.info("用户确认转方案（确认卡）: conversationId={}", conversation.getId());
        } else {
            // 用户取消（或回复非确认内容）：记拒绝记忆，后续轮次不再重复弹确认卡
            conversation.setClarifyDeclined(true);
            log.info("用户取消转方案，继续自由对话（记拒绝记忆）: conversationId={}", conversation.getId());
        }
        conversation.setPendingClarifyConfirm(false);
        // 定点写而非整行回写：本方法在锁外执行（确认卡前置），入参实体可能是早于并发轮的旧快照，
        // 整行 updateById 会把并发轮刚写入的 round_count 覆盖掉。
        conversationService.lambdaUpdate()
                .eq(RequirementConversation::getId, conversation.getId())
                .set(RequirementConversation::getMode, conversation.getMode())
                // smallint 列：LambdaUpdateWrapper.set 不走字段 TypeHandler，
                // Boolean 会以 boolean 发出被 PG 拒绝（smallint vs boolean），故显式传 0/1。
                .set(RequirementConversation::getClarifyDeclined,
                        toSmallInt(conversation.getClarifyDeclined()))
                .set(RequirementConversation::getPendingClarifyConfirm, 0)
                .update();
        return confirmAccepted;
    }

    @Override
    public ClarifyConversationDetail retryRound(Long conversationId) {
        RequirementConversation conversation = commandSearch.requireActive(conversationId);
        List<RequirementMessage> messages = messageService.listByConversation(conversationId);
        if (messages.isEmpty()
                || !ClarifyCommandSearchServiceImpl.ROLE_USER.equals(messages.get(messages.size() - 1).getRole())) {
            throw new BizException("最后一条消息已有助手回复，无需重试: conversationId=" + conversationId);
        }
        log.info("澄清会话重试一轮 LLM: conversationId={}", conversationId);
        RequirementMessage lastUser = messages.get(messages.size() - 1);
        // 重试不重放勾选：勾选是「那一次发送」的瞬时信号，未随之持久化；
        // 传 null（未指定）让作用域回落到模型判定/全量，而不是凭空造一个「全排除」。
        return runRoundCore(conversation,
                lastUser.getContent() == null ? "" : lastUser.getContent(),
                lastUser.getPayload(), null);
    }

    /**
     * 编辑已发送的用户消息并重跑（对齐 ChatGPT/DeepSeek/Kimi「编辑 → 回溯 → 重答」）：
     *
     * <p>三步走：① 校验会话 ACTIVE、目标消息存在且为 user、且是<b>最后一条</b> user 消息
     * （更早消息是「中间编辑」，涉及分支语义，本项目线性会话结构暂不支持，拒绝防误删）；
     * ② 删除该消息之后的所有消息（旧回复 + 后续追问，避免旧上下文污染重跑）——
     * 走 MyBatis-Plus {@code removeByIds} 逻辑删除（BaseEntity.deleted 带 @TableLogic），
     * 查询侧全局过滤 deleted=0，重跑上下文天然不含旧回复；
     * ③ 更新该消息 content → 走 {@link #retryRound} 同语义重跑（不新增消息、不加轮数）。</p>
     *
     * <p>删除语义说明：用逻辑删除而非物理删除，与本项目所有删除路径口径一致
     * （会话/消息删除均软删），避免破坏「可恢复/审计」的既有约定。</p>
     */
    @Override
    public ClarifyConversationDetail editMessage(Long conversationId, Long messageId, String newContent) {
        String trimmed = newContent == null ? "" : newContent.trim();
        if (trimmed.isEmpty()) {
            throw new BizException("编辑后的消息不能为空");
        }
        RequirementConversation conversation = commandSearch.requireActive(conversationId);
        List<RequirementMessage> messages = messageService.listByConversation(conversationId);
        // 定位目标消息（按 id；找不到时尝试按 seq 兜底，防御前端传错 id）
        RequirementMessage target = messages.stream()
                .filter(m -> m.getId().equals(messageId))
                .findFirst().orElse(null);
        if (target == null) {
            throw new BizException("目标消息不存在: messageId=" + messageId);
        }
        if (!ClarifyCommandSearchServiceImpl.ROLE_USER.equals(target.getRole())) {
            throw new BizException("只能编辑自己发送的消息");
        }
        // 仅支持编辑「最后一条 user 消息」：其后若还有 user 消息（中间编辑），拒绝
        // （编辑中间消息会删掉后续用户追问，语义不可控；分支能力留待未来树形会话）
        int targetIndex = messages.indexOf(target);
        boolean lastUserMessage = true;
        for (int i = targetIndex + 1; i < messages.size(); i++) {
            if (ClarifyCommandSearchServiceImpl.ROLE_USER.equals(messages.get(i).getRole())) {
                lastUserMessage = false;
                break;
            }
        }
        if (!lastUserMessage) {
            throw new BizException("只能编辑最后一条自己发送的消息，编辑更早的消息会丢失后续对话");
        }
        // 物理删除目标之后的所有消息（旧回复 + 后续追问）
        List<Long> truncateIds = messages.stream()
                .skip(targetIndex + 1)
                .map(RequirementMessage::getId)
                .toList();
        if (!truncateIds.isEmpty()) {
            messageService.removeByIds(truncateIds);
        }
        // 更新编辑后的内容（payload 保留——纯文本 user 消息无 payload，选择快照等结构化数据不动）
        // 编辑后的内容同样要解析技能前缀：runRoundCore 没有技能分支，
        // 不解析就意味着「编辑重发」必然退化成普通对话 —— 技能名只存在于 payload 里，
        // 而 runRoundCore 从不读它。前端提交时会把技能拼回 `[skill:name] ` 前缀。
        SkillDirective.Parsed edited = skillDirective.parse(trimmed);
        if (edited.hasSkill() && edited.text().isEmpty()) {
            throw new BizException("请说明要生成什么内容（例如「画一张分布式支付的生命周期图」）");
        }
        // 正文与 payload 必须同步：留前缀会把内部语法暴露在气泡里；用户去掉技能则必须清 payload，
        // 否则 chip 显示「用了技能」而本轮实际走普通对话，界面与行为互相矛盾。
        target.setContent(edited.hasSkill() ? edited.text() : trimmed);
        target.setPayload(edited.hasSkill()
                ? skillDirective.mergePayload(target.getPayload(), edited.skillName())
                : skillDirective.withoutSkill(target.getPayload()));
        messageService.updateById(target);
        log.info("澄清会话编辑消息并重跑: conversationId={}, messageId={}, truncated={}, newLen={}, skill={}",
                conversationId, messageId, truncateIds.size(), trimmed.length(), edited.skillName());
        // 重跑该消息（与 retryRound 同语义：不新增消息、不加轮数）；
        // 带技能时走技能执行段 —— 只补 assistant 结果，不再新增 user 消息。
        if (edited.hasSkill()) {
            return executeSkillRound(conversation, edited.skillName(), edited.text(), "EDIT");
        }
        // 编辑重发同样不重放勾选（同 retryRound 的理由：勾选是瞬时信号，未持久化）
        return runRoundCore(conversation, target.getContent(), target.getPayload(), null);
    }

    @Override
    public ClarifyConversationDetail doRound(RequirementConversation conversation, String userMessage) {
        return doRound(conversation, userMessage, null, null);
    }

    @Override
    public ClarifyConversationDetail doRound(RequirementConversation conversation, String userMessage,
                                             String userPayload) {
        return doRound(conversation, userMessage, userPayload, null);
    }

    @Override
    public ClarifyConversationDetail doRound(RequirementConversation conversation, String userMessage,
                                             String userPayload, List<Long> selectedIds) {
        Long conversationId = conversation.getId();
        // 显式技能：用户在「＋→技能」里选了产出型技能包（[skill:name] 前缀）。
        // 语义是「这一轮就出文件」——当场注入技能包、跑 CLI、把产物落成会话附件，
        // **不建任务、不进拆解**（建任务派子任务是 /task 的语义，对「画一张图」全是噪声）。
        ChatRoundRouter.Decision route = ChatRoundRouter.route(
                commandSearch, skillDirective, conversation, userMessage, userPayload);
        if (route.kind() == ChatRoundRouter.Kind.SKILL) {
            return runSkillRound(conversation, userMessage);
        }
        if (route.kind() == ChatRoundRouter.Kind.TASK_DIRECT) {
            return runTaskDirectRound(conversation, userMessage, selectedIds);
        }
        // 斜杠 /planner 在落消息前切换（附加文本由 enterClarify 落库）；自然语言显式词走 runRoundCore
        if (route.kind() == ChatRoundRouter.Kind.EXPLICIT_CLARIFY && route.slashCommand()) {
            log.info("CHAT 会话斜杠命令触发转方案: conversationId={}, extraLen={}",
                    conversationId, route.extra().length());
            return enterClarify(conversationId, route.extra().isEmpty() ? null : route.extra());
        }
        // RC-1 每会话互斥：同步前置段（落 user 消息 + 自增轮数）持锁串行化，解锁后再进 runRoundCore。
        // 竞态全在前置段「读 roundCount → addMessage → setRoundCount(+1) → updateById」，
        // 抢占失败即抛 BizException；unlock 由 runLocked finally 保障（§4.1：不进 LLM 流段）。
        doRoundPrelude(conversationId, conversation, userMessage, userPayload, 0);
        return runRoundCore(conversation, userMessage, userPayload, selectedIds);
    }

    /** 锁内取最新轮数；行被并发删除时退回调用方快照（不阻断本轮落库）。 */
    private int latestRoundCount(Long conversationId, RequirementConversation fallback) {
        RequirementConversation latest = conversationService.getById(conversationId);
        Integer rounds = latest != null ? latest.getRoundCount() : fallback.getRoundCount();
        return rounds != null ? rounds : 0;
    }

    @Override
    public ClarifyConversationDetail enterClarify(Long conversationId, String extraMessage) {
        // RC-1 每会话互斥：转澄清轮前置段（追加 user 消息 + 切 mode + 清标记）持锁串行化。
        // 锁内只做同步写（分配 seq / 切 mode），runLlmRound 是同步 LLM（数百秒），
        // 必须在锁释放后执行（§4.1：临界区只覆盖前置段，长 LLM 持锁放大故障面）。
        roundLocker.runLocked(conversationId, () -> {
            if (extraMessage != null && !extraMessage.isBlank()) {
                messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_USER,
                        extraMessage.trim(), null);
                log.info("澄清会话斜杠命令附加文本落库: conversationId={}", conversationId);
            }
            RequirementConversation conversation = commandSearch.requireActive(conversationId);
            String from = conversation.getMode();
            conversation.setMode(RequirementClarifyService.MODE_CLARIFY);
            // 手动切换时一并清除意图词待确认标记与拒绝记忆（用户显式转方案，重置冷却期）
            conversation.setPendingClarifyConfirm(false);
            conversation.setClarifyDeclined(false);
            conversationService.updateById(conversation);
            log.info("澄清会话切换模式: conversationId={}, from={}, to={}",
                    conversationId, from, RequirementClarifyService.MODE_CLARIFY);
            return null;
        });
        // 锁已释放；切换轮不做联网搜索（后续再评估）；澄清模板基于全量历史直接产草案/追问。
        // selectedIds 传 null：切换轮由斜杠命令触发，本轮没有前端勾选信号（勾选属于「发消息」动作），
        // 走未指定回落才是正确语义——传空集会误判成「用户排除了全部附件」。
        RequirementConversation conversation = commandSearch.requireActive(conversationId);
        return runLlmRound(conversation, null, true, null, null);
    }

    // ══════════════════════════════════════════════════════════════
    //  内部轮次实现
    // ══════════════════════════════════════════════════════════════

    /**
     * 轮次核心：前置决策 → 分发（CHAT 联合决策 / CLARIFY 规则搜索）。
     * doRound（新用户消息，已落库加轮数）与 retryRound（重试，不落库不加轮数）共用；
     * retry 继续跑决策与搜索，与 sendMessage 完全同语义。
     */
    private ClarifyConversationDetail runRoundCore(RequirementConversation conversation,
                                                   String userMessage, String userPayload,
                                                   List<Long> selectedIds) {
        // PA-12 v1.1：超阈值时先压缩（失败不阻断本轮；压缩只改喂模型的上下文，原文不动）
        try {
            contextCompactor.compact(conversation.getId(), false);
        } catch (Exception e) {
            log.warn("自动上下文压缩失败（不阻断澄清轮）: conversationId={}, err={}",
                    conversation.getId(), e.getMessage());
        }
        ChatRoundRouter.Decision route = ChatRoundRouter.route(
                commandSearch, skillDirective, conversation, userMessage, userPayload);
        if (route.kind() == ChatRoundRouter.Kind.CLARIFY_MODE) {
            return runClarifySearchRound(conversation, userMessage, userPayload, selectedIds);
        }
        if (route.kind() == ChatRoundRouter.Kind.EXPLICIT_CLARIFY) {
            log.info("用户显式要求整理方案，切 CLARIFY: conversationId={}", conversation.getId());
            return enterClarify(conversation.getId(), null);
        }
        RoundDecision roundDecision = makeRoundDecision(conversation, userMessage);
        if (roundDecision.decision().isClarify()) {
            // 仅作提示信号：不弹确认卡、不切模式；由 requirement-chat.md 在回复末尾给轻提示。
            log.info("CHAT 判 clarify，仅提示不切模式: conversationId={}", conversation.getId());
        }
        WebSearchOutcome webSearchOutcome = commandSearch.resolveChatSearchOutcome(conversation, userMessage, userPayload,
                roundDecision.decision(), roundDecision.degraded());
        return runLlmRound(conversation, webSearchOutcome,
                roundDecision.decision().shouldInjectAttachment(),
                roundDecision.decision().attachmentTargets(), selectedIds);
    }

    /** CLARIFY 模式轮次（V45 语义）：绕过决策，开关开启则按规则搜索后主回复。 */
    private ClarifyConversationDetail runClarifySearchRound(RequirementConversation conversation,
                                                            String userMessage, String userPayload,
                                                            List<Long> selectedIds) {
        WebSearchOutcome webSearchOutcome = null;
        if (commandSearch.isWebSearchEnabled(conversation)) {
            webSearchOutcome = webSearchOrchestrator.doWebSearch(
                    commandSearch.resolveSearchSource(conversation.getId(), userMessage, userPayload));
        }
        // `G-044`：clarify 分支也必须带 selectedIds——这正是「转入方案模式后勾选失效」的修复点
        return runLlmRound(conversation, webSearchOutcome, true, null, selectedIds);
    }

    /**
     * 显式技能轮：选中的产出型技能<b>当场执行</b>，产物落成会话附件。
     *
     * <p><b>与 {@code runTaskDirectRound} 的分工</b>：那边是「把需求变成待拆解的任务」，
     * 这边是「这一轮就把文件给你」。用户选 archify 说「画一张支付生命周期图」，
     * 期望的是立刻看到图，而不是一个待拆解任务——后者还要经过 PLANNER 拆解、选人、执行、评审。</p>
     *
     * <p><b>失败落到对话里而不是抛给 HTTP</b>：生成失败（模型抽不出输入 / CLI 校验不过）是
     * 业务上完全可能发生的一种<b>结果</b>，用户在对话里能看到原因才谈得上改需求重试；
     * 抛出去只会变成一个红色 toast，前一句需求还留在历史里没解释。</p>
     */
    private ClarifyConversationDetail runSkillRound(RequirementConversation conversation, String userMessage) {
        Long conversationId = conversation.getId();
        SkillDirective.Parsed parsed = skillDirective.parse(userMessage);
        String skillName = parsed.skillName();
        String need = parsed.text();
        if (need.isEmpty()) {
            throw new BizException("请说明要生成什么内容（例如「画一张分布式支付的生命周期图」）");
        }
        // RC-1 每会话互斥：技能轮前置段（落 user 消息 + 自增轮数）持锁串行化；
        // executeSkillRound 是异步投递（SKX-13 后台 worker），锁不跨异步执行。
        roundLocker.runLocked(conversationId, () -> {
            // 用户消息：文本剥掉前缀，技能名进 payload（气泡只展示原文，历史仍可回溯选了哪个技能）
            messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_USER, need,
                    skillDirective.mergePayload(null, skillName));
            // 锁内重读轮数（§7.2）：锁外快照 +1 会覆盖并发轮的自增
            conversation.setRoundCount(latestRoundCount(conversationId, conversation) + 1);
            conversationService.updateById(conversation);
            return null;
        });
        log.info("对话内技能执行开始: conversationId={}, skill={}, needLen={}",
                conversationId, skillName, need.length());
        return executeSkillRound(conversation, skillName, need, "CHAT");
    }

    /**
     * 执行技能轮（用户消息<b>已落库之后</b>的部分：提交执行 + 落 assistant 结果）。
     *
     * <p><b>为什么从 {@link #runSkillRound} 抽出</b>：编辑重发也要走技能，
     * 但编辑场景的 user 消息已被原地更新，不能再 addMessage 一条。抽成独立方法后，
     * 「新增消息 + 执行」与「更新消息 + 执行」共用同一段执行逻辑，避免两份实现漂移。</p>
     *
     * <p><b>改为异步（SKX-13）</b>：技能执行实测一次 377s（LLM 两轮 + 注入 +
     * 三段门禁 + 回读 + 落库），全程挂在 HTTP 线程上 ⇒ 前端一超时就刷一屏 {@code Broken pipe}，
     * 且长任务把线程池占满。现在本方法只做「落库一条运行记录 + 投递后台 + 立即返回句柄」，
     * 真正的执行与产物落库都在 {@code SkillExecutionWorker} 里，
     * 前端凭 {@code skillRunId} 轮询进度。</p>
     *
     * @param skillName     技能包名（非空）
     * @param need          已剥离前缀的用户正文
     * @param triggerSource 触发方式（{@code CHAT} / {@code EDIT}）
     */
    private ClarifyConversationDetail executeSkillRound(RequirementConversation conversation,
                                                        String skillName, String need,
                                                        String triggerSource) {
        Long conversationId = conversation.getId();
        ChatSkillRun run;
        try {
            // userId 传 null：与同步路径同口径（产物附件的归属本就按会话落，不按人落）。
            //   会话本身没有 owner 概念（只有权限码），硬造一个「发起人」反而要另立归属校验。
            run = chatSkillRunService.submit(conversationId, null, skillName, triggerSource);
        } catch (BizException e) {
            // 提交被拒（多为同会话互斥）：失败落在对话里，与执行失败同口径 ——
            // 用户在对话里能看到原因，而历史里那句需求还有解释。
            // 用「未能执行」而不是「生成失败」：这里根本没开始生成（互斥拒绝 / 缺会话上下文），
            // 说「生成失败」会让用户以为技能跑挂了、去看一个不存在的错误。
            log.warn("对话内技能执行提交失败: conversationId={}, skill={}, reason={}",
                    conversationId, skillName, e.getMessage());
            messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT,
                    "未能执行：" + e.getMessage());
            return new ClarifyConversationDetail(conversation,
                    messageService.listByConversation(conversationId));
        }
        // 投递后台执行：立即返回，不等（这正是 SKX-13 要修的那 377s）
        skillExecutionWorker.executeAsync(run.getId());
        ClarifyConversationDetail detail = new ClarifyConversationDetail(conversation,
                messageService.listByConversation(conversationId));
        detail.setSkillRunId(run.getId());
        detail.setSkillRunStatus(run.getStatus());
        detail.setSkillRunPhase(run.getPhase());
        return detail;
    }

    /**
     * /task 直达拆解轮：需求描述即终稿输入，跳过多轮澄清直接产出终稿并建任务（信息严重不足自动降级追问）。
     */
    private ClarifyConversationDetail runTaskDirectRound(RequirementConversation conversation,
                                                         String userMessage,
                                                         List<Long> selectedIds) {
        Long conversationId = conversation.getId();
        // RC-1 每会话互斥：/task 直达拆解轮前置段（切 mode + 落 user 消息 + 自增轮数）持锁串行化；
        // runFinalizeLlmRound 是同步 LLM，锁必须在其中前释放（§4.1：临界区只覆盖前置段）。
        roundLocker.runLocked(conversationId, () -> {
            // 先同步锁内最新轮数：随后的「切 mode」是整行回写，用锁外快照会覆盖并发轮的自增
            int rounds = latestRoundCount(conversationId, conversation);
            conversation.setRoundCount(rounds);
            if (!RequirementClarifyService.MODE_CLARIFY.equals(conversation.getMode())) {
                conversation.setMode(RequirementClarifyService.MODE_CLARIFY);
                conversation.setPendingClarifyConfirm(false);
                conversationService.updateById(conversation);
            }
            // 显式技能不再走本方法（改为 runSkillRound 当场执行）；
            // 这里保留解析只为「历史消息里带过 [skill:x]」的兼容：旧数据 /task 消息 parse 出 null，行为不变。
            SkillDirective.Parsed parsed = skillDirective.parse(userMessage);
            String extraText = parsed.hasSkill() ? parsed.text() : commandSearch.taskCommandExtra(userMessage);
            if (!extraText.isEmpty()) {
                messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_USER, extraText,
                        parsed.hasSkill() ? skillDirective.mergePayload(null, parsed.skillName()) : null);
                conversation.setRoundCount(rounds + 1);
                conversationService.updateById(conversation);
                log.info("/task 直达拆解轮: conversationId={}, extraLen={}, skill={}",
                        conversationId, extraText.length(), parsed.skillName());
                return extraText;
            }
            return "";
        });
        // 锁已释放（§4.1）。webSearch 与 runFinalizeLlmRound 回到主链路；extraText 只在锁内逗留，
        // 这里重新解析以保持「无附加文本」分支可读（锁外仅读不做写）。
        SkillDirective.Parsed outerParsed = skillDirective.parse(userMessage);
        String outerExtra = outerParsed.hasSkill() ? outerParsed.text() : commandSearch.taskCommandExtra(userMessage);
        WebSearchOutcome webSearchOutcome = null;
        if (commandSearch.isWebSearchEnabled(conversation)) {
            webSearchOutcome = webSearchOrchestrator.doWebSearch(
                    commandSearch.resolveSearchSource(conversationId, outerExtra, null));
        }
        return runFinalizeLlmRound(conversation, webSearchOutcome, selectedIds);
    }

    /** 终稿直出 LLM 轮（/task 专用）：final 自动建任务、question 降级为普通追问。 */
    private ClarifyConversationDetail runFinalizeLlmRound(RequirementConversation conversation,
                                                          WebSearchOutcome webSearchOutcome,
                                                          List<Long> selectedIds) {
        Long conversationId = conversation.getId();
        String webSearchContext = webSearchOutcome != null ? webSearchOutcome.toContextText() : "";
        AgentProfileSnapshot planner = plannerAgentPicker.pick(conversation.getPlannerAgentId());
        // 显式技能：把技能正文（frontmatter 之外的执行规范）追加到 prompt 末尾。
        // 追加而非另开参数：模板是完整指令集，末尾段的「本轮显式技能」语义上就是本轮附加约束。
        String skillInstruction = skillDirective.renderInstruction(latestUserSkill(conversationId));
        // `VU-8`：Prompt 与图片引用一次产出（作用域同源；分两次算会让清单与送图不一致）
        ClarifyPromptRenderService.RenderedPrompt rendered =
                promptRenderService.renderFinalizePromptWithMedia(conversationId, webSearchContext, selectedIds);
        String prompt = rendered.prompt() + skillInstruction;
        AgentTask agentTask = AgentTask.builder()
                .systemPrompt("")
                .userPrompt(prompt)
                .context(Map.of("conversationId", conversationId, "scene", "requirement_finalize"))
                .requiredCapabilities(Map.of())
                .mediaRefs(rendered.mediaRefs())
                .build();
        AgentResult result = platformAgentExecutionService.executeSync(planner.id(), agentTask);
        if (!result.isSuccess()) {
            throw new BizException("终稿产出 LLM 调用失败: " + result.getErrorMessage());
        }
        ClarifyReply reply = replyParser.parseReply(result.getOutput());
        // P1-3：description 四小节不全 → 同轮纠偏重试一次（fail-open，不阻断建任务）
        reply = promptRenderService.applyDescriptionSectionGuard(conversation, planner, prompt,
                "requirement_finalize", reply, rendered.mediaRefs());
        if ("final".equals(reply.getType())) {
            String note = reply.getMessage() != null && !reply.getMessage().isBlank()
                    ? reply.getMessage() : "已生成终稿";
            if (webSearchOutcome != null) {
                messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT, note,
                        replyParser.buildWebSearchOnlyPayload(webSearchOutcome));
            } else {
                messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT, note);
            }
            conversation.setFinalTitle(reply.getTitle());
            conversation.setFinalDescription(reply.getDescription());
            Map<String, Object> finalPackage = replyParser.resolvePackage(reply);
            conversation.setFinalPackage(finalPackage);
            // 终稿字段定点写入：不全字段覆盖，避免盖掉并发写入的 status / task_id
            finalizeService.updateFinalDraftFields(conversationId, reply.getTitle(), reply.getDescription(), finalPackage);
            // 复用手动终稿确认：幂等校验 + CAS 推进 + 建任务（事件区分直达路径），
            // 与用户在澄清轮在跑时并发点「创建任务并自动拆解」的竞态由同一套守卫兼顾
            TaskView task = finalizeService.finalizeAfterDraft(conversation, "task_created_from_clarify_direct");
            log.info("/task 直达拆解产出终稿并建任务: conversationId={}, taskId={}",
                    conversationId, task.id());
        } else {
            // 信息严重不足：LLM 输出追问，降级为普通澄清轮（不建任务，会话保持 ACTIVE）
            messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT,
                    replyParser.composeAssistantContent(reply),
                    replyParser.buildQuestionPayload(reply, webSearchOutcome));
            log.info("/task 终稿直出降级为追问: conversationId={}", conversationId);
        }
        return new ClarifyConversationDetail(conversation,
                messageService.listByConversation(conversationId));
    }

    /**
     * 最近一次用户显式选中的技能（沿消息历史反向找）。
     *
     * <p>只认 user 消息：技能是「用户本轮选了什么」，助手消息上的 payload 是过程数据
     * （检索步骤 / 思考），混读会把历史检索信息误当成技能。</p>
     *
     * @param conversationId 会话 ID
     * @return 技能包名；从未选择过返回 {@code null}
     */
    private String latestUserSkill(Long conversationId) {
        List<RequirementMessage> messages = messageService.listByConversation(conversationId);
        for (int i = messages.size() - 1; i >= 0; i--) {
            RequirementMessage message = messages.get(i);
            if (!ClarifyCommandSearchServiceImpl.ROLE_USER.equals(message.getRole())) {
                continue;
            }
            String skill = skillDirective.skillOfPayload(message.getPayload());
            if (skill != null) {
                return skill;
            }
        }
        return null;
    }

    @Override
    public RoundDecision makeRoundDecision(RequirementConversation conversation, String userMessage) {
        Long conversationId = conversation.getId();
        AgentProfileSnapshot planner = plannerAgentPicker.pick(conversation.getPlannerAgentId());
        // `VU-8`：决策轮<b>不</b>送图——这一轮的产物是「要不要搜/是什么意图」的元数据，
        // 图对它没有信息增益，却要付一次字节读取 + 一块 prompt 预算。
        // 送图发生在主回复轮（此时作用域已由决策结论定下：attachmentIntent / attachmentTargets）。
        AgentTask agentTask = AgentTask.builder()
                .systemPrompt("")
                .userPrompt(promptRenderService.renderDecisionPrompt(conversation, userMessage))
                .context(Map.of("conversationId", conversationId, "scene", DECISION_SCENE))
                .requiredCapabilities(Map.of())
                .build();
        try {
            AgentResult result = platformAgentExecutionService.executeSync(planner.id(), agentTask);
            if (!result.isSuccess()) {
                log.warn("联合决策 LLM 调用失败，降级 chat 决策: conversationId={}, err={}",
                        conversationId, result.getErrorMessage());
                return RoundDecision.degradedDefaults();
            }
            ChatRoundDecisionParser.ChatRoundDecision decision = decisionParser.parse(result.getOutput());
            // ATT-5 可观测位：附件意图的取值直接决定「注不注入正文、搜不搜」，必须能从日志判读。
            // 不打印它的话，attachment_intent=none 在界面上没有任何可观察差异（只是正文区变成占位）。
            log.info("联合决策: conversationId={}, intent={}, intentReason={}, needSearch={}, attachmentIntent={}",
                    conversationId, decision.intent(), decision.intentReason(),
                    decision.webSearch() == null ? null : decision.webSearch().needSearch(),
                    decision.attachmentIntent() == null ? null : decision.attachmentIntent().wireValue());
            return new RoundDecision(decision, false);
        } catch (Exception e) {
            log.warn("联合决策解析失败，降级 chat 决策: conversationId={}, err={}",
                    conversationId, e.getMessage());
            return RoundDecision.degradedDefaults();
        }
    }



    @Override
    public void doRoundPrelude(Long conversationId, RequirementConversation snapshot,
                               String message, String payload, int maxRounds) {
        roundLocker.runLocked(conversationId, () -> {
            RequirementConversation latest = conversationService.getById(conversationId);
            Integer latestRounds = latest != null ? latest.getRoundCount() : snapshot.getRoundCount();
            int rounds = latestRounds != null ? latestRounds : 0;
            if (maxRounds > 0 && rounds >= maxRounds) {
                throw new BizException("对话轮数已达上限 " + maxRounds
                        + "，可输入 /planner 转为方案模式，或新建会话");
            }
            messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_USER, message, payload);
            RequirementConversation row = latest != null ? latest : snapshot;
            row.setRoundCount(rounds + 1);
            conversationService.updateById(row);
            // 同步调用方快照的模式字段：整行回写旧快照会把并发 explicit-word 轮切好的 CLARIFY 冲回 CHAT
            snapshot.setRoundCount(rounds + 1);
            if (latest != null) {
                snapshot.setMode(latest.getMode());
                snapshot.setPendingClarifyConfirm(latest.getPendingClarifyConfirm());
                snapshot.setClarifyDeclined(latest.getClarifyDeclined());
            }
            return null;
        });
    }

    @Override
    public RequirementConversation switchModeToClarify(Long conversationId) {
        return roundLocker.runLocked(conversationId, () -> {
            RequirementConversation latest = commandSearch.requireActive(conversationId);
            latest.setMode(RequirementClarifyService.MODE_CLARIFY);
            latest.setPendingClarifyConfirm(false);
            latest.setClarifyDeclined(false);
            conversationService.updateById(latest);
            return latest;
        });
    }

    /**
     * LLM 一轮（不落 user 消息）：选 Planner → 全量历史渲染模板 → LLM → 解析 question/final 分支落库。
     *
     * @param webSearchOutcome 本轮联网搜索归一化记录（未搜索/重试/切换轮传 null）
     */
    private ClarifyConversationDetail runLlmRound(RequirementConversation conversation,
                                                  WebSearchOutcome webSearchOutcome,
                                                  boolean includeAttachment,
                                                  java.util.List<Integer> attachmentTargets,
                                                  List<Long> selectedIds) {
        Long conversationId = conversation.getId();
        // 双模式分派：CLARIFY（含 NULL 老数据）走澄清模板 + JSON 协议解析；
        // CHAT 走通用助手模板，纯文本直接落库
        boolean clarifyMode = commandSearch.isClarifyMode(conversation);

        String webSearchContext = webSearchOutcome != null ? webSearchOutcome.toContextText() : "";
        AgentProfileSnapshot planner = plannerAgentPicker.pick(conversation.getPlannerAgentId());
        // `VU-8`：一次渲染同时产出 Prompt 与图片引用——分两次调会重算作用域（勾选/序号/全量），
        // 两次结果在边界情况下可能不一致，症状是「清单说只看第 2 份、实际送了第 1 份的图」
        ClarifyPromptRenderService.RenderedPrompt rendered = clarifyMode
                ? promptRenderService.renderClarifyPromptWithMedia(conversationId, webSearchContext, selectedIds)
                : promptRenderService.renderChatPromptWithMedia(conversationId, webSearchContext,
                        includeAttachment, attachmentTargets, selectedIds);
        AgentTask agentTask = AgentTask.builder()
                .systemPrompt("")
                .userPrompt(rendered.prompt())
                .context(Map.of("conversationId", conversationId,
                        "scene", clarifyMode ? "requirement_clarify" : "requirement_chat"))
                .requiredCapabilities(Map.of())
                .mediaRefs(rendered.mediaRefs())
                .build();
        AgentResult result = platformAgentExecutionService.executeSync(planner.id(), agentTask);
        if (!result.isSuccess()) {
            throw new BizException("需求澄清 LLM 调用失败: " + result.getErrorMessage());
        }

        // CHAT 模式（纯回复落库，意图/搜索决策已前置到 runRoundCore）：
        //   决策=clarify 的轮次在 runRoundCore 已落单条确认卡返回，不会走到这里；
        //   主回复 LLM 不再输出/解析 __intent__ 标记，只承担回答正文（结构化追问 / 纯文本）
        if (!clarifyMode) {
            persistChatOutcome(conversation, result.getOutput(), webSearchOutcome);
            return new ClarifyConversationDetail(conversation,
                    messageService.listByConversation(conversationId));
        }

        ClarifyReply reply = replyParser.parseReply(result.getOutput());
        // P1-3：description 四小节不全 → 同轮纠偏重试一次（fail-open，不阻断终稿落库）
        reply = promptRenderService.applyDescriptionSectionGuard(conversation, planner, rendered.prompt(),
                "requirement_clarify", reply, rendered.mediaRefs());
        // TD-8：LLM 产出追问 + 用户连续 N 轮无新信息 ⇒ 收敛轮（强制按现有
        // 信息出终稿，不再追问）。判据客观：用户回答是否携带新信息（selections/纯文本），
        // progress 自评不参与门控（计划「不做的」）。
        if (!"final".equals(reply.getType())
                && stallGuard.shouldConverge(messageService.listByConversation(conversationId),
                stallConvergeRounds())) {
            log.info("澄清轮 stall 收敛: conversationId={}, 连续无信息用户回答 ≥{} 轮，强制出终稿",
                    conversationId, stallConvergeRounds());
            return runConvergeRound(conversation, webSearchOutcome, selectedIds);
        }
        persistClarifyOutcome(conversation, reply, webSearchOutcome);
        return new ClarifyConversationDetail(conversation,
                messageService.listByConversation(conversationId));
    }

    /**
     * TD-8 收敛轮：用户连续 N 轮无新信息 → 用 finalize 提示词让 LLM 按现有信息出终稿。
     *
     * <p>产出 final → {@code persistClarifyOutcome} 落终稿（不建任务，与普通终稿轮一致，
     * 用户确认后建任务）；产出 question（信息仍严重不足）→ 正常落追问，不强行建任务。
     * 与 {@code /task} 直出轮（{@code runFinalizeLlmRound}）的区别：后者 final 即自动建任务，
     * 收敛轮不建任务——stall 不代表用户已确认需求，自动建任务会放大误判。</p>
     */
    private ClarifyConversationDetail runConvergeRound(RequirementConversation conversation,
                                                       WebSearchOutcome webSearchOutcome,
                                                       List<Long> selectedIds) {
        Long conversationId = conversation.getId();
        String webSearchContext = webSearchOutcome != null ? webSearchOutcome.toContextText() : "";
        AgentProfileSnapshot planner = plannerAgentPicker.pick(conversation.getPlannerAgentId());
        // 显式技能：把技能正文（frontmatter 之外的执行规范）追加到 prompt 末尾。
        // 追加而非另开参数：模板是完整指令集，末尾段的「本轮显式技能」语义上就是本轮附加约束。
        String skillInstruction = skillDirective.renderInstruction(latestUserSkill(conversationId));
        // `VU-8`：Prompt 与图片引用一次产出（作用域同源）
        ClarifyPromptRenderService.RenderedPrompt rendered =
                promptRenderService.renderFinalizePromptWithMedia(conversationId, webSearchContext, selectedIds);
        String prompt = rendered.prompt() + skillInstruction;
        AgentTask agentTask = AgentTask.builder()
                .systemPrompt("")
                .userPrompt(prompt)
                .context(Map.of("conversationId", conversationId, "scene", "requirement_finalize"))
                .requiredCapabilities(Map.of())
                .mediaRefs(rendered.mediaRefs())
                .build();
        AgentResult result = platformAgentExecutionService.executeSync(planner.id(), agentTask);
        if (!result.isSuccess()) {
            throw new BizException("澄清收敛终稿 LLM 调用失败: " + result.getErrorMessage());
        }
        ClarifyReply reply = replyParser.parseReply(result.getOutput());
        reply = promptRenderService.applyDescriptionSectionGuard(conversation, planner, prompt,
                "requirement_finalize", reply, rendered.mediaRefs());
        if ("final".equals(reply.getType())) {
            log.info("澄清收敛产出终稿: conversationId={}, finalTitle={}", conversationId, reply.getTitle());
        } else {
            // 信息严重不足：LLM 仍出追问（不建任务、不阻断，会话保持 ACTIVE）
            log.info("澄清收敛 LLM 仍判信息不足，回落追问: conversationId={}", conversationId);
        }
        persistClarifyOutcome(conversation, reply, webSearchOutcome);
        return new ClarifyConversationDetail(conversation,
                messageService.listByConversation(conversationId));
    }

    @Override
    public void persistClarifyOutcome(RequirementConversation conversation, ClarifyReply reply,
                                      WebSearchOutcome webSearchOutcome) {
        persistClarifyOutcome(conversation, reply, webSearchOutcome, RoundProcess.EMPTY);
    }

    @Override
    public void persistClarifyOutcome(RequirementConversation conversation, ClarifyReply reply,
                                      WebSearchOutcome webSearchOutcome, RoundProcess process) {
        Long conversationId = conversation.getId();
        if ("final".equals(reply.getType())) {
            Map<String, Object> finalPackage = replyParser.resolvePackage(reply);
            List<RequirementMessage> messages = messageService.listByConversation(conversationId);
            List<String> userApproachSelections = replyParser.latestApproachSelections(messages);
            if (ApproachSelectionNormalizer.applyUserSelection(finalPackage, userApproachSelections)) {
                if (reply.getDescription() != null) {
                    reply.setDescription(reply.getDescription()
                            .replace(ApproachSelectionNormalizer.INFERRED_MARKER, ""));
                }
                log.info("SP-2 方案来源归一化: conversationId={}, 用户选择快照命中现成方案，"
                        + "selectedApproach 已改写为 USER_SELECTED", conversationId);
            }
            if (shouldForceApproachCard(finalPackage, messages, userApproachSelections)) {
                RequirementPackage pkg = RequirementPackageParser.parse(finalPackage);
                ClarifyReply card = replyParser.buildApproachCard(pkg);
                // 先清旧终稿再落卡：清空失败则本轮报错且无卡，下轮重判门禁；
                // 若先落卡后清空失败，既往卡会让后续终稿直接放行，旧终稿会留在会话上。
                finalizeService.clearFinalDraftFields(conversationId);
                conversation.setFinalTitle(null);
                conversation.setFinalDescription(null);
                conversation.setFinalPackage(null);
                messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT,
                        replyParser.composeAssistantContent(card),
                        replyParser.buildQuestionPayload(card, webSearchOutcome, process));
                conversation.setFinalDescription(null);
                conversation.setFinalPackage(null);
                log.info("SP-2 D10 方案门禁：终稿含 {} 个候选方案但选择为推断/缺失，"
                        + "已转方案卡并清空旧终稿: conversationId={}", pkg.approaches().size(), conversationId);
                return;
            }
            String note = reply.getMessage() != null && !reply.getMessage().isBlank()
                    ? reply.getMessage() : "已生成终稿";
            // 终稿轮同样落联网搜索查验信息（未发生搜索时保持原 3 参形态）
            if (webSearchOutcome != null || hasProcess(process)) {
                messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT, note,
                        replyParser.buildWebSearchOnlyPayload(webSearchOutcome, process));
            } else {
                messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT, note);
            }
            conversation.setFinalTitle(reply.getTitle());
            conversation.setFinalDescription(reply.getDescription());
            // 终稿需求包防御式解析（G-011 S2）：缺失 / 非法形态 → null，行为零变化
            conversation.setFinalPackage(finalPackage);
            // 终稿字段定点写入：本轮实体是轮开始时的快照，全字段更新会盖掉期间并发
            // finalize 已写入的 status=FINALIZED / task_id（生产实际丢失更新竞态）
            finalizeService.updateFinalDraftFields(conversationId, reply.getTitle(), reply.getDescription(), finalPackage);
            log.info("澄清会话产出终稿: conversationId={}, finalTitle={}",
                    conversationId, reply.getTitle());
        } else {
            messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT,
                    replyParser.composeAssistantContent(reply),
                    replyParser.buildQuestionPayload(reply, webSearchOutcome, process));
        }
    }

    /**
     * SP-2 / D10：普通澄清终稿是否应转方案卡。
     *
     * <p>{@code /task} 直出走 {@code runFinalizeLlmRound}，不经过本方法；工作台直建无 package。
     * 已有方案卡或用户已答卡时放行，避免无限拦截。</p>
     */
    private boolean shouldForceApproachCard(Map<String, Object> finalPackage,
                                            List<RequirementMessage> messages,
                                            List<String> userApproachSelections) {
        RequirementPackage pkg = RequirementPackageParser.parse(finalPackage);
        if (pkg.approaches().size() < 2) {
            return false;
        }
        String source = pkg.selectedApproach() == null ? null : pkg.selectedApproach().source();
        boolean hasUserSelection = !userApproachSelections.isEmpty();
        boolean hasPriorCard = replyParser.hasApproachCard(messages);
        return ApproachCardPolicy.decide(pkg.approaches().size(), source, hasUserSelection, hasPriorCard)
                == ApproachCardPolicy.Decision.FORCE_CARD;
    }

    @Override
    public void persistChatOutcome(RequirementConversation conversation, String output,
                                   WebSearchOutcome webSearchOutcome) {
        persistChatOutcome(conversation, output, webSearchOutcome, RoundProcess.EMPTY);
    }

    /** 过程数据是否值得落库（思考非空或至少一条步骤）。 */
    private static boolean hasProcess(RoundProcess process) {
        return process != null && !process.isEmpty();
    }

    @Override
    public void persistChatOutcome(RequirementConversation conversation, String output,
                                   WebSearchOutcome webSearchOutcome, RoundProcess process) {
        Long conversationId = conversation.getId();
        if (output == null || output.isBlank()) {
            throw new BizException("自由对话 LLM 返回内容为空");
        }
        String visible = output.trim();
        ClarifyReply chatReply = replyParser.tryParseChatStructured(visible);
        if (chatReply != null) {
            messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT,
                    replyParser.composeAssistantContent(chatReply),
                    replyParser.buildQuestionPayload(chatReply, webSearchOutcome, process));
            log.info("自由对话结构化追问落库: conversationId={}", conversationId);
        } else {
            if (webSearchOutcome != null || hasProcess(process)) {
                messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT, visible,
                        replyParser.buildWebSearchOnlyPayload(webSearchOutcome, process));
            } else {
                messageService.addMessage(conversationId, ClarifyCommandSearchServiceImpl.ROLE_ASSISTANT, visible, null);
            }
            log.info("自由对话回复落库: conversationId={}", conversationId);
        }
    }

    /** Boolean → smallint 列值（1 / 0；null 保持 null）。 */
    private static Integer toSmallInt(Boolean value) {
        return value == null ? null : (value ? 1 : 0);
    }
}
