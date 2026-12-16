package com.helloai.api.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.helloai.api.dto.requirement.ArtifactItemVO;
import com.helloai.api.dto.requirement.AssistantProfileVO;
import com.helloai.api.dto.requirement.ClarifyMessageRequest;
import com.helloai.api.dto.requirement.AssistantTaskConvertRequest;
import com.helloai.api.dto.requirement.BindConversationWorkspaceRequest;
import com.helloai.api.dto.requirement.FinalizeTaskRequest;
import com.helloai.api.dto.requirement.GitIntentRequest;
import com.helloai.api.dto.requirement.SkillRunStatusVO;
import com.helloai.api.dto.requirement.WorkbenchVO;
import com.helloai.api.support.WorkbenchEventHub;
import com.helloai.common.base.R;
import com.helloai.core.agent.service.LlmProviderCatalogService;
import com.helloai.core.planner.assistant.service.AssistantChatService;
import com.helloai.core.planner.assistant.service.AssistantProfileService;
import com.helloai.core.planner.assistant.service.AssistantRoundInput;
import com.helloai.core.planner.assistant.service.ContextCompactor;
import com.helloai.core.planner.assistant.service.ContextUsageService;
import com.helloai.core.planner.assistant.service.ConversationHistorySearchService;
import com.helloai.core.planner.assistant.service.MyArtifactsQueryService;
import com.helloai.core.planner.assistant.service.WorkbenchQueryService;
import com.helloai.core.planner.picker.PlannerAgentPicker;
import com.helloai.core.planner.service.ChatSkillRunService;
import com.helloai.core.planner.service.RequirementClarifyService;
import com.helloai.core.planner.intent.GitIntentAssessor;
import com.helloai.core.agent.runtime.git.GitCredentialProbeService;
import com.helloai.core.planner.service.RequirementConversationService;
import com.helloai.core.agent.runtime.git.GitCredentialBindingService;
import com.helloai.common.base.BizException;
import com.helloai.core.planner.service.RequirementClarifyService.ChatStreamEvent;
import com.helloai.core.shared.util.CurrentUser;
import com.helloai.core.planner.service.RequirementClarifyService.ClarifyConversationDetail;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.task.port.TaskView;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/**
 * 对话式需求澄清（薄转发，编排收口在 {@link RequirementClarifyService}）。
 */
@Slf4j
@RestController
@RequestMapping("/api/requirement-conversations")
public class RequirementConversationController {

    private final RequirementClarifyService requirementClarifyService;
    private final Executor chatStreamExecutor;
    private final ChatSkillRunService chatSkillRunService;
    private final AssistantChatService assistantChatService;
    private final ContextCompactor contextCompactor;
    private final ContextUsageService contextUsageService;
    private final ConversationHistorySearchService conversationHistorySearchService;
    private final AssistantProfileService assistantProfileService;
    private final MyArtifactsQueryService myArtifactsQueryService;
    private final WorkbenchQueryService workbenchQueryService;
    private final WorkbenchEventHub workbenchEventHub;
    private final GitIntentAssessor gitIntentAssessor;
    private final GitCredentialProbeService gitCredentialProbeService;
    private final GitCredentialBindingService gitCredentialBindingService;
    private final RequirementConversationService requirementConversationService;
    private final ObjectMapper objectMapper;

    /**
     * 手写构造器而非 {@code @RequiredArgsConstructor}：
     * 字段上的 {@code @Qualifier} <b>不会</b>被 Lombok 复制到构造参数（项目未配置
     * {@code lombok.config} 的 {@code copyableAnnotations}），容器里出现第二个
     * {@code ThreadPoolTaskExecutor} 时会退化成纯按类型注入而报
     * 「required a single bean, but 2 were found」。
     * 把 {@code @Qualifier} 直接写在构造参数上才真正生效。
     *
     * <p>注入接口 {@link Executor} 而非具体类：本处只用到 {@code execute()}，
     * 具体类型见 {@code ChatStreamConfig} 的说明（`CODE_STYLE` §7.4.2）。</p>
     */
    public RequirementConversationController(
            RequirementClarifyService requirementClarifyService,
            @Qualifier("chatStreamExecutor") Executor chatStreamExecutor,
            ChatSkillRunService chatSkillRunService,
            AssistantChatService assistantChatService,
            ContextCompactor contextCompactor,
            ContextUsageService contextUsageService,
            ConversationHistorySearchService conversationHistorySearchService,
            AssistantProfileService assistantProfileService,
            MyArtifactsQueryService myArtifactsQueryService,
            WorkbenchQueryService workbenchQueryService,
            WorkbenchEventHub workbenchEventHub,
            GitIntentAssessor gitIntentAssessor,
            GitCredentialProbeService gitCredentialProbeService,
            GitCredentialBindingService gitCredentialBindingService,
            RequirementConversationService requirementConversationService,
            ObjectMapper objectMapper) {
        this.requirementClarifyService = requirementClarifyService;
        this.chatStreamExecutor = chatStreamExecutor;
        this.chatSkillRunService = chatSkillRunService;
        this.assistantChatService = assistantChatService;
        this.contextCompactor = contextCompactor;
        this.contextUsageService = contextUsageService;
        this.conversationHistorySearchService = conversationHistorySearchService;
        this.assistantProfileService = assistantProfileService;
        this.myArtifactsQueryService = myArtifactsQueryService;
        this.workbenchQueryService = workbenchQueryService;
        this.workbenchEventHub = workbenchEventHub;
        this.gitIntentAssessor = gitIntentAssessor;
        this.gitCredentialProbeService = gitCredentialProbeService;
        this.gitCredentialBindingService = gitCredentialBindingService;
        this.requirementConversationService = requirementConversationService;
        this.objectMapper = objectMapper;
    }

