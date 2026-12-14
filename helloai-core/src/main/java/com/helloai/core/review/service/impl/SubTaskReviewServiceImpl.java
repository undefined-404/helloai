package com.helloai.core.review.service.impl;

import com.helloai.common.config.AgentDispatchProperties;
import com.helloai.common.config.ReviewProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentEventType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.ReviewResult;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.core.agent.event.AgentEventContextResolver;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.quality.service.AgentQualityProfileService;
import com.helloai.core.agent.service.ExecutionCommandService;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.runtime.git.GitBoundarySyncService;
import com.helloai.core.agent.runtime.git.GitDispatchPayload;
import com.helloai.core.agent.runtime.git.GitRemoteGateway;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ConversationService;
import com.helloai.core.review.picker.ReviewerPicker;
import com.helloai.core.review.ReviewLockTtlResolver;
import com.helloai.core.review.service.SubTaskReviewService;
import com.helloai.core.review.support.ReviewChannel;
import com.helloai.core.review.support.ReviewCoverageParser;
import com.helloai.core.review.support.ReviewEvidenceAssembler;
import com.helloai.core.review.support.ReviewEvidenceUnavailability;
import com.helloai.core.review.support.ReviewEvidenceView;
import com.helloai.core.review.support.ReviewExecutionEngine;
import com.helloai.core.agent.quality.gate.GateDecision;
import com.helloai.core.review.support.VerdictParser;
import com.helloai.core.review.support.ReviewVerdictValidator;
import com.helloai.core.review.support.ReviewSpecGuard;
import com.helloai.core.shared.event.SubTaskSubmittedForReviewEvent;
import com.helloai.core.shared.util.VerificationFence;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.policy.TaskAgentPolicy;
import com.helloai.core.review.quality.RepeatedFailureGate;
import com.helloai.core.review.service.ReviewService;
import com.helloai.core.review.service.ReviewVerificationService;
import com.helloai.common.constant.ManualInterventionReasons;
import com.helloai.core.task.service.DeliveryStateService;
import com.helloai.core.task.service.SubTaskDispatchService;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * 子任务 LLM 自动核验服务实现（内循环核验门控）。
 *
 * <p>入口 {@link #reviewSubTask(Long, Long)}：读取子任务 title/content/deliverable/acceptance
 * + 执行产出（context.lastExecution.output），由 {@link ReviewExecutionEngine}
 * 渲染核验 Prompt 并经平台内 LLM 判定：</p>
 * <ul>
 *     <li>通过 → {@link SubTaskService#complete}（REVIEW→DONE，触发隐式评分与下游解锁）</li>
 *     <li>不通过 → {@link SubTaskService#rework}（REVIEW→REWORK，核验意见写入 context），
 *         并对 API_KEY_LLM 执行者重新下发执行命令闭合返工链</li>
 *     <li>LLM 调用失败/超时/输出不可解析 → <b>不改状态</b>，子任务停留 REVIEW 等人工兜底</li>
 * </ul>
 *
 * <p>触发点：{@code ExecutionResultHandler} 成功提交（→REVIEW）后发布
 * {@link SubTaskSubmittedForReviewEvent}，本类以 AFTER_COMMIT + @Async 异步消费，
 * 核验 LLM 调用不阻塞结果回报事务。</p>
 *
 * <p>防重：核验前检查当前状态仍为 REVIEW；reworkCount 达
 * {@code helloai.dispatch.auto-review-max-rework}（默认 3）后停留 REVIEW 等人工，
 * 不再自动打回，避免"执行→驳回→重执行"无限循环。</p>
 *
 * <p><b>§7.8 类规模拆分评审结论</b>：本类经四轮剥离后仍为
 * 核验编排强内聚汇聚点，按 §7.8 选项二书面声明不继续拆分：</p>
 * <ul>
 *     <li>已剥离：§6.136 解析器/证据装配（VerdictParser / ReviewEvidenceAssembler）、
 *         §6.142 选取职责（ReviewerPicker）、本轮执行与抽检
 *         （ReviewExecutionEngine / ReviewRecheckExecutor）；</li>
 *     <li>剩余职责：L1/L2/L3 三入口 + 防双审互斥锁 + 状态机编排（返工上限/能力与
 *         证据预检/双审共识）+ 判定落地（complete/rework/落库/timeline/返工命令）；</li>
 *     <li>不拆理由：三入口共享同一把锁与状态机决策，判定落地与编排共享 verdict 流转；
 *         继续拆分将导致依赖搬家与跨类内部状态共享，行为验证面扩大且无独立可测职责可剥。</li>
 * </ul>
 */
@Slf4j
@Service
public class SubTaskReviewServiceImpl implements SubTaskReviewService {

    /** §6.82 批次 D：核验互斥锁（防 L1/L2/L3 三路并发双审），key = review:lock:{subTaskId}
     *  （v1.2 §阶段1：setIfAbsent 自旋锁迁 Redisson RLock，key 不变兼容存量） */
    private static final String REVIEW_LOCK_PREFIX = "review:lock:";

    /**
     * 核验通过的评分下限（MED-2）。
     *
     * <p>与评审 prompt 的明规则同源：`prompts/subtask-review.md`「score 为 1~5 整数…
     * <b>pass=true 时 score 不低于 3</b>」。此前代码不校验该一致性 ⇒ 矛盾评分被放行，
     * 现作为拒收门限（{@code pass=true 且 score < 本值} ⇒ 结论不可用，转人工）。</p>
     */
    private static final int MIN_PASS_SCORE = 3;

    /** 判定不可采信：静态校验命中逻辑矛盾。 */
    private static final String INCONCLUSIVE_REASON_VERDICT_INVALID = "review_verdict_invalid";

    /** 判定不可采信：驳回侧证据不可得（平台注入缺口，不得消耗返工预算）。 */
    private static final String INCONCLUSIVE_REASON_EVIDENCE_UNAVAILABLE = "review_evidence_unavailable";

    /**
     * 判定不可采信：通过侧视觉证据不可得（`VU-6b`）——受审产物含图片但 reviewer 看不到，
     * 判定却是通过。
     *
     * <p><b>为什么不复用 {@link #INCONCLUSIVE_REASON_EVIDENCE_UNAVAILABLE}</b>：两者处置方向相反。
     * 前者是「平台把证据截断了」⇒ 补证据即可（返工/补注入）；本条是「这个 reviewer 看不了这类
     * 证据」⇒ 换执行者或人工看图。合成一个原因码之后，日志里只剩「证据不可得」，
     * 排障的人会去补证据，而真正该做的是换个能看图的 reviewer。</p>
     */
    private static final String INCONCLUSIVE_REASON_VISUAL_EVIDENCE_UNAVAILABLE =
            "review_visual_evidence_unavailable";

    /**
     * 评审侧写入的 manualIntervention 原因白名单：复核出口（通过/驳回）落库前清理，
     * 避免「标记仍显示等待人工」与「平台已自动接手」自相矛盾。
     *
     * <p>只清评审侧原因；派单侧原因（如 {@code dispatch_skip_execution_dense}）不由评审链路清理，
     * 避免越权改变派单语义。</p>
     */
    private static final Set<String> REVIEW_SIDE_MARKS = Set.of(
            INCONCLUSIVE_REASON_VERDICT_INVALID, INCONCLUSIVE_REASON_EVIDENCE_UNAVAILABLE,
            INCONCLUSIVE_REASON_VISUAL_EVIDENCE_UNAVAILABLE,
            "reviewer_score_inconsistent", "reviewer_disagreement");

    private final SubTaskService subTaskService;
    private final AgentService agentService;
    /** §7.8 拆分：单次核验执行（渲染 Prompt/LLM 调用/对话流双写/判定解析）迁出为独立引擎。 */
    private final ReviewExecutionEngine reviewExecutionEngine;
    private final TaskTimelineService taskTimelineService;
    private final ExecutionCommandService executionCommandService;
    private final AgentDispatchProperties dispatchProperties;
    private final ConversationService conversationService;
    private final ReviewService reviewService;
    /** §6.82 核验互斥锁客户端（v1.2 §阶段1：Redis setIfAbsent 迁 Redisson RLock）。 */
    private final RedissonClient redissonClient;
    /** 核验锁 TTL 解析（`MED-3`）：有效值 = max(配置值, provider 读超时上界 + 余量)。 */
    private final ReviewLockTtlResolver reviewLockTtlResolver;
    private final ReviewEvidenceAssembler reviewEvidenceAssembler;
    private final VerdictParser verdictParser;
    /** §6.142 双审/抽检：选取职责收口（原 pickReviewerAgent 三段私有方法迁出）。 */
    private final ReviewerPicker reviewerPicker;
    /** §6.142 双审/抽检配置（helloai.review.*）。 */
    private final ReviewProperties reviewProperties;
    /** §6.142 双审 Reviewer 维度画像计数增量（best-effort 不阻断主链路）。 */
    private final AgentQualityProfileService agentQualityProfileService;
    /** §6.142 双审并行化：两路核验共享的专用线程池（helloai-start ReviewDualExecutorConfig）。 */
    private final Executor reviewDualExecutor;
    /** 事件记录器（REVIEW_STARTED/APPROVED/REJECTED 埋点；事件 write-only，失败仅告警）。 */
    private final AgentEventRecorder agentEventRecorder;
    /** RM12（B4 Quality Gate 泛化）：重复失败判定闸门（判定收口；事件/死信处置仍在本类）。 */
    private final RepeatedFailureGate repeatedFailureGate;
    /** `GT-8`/`GT-12B`：审核通过后的合并 + 发布唯一出口（失败挂人工标记，不阻断审核结论）。 */
    private final GitBoundarySyncService gitBoundarySyncService;

    /** `GT-6②`：reviewer 通过前的确定性复验（声明了 acceptanceCommand 才执行）。 */
    private final ReviewVerificationService reviewVerificationService;

    /** `GT-6②` 第三问：提交 diff 的路径级规范命中检查（敏感文件 / 构建产物）。 */
    private final ReviewSpecGuard reviewSpecGuard;

    /**
     * `GT-6`：审计基线（{@code task.context.gitAuditBase}）的写回通道。
     *
     * <p><b>为什么要在这里注入 task 域服务</b>：审计基线属 {@code task.context}，写它必须走
     * task 域的入口（CODE_STYLE §7.1 跨域禁直捅 Mapper）。依赖方向 {@code review(1) > task(2)}
     * 允许本域依赖 task 域；`SubTaskService` 本来就来自同一域。</p>
     */
    private final TaskService taskService;

    /** 交付状态轴写口（`GT-15`）：审核通过后按 git 收口结果推进交付状态。 */
    private final DeliveryStateService deliveryStateService;

    /**
     * 显式全参构造器（绕开 Lombok {@code @RequiredArgsConstructor} 在
     * IDE 增量编译里漏抓新增 final 字段的坑：显式列为 Spring DI 唯一依据）。
     */
    @Autowired
    public SubTaskReviewServiceImpl(SubTaskService subTaskService,
                                    AgentService agentService,
                                    ReviewExecutionEngine reviewExecutionEngine,
                                    TaskTimelineService taskTimelineService,
                                    ExecutionCommandService executionCommandService,
                                    AgentDispatchProperties dispatchProperties,
                                    ConversationService conversationService,
                                    ReviewService reviewService,
                                    RedissonClient redissonClient,
                                    ReviewLockTtlResolver reviewLockTtlResolver,
                                    ReviewEvidenceAssembler reviewEvidenceAssembler,
                                    VerdictParser verdictParser,
                                    ReviewerPicker reviewerPicker,
                                    ReviewProperties reviewProperties,
                                    AgentQualityProfileService agentQualityProfileService,
                                    @Qualifier("reviewDualExecutor") Executor reviewDualExecutor,
                                    AgentEventRecorder agentEventRecorder,
                                    RepeatedFailureGate repeatedFailureGate,
                                GitBoundarySyncService gitBoundarySyncService,
                                ReviewVerificationService reviewVerificationService,
                                ReviewSpecGuard reviewSpecGuard,
                                TaskService taskService,
                                DeliveryStateService deliveryStateService) {
        this.subTaskService = subTaskService;
        this.agentService = agentService;
        this.reviewExecutionEngine = reviewExecutionEngine;
        this.taskTimelineService = taskTimelineService;
        this.executionCommandService = executionCommandService;
        this.dispatchProperties = dispatchProperties;
        this.conversationService = conversationService;
        this.reviewService = reviewService;
        this.redissonClient = redissonClient;
        this.reviewLockTtlResolver = reviewLockTtlResolver;
        this.reviewEvidenceAssembler = reviewEvidenceAssembler;
        this.verdictParser = verdictParser;
        this.reviewerPicker = reviewerPicker;
        this.reviewProperties = reviewProperties;
        this.agentQualityProfileService = agentQualityProfileService;
        this.reviewDualExecutor = reviewDualExecutor;
        this.agentEventRecorder = agentEventRecorder;
        this.repeatedFailureGate = repeatedFailureGate;
        this.gitBoundarySyncService = gitBoundarySyncService;
        this.reviewVerificationService = reviewVerificationService;
        this.reviewSpecGuard = reviewSpecGuard;
        this.taskService = taskService;
        this.deliveryStateService = deliveryStateService;
    }

    /** AFTER_COMMIT 异步监听：结果回报事务提交后触发自动核验。 */
    @Override
    @Async("appEventExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSubmittedForReview(SubTaskSubmittedForReviewEvent event) {
        if (!dispatchProperties.isAutoReviewEnabled()) {
            log.debug("自动核验未启用，子任务停留 REVIEW 等人工: subTaskId={}", event.getSubTaskId());
            return;
        }
        try {
            reviewSubTask(event.getSubTaskId(), event.getExecutorAgentId());
        } catch (Exception e) {
            log.warn("自动核验异常，子任务停留 REVIEW 等人工兜底: subTaskId={}, err={}",
                    event.getSubTaskId(), e.getMessage());
        }
    }

    /**
     * REVIEW 孤儿兜底扫描：当 AFTER_COMMIT 事件链因线程池 / 序列化丢失时，
     * 基于 DB 状态的定期扫描作为二次确保。
     *
     * <p>扫描间隔可通过 {@code helloai.dispatch.review-orphan-scan-interval-ms} 配置（默认 30s），
     * 扫描阈值通过 {@code helloai.dispatch.review-orphan-threshold-seconds} 配置（默认 60s），
     * 表示子任务进入 REVIEW 超过该时间<b>且未被标记人工介入</b>时才触发兜底核验
     * （候选口径见 {@link SubTaskReviewService#scanReviewOrphans()}：只查状态 + 时间 + 无人工介入标记，
     * <b>不查 {@code review_record}</b>）。</p>
     */
    @Override
    @Scheduled(fixedDelayString = "${helloai.dispatch.review-orphan-scan-interval-ms:30000}")
    public void scanReviewOrphans() {
        if (!dispatchProperties.isAutoReviewEnabled()) {
            return;
        }
        int threshold = dispatchProperties.getReviewOrphanThresholdSeconds() > 0
                ? dispatchProperties.getReviewOrphanThresholdSeconds() : 60;
        int batchSize = dispatchProperties.getReviewOrphanBatchSize() > 0
                ? dispatchProperties.getReviewOrphanBatchSize() : 10;

        List<SubTaskView> orphans = subTaskService.listReviewOrphanViews(threshold, batchSize);
        if (orphans.isEmpty()) {
            return;
        }
        log.info("REVIEW 孤儿扫描发现 {} 条候选: threshold={}s, batchSize={}",
                orphans.size(), threshold, batchSize);
        for (SubTaskView st : orphans) {
            try {
                reviewSubTask(st.id(), st.assignedAgentId());
            } catch (Exception e) {
                log.warn("REVIEW 孤儿兜底核验异常: subTaskId={}, err={}", st.id(), e.getMessage());
            }
        }
    }

    /**
     * 对指定子任务执行一次 LLM 自动核验。
     *
     * <p>不加类级事务：LLM 调用耗时较长；complete/rework 各自内部事务原子提交，
     * 判定失败/不可解析时不改状态（子任务停留 REVIEW）。</p>
     *
     * <p>§6.82 批次 D 防双审互斥锁：L1 AFTER_COMMIT 事件 / L2 MQ consumer / L3 孤儿扫描
     * 三路可能并发触发同一子任务核验，Redisson RLock 保证 LLM 调用窗口内仅一路进入
     * （其他路直接跳过），显式 leaseTime 兜底崩溃残留，finally isHeldByCurrentThread
     * 防御释放（v1.2 §阶段1：setIfAbsent + 无条件 delete 迁 RLock，修掉锁过期被接管后
     * 误删他人锁的窗口）。</p>
     */
    @Override
    public void reviewSubTask(Long subTaskId, Long executorAgentId) {
        if (subTaskId == null) {
            log.debug("自动核验跳过：subTaskId 为空");
            return;
        }
        RLock lock = redissonClient.getLock(REVIEW_LOCK_PREFIX + subTaskId);
        try {
            // waitTime=0 保持"抢占失败即跳过"语义；显式 leaseTime 禁看门狗，TTL 兜底口径与旧 setIfAbsent 一致。
            // ★MED-3：TTL 改由 ReviewLockTtlResolver 提供「有效值」——
            //   = max(helloai.review.lock-ttl-seconds, 各 provider 读超时最大值 × 调用次数 + 余量)。
            //   原硬编码 120s < 读超时（默认 180s / dev 档 600s）⇒ 单审可跑到读超时才结束，
            //   而锁已过期，留出并发核验窗口（重复 review_record / 画像重复计数）。
            //   调用次数 = 1，或 2（helloai.review.unparseable-retry-enabled 开启时的即时重试）。
            boolean locked = lock.tryLock(0, reviewLockTtlResolver.effectiveTtlSeconds(), TimeUnit.SECONDS);
            if (!locked) {
                log.debug("自动核验跳过：已有核验进行中（防双审）, subTaskId={}", subTaskId);
                return;
            }
            try {
                doReview(subTaskId, executorAgentId);
            } finally {
                // isHeldByCurrentThread 防御：锁已过期被他人接管时，本线程不得释放他人持有的锁
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("自动核验锁获取中断，子任务停留 REVIEW 等兜底: subTaskId={}", subTaskId);
        }
    }

    /** 核验主体（互斥锁内执行，入口见 {@link #reviewSubTask(Long, Long)}）。 */
    private void doReview(Long subTaskId, Long executorAgentId) {
        SubTaskView subTask = subTaskService.getView(subTaskId);
        if (subTask == null) {
            log.warn("自动核验跳过：子任务不存在, subTaskId={}", subTaskId);
            return;
        }
        // 防重：状态必须仍为 REVIEW（可能已被人工审查推进）
        if (subTask.status() != SubTaskStatus.REVIEW) {
            log.debug("自动核验跳过：状态非 REVIEW, subTaskId={}, status={}", subTaskId, subTask.status());
            return;
        }
        // 返工次数上限：达上限后停留 REVIEW 等人工，不再自动打回
        int reworkCount = subTask.reworkCount() != null ? subTask.reworkCount() : 0;
        int maxRework = dispatchProperties.getAutoReviewMaxRework();
        if (maxRework > 0 && reworkCount >= maxRework) {
            log.warn("自动核验跳过：返工已达上限, subTaskId={}, reworkCount={}, max={}",
                    subTaskId, reworkCount, maxRework);
            taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                    TimelineEventCode.SUB_TASK_AUTO_REVIEW_SKIP_MAX_REWORK.code(), AgentRole.REVIEWER, null,
                    Map.of("reworkCount", reworkCount, "maxRework", maxRework));
            // 核验返工熔断显式入死信：与调度维度 sub_task_dead_letter 对称，
            // 时序图 DLQ 泳道可见"熔断 → 人工打捞"，回调链路清晰
            taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                    TimelineEventCode.SUB_TASK_REVIEW_DEAD_LETTER.code(), AgentRole.SYSTEM, null,
                    Map.of("reason", "rework_limit_exceeded",
                            "reworkCount", reworkCount, "maxRework", maxRework));
            // 状态真正转入 DEAD_LETTER 死信池（REVIEW → DEAD_LETTER，状态机已放行）：
            // 前端"死信待人工"筛选/死信池菜单据此可见，不再伪装成"审查中"卡死；
            // 人工可通过死信重派（ASSIGNED）/人工介入面板（DONE/REWORK）打捞。
            // changeStatus 副作用已核：outbox 无消费者、inbox 默认分支不通知、
            // agent 不变不触发 handover，与调度维度熔断行为一致。
            subTaskService.changeStatus(subTaskId, SubTaskStatus.DEAD_LETTER, null);
            // §6.52 人工介入标记：前端据此展示"人工介入"面板（用户选 agent 驳回改派 / 直接通过）
            subTaskService.markManualIntervention(subTaskId, TimelineEventCode.REWORK_LIMIT.code(),
                    Map.of("reworkCount", reworkCount, "maxRework", maxRework));
            // 对话流留痕：终态分支与核验正常路径一样在对话流可见，
            // 避免「对话流断档、时间线继续」导致用户看到两边对不上
            recordReviewSkipConversation(subTaskId, null,
                    "自动核验跳过：返工已达上限（reason=rework_limit_exceeded，reworkCount=" + reworkCount
                            + "，maxRework=" + maxRework + "）；子任务已转入死信池，"
                            + "等待人工处置（人工通过 / 改派执行者 / 人工驳回）。",
                    TimelineEventCode.SUBTASK_REVIEW_SKIP_MAX_REWORK.code());
            return;
        }

        // 执行密集 × 无本机能力提交者：**只观测，不阻断**（★ 修正）。
        // 历史做法是「跳过自动核验 + 标记人工介入 + return」，理由是「核验 LLM 无法辨别幻觉证据」。
        // 实测证明这条护栏会必然卡死：子任务 2114355728453206020「字数与合规机器终检」的
        // content 里「对定稿执行脚本化终检」命中旧词条「执行脚本」被判执行密集；提交者
        // inner-MiniMax-M3 是 API_KEY_LLM + supportsMCP=false ⇒ 判无本机能力 ⇒ 跳过核验。
        // 而该轮执行是 3 次 internal_run_in_sandbox 实测（exitCode=0 / truncated=false）、
        // 附件已物化 8747B、验收项逐字对上——恰恰是最该被机器核验放行的一类，却成了唯一被拦的。
        // 真正的防线是紧邻的证据硬检查（ReviewEvidenceAssembler：执行密集任务无可读物化附件
        // 一律 fail-close，且带物化竞态补偿等待），能力闸在此处是错位复刻——判的是「能不能接」
        // （派发侧语义），而非「证据够不够」（核验侧语义），且比证据闸更早返回、更硬。
        // 故降级为「只记日志」：保留排障可见性，不再改状态、不再吞掉核验。
        // 另注：「无本机能力」≠「无执行能力」——内部 LLM 可经 internal_run_in_sandbox（OpenSandbox）
        // 执行命令，判据口径的彻底修订属独立改造（需同时拆分「沙箱可做 / 必须本机」两档信号）。
        Long submitterId = executorAgentId != null ? executorAgentId : subTask.assignedAgentId();
        if (dispatchProperties.isFallbackSkipExecutionDense()
                && SubTaskDispatchService.isExecutionDense(subTask)
                && submitterId != null) {
            AgentProfileSnapshot submitter = agentService.getProfileById(submitterId);
            if (submitter != null && !submitter.localExecutionCapable()) {
                log.warn("核验观测：执行密集任务由无本机能力 Agent 提交——仍照常核验（证据闸为真正防线）, "
                        + "subTaskId={}, submitterAgentId={}", subTaskId, submitterId);
            }
        }

        //  证据硬检查（承 预检之后）：声称的交付物必须有物化附件/可读产出支撑。
        // 无任何产出本体（output 与附件皆空）或执行密集任务无可读物化附件时，
        // 跳过自动核验并打人工介入标记——杜绝"编造文字证据也能过初筛"（trae 1923）
        ReviewEvidenceAssembler.EvidenceCheckResult evidence = reviewEvidenceAssembler.checkEvidence(subTask);
        if (!evidence.ok()) {
            log.warn("自动核验跳过：无产出证据支撑, subTaskId={}, reason={}", subTaskId, evidence.reason());
            taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                    TimelineEventCode.SUB_TASK_REVIEW_SKIP_NO_EVIDENCE.code(), AgentRole.REVIEWER, submitterId,
                    Map.of("reason", evidence.reason(), "submitterAgentId", submitterId,
                            "attachmentCount", evidence.attachmentCount(),
                            "outputPresent", evidence.outputPresent()));
            subTaskService.markManualIntervention(subTaskId, TimelineEventCode.REVIEW_SKIP_NO_EVIDENCE.code(),
                    Map.of("reason", evidence.reason(), "submitterAgentId", submitterId,
                            "attachmentCount", evidence.attachmentCount(),
                            "outputPresent", evidence.outputPresent()));
            recordReviewSkipConversation(subTaskId, submitterId,
                    "自动核验跳过：无产出证据支撑（reason=" + evidence.reason()
                            + "，attachmentCount=" + evidence.attachmentCount()
                            + "，outputPresent=" + evidence.outputPresent() + "）；"
                            + "已标记人工介入，等待人工核验处置。",
                    TimelineEventCode.SUBTASK_REVIEW_SKIP_NO_EVIDENCE.code());
            return;
        }

        // REVIEW_STARTED（Run 级事件 turn=0/step=0）。
        // 已过返工上限/能力预检/证据硬检查，正式进入核验；审核者此刻尚未选出，agentId 留空
        // ★GT-12A：核验之前必须把平台工作区前进到远端任务分支。
        // 外部 agent 的提交只在远端、平台侧无副本；缺这一步时 reviewer 看到的是旧基线，
        // 结论会是「一行没改 / 这条没做」——看起来完全像 agent 没干活，且不报错，极难归因。
        // 前进失败（工作区脏 / 远端不可达）不在此阻断核验：那会把「代码没取回来」
        // 变成「核验没跑」，而后者更难发现。此处只记事件，让时间线上明确显示基线未刷新。
        advanceWorkspaceQuietly(subTask.taskId(), subTaskId, submitterId);
        try {
            agentEventRecorder.record(
                    AgentEventContextResolver.resolveRunId(subTask.taskId()),
                    subTask.taskId(), subTaskId, 0, 0,
                    AgentEventType.REVIEW_STARTED, null,
                    VerdictParser.safeMap("submitterAgentId", submitterId));
        } catch (Exception e) {
            log.warn("Agent 事件记录失败（事件 write-only，降级不阻断主链路）: type={}, subTaskId={}, err={}",
                    AgentEventType.REVIEW_STARTED, subTaskId, e.getMessage());
        }

        // GT-9：reviewer 执行前先把外部分支取回到 exec 副本；否则 reviewer 只看 /workspace/repo。
        if (!prepareExternalExecutorBranchForReview(subTask, submitterId)) {
            taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                    TimelineEventCode.GIT_WORKSPACE_ADVANCE_FAILED.code(), AgentRole.SYSTEM, submitterId,
                    Map.of("reason", "external_executor_branch_not_ready",
                            "message", "外部执行者分支在 review 等待窗口内仍未推进，本轮 review 延后"));
            return;
        }

        // §6.142 双审入口：difficulty=HIGH 且未指定 reviewerAgentId 时优先双审；
        // 候选不足 2 个降级单审（timeline 观测降级），关闭开关走既有单审链路
        if (reviewProperties.isDualReviewEnabled()
                && reviewerPicker.isDualReviewRequired(subTask.taskId())) {
            List<AgentProfileSnapshot> pair = reviewerPicker.pickDual(subTask);
            if (pair.size() == 2) {
                doDualReview(subTask, executorAgentId, pair.get(0), pair.get(1));
                return;
            }
            log.warn("双审候选不足，降级单审: subTaskId={}, available={}", subTaskId, pair.size());
            taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                    TimelineEventCode.SUB_TASK_DUAL_REVIEW_DEGRADED.code(), AgentRole.REVIEWER, null,
                    Map.of("reason", "insufficient_reviewer_candidates", "available", pair.size()));
        }

        AgentProfileSnapshot reviewer = reviewerPicker.pickSingle(subTask);
        if (reviewer == null) {
            log.warn("自动核验跳过：无可用平台内核验 Agent（REVIEWER/PLANNER 且 API_KEY_LLM），"
                    + "子任务停留 REVIEW 等人工: subTaskId={}", subTaskId);
            return;
        }

        ReviewExecutionEngine.ExecutionOutcome outcome = reviewExecutionEngine.execute(subTask, reviewer);
        if (outcome.verdict() == null) {
            return;
        }
        // `RV-2`：BLOCK 级 finding（驳回却给满分）⇒ INCONCLUSIVE，停 REVIEW 转人工，不返工
        if (outcome.inconclusive()) {
            markInconclusive(subTask, reviewer.id(), ReviewChannel.SINGLE, outcome);
            return;
        }
        applyVerdict(subTask, executorAgentId, reviewer, outcome.verdict());
    }

    /** 判定落地：对话流结果文本 + 按判定走既有通过/驳回链（单审默认链路）。 */
    private void applyVerdict(SubTaskView subTask, Long executorAgentId, AgentProfileSnapshot reviewer, ReviewVerdict verdict) {
        applyVerdict(subTask, executorAgentId, reviewer, verdict, ReviewChannel.SINGLE, null);
    }

    /**
     * 判定落地：对话流结果文本 + 按判定走既有通过/驳回链（单审/双审共识共用）。
     *
     * @param channel          链路来源（SINGLE/DUAL），决定结果消息类型
     * @param consensusSummary 双审共识摘要（首部附加行，双审才有；单审传 null）
     */
    private void applyVerdict(SubTaskView subTask, Long executorAgentId, AgentProfileSnapshot reviewer, ReviewVerdict verdict,
                              ReviewChannel channel, String consensusSummary) {
        Long subTaskId = subTask.id();
        // 对话流：审核结果（通过/驳回 + 评分 + 问题）以可读文本单独落库，
        // 与 verdict JSON 原文互补，方便前端直接展示结论；双审附加共识摘要行
        try {
            String resultText = VerdictParser.formatReviewResult(verdict);
            if (consensusSummary != null && !consensusSummary.isBlank()) {
                resultText = consensusSummary + "\n\n" + resultText;
            }
            conversationService.addMessage(subTaskId, reviewer.id(),
                    "assistant", "agent", resultText, channel.toolName("result"));
        } catch (Exception e) {
            log.warn("核验结果对话流写入失败（不阻断核验）: subTaskId={}, err={}", subTaskId, e.getMessage());
        }

        // MED-2：核验结论自相矛盾拒收。
        // prompt 明规则「pass=true 时 score 不低于 3」（prompts/subtask-review.md:87），
        // 但此前代码无条件接受 pass=true ⇒ 矛盾评分（pass=true/score=1）被直接放行，
        // 等于把「评审太宽容」这个本该被纠正的信号当成有效判定。
        // 现按既有「不可判定」口径处理（同双审分歧）：不改状态、停 REVIEW、转人工。
        int passScore = verdict.getScore() != null ? verdict.getScore() : 0;
        if (Boolean.TRUE.equals(verdict.getPass()) && passScore < MIN_PASS_SCORE) {
            clearReviewSideMark(subTask);
            subTaskService.markManualIntervention(subTaskId, "reviewer_score_inconsistent",
                    new HashMap<>(Map.of(
                            "score", passScore,
                            "minPassScore", MIN_PASS_SCORE,
                            "channel", channel != null ? channel.name() : "",
                            "reviewerAgentId", reviewer.id())));
            log.warn("核验结论自相矛盾（pass=true 但 score={} < {}），停 REVIEW 转人工: subTaskId={}, reviewerAgentId={}",
                    passScore, MIN_PASS_SCORE, subTaskId, reviewer.id());
            taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                    TimelineEventCode.SUB_TASK_REVIEW_SCORE_INCONSISTENT.code(), AgentRole.REVIEWER, reviewer.id(),
                    VerdictParser.safeMap("score", passScore, "minPassScore", MIN_PASS_SCORE,
                            "comment", verdict.getComment()));
            return;
        }

        if (Boolean.TRUE.equals(verdict.getPass())) {
            // `GT-6②`：模型判通过后，用同一提交复跑声明的验收命令。命令失败 ⇒ 结论与确定性
            // 证据冲突，落 INCONCLUSIVE 转人工；未声明 / 环境不可用 ⇒ 不阻断（沿用验收机语义）。
            // GT-9：外部 agent 的提交只在远端；复验/规范守卫前先把它取回 exec 副本并更新工作区。
            // 取回失败 → 跳过确定性检查（避免把「文件还没取回」判成代码不合格）。
            boolean deterministicChecksReady =
                    prepareExternalExecutorBranchForReview(subTask, executorAgentId);
            ReviewVerificationService.Outcome verification = !deterministicChecksReady || reviewVerificationService == null
                    ? null : reviewVerificationService.verify(subTask);
            if (verification != null && verification.blocksPass()) {
                markVerificationInconclusive(subTask, reviewer, channel, verdict, verification);
                return;
            }
            // `GT-6②` 第三问：路径级规范命中（敏感文件 / 构建产物）。未声明 gitDispatch /
            // 工作区缺失 / diff 截断一律降级不阻断；只有命中禁区才拦。
            ReviewSpecGuard.Outcome spec = !deterministicChecksReady || reviewSpecGuard == null
                    ? null : reviewSpecGuard.verify(subTask);
            if (spec != null && spec.violated()) {
                markSpecViolation(subTask, reviewer, channel, verdict, spec);
                return;
            }
            clearReviewSideMark(subTask);
            subTaskService.complete(subTaskId);
            // ★GT-8 + GT-12B 的唯一闸门：DONE 已落库，此刻才允许把执行者分支合进任务分支并发布。
            // 顺序不可颠倒、也不能前移到「执行方说做完了」——那会让未过审代码立刻进
            // helloai/t{taskId} 并被推上远端，下游 agent clone 即得，审核退化成事后追认，且不报错。
            syncGitBoundary(subTask, reviewer.id());
            recordAutoReviewQuietly(subTask, reviewer.id(), ReviewResult.APPROVED, verdict);
            taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                    TimelineEventCode.SUB_TASK_AUTO_REVIEW_PASSED.code(), AgentRole.REVIEWER, reviewer.id(),
                    // TD-5 验收③：payload 补 acceptanceKind（REVIEWED kind 子任务
                    // 审查逐条可见）+ analysis（逐条对照验收标准的核验分析），仅增强观测不改变判定
                    VerdictParser.safeMap("score", verdict.getScore(), "comment", verdict.getComment(),
                            "acceptanceKind", subTask.acceptanceKind() == null ? null
                                    : subTask.acceptanceKind().name(),
                            "analysis", verdict.getAnalysis()));
            log.info("自动核验通过: subTaskId={}, reviewerAgentId={}, score={}",
                    subTaskId, reviewer.id(), verdict.getScore());
            recordReviewEventSafely(subTask, reviewer.id(), AgentEventType.REVIEW_APPROVED, verdict, channel);
        } else {
            clearReviewSideMark(subTask);
            rejectAndRework(subTask, executorAgentId, reviewer.id(), verdict);
            recordReviewEventSafely(subTask, reviewer.id(), AgentEventType.REVIEW_REJECTED, verdict, channel);
        }
    }

    /**
     * `GT-12A`：核验前把平台工作区前进到远端任务分支（best-effort，不阻断核验）。
     *
     * <p><b>为什么失败只记事件、不 return</b>：核验本身对「代码是旧的」这件事是<b>无感</b>的——
     * 它会照常给出结论，只是结论基于旧代码。若这里 return，症状从「结论基于旧代码」变成
     * 「核验根本没跑、子任务停在 REVIEW」，后者更难归因，也更容易被误当成平台卡死。
     * 故失败必须留下<b>一条能被看见的事件</b>（含原因），让读时间线的人知道这份结论的基线没刷新。</p>
     *
     * <p><b>为什么必须是同步调用</b>：核验读工作区就在接下来几行；异步前进等于让核验与
     * 「工作区正在被改写」并发，而 {@code WorktreeSnapshot} 读到的是中间态（`GT-0` ② 已证：
     * 那份快照看起来完全合法，只是偏短）。</p>
     *
     * <p><b>★前进成功后必须把新 HEAD 记成审计基线（`GT-6`）</b>：审计工具的 {@code base}
     * 留空时取 {@code HEAD}，而 {@code HEAD} 会在下一个子任务合进来后前移——那时再算
     * 「相对 HEAD 的改动」，得到的是<b>本子任务的提交被当成基线</b>、差异恒为空（看起来像
     * 「一行没改」）。记账值冻结在前进那一刻，才是 reviewer 真正看到的那份代码。
     * 写回走 {@code updateContextInNewTx}（该入口的注释写明「审计写点专用」）：
     * 基线是审计数据，不该随核验事务回滚。</p>
     */
    /**
     * `GT-9`：外部 CLI agent 的提交只在远端，review 前取回到 exec 副本。
     *
     * @return true = 可以跑确定性检查（内部执行者 / 非 git / 取回成功）；
     *         false = 外部分支取回失败，跳过复验与规范守卫，避免把「没取回来」判成代码错
     */
    private boolean prepareExternalExecutorBranchForReview(SubTaskView subTask, Long executorAgentId) {
        if (subTask == null || subTask.id() == null || executorAgentId == null || subTask.context() == null) {
            return true;
        }
        // 勘察类子任务没有 acceptanceCommand，不会跑确定性复验；不为它等待分支推进。
        AcceptanceCommand command = AcceptanceCommand.parse(
                subTask.context().get(SubTaskContextKeys.ACCEPTANCE_COMMAND));
        // 勘察类 acceptanceCommand（如 git rev-parse）不验证代码，不为它等待分支推进。
        if (command == null || !command.verifiesCode()) {
            return true;
        }
        GitDispatchPayload payload = GitDispatchPayload.from(
                subTask.context().get(GitDispatchPayload.KEY));
        if (payload == null || payload.branchName() == null) {
            return true;
        }
        try {
            AgentProfileSnapshot executor = agentService.getProfileById(executorAgentId);
            if (executor == null || executor.accessType() != AgentAccessType.CLI_CLIENT) {
                return true;
            }
            String base = payload.baseSha();
            // 外部 agent 可能在 submitResult 后才真正 push；给一个短等待窗口，避免在 base 上复验。
            for (int attempt = 0; attempt < 10; attempt++) {
                GitRemoteGateway.BranchFetchResult fetched =
                        gitBoundarySyncService.syncExecutorBranchForReview(subTask.id());
                boolean advanced = fetched.ok() && fetched.sha() != null
                        && (base == null || base.isBlank() || !base.equals(fetched.sha()));
                if (advanced) {
                    log.info("review 前已取回外部执行者分支: subTaskId={}, status={}, sha={}",
                            subTask.id(), fetched.status(), fetched.sha());
                    return true;
                }
                if (fetched.status() == GitRemoteGateway.BranchFetchStatus.FAILED) {
                    log.warn("review 前取回外部执行者分支失败: subTaskId={}, msg={}",
                            subTask.id(), fetched.message());
                    return false;
                }
                if (attempt < 9) {
                    try {
                        Thread.sleep(2000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
            log.warn("外部执行者分支在等待窗口内仍未推进，本轮 review 延后: subTaskId={}, branch={}, base={}",
                    subTask.id(), payload.branchName(), base);
            return false;
        } catch (Exception e) {
            log.warn("review 前取回外部执行者分支异常: subTaskId={}, err={}",
                    subTask.id(), e.toString());
            return false;
        }
    }

    private void advanceWorkspaceQuietly(Long taskId, Long subTaskId, Long submitterAgentId) {
        try {
            GitBoundarySyncService.Result advanced = gitBoundarySyncService.fastForwardWorkspace(taskId);
            if (advanced.ok() || advanced.outcome() == GitBoundarySyncService.Outcome.NOTHING_TO_SYNC) {
                recordAuditBase(taskId, subTaskId, advanced);
                return;
            }
            log.warn("核验前工作区前进未完成（核验将基于当前工作区，可能是旧基线）: "
                    + "taskId={}, subTaskId={}, outcome={}, msg={}",
                    taskId, subTaskId, advanced.outcome(), advanced.message());
            taskTimelineService.recordEvent(taskId, subTaskId,
                    TimelineEventCode.GIT_WORKSPACE_ADVANCE_FAILED.code(), AgentRole.SYSTEM, submitterAgentId,
                    Map.of("reason", advanced.message() == null ? "" : advanced.message(),
                            "outcome", advanced.outcome().name()));
        } catch (Exception e) {
            log.warn("核验前工作区前进异常（核验继续，但基线可能未刷新）: taskId={}, subTaskId={}, err={}",
                    taskId, subTaskId, e.toString());
        }
    }

    /**
     * 把前进后的任务分支 tip 记成审计基线（`GT-6`）。
     *
     * <p><b>为什么只写非空 sha</b>：{@code NOTHING_TO_SYNC} 时 {@code headSha} 为空
     * （一个子任务都还没合过）。写一个空值进去会把「尚无基线」变成「基线为空串」，
     * 而 {@code resolveAuditBase} 对空串的处理是「回落取分支 tip」——两者行为恰好一致，
     * 但库里多出一条没有信息量的记录，排障时会误以为「记过基线了」。</p>
     *
     * <p><b>失败只 warn</b>：基线没记上，退化为「按任务分支 tip 算」，后果是多算别人的改动，
     * 而不是核验跑不起来。让一次写库失败阻断核验，属于把小问题放大成大问题。</p>
     */
    private void recordAuditBase(Long taskId, Long subTaskId, GitBoundarySyncService.Result advanced) {
        String headSha = advanced.headSha();
        if (taskId == null || headSha == null || headSha.isBlank()) {
            return;
        }
        try {
            taskService.updateContextInNewTx(taskId, Map.of(GitBoundarySyncService.KEY_AUDIT_BASE, headSha));
        } catch (Exception e) {
            log.warn("审计基线写回失败（核验继续，审计将回落到任务分支 tip）: "
                    + "taskId={}, subTaskId={}, head={}, err={}", taskId, subTaskId, headSha, e.toString());
        }
    }

    /**
     * 审核通过后的 git 边界收口（`GT-8` 合并 + `GT-12B` 发布）。
     *
     * <p><b>为什么在 {@code complete()} 之后立刻做，而不是发事件异步做</b>：下游解锁
     * （{@code SubTaskCompletedListener}）是 {@code AFTER_COMMIT} 的 {@code @Async}，
     * 它会在下一个子任务派发时 clone/前进工作区。合并若也异步排在同一队列里，两者抵达顺序
     * <b>不确定</b>——下游可能先拿到「还没合入上一个子任务产出」的任务分支，而这种时序错
     * 只表现为「改动看起来少了」，不报错。同步做在最前，让顺序成为确定的。</p>
     *
     * <p><b>失败不阻断审核结论</b>：合并/发布失败是「交付之后的搬运问题」，不是「审核没通过」。
     * 把异常抛出去会让调用方以为审核失败（或整轮事务回滚），而审核其实已经通过了。
     * 故失败一律就地消化为人工标记（带「任务分支当前不含本子任务的提交」这句人话）。</p>
     */
    private void syncGitBoundary(SubTaskView subTask, Long reviewerAgentId) {
        try {
            GitBoundarySyncService.Result result =
                    gitBoundarySyncService.onSubTaskApproved(subTask.id());
            // `GT-2` 第①层：把「最近一次发布是否成功」记到 task.context。
            // 先记账再判 ok——失败也要覆盖，否则「上次成功、本次失败」会被读成已发布。
            recordPublishedQuietly(subTask, result);
            if (!result.ok()) {
                log.warn("git 边界收口未完成（审核结论不变，已挂人工标记）: subTaskId={}, outcome={}, msg={}",
                        subTask.id(), result.outcome(), result.message());
            }
            syncDeliveryStateAfterGit(subTask, result);
        } catch (Exception e) {
            // 兜底：git 链路任何未预期异常都不许冒泡到审核链路（否则「审核通过」会变成一次失败）
            log.warn("git 边界收口异常（审核结论不变）: subTaskId={}, reviewerAgentId={}, err={}",
                    subTask.id(), reviewerAgentId, e.toString());
            moveDeliveryBlockedQuietly(subTask == null ? null : subTask.taskId(), "GIT_BOUNDARY_EXCEPTION");
        }
    }

    /** 按 git 边界结论推进任务交付状态（`GT-15`）：发布成功 → READY_FOR_HUMAN；失败 → DELIVERY_BLOCKED。 */
    private void syncDeliveryStateAfterGit(SubTaskView subTask, GitBoundarySyncService.Result result) {
        if (subTask == null || subTask.taskId() == null || result == null) {
            return;
        }
        try {
            if (result.published()) {
                deliveryStateService.moveIfRequired(subTask.taskId(), DeliveryState.READY_FOR_HUMAN,
                        "git_published");
            } else if (!result.ok()) {
                // ★判据用 Result#ok() 而非 `outcome != NOT_GIT_TASK`：后者把两种「无需人工处置」
                //   的结论也记成交付受阻 —— NOTHING_TO_SYNC（执行方没交代码）与「工作区前进」路径
                //   的 ALREADY_SYNCED（该路径 published=false）。写进 DELIVERY_BLOCKED 是吸收态，
                //   只能改库恢复，且面板会把「没东西可交付」显示成「交付失败」。
                deliveryStateService.moveIfRequired(subTask.taskId(), DeliveryState.DELIVERY_BLOCKED,
                        result.outcome().name());
            }
            // else：无交付内容（NOT_GIT_TASK / NOTHING_TO_SYNC / 工作区前进的 ALREADY_SYNCED）
            // ⇒ 状态轴停在原位，既不伪造「待人工验收」，也不误标「受阻」。
        } catch (Exception e) {
            log.warn("推进交付状态失败（不阻断审核结论）: taskId={}, subTaskId={}, outcome={}, err={}",
                    subTask.taskId(), subTask.id(), result.outcome(), e.getMessage());
        }
    }

    /** 异常兜底：best-effort 写 DELIVERY_BLOCKED。 */
    private void moveDeliveryBlockedQuietly(Long taskId, String reason) {
        if (taskId == null) {
            return;
        }
        try {
            deliveryStateService.moveIfRequired(taskId, DeliveryState.DELIVERY_BLOCKED, reason);
        } catch (Exception e) {
            log.warn("兜底推进交付状态失败: taskId={}, reason={}, err={}", taskId, reason, e.getMessage());
        }
    }

    /**
     * 把「最近一次 git 发布结果」写入 {@code task.context.gitPublished}（`GT-2` 第①层）。
     *
     * <p><b>只对 git 子任务写</b>：无 {@code gitDispatch} 的子任务没有发布语义，写 {@code ok=false}
     * 会把「非 git 任务」误标成「发布失败」，进而让回收永远拿不到第 ① 层。</p>
     *
     * <p><b>失败也覆盖</b>：值固定为 {@code {ok, at, sha?}}，{@code ok=false} 覆盖上一次的成功——
     * 回收主通道读的是「最近一次」，不能把历史成功当成当前已发布。写失败只 warn：回收会退回
     * 时间窗策略（多留一会儿），不会误删。</p>
     */
    private void recordPublishedQuietly(SubTaskView subTask, GitBoundarySyncService.Result result) {
        if (subTask == null || subTask.taskId() == null || result == null) {
            return;
        }
        GitDispatchPayload dispatch = GitDispatchPayload.from(subTask.context() == null
                ? null : subTask.context().get(GitDispatchPayload.KEY));
        if (dispatch == null) {
            return;
        }
        Map<String, Object> value = new HashMap<>();
        value.put("ok", result.published());
        value.put("at", OffsetDateTime.now().toString());
        if (result.headSha() != null && !result.headSha().isBlank()) {
            value.put("sha", result.headSha());
        }
        try {
            taskService.updateContextInNewTx(subTask.taskId(),
                    Map.of(GitBoundarySyncService.KEY_PUBLISHED, value));
        } catch (Exception e) {
            log.warn("git 发布事实写回失败（回收退回时间窗策略）: taskId={}, subTaskId={}, err={}",
                    subTask.taskId(), subTask.id(), e.toString());
        }
    }

    /**
     * `RV-2` 不可判定处置：落 {@code INCONCLUSIVE} + 停 REVIEW 转人工，**不调用 {@code rework()}**
     * （因此不消耗返工预算）。
     *
     * <p>触发条件由 {@link ReviewExecutionEngine} 的静态校验给出，当前三种 BLOCK：
     * ① 驳回却给满分（{@code review_verdict_invalid}）；② 驳回侧证据不可得
     * （{@code review_evidence_unavailable}）；③ <b>通过侧视觉证据不可得</b>
     * （{@code review_visual_evidence_unavailable}，`VU-6b`——产物含图片但 reviewer 看不到）。
     * 三者都落到「不返工、转人工」，但<b>原因码分开</b>：处置方向不同（补证据 / 换 reviewer /
     * 直接裁决），合成一个码会让排障的人做错动作。与既有
     * {@code reviewer_score_inconsistent}（pass=true 且 score&lt;3）互补：
     * 那条不改状态只转人工，缺少一条可统计的结论；本项把「判定不可采信」本身落成三态之一。</p>
     */
    private void markInconclusive(SubTaskView subTask, Long reviewerAgentId, ReviewChannel channel,
                                  ReviewExecutionEngine.ExecutionOutcome outcome) {
        Long subTaskId = subTask.id();
        ReviewVerdict verdict = outcome.verdict();
        List<Map<String, Object>> items = outcome.blockFindings().stream()
                .map(f -> {
                    Map<String, Object> item = new HashMap<>();
                    item.put("code", f.code());
                    item.put("detail", f.detail());
                    return item;
                })
                .toList();
        String reason = resolveInconclusiveReason(outcome.blockFindings());
        Map<String, Object> extra = new HashMap<>();
        extra.put("channel", channel != null ? channel.name() : "");
        extra.put("reviewerAgentId", reviewerAgentId);
        extra.put("score", verdict.getScore());
        extra.put("findings", items);
        // 先清旧评审标记再写新标记，避免同一子任务叠两条（派单侧标记不在清理范围）
        clearReviewSideMark(subTask);
        subTaskService.markManualIntervention(subTaskId, reason, extra);
        recordAutoReviewQuietly(subTask, reviewerAgentId, ReviewResult.INCONCLUSIVE, verdict);
        taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_INCONCLUSIVE.code(), AgentRole.REVIEWER, reviewerAgentId,
                VerdictParser.safeMap("channel", channel != null ? channel.name() : null,
                        "score", verdict.getScore(), "findings", items,
                        "reason", reason));
        String cause = switch (reason) {
            case INCONCLUSIVE_REASON_EVIDENCE_UNAVAILABLE ->
                    "平台证据不可得（附件被截断/不可读）导致无法独立复核";
            case INCONCLUSIVE_REASON_VISUAL_EVIDENCE_UNAVAILABLE ->
                    "受审产物含图片，但本次 reviewer 不具备图片理解能力 ⇒ 视觉证据未被核验，"
                            + "不能据此判通过（换能看图的 reviewer 重核，或人工看图裁决）";
            default -> "静态校验命中 " + items.size() + " 条阻断项";
        };
        recordReviewSkipConversation(subTaskId, reviewerAgentId,
                "核验判定不可信（reason=" + reason + "）：" + cause
                        + "；已落 INCONCLUSIVE，子任务停留 REVIEW 等待人工裁决。"
                        + "未触发返工，不消耗返工预算。",
                TimelineEventCode.SUBTASK_REVIEW_INCONCLUSIVE.code());
        log.warn("核验判定不可采信，落 INCONCLUSIVE 转人工: subTaskId={}, reviewerAgentId={}, reason={}, blocks={}",
                subTaskId, reviewerAgentId, reason, items.size());
    }

    /**
     * `GT-6②`：reviewer 通过但平台复验失败 ⇒ 落 INCONCLUSIVE 转人工。
     *
     * <p>不复用 {@link #markInconclusive}：那条的参数是 {@code ExecutionOutcome}（含 BLOCK findings），
     * 复验冲突没有 findings，硬造一个会让「不可采信原因」映射表出现伪来源。处置动作相同
     * （清评审标记 → 人工标记 → INCONCLUSIVE 记录 → 对话流），但原因码独立、可单独统计。</p>
     */
    private void markVerificationInconclusive(SubTaskView subTask, AgentProfileSnapshot reviewer,
                                              ReviewChannel channel, ReviewVerdict verdict,
                                              ReviewVerificationService.Outcome verification) {
        Long subTaskId = subTask.id();
        Map<String, Object> extra = new HashMap<>();
        extra.put("channel", channel != null ? channel.name() : "");
        extra.put("reviewerAgentId", reviewer.id());
        extra.put("score", verdict.getScore());
        extra.put("command", verification.command());
        extra.put("exitCode", verification.exitCode());
        extra.put("message", verification.message());
        clearReviewSideMark(subTask);
        subTaskService.markManualIntervention(subTaskId,
                ManualInterventionReasons.REVIEW_VERIFICATION_FAILED, extra);
        recordAutoReviewQuietly(subTask, reviewer.id(), ReviewResult.INCONCLUSIVE, verdict);
        taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_INCONCLUSIVE.code(), AgentRole.REVIEWER, reviewer.id(),
                VerdictParser.safeMap("reason", ManualInterventionReasons.REVIEW_VERIFICATION_FAILED,
                        "channel", channel != null ? channel.name() : null,
                        "score", verdict.getScore(),
                        "command", verification.command(),
                        "exitCode", verification.exitCode(),
                        "message", verification.message()));
        recordReviewSkipConversation(subTaskId, reviewer.id(),
                "平台复验未通过（" + verification.message() + "），与 reviewer 通过结论冲突；"
                        + "已落 INCONCLUSIVE，子任务停留 REVIEW 等待人工裁决。未触发返工。",
                TimelineEventCode.SUBTASK_REVIEW_INCONCLUSIVE.code());
        log.warn("reviewer 通过但平台复验失败，落 INCONCLUSIVE 转人工: subTaskId={}, reviewerAgentId={}, cmd={}, exitCode={}",
                subTaskId, reviewer.id(), verification.command(), verification.exitCode());
    }

    /**
     * `GT-6②` 第三问：reviewer 通过但提交命中规范禁区（敏感文件 / 构建产物）⇒ 落 INCONCLUSIVE 转人工。
     */
    private void markSpecViolation(SubTaskView subTask, AgentProfileSnapshot reviewer,
                                   ReviewChannel channel, ReviewVerdict verdict,
                                   ReviewSpecGuard.Outcome spec) {
        Long subTaskId = subTask.id();
        Map<String, Object> extra = new HashMap<>();
        extra.put("channel", channel != null ? channel.name() : "");
        extra.put("reviewerAgentId", reviewer.id());
        extra.put("score", verdict.getScore());
        extra.put("violations", spec.violations());
        extra.put("message", spec.message());
        clearReviewSideMark(subTask);
        subTaskService.markManualIntervention(subTaskId,
                ManualInterventionReasons.REVIEW_SPEC_VIOLATION, extra);
        recordAutoReviewQuietly(subTask, reviewer.id(), ReviewResult.INCONCLUSIVE, verdict);
        taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_INCONCLUSIVE.code(), AgentRole.REVIEWER, reviewer.id(),
                VerdictParser.safeMap("reason", ManualInterventionReasons.REVIEW_SPEC_VIOLATION,
                        "channel", channel != null ? channel.name() : null,
                        "score", verdict.getScore(),
                        "violations", spec.violations(),
                        "message", spec.message()));
        recordReviewSkipConversation(subTaskId, reviewer.id(),
                "平台规范命中检查未通过（" + spec.message() + "），与 reviewer 通过结论冲突；"
                        + "已落 INCONCLUSIVE，子任务停留 REVIEW 等待人工裁决。未触发返工。",
                TimelineEventCode.SUBTASK_REVIEW_INCONCLUSIVE.code());
        log.warn("reviewer 通过但提交命中规范禁区，落 INCONCLUSIVE 转人工: subTaskId={}, reviewerAgentId={}, violations={}",
                subTaskId, reviewer.id(), spec.violations());
    }

    /**
     * 不可采信原因映射（`RV-2` / `VU-6b`）：BLOCK code → 人工介入原因码，无匹配回落判定校验。
     *
     * <p><b>为什么抽成方法而不是继续用三目</b>：本轮从两档变三档，三目再嵌一层就成了
     * 「任一档漏写 ⇒ 静默落到默认档」，而默认档（判定校验）本身看起来完全合理，
     * 事后没人能发现一条视觉类不可采信被记成了判定矛盾。改成短路查表后，加一种原因只加一行，
     * 各分支同层，漏写肉眼可见。</p>
     *
     * <p>视觉与驳回两个 code <b>互斥</b>（一个只在 {@code pass=true} 产出、一个只在
     * {@code pass=false}），故遍历顺序不构成优先级语义，不额外定义先后。</p>
     */
    private static String resolveInconclusiveReason(List<ReviewVerdictValidator.Finding> blocks) {
        for (ReviewVerdictValidator.Finding finding : blocks) {
            if (ReviewEvidenceUnavailability.VISUAL_UNAVAILABLE.equals(finding.code())) {
                return INCONCLUSIVE_REASON_VISUAL_EVIDENCE_UNAVAILABLE;
            }
            if (ReviewEvidenceUnavailability.CODE.equals(finding.code())) {
                return INCONCLUSIVE_REASON_EVIDENCE_UNAVAILABLE;
            }
        }
        return INCONCLUSIVE_REASON_VERDICT_INVALID;
    }

    /**
     * 复核出口清理评审侧人工介入标记：只清 {@link #REVIEW_SIDE_MARKS} 白名单内的原因。
     *
     * <p>标记是「等待人工处置」的粘滞态；复核已经给出通过/驳回结论，评审侧原因即已失效。
     * 派单侧原因（如执行密集跳派）不在此清理，避免越权改变派单语义。</p>
     */
    private void clearReviewSideMark(SubTaskView subTask) {
        Map<String, Object> context = subTask.context();
        Object node = context == null ? null : context.get("manualIntervention");
        if (!(node instanceof Map<?, ?> mark)) {
            return;
        }
        Object reason = mark.get("reason");
        if (reason != null && REVIEW_SIDE_MARKS.contains(String.valueOf(reason))) {
            subTaskService.clearManualIntervention(subTask.id());
        }
    }

    /**
     * 审核终态事件记录（REVIEW_APPROVED / REVIEW_REJECTED，Run 级 turn=0/step=0）。
     * 单审/双审共识共用同一落地口，此处统一降级封装（事件 write-only，失败仅告警）。
     */
    private void recordReviewEventSafely(SubTaskView subTask, Long reviewerAgentId, AgentEventType eventType,
                                         ReviewVerdict verdict, ReviewChannel channel) {
        try {
            agentEventRecorder.record(
                    AgentEventContextResolver.resolveRunId(subTask.taskId()),
                    subTask.taskId(), subTask.id(), 0, 0,
                    eventType, reviewerAgentId,
                    VerdictParser.safeMap("reviewerAgentId", reviewerAgentId,
                            "score", verdict.getScore(),
                            "comment", verdict.getComment(),
                            "channel", channel != null ? channel.name() : null));
        } catch (Exception e) {
            log.warn("Agent 事件记录失败（事件 write-only，降级不阻断主链路）: type={}, subTaskId={}, err={}",
                    eventType, subTask.id(), e.getMessage());
        }
    }

    /**
     * 双审编排：两个不同模型 Reviewer 在专用线程池上<b>并行</b>独立核验，按共识策略落地。
     *
     * <p>REQUIRE_BOTH（默认）：两审一致按共识走既有通过/驳回链；分歧停 REVIEW
     * 转人工介入（复用前端人工介入面板，零新增通道）。ANY：任一通过即按通过落地。
     * 任一侧核验不可判定（LLM 失败/不可解析/超时）不冒然改状态，停留 REVIEW 等人工。</p>
     *
     * <p>超时口径：两侧共用同一 deadline（{@code helloai.review.dual-review-timeout-seconds}，
     * 默认 90s，严格收进核验互斥锁 TTL 120s 内），各以剩余时间等待；超时侧判定为不可判定走
     * incomplete 路径，
     * future 不取消（LLM 调用已在途，取消无收益），残留线程自然跑完由线程池回收。</p>
     *
     * <p>落库口径：共识后仅落一条 review_record（reviewer1 为记录归属），避免
     * 双审两条 record 使执行者画像 reviewed_count 重复计数（QualityProfileUpdater
     * 按 record 逐条增量）；reviewer2 判定完整保留在对话流与 timeline payload。</p>
     */
    private void doDualReview(SubTaskView subTask, Long executorAgentId, AgentProfileSnapshot reviewer1, AgentProfileSnapshot reviewer2) {
        Long subTaskId = subTask.id();
        long timeoutMs = reviewProperties.getDualReviewTimeoutSeconds() * 1000L;
        long deadline = System.currentTimeMillis() + timeoutMs;
        CompletableFuture<ReviewExecutionEngine.ExecutionOutcome> future1 = CompletableFuture.supplyAsync(
                () -> reviewExecutionEngine.execute(subTask, reviewer1, ReviewChannel.DUAL), reviewDualExecutor);
        CompletableFuture<ReviewExecutionEngine.ExecutionOutcome> future2 = CompletableFuture.supplyAsync(
                () -> reviewExecutionEngine.execute(subTask, reviewer2, ReviewChannel.DUAL), reviewDualExecutor);
        ReviewExecutionEngine.ExecutionOutcome o1 = awaitOutcome(future1, deadline);
        ReviewExecutionEngine.ExecutionOutcome o2 = awaitOutcome(future2, deadline);
        ReviewVerdict v1 = o1 != null ? o1.verdict() : null;
        ReviewVerdict v2 = o2 != null ? o2.verdict() : null;
        if (v1 == null || v2 == null) {
            log.warn("双审核验不完整，停留 REVIEW 等人工: subTaskId={}, verdict1Ready={}, verdict2Ready={}",
                    subTaskId, v1 != null, v2 != null);
            taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                    TimelineEventCode.SUB_TASK_DUAL_REVIEW_INCOMPLETE.code(), AgentRole.REVIEWER, null,
                    Map.of("reviewer1AgentId", reviewer1.id(), "reviewer2AgentId", reviewer2.id(),
                            "verdict1Ready", v1 != null, "verdict2Ready", v2 != null));
            return;
        }
        // `RV-2`：任一侧 BLOCK（判定不可采信）⇒ 共识本身不成立，落 INCONCLUSIVE 转人工
        if (o1.inconclusive() || o2.inconclusive()) {
            markInconclusive(subTask, reviewer1.id(), ReviewChannel.DUAL, mergeInconclusive(o1, o2));
            return;
        }
        boolean pass1 = Boolean.TRUE.equals(v1.getPass());
        boolean pass2 = Boolean.TRUE.equals(v2.getPass());
        boolean requireBoth = reviewProperties.getDualReviewConsensusPolicy()
                == ReviewProperties.DualReviewConsensusPolicy.REQUIRE_BOTH;
        // 分歧（仅 REQUIRE_BOTH 存在：一过一拒）：停 REVIEW 转人工，复用前端人工介入面板
        if (requireBoth && pass1 != pass2) {
            subTaskService.markManualIntervention(subTaskId, "reviewer_disagreement",
                    new HashMap<>(Map.of(
                            "reviewer1AgentId", reviewer1.id(), "pass1", pass1,
                            "reviewer2AgentId", reviewer2.id(), "pass2", pass2,
                            "comment1", VerdictParser.nullToEmpty(v1.getComment()),
                            "comment2", VerdictParser.nullToEmpty(v2.getComment()))));
            taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                    TimelineEventCode.SUB_TASK_REVIEWER_DISAGREEMENT.code(), AgentRole.REVIEWER, null,
                    Map.of("reviewer1AgentId", reviewer1.id(), "pass1", pass1,
                            "reviewer2AgentId", reviewer2.id(), "pass2", pass2,
                            "comment1", VerdictParser.nullToEmpty(v1.getComment()),
                            "comment2", VerdictParser.nullToEmpty(v2.getComment())));
            recordReviewerStats(reviewer1.id(), reviewer2.id(), 1, 1);
            log.warn("双审分歧，停 REVIEW 转人工: subTaskId={}, reviewer1={}(pass={}), reviewer2={}(pass={})",
                    subTaskId, reviewer1.id(), pass1, reviewer2.id(), pass2);
            recordReviewSkipConversation(subTaskId, reviewer1.id(),
                    "双审分歧（reason=reviewer_disagreement）：评审1=" + reviewer1.id() + "(pass=" + pass1
                            + ") 与 评审2=" + reviewer2.id() + "(pass=" + pass2 + ") 结论不一致；"
                            + "子任务停留 REVIEW，等待人工介入裁决。",
                    TimelineEventCode.SUBTASK_REVIEW_SKIP_DISAGREEMENT.code());
            return;
        }
        // 共识落地：REQUIRE_BOTH 一致或 ANY 至少一过即走既有链；落库取 reviewer1 判定
        // （ANY 仅 reviewer2 通过时取 v2），reviewer2 判定完整保留在对话流与 timeline payload
        ReviewVerdict chosen = pass1 ? v1 : v2;
        boolean consensusPass = requireBoth ? pass1 : (pass1 || pass2);
        // 双审共识摘要：两位评审观点 + 共识策略落成可读文本，附在结果消息首部
        String consensusSummary = "## 双审共识\n\n"
                + "- 策略: " + (requireBoth ? "REQUIRE_BOTH（两审一致才落地）" : "ANY（任一通过即落地）") + "\n"
                + "- 评审1: " + verdictSummary(v1, pass1) + "\n"
                + "- 评审2: " + verdictSummary(v2, pass2) + "\n"
                + "- 共识: " + (consensusPass ? "通过" : "驳回");
        applyVerdict(subTask, executorAgentId, reviewer1, chosen, ReviewChannel.DUAL, consensusSummary);
        recordReviewerStats(reviewer1.id(), reviewer2.id(), 1, 0);
        taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                TimelineEventCode.SUB_TASK_DUAL_REVIEW_CONSENTED.code(), AgentRole.REVIEWER, reviewer1.id(),
                Map.of("consensus", consensusPass ? "APPROVED" : "REJECTED",
                        "policy", requireBoth ? "REQUIRE_BOTH" : "ANY",
                        "reviewer1AgentId", reviewer1.id(), "reviewer2AgentId", reviewer2.id(),
                        "pass1", pass1, "pass2", pass2,
                        "score1", v1.getScore() != null ? v1.getScore() : 0,
                        "score2", v2.getScore() != null ? v2.getScore() : 0));
        log.info("双审{}: subTaskId={}, consensus={}, reviewer1={}, reviewer2={}",
                requireBoth ? "一致" : "落地", subTaskId,
                consensusPass ? "APPROVED" : "REJECTED", reviewer1.id(), reviewer2.id());
    }

    /**
     * 双审共识摘要用：单侧评审观点行（通过/驳回 + 评分，评分缺失显示 -）。
     */
    private String verdictSummary(ReviewVerdict verdict, boolean pass) {
        String score = verdict.getScore() != null ? verdict.getScore() + " / 5" : "-";
        return (pass ? "通过" : "驳回") + "（评分 " + score + "）";
    }

    /**
     * 等待单侧核验结果（双审并行：以共同 deadline 的剩余时间等待）。
     *
     * <p>超时/中断/异常均返回 null（不可判定），由调用方走既有
     * {@code sub_task_dual_review_incomplete} 路径；future 不取消：核验 LLM 调用
     * 已在途，取消无收益且会中断共享连接池，残留线程自然跑完由线程池回收。</p>
     */
    private ReviewExecutionEngine.ExecutionOutcome awaitOutcome(
            CompletableFuture<ReviewExecutionEngine.ExecutionOutcome> future, long deadline) {
        long remain = deadline - System.currentTimeMillis();
        if (remain <= 0) {
            return null;
        }
        try {
            return future.get(remain, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.warn("双审单侧核验等待异常（按不可判定处理）: err={}", e.getMessage());
            return null;
        }
    }

    /** 合并两侧 BLOCK finding（任一侧不可采信时，取不可采信一侧的判定作落库依据）。 */
    private static ReviewExecutionEngine.ExecutionOutcome mergeInconclusive(
            ReviewExecutionEngine.ExecutionOutcome o1, ReviewExecutionEngine.ExecutionOutcome o2) {
        List<ReviewVerdictValidator.Finding> blocks = new ArrayList<>(o1.blockFindings());
        blocks.addAll(o2.blockFindings());
        ReviewExecutionEngine.ExecutionOutcome base = o1.inconclusive() ? o1 : o2;
        return new ReviewExecutionEngine.ExecutionOutcome(base.verdict(), blocks);
    }

    /** Reviewer 维度画像计数增量（best-effort，失败不阻断双审主链路）。 */
    private void recordReviewerStats(Long reviewer1Id, Long reviewer2Id,
                                     int reviewedDelta, int disagreementDelta) {
        try {
            agentQualityProfileService.incrementReviewerStats(reviewer1Id, reviewedDelta, disagreementDelta);
            agentQualityProfileService.incrementReviewerStats(reviewer2Id, reviewedDelta, disagreementDelta);
        } catch (Exception e) {
            log.warn("Reviewer 画像计数增量失败（不阻断双审）: err={}", e.getMessage());
        }
    }

    /** 驳回处理：核验意见写入 context，rework 累加 reworkCount，并对 API_KEY_LLM 执行者重派执行命令。 */
    private void rejectAndRework(SubTaskView subTask, Long executorAgentId, Long reviewerAgentId, ReviewVerdict verdict) {
        Long subTaskId = subTask.id();
        Long targetExecutor = executorAgentId != null ? executorAgentId : subTask.assignedAgentId();

        // 核验意见写入子任务 context（作为返工原因，供执行者/人工查看）
        List<Map<String, Object>> historySnapshot = null;
        try {
            SubTaskView fresh = subTaskService.getView(subTaskId);
            if (fresh != null) {
                Map<String, Object> ctx = new HashMap<>(fresh.context() != null ? fresh.context() : Map.of());

                // §6.41 reviewHistory 多轮累积：读已有 List，缺失时把旧 lastAutoReview 包成首轮
                List<Map<String, Object>> history = new ArrayList<>();
                Object existing = ctx.get("reviewHistory");
                if (existing instanceof List<?> existList) {
                    for (Object o : existList) {
                        if (o instanceof Map<?, ?> m) {
                            // 浅拷贝防后续 current 覆盖旧轮（Map 是引用）
                            history.add(new HashMap<>((Map<String, Object>) m));
                        }
                    }
                } else if (ctx.get("lastAutoReview") instanceof Map<?, ?> legacy) {
                    Map<String, Object> first = new HashMap<>();
                    first.put("round", 1);
                    first.put("ts", OffsetDateTime.now().toString());
                    first.put("reviewerAgentId", legacy.get("reviewerAgentId"));
                    first.put("issues", legacy.get("issues"));
                    first.put("comment", legacy.get("comment"));
                    first.put("score", legacy.get("score"));
                    first.put("executorDoneIssues", List.of());
                    history.add(first);
                }

                // append 当前轮次
                int nextRound = history.size() + 1;
                Map<String, Object> current = new HashMap<>();
                current.put("round", nextRound);
                current.put("ts", OffsetDateTime.now().toString());
                current.put("reviewerAgentId", reviewerAgentId);
                current.put("issues", verdict.getIssues());
                current.put("comment", verdict.getComment());
                current.put("score", verdict.getScore());
                current.put("executorDoneIssues", List.of());  // 留待执行回填 hook（不在本轮范围）
                // P2-4：驳回携带结构化缺失证据清单（LLM 未产出/形态非法 → 空清单，零影响）
                current.put("missingEvidence", VerdictParser.normalizeMissingEvidence(verdict.getMissingEvidence()));
                // `LOG-20261011-007` B 收敛熔断：记本轮执行者轮报的 VERIFICATION/STATUS 值，
                // 供 RepeatedFailureGate 判「自报未完成连续 N 轮」（跨轮比较只能在本层做：
                // 循环内一次执行只有一份轮报，无「上一份」可比）。
                // 解析不到（外部执行者无围栏 / 输出为空）⇒ 不写该键，判据自行判「不适用」。
                String executorStatus = parseExecutorStatus(fresh);
                if (executorStatus != null) {
                    current.put("executorStatus", executorStatus);
                }
                history.add(current);

                ctx.put("reviewHistory", history);
                // 旧字段保留读，写入收敛到 reviewHistory（不删 lastAutoReview 以保完全向后兼容）
                ctx.put("lastAutoReview", current);

                // 供写库后的重复失败短路判定使用（含本轮，末尾两条 = 上轮 + 本轮）
                historySnapshot = history;
                subTaskService.updateContext(subTaskId, ctx);
            }
        } catch (Exception e) {
            log.warn("核验意见写入 context 失败（不阻断返工）: subTaskId={}, err={}", subTaskId, e.getMessage());
        }

        // P-1 防御（A2-2）：重复失败短路——同一输入连续驳回相同结构性失败时，
        // 重派只是空转（tku-e2e-01 空转 4 轮烧 346K tokens 后仍进死信）。判定在 reviewHistory
        // 落库后、返工之前：评分连续未严格提升（主判据）或文本高度相似（兜底）→ 不触发
        // 返工重派，直接 DEAD_LETTER 待人工。
        // 2026-10-16（`LOG-20261011-007` B）：闸门内新增**先判**的「执行者自报未完成连续 N 轮」
        // （信号 = 各轮 executorStatus，句法级、零阈值）——早于 autoReviewMaxRework 转人工，
        // 并随证据下发 annotation 归因。
        if (dispatchProperties.isAutoReviewRepeatFailureShortCircuit()
                && shortCircuitRepeatedFailure(subTask, reviewerAgentId, historySnapshot, verdict)) {
            return;
        }

        // LOG-20260904-007：rework 返回 false = 共享预算耗尽（attempt_total 达
        // max-reassign-attempts），子任务已转 DEAD_LETTER 待人工——不再补发执行命令，
        // 避免给死信子任务触发新一轮执行尝试（执行预算已封顶）。
        //
        // B1a（`LOG-20261025-014`）：写 review_record 与发 SUB_TASK_AUTO_REVIEW_REJECTED 事件
        // **必须前置到 rework() 之前**。原实现把两件事放在 `if (!rework(...)) return;` 之后，
        // 导致「预算耗尽」这个分支把整条评审结论整体吞掉——库里查不到驳回记录、时间线上
        // 也没有驳回事件，用户只能看到「任务进了死信」，看不到「为什么被驳回」。
        // 判据：**「评审驳回」是一个与后续处置无关的既成事实**，处置（返工/死信）可以有分支，
        // 事实记录不能有分支。重复失败短路路径（`shortCircuitRepeatedFailure`）本就遵守这条，
        // 只有本方法漏了。
        recordAutoReviewQuietly(subTask, reviewerAgentId, ReviewResult.REJECTED, verdict);
        taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_REJECTED.code(), AgentRole.REVIEWER, reviewerAgentId,
                // TD-5 验收③：payload 补 acceptanceKind + analysis（逐条核验可见），
                // 与 PASSED 路径同口径——仅增强观测不改变判定
                VerdictParser.safeMap("score", verdict.getScore(), "issues", verdict.getIssues(),
                        "comment", verdict.getComment(),
                        "acceptanceKind", subTask.acceptanceKind() == null ? null
                                : subTask.acceptanceKind().name(),
                        "analysis", verdict.getAnalysis()));

        if (!subTaskService.rework(subTaskId, targetExecutor)) {
            log.warn("自动核验驳回跳过执行命令补发（返工预算已耗尽，子任务转死信）: subTaskId={}, executorAgentId={}",
                    subTaskId, targetExecutor);
            return;
        }
        log.info("自动核验驳回返工: subTaskId={}, reviewerAgentId={}, issues={}",
                subTaskId, reviewerAgentId, VerdictParser.summarize(verdict.getIssues(), 200));

        // 内循环闭合：对 API_KEY_LLM 执行者重新下发执行命令，触发返工重执行
        if (targetExecutor == null) {
            return;
        }
        AgentProfileSnapshot executor = agentService.getProfileById(targetExecutor);
        if (executor == null || executor.accessType() != AgentAccessType.API_KEY_LLM) {
            log.debug("返工不自动重执行（执行者非 API_KEY_LLM 或不存在），等外部/人工链路: subTaskId={}, executorAgentId={}",
                    subTaskId, targetExecutor);
            return;
        }
        try {
            // LOG-20260904-009：requiredSkills 装箱透传
            // （task 域数据随命令正向传入执行侧，执行侧不再反向查询 task）
            // G-010：改用并集装箱（子任务级 ∪ 任务级），核验与执行同清单
            executionCommandService.createAssignedCommand(subTaskId, targetExecutor, "auto-review-rework",
                    subTaskService.mergeSkills(subTask.id()));
            log.info("返工重执行命令已下发: subTaskId={}, executorAgentId={}", subTaskId, targetExecutor);
        } catch (Exception e) {
            log.warn("返工重执行命令下发失败（子任务停留 REWORK 等兜底）: subTaskId={}, err={}",
                    subTaskId, e.getMessage());
        }
    }

    /**
     * P-1 防御（A2-2；R1 修订  §15.2；<b> 二次修订</b>）：重复失败短路判定与处置。
     *
     * <p>判定（reviewHistory 末尾两条 = 上轮 + 本轮，先决条件两轮 issues 均非空）：</p>
     * <ul>
     *     <li><b>主判据（双条件）</b>：「本轮评分未严格提升（curr ≤ prev）」<b>且</b>
     *     「两轮 issues 字符 bigram 相似度 ≥ {@code helloai.dispatch.auto-review-repeat-failure-similarity}」
     *     两者<b>同时成立</b>才判「同一结构性失败」。<br>
     *     <b>为什么加相似度第二条件</b>：原「评分未提升」单判据过强——评分是 1~5 粗粒度，
     *     连续 2→2 会掩盖「问题性质已变」的实质进展。真机 687 连续两次误伤：round6
     *     （附件截断 → 代码自洽矛盾，similarity 0.17）与 round8（→ 契约未物化，similarity 0.24）
     *     均为<b>全新问题</b>，却被 score 停滞误判为「重复失败」送死信，各靠一次人工打捞才救回。<br>
     *     <b>代价与兜底</b>：真停滞（tku-e2e-01 形态：评分恒定 2→2 且 issues 整篇重写、
     *     相似度仅 0.18~0.25）不再被本判定短路，会多空转若干轮——由其上的返工预算
     *     （{@code autoReviewMaxRework}）与共享重试预算（{@code attempt_total}）兜底封顶，
     *     不会无限循环。</li>
     *     <li><b>兜底（score 任一轮缺失）</b>：退回两轮 issues 字符 bigram 相似度
     *     ≥ {@code helloai.dispatch.auto-review-repeat-failure-similarity}（默认 0.85）——
     *     无法判「评分是否提升」时，只能以文本重复度为准。</li>
     * </ul>
     *
     * <p>处置（复用 §6.52 熔断范式，与 {@link #doReview} 的 rework_limit 熔断对称）：
     * 跳过事件 → 显式入死信事件 → 判决落 review_record → {@code changeStatus(DEAD_LETTER)}
     * → 人工介入标记；返回 true 表示已短路（用方不再走返工重派）。事件 / 死信 / 人工
     * 介入 payload 均携带 {@code basis}（{@code score_stall_and_text_repeat} / {@code text_repeat} /
     * {@code self_reported_stall}）与 {@code scoreTrend} 证据，DLQ 泳道可机读归因。</p>
     *
     * <p><b>增补（`LOG-20261011-007` B 收敛熔断）</b>：闸门新增先判的
     * {@code basis=self_reported_stall}（执行者自报未完成连续 N 轮，见
     * {@link RepeatedFailureGate}）。该 basis 随证据额外交付 {@code annotation}
     * = {@code executor_incapable_or_input_missing} ⇒ 本方法把它一并写入三处 payload
     * 与对话流，并附一段人可读的归因提示（「能力不足 / 输入缺失，继续返工只会空转」），
     * 让「转人工」带上可读原因。其余 basis 不带 annotation ⇒ 三处 payload 与对话流
     * <b>逐字不变</b>。</p>
     */
    private boolean shortCircuitRepeatedFailure(SubTaskView subTask, Long reviewerAgentId,
                                                List<Map<String, Object>> history, ReviewVerdict verdict) {
        // RM12 收口：判定移交 RepeatedFailureGate（判定逻辑逐字未变，仅位置收口）；
        // 处置（事件 / 死信 / 人工介入 / 状态流转）仍留此处——涉及业务对象，属编排职责。
        GateDecision decision = repeatedFailureGate.evaluate(history);
        if (!decision.blocks()) {
            return false;
        }
        String basis = String.valueOf(decision.evidence("basis"));
        String scoreTrend = String.valueOf(decision.evidence("scoreTrend"));
        double similarity = asDouble(decision.evidence("similarity"));
        double threshold = asDouble(decision.evidence("threshold"));
        String currIssues = String.valueOf(decision.evidence("issues"));
        // `LOG-20261011-007` B：命中「同一驳回原因连续 N 轮」时闸门下发归因标注
        // （疑似执行者无能力满足 / 输入缺失）。其余判据不携带 ⇒ 该键不出现在 payload 中。
        String annotation = decision.evidence("annotation") instanceof String s && !s.isBlank() ? s : null;

        Long subTaskId = subTask.id();
        int round = decision.evidence("round") instanceof Number n ? n.intValue() : history.size();
        int reworkCount = subTask.reworkCount() != null ? subTask.reworkCount() : 0;
        log.warn("自动核验重复失败短路：判结构性失败转死信, subTaskId={}, basis={}, round={}, score={}, similarity={}, threshold={}, annotation={}",
                subTaskId, basis, round, scoreTrend, String.format("%.3f", similarity), threshold, annotation);
        // 三处 payload 用 LinkedHashMap（而非 Map.of）：annotation 仅在 B 判据命中时存在，
        // 需「缺省即不出现该键」的语义 —— Map.of 不接受 null 值。
        Map<String, Object> skipPayload = new LinkedHashMap<>();
        skipPayload.put("reason", "repeated_failure_signature");
        skipPayload.put("basis", basis);
        skipPayload.put("round", round);
        skipPayload.put("scoreTrend", scoreTrend);
        skipPayload.put("similarity", similarity);
        skipPayload.put("threshold", threshold);
        skipPayload.put("issues", VerdictParser.summarize(currIssues, 200));
        if (annotation != null) {
            skipPayload.put("annotation", annotation);
        }
        taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_SKIP_REPEATED_FAILURE.code(), AgentRole.REVIEWER, reviewerAgentId,
                skipPayload);
        // 与调度/返工上限熔断对称：显式入死信事件，DLQ 泳道"短路 → 人工打捞"可见
        Map<String, Object> deadLetterPayload = new LinkedHashMap<>();
        deadLetterPayload.put("reason", "repeated_failure_signature");
        deadLetterPayload.put("basis", basis);
        deadLetterPayload.put("round", round);
        deadLetterPayload.put("scoreTrend", scoreTrend);
        deadLetterPayload.put("similarity", similarity);
        deadLetterPayload.put("reworkCount", reworkCount);
        if (annotation != null) {
            deadLetterPayload.put("annotation", annotation);
        }
        taskTimelineService.recordEvent(subTask.taskId(), subTaskId,
                TimelineEventCode.SUB_TASK_REVIEW_DEAD_LETTER.code(), AgentRole.SYSTEM, null,
                deadLetterPayload);
        // 判决照常落 review_record（REJECTED），保留完整留痕供人工复核
        recordAutoReviewQuietly(subTask, reviewerAgentId, ReviewResult.REJECTED, verdict);
        subTaskService.changeStatus(subTaskId, SubTaskStatus.DEAD_LETTER, null);
        Map<String, Object> interventionPayload = new LinkedHashMap<>();
        interventionPayload.put("basis", basis);
        interventionPayload.put("round", round);
        interventionPayload.put("scoreTrend", scoreTrend);
        interventionPayload.put("similarity", similarity);
        interventionPayload.put("threshold", threshold);
        if (annotation != null) {
            interventionPayload.put("annotation", annotation);
        }
        subTaskService.markManualIntervention(subTaskId, "repeated_failure_signature", interventionPayload);
        recordReviewSkipConversation(subTaskId, reviewerAgentId,
                "自动核验跳过：重复失败熔断（reason=repeated_failure_signature，basis=" + basis
                        + "，round=" + round + "，scoreTrend=" + scoreTrend
                        + "，similarity=" + String.format("%.3f", similarity)
                        + "，threshold=" + threshold
                        + (annotation == null ? "" : "，annotation=" + annotation)
                        + "）；子任务已转入死信池，等待人工处置。"
                        + (annotation == null ? ""
                                : "归因提示：连续多轮同一驳回原因且评分无提升，高概率为"
                                        + "「执行者能力上满足不了 / 输入缺失」，而非质量不达标——"
                                        + "继续返工只会空转；建议人工判定是改派有能力的执行者，"
                                        + "还是补齐缺失输入后重派。"),
                TimelineEventCode.SUBTASK_REVIEW_SKIP_REPEATED_FAILURE.code());
        return true;
    }

    /** 证据值转 double（非 Number 时取 0）。 */
    private static double asDouble(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0d;
    }

    /**
     * 解析执行者轮报的 {@code VERIFICATION:}/{@code STATUS:} 值（`LOG-20261011-007` B 收敛熔断信号源）。
     *
     * <p>数据源 = {@code subTask.context().lastExecution.output}（本轮执行者产出原文，
     * 经 {@link ReviewEvidenceAssembler#extractRawOutput} 不截断取出）；解析器复用
     * {@link VerificationFence}（与执行侧 `REF-8.4` 出口分类<b>同一匹配器</b>，
     * 防「两份围栏判定」漂移）。</p>
     *
     * <p>取不到（无输出 / 无围栏 / 无 STATUS 段）返回 {@code null} —— 调用方据此<b>不写该字段</b>，
     * 闸门按「判据不适用」放行，从而不误伤不产出围栏的外部执行者（{@code CLI_CLIENT}）。</p>
     *
     * <p><b>write-only 纪律</b>：解析与写库异常一律吞掉（仅 debug 日志），绝不阻断核验主链路
     * ——与 {@link #recordReviewSkipConversation} 同口径。</p>
     */
    private String parseExecutorStatus(SubTaskView subTask) {
        try {
            String raw = reviewEvidenceAssembler.extractRawOutput(subTask);
            VerificationFence.Parsed parsed = VerificationFence.parse(raw);
            String status = parsed.status();
            return status == null || status.isBlank() ? null : status;
        } catch (Exception e) {
            log.debug("解析执行者轮报 STATUS 失败（不影响核验主链路）: subTaskId={}, err={}",
                    subTask.id(), e.getMessage());
            return null;
        }
    }

    /**
     * 核验「跳过 / 终态」分支的对话流留痕（做）。
     *
     * <p>背景：本类 5 个终态分支（返工超上限 / 执行密集无能力 / 无产出证据 / 双审分歧 / 重复失败熔断）
     * 此前只写 {@code taskTimelineService} 与 {@code markManualIntervention}，<b>不写对话流</b>，
     * 导致终态分支上「对话流断档、时间线继续」，用户看到两边对不上。本方法让这些分支与核验正常
     * 路径（{@link #applyVerdict}）一样在对话流可见。</p>
     *
     * <p><b>toolName 硬约束</b>：必须以 {@code subtask_review} 为前缀——前端
     * {@code SubTaskDetail.vue} 的 {@code convRounds} 用 {@code tool.startsWith('subtask_review')}
     * 判定核验轮次；否则这些消息会被错误归入执行轮次。</p>
     *
     * <p><b>write-only 纪律</b>：失败仅告警，绝不阻断核验主链路（与
     * {@link #applyVerdict} 的对话流写入同口径）。仅新增留痕，不改动任何判定 / 状态流转 / 事件语义。</p>
     */
    private void recordReviewSkipConversation(Long subTaskId, Long agentId, String content, String toolName) {
        try {
            conversationService.addMessage(subTaskId, agentId, "assistant", "agent", content, toolName);
        } catch (Exception e) {
            log.warn("核验跳过对话流写入失败（不阻断核验）: subTaskId={}, toolName={}, err={}",
                    subTaskId, toolName, e.getMessage());
        }
    }

    /** 自动核验落 review_record（仅记录；失败不阻断主链路）。score 缺失时按判定结果兜底并限幅 1~5。 */
    private void recordAutoReviewQuietly(SubTaskView subTask, Long reviewerAgentId,
                                          ReviewResult result, ReviewVerdict verdict) {
        Long subTaskId = subTask.id();
        try {
            int fallback = result == ReviewResult.APPROVED ? 3 : 1;
            int score = verdict.getScore() != null ? verdict.getScore() : fallback;
            score = Math.max(1, Math.min(5, score));
            // `RV-3`：落库的是归一后的覆盖清单（畸形条目已在解析阶段丢弃），不是模型原文
            List<Map<String, String>> coverage = ReviewCoverageParser.toMaps(
                    ReviewCoverageParser.parse(verdict.getCoverage()));
            // `RV-5`：判定快照与 review_record 同事务落库——复判时据此判断「对象是否还是原判对象」。
            // `RV-6`：驳回记录额外冻结判定当时的五段证据（附件返工失效后仍可复判）
            ReviewEvidenceView frozenEvidence = result == ReviewResult.REJECTED
                    ? reviewExecutionEngine.buildEvidenceView(subTask) : null;
            Map<String, Object> snapshot = reviewEvidenceAssembler.buildReviewSnapshot(
                    subTask, result, frozenEvidence);
            reviewService.recordAutoReview(subTaskId, reviewerAgentId, result, score,
                    verdict.getIssues(), verdict.getComment(), coverage, snapshot);
        } catch (Exception e) {
            log.warn("自动核验落 review_record 失败（不阻断主链路）: subTaskId={}, err={}",
                    subTaskId, e.getMessage());
        }
    }

    /**
     * 解析核验判定 JSON；不可解析返回 null（用方据此停留 REVIEW）。
     * 解析逻辑委托 {@link VerdictParser}（fence 剥离 + 未转义反斜杠修复）。
     */
    @Override
    public ReviewVerdict parseVerdict(String rawOutput) {
        return verdictParser.parseVerdict(rawOutput);
    }
}