    /** SseEmitter 显式超时（与前端 120s 对话超时档位对齐，超时后连接自动关闭）。 */
    private static final long STREAM_EMITTER_TIMEOUT_MS = 120_000L;

    /** Chat SSE 流式发送（S1 最小闭环）：快速建立连接 → 线程池内执行
     *  「决策/搜索同步前置 + 主回复 token 流」，事件协议 token/done/error。
     *
     *  <p><b>停止生成</b>：客户端主动中断（前端「停止」按钮 abort 连接）时，
     *  SseEmitter 触发 onCompletion/onError → dispose LLM 流订阅。Reactor 取消沿 Flux 链向上游
     *  传播（executeStream → generateStream → Spring AI stream），真实 LLM 调用被中断、
     *  未完成的回复<b>不落库</b>（user 消息已在前置段落库，前端刷新详情后走重试条续跑）。</p>
     */
    @SaCheckPermission("conversation:send")
    @PostMapping(value = "/streamSendById/{id}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamSendById(@PathVariable("id") Long id,
                                     @Valid @RequestBody ClarifyMessageRequest req,
                                     HttpServletResponse response) {
        return streamSse(response, "流式对话(conversationId=" + id + ")",
                () -> requirementClarifyService.streamRound(id, req.getMessage(), req.getSelectedOptions(),
                        req.getAttachmentIds()));
    }

    /**
     * Chat SSE 流式「新建会话 + 首轮」：
     *
     * <p><b>为什么需要</b>：前端新会话首条消息此前走同步 {@code POST /requirement-conversations}，
     * 该接口要跑完「意图决策 + 联网搜索（21.5s）+ 完整 LLM 生成」才一次性返回——用户只看到
     * 「思考中」占位，没有打字机也没有思考过程。本端点把「建会话」与「跑首轮」解耦后，
     * 新会话与老会话走同一条流式通道。</p>
     *
     * <p>事件序：首帧 {@code session}（data=会话 id，前端据此在 done 后拉 detail）→
     * {@code reasoning}/{@code token} 增量 → {@code done}/{@code error}。
     *
     * <p>与 {@link #streamSendById} 同支持「停止生成」：客户端中断连接时 dispose 订阅，
     * 取消 LLM 流且不落库（建会话与 user 消息已落库，前端可用重试条续跑）。</p>
     */
    @SaCheckPermission("conversation:add")
    @PostMapping(value = "/streamCreate", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamCreate(@Valid @RequestBody ClarifyMessageRequest req,
                                   HttpServletResponse response) {
        return streamSse(response, "流式新建会话",
                () -> requirementClarifyService.streamCreateWithClientToken(req.getMessage(),
                        req.getPlannerAgentId(), req.getWebSearchEnabled(), req.getClientToken(),
                        req.getAttachmentIds(), req.getWorkspaceId()));
    }

    /**
     * 助理 SSE 流式「新建会话 + 首轮」（PA-11 与需求对话对齐）。
     *
     * <p>与同步 {@link #assistantCreate} 同参，事件协议同 {@link #streamCreate}。补齐流式的动因：
     * 工作台此前只有同步端点，联网搜索（可达 20s+）与整段 LLM 输出期间用户无任何反馈，
     * 也没有思考过程与「停止生成」；同步端点保留作兜底。</p>
     */
    @SaCheckPermission("conversation:add")
    @PostMapping(value = "/assistant/streamCreate", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter assistantStreamCreate(@Valid @RequestBody ClarifyMessageRequest req,
                                            HttpServletResponse response) {
        return streamSse(response, "助理流式新建会话",
                () -> assistantChatService.streamCreateConversation(req.getMessage(), req.getPlannerAgentId(),
                        new AssistantRoundInput(req.getWebSearchEnabled(), req.getSkill(),
                                req.getAttachmentIds(), req.getClientToken(), req.getModelType(),
                                req.getWorkspaceId())));
    }

    /** 助理 SSE 流式追加一条消息（PA-11）：支持停止生成，事件协议与澄清链路一致。 */
    @SaCheckPermission("conversation:send")
    @PostMapping(value = "/assistant/streamSend/{id}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter assistantStreamSend(@PathVariable("id") Long id,
                                          @Valid @RequestBody ClarifyMessageRequest req,
                                          HttpServletResponse response) {
        return streamSse(response, "助理流式对话(conversationId=" + id + ")",
                () -> assistantChatService.streamSendMessage(id, req.getMessage(),
                        new AssistantRoundInput(req.getWebSearchEnabled(), req.getSkill(),
                                req.getAttachmentIds(), null, req.getModelType(), null)));
    }

    /** 助理重新生成最后一条回复（PA-16）：取最后一条 user 消息重跑，替换原回复。 */
    @SaCheckPermission("conversation:regenerate")
    @PostMapping(value = "/assistant/streamRegenerate/{id}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter assistantStreamRegenerate(@PathVariable("id") Long id,
                                                HttpServletResponse response) {
        return streamSse(response, "助理重新生成(conversationId=" + id + ")",
                () -> assistantChatService.streamRegenerate(id, AssistantRoundInput.empty()));
    }

    /**
     * SSE 端点公共骨架（澄清 / 助理四条流式通道共用）：
     * 建连接 → 客户端断开即 dispose 订阅（停止生成）→ 线程池内订阅 → 聚合帧发送 → 终态补 flush。
     *
     * <p>{@code streamFactory} 内的同步异常由 {@code Flux.defer} 转为 onError，
     * 统一走 error 帧并正常结束连接，不会悬到超时。</p>
     *
     * @param scene 日志场景前缀（含会话 id 等业务标识）
     */
    private SseEmitter streamSse(HttpServletResponse response, String scene,
                                 Supplier<Flux<ChatStreamEvent>> streamFactory) {
        // 反代缓冲关闭（Nginx 需逐帧透传，X-Accel-Buffering 对 1.7.11+ 生效）：SSE 帧不被中间层攒批
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache");
        SseEmitter emitter = new SseEmitter(STREAM_EMITTER_TIMEOUT_MS);
        // ★停止生成核心：保存订阅句柄，连接断开（客户端 abort / 超时 / 异常）时 dispose 取消 LLM 流。
        // 正常 done 完成路径 completeQuietly 后 onCompletion 也会触发 dispose——此时订阅已结束，
        // dispose 为幂等 no-op，无副作用。
        // cancelled 标记覆盖「连接在订阅创建前就断开」的竞态（chatStreamExecutor 异步执行）：
        // 断开已发生则不再启动订阅，避免拉起一条注定无人接收的 LLM 流。
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Disposable[] subscription = new Disposable[1];
        Runnable cancelStream = () -> {
            cancelled.set(true);
            Disposable d = subscription[0];
            if (d != null) {
                d.dispose();
            }
        };
        emitter.onCompletion(cancelStream);
        emitter.onTimeout(() -> {
            log.warn("{} 连接超时", scene);
            cancelStream.run();
            completeQuietly(emitter);
        });
        emitter.onError(e -> {
            log.warn("{} 连接异常: {}", scene, e.toString());
            cancelStream.run();
        });
        StreamFrameAggregator aggregator = new StreamFrameAggregator(emitter);
        chatStreamExecutor.execute(() -> {
            if (cancelled.get()) {
                return;
            }
            subscription[0] = Flux.defer(streamFactory)
                    .subscribe(aggregator::onEvent,
                            // 服务层已将异常转 error 事件（onErrorResume），此处为订阅侧防御
                            error -> aggregator.onEvent(ChatStreamEvent.error(fallbackErrorMessage(error))),
                            () -> {
                                aggregator.flush();
                                completeQuietly(emitter);
                            });
        });
        return emitter;
    }

    /** 订阅侧防御错误文本（正常路径不会触发）：取根因 message，缺失回落类名。 */
    private static String fallbackErrorMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null || root.getMessage().isBlank()
                ? root.getClass().getSimpleName() : root.getMessage();
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignore) {
            // 连接已不可用，忽略
        }
    }

    /**
     * SseEmitter 帧聚合器：token 增量按「长度 ≥ 50 字符或距上次发送 ≥ 100ms」聚合发射，
     * 防止真实 provider 高频小帧打爆连接；done/error 终帧前先 flush 剩余 token。
     * 连接断开后置 dead 静默停止发送（连接断开由外层 dispose 订阅，
     * LLM 流被取消不再跑完、不落库）。
     */
    private static final class StreamFrameAggregator {

        private static final int FLUSH_CHAR_THRESHOLD = 50;
        private static final long FLUSH_INTERVAL_MS = 100L;

        private final SseEmitter emitter;
        private final StringBuilder pending = new StringBuilder();
        /** 思考过程独立缓冲：高频小帧若不聚合会打爆连接，且与正文缓冲分开
         *  才能保证两条流各自的顺序（前端分区渲染，思考在前、正文在正文区）。 */
        private final StringBuilder pendingReasoning = new StringBuilder();
        private long lastSendAt;
        private boolean alive = true;

        StreamFrameAggregator(SseEmitter emitter) {
            this.emitter = emitter;
        }

        void onEvent(ChatStreamEvent event) {
            if (event.type() == ChatStreamEvent.Type.TOKEN) {
                pending.append(event.data());
                if (shouldFlush(pending)) {
                    flushContent();
                }
            } else if (event.type() == ChatStreamEvent.Type.REASONING) {
                pendingReasoning.append(event.data());
                if (shouldFlush(pendingReasoning)) {
                    flushReasoning();
                }
            } else {
                flush();
                send(event.type().name().toLowerCase(), event.data());
            }
        }

        /** 聚合判据：缓冲够长或距上次发送够久（两个通道共用同一口径，避免各写一套）。 */
        private boolean shouldFlush(StringBuilder buffer) {
            return buffer.length() >= FLUSH_CHAR_THRESHOLD
                    || System.currentTimeMillis() - lastSendAt >= FLUSH_INTERVAL_MS;
        }

        void flush() {
            flushReasoning();
            flushContent();
        }

        private void flushContent() {
            if (pending.length() > 0) {
                send("token", pending.toString());
                pending.setLength(0);
            }
        }

        private void flushReasoning() {
            if (pendingReasoning.length() > 0) {
                send("reasoning", pendingReasoning.toString());
                pendingReasoning.setLength(0);
            }
        }

        private void send(String eventName, String data) {
            if (!alive) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().name(eventName).data(data));
                lastSendAt = System.currentTimeMillis();
            } catch (Exception e) {
                alive = false;
            }
        }
    }

    /** 新建澄清会话（首条用户消息触发一轮 LLM；可选手动指定 Planner；可带联网搜索开关；新会话始终 CHAT 模式）。 */
    @SaCheckPermission("conversation:add")
    @PostMapping
    public R<ClarifyConversationDetail> create(@Valid @RequestBody ClarifyMessageRequest req) {
        // 联网搜索开关透传：NULL 走默认开启语义（与老数据兼容）；
        // initialMode 已废弃，新会话始终 CHAT 模式。
        // 同步 create 不接受 attachmentIds：它是流式失败后的兜底入口（前端 sendSyncCreate 同样不传），
        // 且同步链 doRound 没有「本轮参与附件集」这一层参数。此处显式不传而非静默丢弃——
        // 需要精确控制附件参与范围请走 /streamCreate。
        return R.ok(requirementClarifyService.createWithClientToken(
                req.getMessage(), req.getPlannerAgentId(), req.getWebSearchEnabled(), req.getClientToken(),
                req.getWorkspaceId()));
    }

    /**
     * 显式「整理成方案」入口：直接以 CLARIFY 模式建会话并跑首轮，**不**产生 CHAT 确认卡。
     */
    @SaCheckPermission("conversation:add")
    @PostMapping("/createClarify")
    public R<ClarifyConversationDetail> createClarify(@Valid @RequestBody ClarifyMessageRequest req) {
        return R.ok(requirementClarifyService.createClarify(
                req.getMessage(), req.getPlannerAgentId(), req.getWebSearchEnabled(), req.getClientToken(),
                req.getWorkspaceId()));
    }


    /** Planner 下拉选数据源（平台内 PLANNER 可选 + 在班外部 Agent 置灰）。 */
    @GetMapping("/listPlannerOptions")
    public R<List<PlannerAgentPicker.PlannerOption>> listPlannerOptions() {
        return R.ok(requirementClarifyService.listPlannerOptions());
    }

    /**
     * 工作台 Composer「选模型」数据源：<b>已注册的纯 LLM 模型</b> + 有效性判定。
     *
     * <p><b>为什么与 {@link #listPlannerOptions} 分成两个端点</b>：两者是不同语义的候选集——
     * 这里选「用哪个模型答」（无角色），那里选「谁来扮演 Planner」（角色，模型由角色绑定）。
     * 合成一个端点必然让前端在同一个下拉里混排角色与模型（改造前的实际缺陷）。</p>
     *
     * <p>无鉴权注解：与 {@code assistantProfile} 同属工作台首屏展示数据，前端登录后才渲染。</p>
     */
    @GetMapping("/listLlmModelOptions")
    public R<List<LlmProviderCatalogService.ModelOption>> listLlmModelOptions() {
        return R.ok(workbenchQueryService.modelOptions());
    }

    /**
     * 对话页头部身份卡（PA-3）。
     *
     * <p>用户级助理优先，回退平台预置；表空/异常由服务给默认值兜底，永不 404。
     * 无鉴权注解：身份卡是对话页通用展示，不依赖登录态（未登录返回默认值）。</p>
     */
    @GetMapping("/assistantProfile")
    public R<AssistantProfileVO> assistantProfile() {
        // 未登录（含外部 Agent 通道）userId 为 null，服务侧回落平台预置/默认身份
        return R.ok(AssistantProfileVO.from(assistantProfileService.getActiveByUser(CurrentUser.userId())));
    }

    /** 新建助理会话并跑首轮（PA-11）：检索增强的通用问答，不产出任务草案。 */
    @SaCheckPermission("conversation:add")
    @PostMapping("/assistant/create")
    public R<ClarifyConversationDetail> assistantCreate(@Valid @RequestBody ClarifyMessageRequest req) {
        return R.ok(assistantChatService.createConversation(req.getMessage(), req.getPlannerAgentId(),
                new AssistantRoundInput(req.getWebSearchEnabled(), req.getSkill(), req.getAttachmentIds(),
                        req.getClientToken(), req.getModelType(), req.getWorkspaceId())));
    }

    /** 助理会话追加一条消息并跑一轮（PA-11）。 */
    @SaCheckPermission("conversation:send")
    @PostMapping("/assistant/send/{id}")
    public R<ClarifyConversationDetail> assistantSend(@PathVariable("id") Long id,
                                                      @Valid @RequestBody ClarifyMessageRequest req) {
        return R.ok(assistantChatService.sendMessage(id, req.getMessage(),
                new AssistantRoundInput(req.getWebSearchEnabled(), req.getSkill(), req.getAttachmentIds(), null,
                        req.getModelType(), null)));
    }

    /**
     * 从助理会话显式创建需求会话（PA-11）：返回新会话 id（字符串，防雪花精度丢失）。
     * <p>血缘写入 {@code parent_conversation_id} / {@code forked_from_message_id}，
     * 新会话由既有需求澄清流程接管。</p>
     */
    @SaCheckPermission("conversation:add")
    @PostMapping("/assistant/createTaskFromContextById/{id}")
    public R<String> createTaskFromContext(
            @PathVariable("id") Long id,
            @RequestParam(value = "forkedFromMessageId", required = false) Long forkedFromMessageId,
            @RequestBody(required = false) AssistantTaskConvertRequest req) {
        return R.ok(String.valueOf(assistantChatService.createTaskFromContext(id, forkedFromMessageId,
                req == null ? null : req.getSelectedMessageIds())));
    }

    /**
     * `PA-18` 工作台历史对话检索（按会话）：严格 owner + {@code kind=ASSISTANT}。
     *
     * <p>{@code q} 空白 = 最近列表；非空按标题/正文 ILIKE。游标分页固定
     * {@code update_time DESC, id DESC}，游标非法返回 400。未登录返回空页（不外泄）。</p>
     */
    @GetMapping("/assistant/search")
    public R<ConversationHistorySearchService.AssistantConversationPage> assistantSearch(
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return R.ok(conversationHistorySearchService.searchConversations(
                CurrentUser.userId(), q, cursor, limit));
    }

    /**
     * `PA-18` 删除助理会话：幂等；活跃技能运行 409；附件与 KB 分片物理删，
     * 消息/上下文摘要/会话逻辑删；子需求会话与任务不级联。
     */
    @SaCheckPermission("conversation:delete")
    @PostMapping("/assistant/deleteById/{id}")
    public R<Void> assistantDelete(@PathVariable("id") Long id) {
        assistantChatService.deleteConversation(id);
        return R.ok(null);
    }

    /**
     * 上下文窗口占用（PA-12）：五项 token 拆分 + 比率 + 已压缩到的 seq。
     * <p>登录即可读（按 owner 过滤）。</p>
     */
    @GetMapping("/contextWindowById/{id}")
    public R<ContextUsageService.ContextUsage> contextWindow(@PathVariable("id") Long id) {
        return R.ok(contextUsageService.usage(id));
    }

    /** 手动压缩上下文（PA-12）：立即把中段折叠为摘要，返回压缩前后比率。 */
    @SaCheckPermission("conversation:send")
    @PostMapping("/compactById/{id}")
    public R<ContextCompactor.CompactResult> compact(@PathVariable("id") Long id) {
        return R.ok(contextCompactor.compact(id, true));
    }

    /**
     * 「我的产物」聚合读取（PA-5）：会话附件 + 子任务执行产物两源归一，按时间倒序。
     *
     * <p>只做查询聚合展示（计划 §0 ④），无下载/预览凭据；下载/预览走既有
     * {@code /chat-attachments/*} 与 {@code /attachments/*}。无 {@code @SaCheckPermission}：
     * 登录态由当前用户取 userId 决定（Interceptors 已注入 {@code UserContext}），
     * 未登录返回空列表。</p>
     */
    @GetMapping("/myArtifacts")
    public R<List<ArtifactItemVO>> myArtifacts(
            @RequestParam(value = "limit", required = false) Integer limit) {
        return R.ok(ArtifactItemVO.fromList(myArtifactsQueryService.myArtifacts(limit)));
    }

    /**
     * 个人工作台聚合读取（PA-4）：身份卡 + 最近任务 + 工作产物 + 项目历史。
     *
     * <p>只读聚合，四段各复用既有读取面；未登录返回默认身份 + 空列表，
     * 前端开右栏时一次拉齐，不再分打四个接口。</p>
     */
    @GetMapping("/workbench")
    public R<WorkbenchVO> workbench() {
        return R.ok(WorkbenchVO.from(workbenchQueryService.aggregate()));
    }

    /**
     * 工作台事件推送（PA-6）：任务状态变化时推一帧 {@code event: task}，前端收到后
     * 重拉 {@code /workbench}。帧里不带业务数据，权限过滤只在聚合读取侧做一次。
     */
    @GetMapping(value = "/workbench/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter workbenchStream(HttpServletResponse response) {
        // 反代缓冲关闭：与对话流 streamSse 同口径（审查修复 B1，存量同病一并补）
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache");
        return workbenchEventHub.connect(CurrentUser.userId());
    }

    /** 追加一条用户消息并走一轮 LLM 澄清（可附结构化选项回答快照）。 */    @SaCheckPermission("conversation:send")
    @PostMapping("/sendMessageById/{id}")
    public R<ClarifyConversationDetail> sendMessageById(@PathVariable("id") Long id,
                                                    @Valid @RequestBody ClarifyMessageRequest req) {
        // `G-048`：同步端点此前不接收 attachmentIds，流式一失败退同步，用户勾选就被静默丢弃。
        // 补传后两条入口的附件参数完全同构（同一份 DTO、同一份透传链），兜底切换对用户无感。
        return R.ok(requirementClarifyService.sendMessage(id, req.getMessage(), req.getSelectedOptions(),
                req.getAttachmentIds()));
    }

    /**
     * 技能执行状态轮询（SKX-13）。
     *
     * <p>技能执行已改为「提交即返回 + 后台跑」（一次 377s，不能挂在 HTTP 线程上），
     * 所以前端拿到 {@code skillRunId} 后靠本端点轮询进度，终态后再拉一次会话详情。</p>
     *
     * <p>只回状态与阶段，不回产物内容 —— 产物走会话详情里的那条 assistant 消息。</p>
     */
    @SaCheckPermission("conversation:send")
    @GetMapping("/skillRun/{runId}")
    public R<SkillRunStatusVO> skillRun(@PathVariable("runId") Long runId) {
        return R.ok(SkillRunStatusVO.from(chatSkillRunService.get(runId)));
    }

    /**
     * 取消技能执行（SKX-13）。
     *
     * <p>取消是<b>协作式</b>：状态先置 CANCELLED，worker 在下一个阶段边界自查到就停。
     * 已终态的（成功/失败）不会被改 —— 否则一次迟到的取消会把已成功的产物标成取消。</p>
     */
    @SaCheckPermission("conversation:send")
    @PostMapping("/skillRun/{runId}/cancel")
    public R<Boolean> cancelSkillRun(@PathVariable("runId") Long runId) {
        return R.ok(chatSkillRunService.cancel(runId));
    }

    /**
     * 该会话当前活跃的技能执行（A3：刷新页面后恢复进度）。
     *
     * <p>runId 只在提交响应里，前端刷新即丢；后台仍在跑时打开会话要靠本端点把轮询接回来，
     * 否则用户既看不到进度、再发一条又会被互斥拒掉。没有活跃执行时返回 {@code null}。</p>
     */
    @SaCheckPermission("conversation:send")
    @GetMapping("/skillRun/active/{conversationId}")
    public R<SkillRunStatusVO> activeSkillRun(@PathVariable("conversationId") Long conversationId) {
        return R.ok(SkillRunStatusVO.from(chatSkillRunService.active(conversationId)));
    }

    /** 重试上一轮 LLM（仅当最后一条是用户消息，即上轮 LLM 失败时可用）。 */
    @SaCheckPermission("conversation:retry")
    @PostMapping("/retryById/{id}")
    public R<ClarifyConversationDetail> retryById(@PathVariable("id") Long id) {
        return R.ok(requirementClarifyService.retryRound(id));
    }

    /**
     * 编辑已发送的用户消息并重跑（对齐 ChatGPT/DeepSeek/Kimi「编辑消息」交互）。
     *
     * <p>事务内：物理删除目标消息之后的旧回复 → 更新内容 → 从该点重跑一轮 LLM。
     * 仅支持编辑最后一条 user 消息；更早消息返回业务错误。
     * 权限复用 {@code conversation:retry}（编辑=改消息+重跑，与重试同权，避免新增 RBAC 码）。</p>
     */
    @SaCheckPermission("conversation:retry")
    @PostMapping("/editMessageById/{id}/{messageId}")
    public R<ClarifyConversationDetail> editMessage(@PathVariable("id") Long id,
                                                    @PathVariable("messageId") Long messageId,
                                                    @RequestBody ClarifyMessageRequest req) {
        String newContent = req != null ? req.getMessage() : null;
        return R.ok(requirementClarifyService.editMessage(id, messageId, newContent));
    }

    /** 切换到方案澄清模式：置位落库 + 一轮 LLM 基于全量历史产终稿草案/结构化追问；
     *  支持可选 body.message（斜杠命令 /planner 附加文本，先落库进上下文再切）。 */
    @SaCheckPermission("conversation:mode")
    @PostMapping("/toClarifyById/{id}")
    public R<ClarifyConversationDetail> toClarify(@PathVariable("id") Long id,
                                                  @RequestBody(required = false) ClarifyMessageRequest req) {
        String extraMessage = req != null ? req.getMessage() : null;
        return R.ok(requirementClarifyService.switchToClarify(id, extraMessage));
    }

    /** 切回自由对话模式：仅置位，不调用 LLM。 */
    @SaCheckPermission("conversation:mode")
    @PostMapping("/toChatById/{id}")
    public R<ClarifyConversationDetail> toChat(@PathVariable("id") Long id) {
        return R.ok(requirementClarifyService.switchToChat(id));
    }

    /**
     * 会话列表（创建时间倒序，LIMIT 50）。
     *
     * @param kind 会话类型，缺省 {@code REQUIREMENT}；个人工作台传 {@code ASSISTANT}，
     *             两类会话共用存储但读取侧按 kind 分流
     */
    @GetMapping
    public R<List<RequirementConversation>> list(
            @RequestParam(value = "kind", required = false) String kind) {
        return R.ok(requirementClarifyService.listConversations(kind));
    }

    /** 会话详情（含全部消息按 seq 升序）。 */
    @GetMapping("/getById/{id}")
    public R<ClarifyConversationDetail> getById(@PathVariable("id") Long id) {
        return R.ok(requirementClarifyService.detail(id));
    }

    /**
     * 终稿确认：创建任务并回填会话。
     *
     * <p>{@code selectedMessageIds} 为转任务时勾选的会话消息（可空，兼容旧前端）；
     * 仅记录与回溯，不改变终稿组装来源。</p>
     */
    @SaCheckPermission("conversation:finalize")
    @PostMapping("/finalizeById/{id}")
    public R<TaskView> finalizeById(@PathVariable("id") Long id,
                                    @RequestBody(required = false) FinalizeTaskRequest req) {
        return R.ok(requirementClarifyService.finalize(id,
                req == null ? null : req.getSelectedMessageIds()));
    }

    /**
     * 仓库修改意图分析（`G-059`）：只做提示 / 预填 / 澄清，**不创建任务**。
     *
     * <p>低置信 / 多仓库 / 无仓库地址一律返回 `AMBIGUOUS`；LLM 失败降级但不阻断转任务。</p>
     */
    @SaCheckPermission("conversation:finalize")
    @PostMapping("/gitIntentById/{id}")
    public R<GitIntentAssessor.Assessment> gitIntentById(
            @PathVariable("id") Long id,
            @RequestBody(required = false) GitIntentRequest req) {
        return R.ok(gitIntentAssessor.assess(id, req == null ? null : req.getSelectedMessageIds()));
    }

    /**
     * 需求会话级仓库预检（`G-059`）：对意图分析得到的候选仓库做一次 `ls-remote`。
     *
     * <p>只探测白名单内地址（probe 内部 fail-close）；不返回令牌，结果给前端展示，
     * 由用户在「是否修改仓库代码」确认后决定是否继续。</p>
     */
    @SaCheckPermission("conversation:finalize")
    @PostMapping("/gitPreflightById/{id}")
    public R<Map<String, Object>> gitPreflightById(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, String> body) {
        String repoUrl = body == null ? null : body.get("repoUrl");
        RequirementConversation conversation = requireConversation(id);
        Map<String, Object> result =
                gitCredentialProbeService.probe(repoUrl, id, conversation.getOwnerId());
        // G-059：预检结果落会话（不含 token）；finalize 在 decision=YES 时要求 success=true
        try {
            requirementConversationService.updateGitGate(id, null, null,
                    objectMapper.writeValueAsString(result));
        } catch (Exception e) {
            log.warn("仓库预检结果落库失败（不影响本次返回）: conversationId={}, err={}", id, e.getMessage());
        }
        return R.ok(result);
    }

    /**
     * `G-059` 确认是否为「修改仓库代码」任务：YES ⇒ finalize 前必须有成功的预检。
     */
    @SaCheckPermission("conversation:finalize")
    @PostMapping("/gitIntentDecisionById/{id}")
    public R<Void> gitIntentDecisionById(
            @PathVariable("id") Long id,
            @RequestBody Map<String, String> body) {
        String raw = body.get("decision");
        String decision = raw == null ? "" : raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (!"YES".equals(decision) && !"NO".equals(decision)) {
            throw new BizException("decision 只能是 YES / NO");
        }
        RequirementConversation conversation = requireConversation(id);
        String repoUrl = "YES".equals(decision) ? body.get("repoUrl") : null;
        requirementConversationService.updateGitGate(id, decision, repoUrl, null);
        if ("YES".equals(decision)) {
            // 用户默认凭据物化为会话绑定，供 clone / 建分支按会话解析
            gitCredentialBindingService.ensureConversationBinding(
                    id, conversation.getOwnerId(), repoUrl);
        }
        return R.ok();
    }

    /**
     * 绑定会话级 Git 凭证（`G-060`）：token 只走请求体，不落消息、不回显。
     *
     * <p>{@code saveAsDefault=true} 时同时保存为该用户的默认凭据（按 owner + repo 复用）。</p>
     */
    @SaCheckPermission("conversation:finalize")
    @PostMapping("/gitCredentialBindById/{id}")
    public R<Map<String, Object>> gitCredentialBindById(
            @PathVariable("id") Long id,
            @RequestBody Map<String, String> body) {
        RequirementConversation conversation = requireConversation(id);
        boolean saveAsDefault = Boolean.parseBoolean(String.valueOf(body.get("saveAsDefault")));
        GitCredentialBindingService.Bound bound = gitCredentialBindingService.bindConversation(
                id, conversation.getOwnerId(), body.get("repoUrl"),
                body.get("username"), body.get("token"), saveAsDefault);
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("ok", true);
        data.put("authMode", bound.authMode());
        data.put("username", bound.username() == null ? "" : bound.username());
        return R.ok(data);
    }

    /** 解除会话级绑定（不动用户默认凭据）。 */
    @SaCheckPermission("conversation:finalize")
    @PostMapping("/gitCredentialUnbindById/{id}")
    public R<Void> gitCredentialUnbindById(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, String> body) {
        requireConversation(id);
        gitCredentialBindingService.unbindConversation(id, body == null ? null : body.get("repoUrl"));
        return R.ok();
    }

    /** GT-14-F2：会话绑定项目工作区（唯一写点；三条 fail-close 校验在服务层，仅要求登录）。 */
    @PutMapping("/{id}/workspace")
    public R<Void> bindWorkspace(
            @PathVariable("id") Long id,
            @Valid @RequestBody BindConversationWorkspaceRequest req) {
        requirementConversationService.bindWorkspace(id, req.getWorkspaceId());
        return R.ok();
    }

    private RequirementConversation requireConversation(Long id) {
        RequirementConversation conversation = requirementConversationService.getById(id);
        if (conversation == null) {
            throw new BizException("会话不存在: conversationId=" + id);
        }
        return conversation;
    }

    /** 重新生成：FINALIZED 会话原任务已删除时，复用终稿重建任务并回填。 */
    @SaCheckPermission("conversation:regenerate")
    @PostMapping("/regenerateById/{id}")
    public R<TaskView> regenerateById(@PathVariable("id") Long id) {
        return R.ok(requirementClarifyService.regenerate(id));
    }

    /** 放弃会话。 */
    @SaCheckPermission("conversation:abandon")
    @PostMapping("/abandonById/{id}")
    public R<Void> abandonById(@PathVariable("id") Long id) {
        requirementClarifyService.abandon(id);
        return R.ok(null);
    }

    /** 删除已放弃会话：仅 ABANDONED 可删（软删，列表自动隐藏；ACTIVE/FINALIZED 拒绝）。 */
    @SaCheckPermission("conversation:delete")
    @PostMapping("/deleteById/{id}")
    public R<Void> deleteById(@PathVariable("id") Long id) {
        requirementClarifyService.delete(id);
        return R.ok(null);
    }
}
