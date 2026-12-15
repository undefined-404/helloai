package com.helloai.core.review.support;

import com.helloai.common.config.ReviewProperties;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.TaskContextKeys;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.domain.AgentTask;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.port.MediaRef;
import com.helloai.core.agent.runtime.git.DeliveryShaGate;
import com.helloai.core.agent.runtime.git.GitDispatchPayload;
import com.helloai.core.agent.service.ConversationService;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.agent.support.ImageInputCapabilityPolicy;
import com.helloai.core.review.service.SubTaskReviewService;
import com.helloai.core.task.entity.TaskTimeline;
import com.helloai.core.task.port.ConstraintRefView;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.UncertaintyView;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 单次核验执行引擎（§7.8 拆分：核验执行与编排分离，SubTaskReviewServiceImpl 迁出）。
 *
 * <p>职责边界：渲染核验 Prompt → 平台 LLM 调用 → 对话流双写 → 判定解析（不可解析时<b>即时重试一次</b>）。
 * <b>不改状态不落库</b>：失败/（重试后仍）不可解析返回空 outcome（内部已记日志/timeline），
 * 由调用方决定停留 REVIEW 或按共识落地。</p>
 *
 * <p>单审（doReview）、双审（doDualReview）、抽检复审（ReviewRecheckExecutor）
 * 三方共用同一执行口径，保证判定语义一致。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewExecutionEngine {

    private static final String PROMPT_TEMPLATE_PATH = "prompts/subtask-review.md";

    /** 自审信号注入上限（防止失败原因列表撑大核验 Prompt）。 */
    private static final int SELF_REVIEW_SIGNAL_MAX_CHARS = 800;

    /**
     * 不可解析即时重试的追加段：只重申输出契约，<b>不改判定规则</b>。
     *
     * <p>真机实测的失败形态是「先吐自然语言思维链」或「工具轮次后丢 JSON」（两场景各命中一次），
     * 故把「只输出一个 JSON 对象 + 首尾必须是花括号」显式压到 prompt 末尾 —— 贴近失败点，
     * 而不是在 systemPrompt 里加一条通用纪律（{@code AgentTask.systemPrompt} 当前为空串，
     * 且该段被多个进循环面共用，改它会影响执行侧）。</p>
     */
    private static final String UNPARSEABLE_RETRY_SUFFIX = String.join("\n",
            "",
            "---",
            "**上一轮你的输出无法解析为核验判定，本轮只输出一个 JSON 对象**：",
            "- 不要输出任何自然语言说明、思考过程、Markdown 代码块围栏或前后缀；"
                    + "首个字符必须是 `{`，最后一个字符必须是 `}`。",
            "- 字段：pass(布尔) / score(1~5 整数) / issues(字符串，不通过时必填四元组) / comment(一句话结论) /"
                    + " analysis(逐条核验分析) / missingEvidence(数组) / coverage(数组，每条验收标准一个对象)。",
            "- 判定规则与核验要求完全按下文执行，本轮不得因为「只是重述格式」而改变结论。");

    /**
     * 单次核验结果（`RV-2`）：结构化判定 + 静态校验 findings。
     *
     * <p>{@link #inconclusive()} 为 true 表示存在 {@code BLOCK} 级 finding，当前三个来源：
     * 判定自相矛盾（驳回却给满分）、驳回侧证据不可得、<b>通过侧视觉证据不可得</b>（`VU-6b`）。
     * 调用方据此落 {@code INCONCLUSIVE}、停 REVIEW 转人工，不得再按 pass/score 推进状态。
     * 静态校验开关关闭时「判定类」findings 全部归零，但<b>视觉证据不可得仍会产出</b>——
     * 它是安全边界而非质量校验，不受该开关控制（见 {@code collectFindings} 的 javadoc）。</p>
     */
    public record ExecutionOutcome(SubTaskReviewService.ReviewVerdict verdict,
                                   List<ReviewVerdictValidator.Finding> findings) {

        public ExecutionOutcome {
            findings = findings == null ? List.of() : List.copyOf(findings);
        }

        public static ExecutionOutcome empty() {
            return new ExecutionOutcome(null, List.of());
        }

        /** 是否存在 BLOCK 级 finding（判定不可采信）。 */
        public boolean inconclusive() {
            return !blockFindings().isEmpty();
        }

        public List<ReviewVerdictValidator.Finding> blockFindings() {
            return findings.stream()
                    .filter(f -> f.severity() == ReviewVerdictValidator.Severity.BLOCK)
                    .toList();
        }
    }

    private final PlatformAgentExecutionService platformAgentExecutionService;
    private final ConversationService conversationService;
    private final TaskTimelineService taskTimelineService;
    private final VerdictParser verdictParser;
    private final ReviewEvidenceAssembler reviewEvidenceAssembler;
    private final SubTaskService subTaskService;
    private final TaskService taskService;
    private final ReviewProperties reviewProperties;
    private final ReviewEvidenceMaterializer evidenceMaterializer;
    /**
     * 「本次核验所用 reviewer 模型能不能看图」的唯一判定（`VU-2`）。
     *
     * <p>注入的是 {@code agent.support} 的同一个策略组件——与对话面
     * （{@code AgentChatClientServiceImpl}）、执行面（{@code AgentRuntimeContextAssembler}）
     * <b>同源</b>。核验侧若自写一份判据，就会出现「同一个 reviewer 模型在执行面能看图、
     * 在核验面不能」这种最难排查的形态（判据 4）。</p>
     */
    private final ImageInputCapabilityPolicy imageInputCapabilityPolicy;

    /**
     * 单次核验（不改状态不落库）：渲染 Prompt → LLM 调用 → 对话流双写 → 解析判定；
     * 失败/不可解析返回 null（内部已记日志/timeline，用方据此停留 REVIEW 等人工）。
     *
     * <p>默认走单审链路（{@link ReviewChannel#SINGLE}），双审/抽检显式传链路来源，
     * 对话流消息类型随链路切换（subtask_review_* / subtask_dual_review_* /
     * subtask_recheck_*），保证执行对话流可分辨三种链路。</p>
     *
     * @param subTask  待核验子任务
     * @param reviewer 核验 Reviewer Agent
     * @return 结构化判定 + 静态校验 findings；LLM 调用失败/超时、或不可解析且即时重试仍失败时 verdict 为 null
     */
    public ExecutionOutcome execute(SubTaskView subTask, AgentProfileSnapshot reviewer) {
        return execute(subTask, reviewer, ReviewChannel.SINGLE);
    }

    /**
     * 单次核验（不改状态不落库）：同 {@link #execute(SubTaskView, AgentProfileSnapshot)}，按链路来源
     * 切换对话流消息类型前缀（单审/双审/抽检三态可分辨）。
     *
     * <p>本入口走<b>当前证据路径</b>（`RV-15`）：渲染 Prompt 前后台自动把受审附件物化进
     * reviewer 沙箱（{@link ReviewEvidenceMaterializer}），物化结果以「证据就位清单」段拼进
     * Prompt —— 模型零操作拿到可执行证据，不需要再「想起」stage 工具。</p>
     *
     * @param subTask  待核验子任务
     * @param reviewer 核验 Reviewer Agent
     * @param channel  链路来源（SINGLE / DUAL / RECHECK），决定消息类型前缀
     * @return 结构化判定 + 静态校验 findings；LLM 调用失败/超时、或不可解析且即时重试仍失败时 verdict 为 null
     */
    public ExecutionOutcome execute(SubTaskView subTask, AgentProfileSnapshot reviewer, ReviewChannel channel) {
        // B4-2：git 子任务无候选 / 候选验收未绑定同一候选 sha ⇒ fail-close，不进入审核判定
        if (hasGitDispatch(subTask)) {
            Map<String, Object> delivery = deliveryEvidence(subTask);
            String candidateSha = valueOf(delivery == null ? null : delivery.get("candidateSha"));
            String verifiedSha = valueOf(delivery == null ? null : delivery.get("verifiedSha"));
            String acceptanceStatus = valueOf(delivery == null ? null : delivery.get("acceptanceStatus"));
            if (!DeliveryShaGate.candidateReady(candidateSha, verifiedSha, acceptanceStatus)) {
                log.warn("git 子任务缺少候选绑定（candidateSha={} verifiedSha={} acceptanceStatus={}），按 fail-close 不执行审核: subTaskId={}",
                        candidateSha, verifiedSha, acceptanceStatus, subTask.id());
                return ExecutionOutcome.empty();
            }
        }
        // `VU-2`：能力判定 → 证据装配（含媒体引用与说明，一次算完）→ 执行。
        // 判定必须用 reviewer 实际绑定的模型（`AgentProfileSnapshot.modelType`），
        // 而不是「核验场景该用什么模型」——两者在本项目会因 provider 回落而分叉（不变量 I-2）。
        // 用短路写而不是 `reviewer == null ? null : ...`：后者会得出一个「可能为 null 的实参」，
        // 一旦将来有人再加同名重载就又是歧义（本类已因此撞过一次编译错）。
        //
        // `G-055` ①：**必须同时看 Agent 声明的能力位**。只判模型元数据时，
        // `agent.capabilities.supportsImageUnderstanding` 是只写不读的死字段——
        // 运营在注册时取消勾选「支持看图」，平台照旧把图送进 reviewer，声明毫无约束力。
        // 两侧判据的分工：模型元数据答「provider 收不收图」（硬约束，拒收即 400），
        // 能力位答「这个 Agent 被允许收图吗」（治理意图）⇒ 取 AND，任一不成立都不送图。
        // 能力位本身已是「声明 AND 模型支持」的收敛结果（AgentController.convergeModalityCapabilities），
        // 故此处与模型元数据再 AND 一次是幂等的，作用是把「声明被撤销」这一变化接进链路。
        boolean mediaVisible = reviewer != null
                && reviewer.imageUnderstandable()
                && imageInputCapabilityPolicy.supportsImageInputByModelType(reviewer.modelType());
        ReviewEvidenceAssembler.EvidenceContent content =
                reviewEvidenceAssembler.buildEvidenceContent(subTask, mediaVisible);
        return execute(subTask, reviewer, channel, buildEvidenceView(subTask, content),
                content.mediaRefs(), materializeEvidenceQuietly(subTask), content.unviewableImageCount());
    }

    /**
     * 用冻结证据复判（`RV-6`）：证据五段由调用方提供（通常来自 `review_record.snapshot.frozenEvidence`），
     * 不再读当前附件/产出——驳回记录返工后原件已失效，读当前视图必然漂移。
     *
     * <p><b>F3：冻结证据路径不物化</b>。冻结复判重放的是驳回时冻结的<b>文本</b>证据做漂移检测，
     * 返工后当前附件可能已被替换——若同时物化当前文件，模型会「Prompt 看冻结文本、沙箱跑当前文件」
     * 自相矛盾，且给漂移检测注入未冻结的活通道。{@code evidence == null} 时回落当前证据路径
     * （等价 {@link #execute}，此时照常物化）。</p>
     *
     * @param evidence 冻结证据；null ⇒ 回退到当前证据装配（与 {@link #execute} 等价）
     */
    public ExecutionOutcome executeWithEvidence(SubTaskView subTask, AgentProfileSnapshot reviewer,
                                                ReviewChannel channel, ReviewEvidenceView evidence) {
        if (evidence != null) {
            // `VU-2`：冻结复判**不送当前活的媒体**——与 F3「冻结路径不物化」同一条理由：
            // 复判重放的是原判冻结的文本证据，若同时把返工后的当前图片送进消息，
            // 模型就会「照着冻结文本判、眼里却看着新图」，漂移检测被活通道污染。
            //
            // `VU-6b`：冻结路径同样传 0 —— 复判重放的是**已发生过的判定**，当时能不能看图
            // 已定格在冻结证据里；此刻再按当前 reviewer 的能力重判一次，会让同一条记录
            // 因换了个 reviewer 就从「通过」变「不可采信」，那是把能力判定当成事后审计用。
            return execute(subTask, reviewer, channel, evidence, List.of(), null, 0);
        }
        return execute(subTask, reviewer, channel);
    }

    /**
     * 装配本次核验的证据视图（五段文本）：Prompt 渲染、编码检测（`RV-7`）与
     * 驳回侧冻结（`RV-6`）共用同一来源，避免三处各读一遍附件正文。
     *
     * <p>`VU-2` 起媒体说明是第 8 段（{@link ReviewEvidenceView#mediaVisibility()}）；
     * 本无参入口按<b>看不到图</b>装配（保守默认），想启用看图用
     * {@link #buildEvidenceView(SubTaskView, boolean)}。</p>
     */
    public ReviewEvidenceView buildEvidenceView(SubTaskView subTask) {
        return buildEvidenceView(subTask, false);
    }

    /**
     * 证据视图（显式媒体能力口径）：供冻结侧（`RV-6`）与方法内部共用。
     *
     * @param mediaVisible 判定当时所用模型是否能看图（决定媒体段的措辞与是否列图）
     */
    public ReviewEvidenceView buildEvidenceView(SubTaskView subTask, boolean mediaVisible) {
        return buildEvidenceView(subTask, reviewEvidenceAssembler.buildEvidenceContent(subTask, mediaVisible));
    }

    /** 证据视图（装配结果已就绪）：避免同一份证据在一条链上被装配两次（判据 32）。 */
    private ReviewEvidenceView buildEvidenceView(SubTaskView subTask,
                                                 ReviewEvidenceAssembler.EvidenceContent content) {
        Map<String, Object> delivery = deliveryEvidence(subTask);
        return new ReviewEvidenceView(
                reviewEvidenceAssembler.extractExecutionOutput(subTask),
                reviewEvidenceAssembler.buildAttachmentList(subTask),
                content.attachmentContent(),
                reviewEvidenceAssembler.verificationSignal(reviewEvidenceAssembler.extractRawOutput(subTask)),
                renderSelfReviewSignal(subTask),
                content.mechanicalCheck(),
                content.evidenceLedger(),
                content.mediaVisibility(),
                // `GT-6`②：前端交付物「无测试基建」是**平台事实**，由平台推、不由模型猜
                // （与 verificationSignal / selfReviewSignal 同一条路）
                ReviewTestDimensionSignal.render(subTask),
                valueOf(delivery == null ? null : delivery.get("candidateSha")),
                valueOf(delivery == null ? null : delivery.get("baseSha")),
                valueOf(delivery == null ? null : delivery.get("candidateDiff")),
                valueOf(delivery == null ? null : delivery.get("candidateWorkDir")));
    }

    private static boolean hasGitDispatch(SubTaskView subTask) {
        if (subTask == null || subTask.context() == null) {
            return false;
        }
        GitDispatchPayload payload = GitDispatchPayload.from(subTask.context().get(GitDispatchPayload.KEY));
        return payload != null && payload.branchName() != null && !payload.branchName().isBlank();
    }

    private Map<String, Object> deliveryEvidence(SubTaskView subTask) {
        if (subTask == null || subTask.taskId() == null || taskService == null) {
            return null;
        }
        try {
            TaskView task = taskService.getView(subTask.taskId());
            if (task == null || task.context() == null) {
                return null;
            }
            Object raw = task.context().get(TaskContextKeys.GIT_DELIVERY);
            if (!(raw instanceof Map<?, ?> map)) {
                return null;
            }
            Map<String, Object> copy = new HashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return copy;
        } catch (Exception e) {
            log.debug("读取 task.context.gitDelivery 失败: taskId={}, err={}", subTask.taskId(), e.getMessage());
            return null;
        }
    }

    private static String valueOf(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private ExecutionOutcome execute(SubTaskView subTask, AgentProfileSnapshot reviewer,
                                     ReviewChannel channel, ReviewEvidenceView evidence,
                                     List<MediaRef> mediaRefs, String materializationNote,
                                     int unviewableImages) {
        String prompt = renderPrompt(subTask, evidence);
        if (materializationNote != null && !materializationNote.isBlank()) {
            prompt = prompt + "\n" + materializationNote;
        }
        Attempt attempt = runOnce(subTask, reviewer, channel, prompt, mediaRefs, false);
        if (attempt == null) {
            // 调用异常 / 超时 / 结果失败：已记 execution_failed，**不重试**
            // （重试会再吃一次读超时，把单次核验的最坏时长从 1 倍推到 2 倍，而这类失败与输出格式无关）
            return ExecutionOutcome.empty();
        }
        VerdictParser.ParseResult parsed = attempt.parsed();
        if (parsed.verdict() == null) {
            if (!reviewProperties.isUnparseableRetryEnabled()) {
                recordUnparseable(subTask, reviewer.id(), attempt.rawOutput(), 1);
                return ExecutionOutcome.empty();
            }
            log.warn("自动核验输出不可解析，立即重试一次: subTaskId={}, rawOutput={}",
                    subTask.id(), VerdictParser.summarize(attempt.rawOutput(), 300));
            Attempt retried = runOnce(subTask, reviewer, channel,
                    prompt + UNPARSEABLE_RETRY_SUFFIX, mediaRefs, true);
            if (retried == null) {
                return ExecutionOutcome.empty();
            }
            if (retried.parsed().verdict() == null) {
                recordUnparseable(subTask, reviewer.id(), retried.rawOutput(), 2);
                return ExecutionOutcome.empty();
            }
            log.info("自动核验不可解析重试成功: subTaskId={}", subTask.id());
            parsed = retried.parsed();
        }
        SubTaskReviewService.ReviewVerdict verdict = parsed.verdict();
        List<ReviewVerdictValidator.Finding> findings = collectFindings(
                subTask, verdict, parsed.looseParse(), evidence.executionOutput(), evidence.attachmentContent(),
                evidence.mechanicalCheck(), evidence.evidenceLedger(), unviewableImages);
        recordVerdictFindings(subTask, reviewer.id(), channel, verdict, parsed.looseParse(), findings);
        return new ExecutionOutcome(verdict, findings);
    }

    /**
     * 审核证据自动物化（`RV-15`）——<b>fail-open</b>：物化器整体抛异常不阻断核验，
     * 降级为「物化失败」提示段（引导模型 stage 补拉 / 退回读工具）。
     *
     * <p>只被<b>当前证据路径</b>（三参 {@link #execute}）调用；冻结复判（{@code executeWithEvidence}）
     * 传 {@code null} 跳过（F3）。返回的「证据就位清单」段随不可解析重试轮自动保留——物化一次
     * 够首轮 + 重试轮共用（写入是覆盖语义）。</p>
     */
    private String materializeEvidenceQuietly(SubTaskView subTask) {
        try {
            ReviewEvidenceMaterializer.MaterializationResult result =
                    evidenceMaterializer.materialize(subTask.taskId(), subTask.id());
            return result.renderPromptNote();
        } catch (Exception e) {
            log.warn("审核证据自动物化异常（核验继续，按未物化处理）: subTaskId={}, err={}",
                    subTask.id(), e.getMessage());
            return "---\n**证据物化失败**（平台异常，未注入证据文件）：需要实测时请用 "
                    + "internal_stage_attachment_to_sandbox 按需注入；无法执行时退回 "
                    + "internal_read_attachment_range 分段核对附件内容。";
        }
    }

    /** 单次「调用 → 双写 → 解析」的结果；{@code parsed.verdict()==null} 即「输出不可解析」。 */
    private record Attempt(VerdictParser.ParseResult parsed, String rawOutput) {
    }

    /**
     * 单次「平台 LLM 调用 → 对话流双写 → 判定解析」。
     *
     * @param retry 是否为不可解析后的即时重试：真则在对话流消息类型上加 {@code _retry} 后缀，
     *              使同一子任务的两次尝试在前端可分辨（否则会看到两条同类型 prompt / verdict）
     * @param mediaRefs 随本次核验送模型的图片引用（`VU-2`；空表 = 不送图，行为与改造前一致）
     * @return 解析结果 + 原始输出；调用异常 / 超时 / 结果失败时返回 {@code null}（已记 execution_failed 事件）
     */
    private Attempt runOnce(SubTaskView subTask, AgentProfileSnapshot reviewer,
                            ReviewChannel channel, String prompt, List<MediaRef> mediaRefs, boolean retry) {
        Long subTaskId = subTask.id();
        String kindSuffix = retry ? "_retry" : "";
        AgentResult result;
        try {
            AgentTask agentTask = AgentTask.builder()
                    .subTaskId(subTaskId)
                    .systemPrompt("")
                    .userPrompt(prompt)
                    // REF-8.5：context 补 taskId —— 业务面循环入口据此构造 Run 标识与工具解析上下文
                    // （本面 Task 级信息在手，无需额外查询；亦与其余三个进循环面（均带 taskId）同形）
                    .context(Map.of("subTaskId", subTaskId, "taskId", subTask.taskId(),
                            "scene", "subtask_review"))
                    .requiredCapabilities(Map.of())
                    // G-016 契约层技能注入：核验与执行同一技能清单（mergeSkills 恒非 null）
                    .skills(subTaskService.mergeSkills(subTask.id()))
                    // `VU-2`：图片引用（只存引用不存字节）——字节在请求装配层按能力判定后读，
                    // 两处消费方（业务面循环 / 回落单次链路）共用同一份引用
                    .mediaRefs(mediaRefs == null ? List.of() : mediaRefs)
                    .build();
            result = platformAgentExecutionService.executeSync(reviewer.id(), agentTask);
        } catch (Exception e) {
            log.warn("自动核验 LLM 调用异常，子任务停留 REVIEW: subTaskId={}, err={}", subTaskId, e.getMessage());
            recordExecutionFailureQuietly(subTask, reviewer.id(), channel, "exception",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
        if (result == null || !result.isSuccess()) {
            log.warn("自动核验 LLM 调用失败，子任务停留 REVIEW: subTaskId={}, err={}",
                    subTaskId, result != null ? result.getErrorMessage() : "null_result");
            recordExecutionFailureQuietly(subTask, reviewer.id(), channel,
                    result == null ? "null_result" : "result_failed",
                    result != null ? result.getErrorMessage() : "");
            return null;
        }

        // 对话流双写：核验 Prompt + REVIEWER 分析原文全量落 conversation_message
        // （消息类型随链路来源切换：subtask_review_* / subtask_dual_review_* / subtask_recheck_*，
        // 重试轮再加 _retry 后缀），不可解析时同样保留原始输出（正是人工兜底最需要看的内容）；
        // 失败不阻断核验主链路。
        // 三条消息经 writeConversationQuietly 逐条独立 try-catch：单条偶发写入失败
        // （如连接短暂不可用）不连带丢失其余消息，避免复盘只见结论不见请求/思考/分析
        writeConversationQuietly(subTaskId, null,
                "user", "platform", prompt, channel.toolName("prompt" + kindSuffix));
        // 推理模型的思考过程单独落一条消息（保留 thinking，供前端动态展示）
        if (result.getThinking() != null && !result.getThinking().isBlank()) {
            writeConversationQuietly(subTaskId, reviewer.id(),
                    "assistant", "agent",
                    result.getThinking(),
                    channel.toolName("thinking" + kindSuffix));
        }
        String rawOutput = result.getOutput() != null ? result.getOutput() : "";
        writeConversationQuietly(subTaskId, reviewer.id(),
                "assistant", "agent", rawOutput, channel.toolName("verdict" + kindSuffix));

        return new Attempt(verdictParser.parseWithMeta(rawOutput), rawOutput);
    }

    /**
     * 「输出不可解析」事件（与 {@code execution_failed} 区分：这里 LLM 调用是<b>成功</b>的，只是格式不对）。
     *
     * <p><b>只在最终不可解析时落事件</b>（重试成功不落）——否则时间线会同时出现「核验异常」与
     * 「核验通过」，看起来自相矛盾。两次尝试的可见性由对话流 {@code *_retry} 消息与
     * {@code log.warn} 承担。</p>
     *
     * @param attempts 本次核验已尝试的调用次数（1=未开重试或首轮即终局，2=重试后仍不可解析）
     */
    private void recordUnparseable(SubTaskView subTask, Long reviewerAgentId, String rawOutput, int attempts) {
        log.warn("自动核验输出不可解析，子任务停留 REVIEW 等人工: subTaskId={}, attempts={}, rawOutput={}",
                subTask.id(), attempts, VerdictParser.summarize(rawOutput, 300));
        taskTimelineService.recordEvent(subTask.taskId(), subTask.id(),
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_UNPARSEABLE.code(), AgentRole.REVIEWER,
                reviewerAgentId,
                Map.of("rawOutput", VerdictParser.summarize(rawOutput, 300),
                        "attempts", attempts));
    }

    /**
     * 静态判定校验（`RV-1` / `RV-2`）+ 覆盖批评（`RV-3`）+ 编码损坏检测（`RV-7`）：
     * 三段各由独立开关控制。
     *
     * <p>{@code verdictValidatorEnabled} 关闭 ⇒ 判定校验与覆盖批评都不跑（行为回到改造前，
     * 含不触发 {@code INCONCLUSIVE}）；{@code coverageCriticEnabled} 只关覆盖批评段；
     * {@code encodingDetectionEnabled} 独立于前两者——它只产 {@code WARN}，不影响判定，
     * 即使判定校验器关闭也应继续观测。</p>
     *
     * <p><b>★唯一不受 {@code verdictValidatorEnabled} 控制的项：视觉证据不可得</b>（`VU-6b`）。
     * 前者关掉的是「判定质量校验」（模型自己判得对不对）；后者关掉的是「平台没把证据送到眼前
     * 却放行」——那是安全边界，不是质量口径。**能用一个开关关掉的 fail-close 等于没设**，
     * 而它被关掉的后果（无视觉能力却判视觉类通过）在 {@code review_record} 里完全看不出来。
     * 故这一项写在开关之外，开关只影响「判得准不准」，不影响「能不能闭眼放行」。</p>
     */
    private List<ReviewVerdictValidator.Finding> collectFindings(
            SubTaskView subTask, SubTaskReviewService.ReviewVerdict verdict, boolean looseParse,
            String executionOutput, String attachmentContent,
            String mechanicalCheck, String evidenceLedger, int unviewableImages) {
        List<ReviewVerdictValidator.Finding> findings = new ArrayList<>();
        // `VU-6b`（开关之外，见方法 javadoc）：有图却看不到 + 判通过 ⇒ BLOCK
        ReviewVerdictValidator.Finding visual =
                ReviewEvidenceUnavailability.visualUnavailable(verdict, unviewableImages);
        if (visual != null) {
            findings.add(visual);
        }
        // `GT-6`②：前端交付物判通过却通篇未提测试维度 ⇒ 标出（空集恒真，判据 9）
        // 与 `VU-6b` 同理放在开关之外：这是「空集被当成通过」的 fail-open 形态，
        // 不是可关的判定质量校验；能用一个开关关掉的 fail-close 等于没设。
        ReviewVerdictValidator.Finding testDimension = ReviewTestDimensionSignal.check(subTask, verdict);
        if (testDimension != null) {
            findings.add(testDimension);
        }
        if (reviewProperties.isVerdictValidatorEnabled()) {
            findings.addAll(ReviewVerdictValidator.validate(verdict, subTask.acceptance(), looseParse));
            if (reviewProperties.isCoverageCriticEnabled()) {
                findings.addAll(ReviewCoverageCritic.critique(verdict, subTask.acceptance(),
                        subTask.uncertainties(), mechanicalCheck));
            }
            // `RV-11`：声称值 ↔ 实测值（确定性，容忍度为 0）+ 驳回侧证据不可得出口
            findings.addAll(ReviewClaimComparison.compare(verdict, mechanicalCheck));
            ReviewVerdictValidator.Finding unavailable =
                    ReviewEvidenceUnavailability.detect(verdict, evidenceLedger);
            if (unavailable != null) {
                findings.add(unavailable);
            }
            // 编造附件 id 只留痕、不构成缺口（`gap` 已按三态收敛），否则「编 id 换转人工」成为奖励
            ReviewVerdictValidator.Finding unknownRef =
                    ReviewEvidenceUnavailability.unknownIds(verdict, evidenceLedger);
            if (unknownRef != null) {
                findings.add(unknownRef);
            }
        }
        if (reviewProperties.isEncodingDetectionEnabled()) {
            ReviewEncodingDetector.Result encoding = ReviewEncodingDetector.detect(
                    concatEvidence(executionOutput, attachmentContent));
            if (encoding.corrupted()) {
                findings.add(new ReviewVerdictValidator.Finding(
                        ReviewVerdictValidator.Severity.WARN,
                        ReviewEncodingDetector.OUTPUT_ENCODING_CORRUPTED,
                        encoding.detail()));
            }
        }
        return findings;
    }

    /** 编码检测的输入：执行产出 + 物化附件正文（两段都可能承载交付正文）。 */
    private static String concatEvidence(String executionOutput, String attachmentContent) {
        if (executionOutput == null || executionOutput.isEmpty()) {
            return attachmentContent == null ? "" : attachmentContent;
        }
        if (attachmentContent == null || attachmentContent.isEmpty()) {
            return executionOutput;
        }
        return executionOutput + "\n" + attachmentContent;
    }

    /**
     * `RV-1` / `RV-2` 判定静态校验埋点。
     *
     * <p>{@code Warn} 级 finding 只观测，不改变判定；{@code Block} 级 finding（当前唯一：
     * 「驳回却给满分」）由调用方按 `RV-2` 落 {@code INCONCLUSIVE}，事件 payload 的
     * {@code enforced=true} 即声明「本轮判定已被拦截」。静态校验开关关闭时
     * {@link #collectFindings} 返回空清单，本方法直接返回（零事件）。</p>
     *
     * <p>事件写入失败只降级告警：静态校验是旁路观测，不得影响核验主链路。</p>
     */
    private void recordVerdictFindings(SubTaskView subTask, Long reviewerAgentId, ReviewChannel channel,
                                       SubTaskReviewService.ReviewVerdict verdict, boolean looseParse,
                                       List<ReviewVerdictValidator.Finding> findings) {
        if (findings.isEmpty()) {
            return;
        }
        long blockCount = findings.stream()
                .filter(f -> f.severity() == ReviewVerdictValidator.Severity.BLOCK)
                .count();
        List<Map<String, Object>> items = findings.stream()
                .map(f -> {
                    Map<String, Object> item = new HashMap<>();
                    item.put("severity", f.severity().name());
                    item.put("code", f.code());
                    item.put("detail", f.detail());
                    return item;
                })
                .toList();
        Map<String, Object> payload = new HashMap<>();
        payload.put("channel", channel != null ? channel.name() : "");
        payload.put("pass", verdict.getPass());
        payload.put("score", verdict.getScore());
        payload.put("looseParse", looseParse);
        payload.put("blockCount", blockCount);
        payload.put("warnCount", findings.size() - blockCount);
        payload.put("enforced", blockCount > 0);
        payload.put("findings", items);
        try {
            taskTimelineService.recordEvent(subTask.taskId(), subTask.id(),
                    TimelineEventCode.SUB_TASK_AUTO_REVIEW_VERDICT_WARN.code(), AgentRole.REVIEWER,
                    reviewerAgentId, payload);
        } catch (Exception e) {
            log.warn("核验判定告警事件写入失败（观测降级，不阻断核验）: subTaskId={}, err={}",
                    subTask.id(), e.getMessage());
        }
        log.info("核验判定静态校验命中: subTaskId={}, reviewerAgentId={}, block={}, warn={}",
                subTask.id(), reviewerAgentId, blockCount, findings.size() - blockCount);
    }

    /**
     * `RV-4` 核验调用失败事件（异常 / 结果失败），与「输出不可解析」区分。
     *
     * <p>此前失败路径只有 {@code log.warn}，时间线上看不到「这一轮根本没判」，
     * 事后只能从「没有核验事件」反推。事件按链路来源（SINGLE/DUAL/RECHECK）记 {@code channel}，
     * 双审单侧失败与抽检失败因此可分辨。写入失败只降级告警，不影响「返回 null 停留 REVIEW」契约。</p>
     */
    private void recordExecutionFailureQuietly(SubTaskView subTask, Long reviewerAgentId,
                                               ReviewChannel channel, String reason, String error) {
        try {
            taskTimelineService.recordEvent(subTask.taskId(), subTask.id(),
                    TimelineEventCode.SUB_TASK_AUTO_REVIEW_EXECUTION_FAILED.code(), AgentRole.REVIEWER,
                    reviewerAgentId,
                    Map.of("channel", channel != null ? channel.name() : "",
                            "reason", reason,
                            "error", VerdictParser.summarize(error, 300)));
        } catch (Exception e) {
            log.warn("核验失败事件写入失败（观测降级，不阻断核验）: subTaskId={}, err={}",
                    subTask.id(), e.getMessage());
        }
    }

    /** 核验对话流单条消息写入：失败仅告警（WARN 带异常栈）不阻断核验主链路。 */
    private void writeConversationQuietly(Long subTaskId, Long senderId,
                                          String role, String senderType,
                                          String content, String toolName) {
        try {
            conversationService.addMessage(subTaskId, senderId, role, senderType, content, toolName);
        } catch (Exception e) {
            log.warn("核验对话流写入失败（不阻断核验）: subTaskId={}, toolName={}, err={}",
                    subTaskId, toolName, e.getMessage(), e);
        }
    }

    /**
     * 加载核验 Prompt 模板并替换占位符（证据/附件占位由装配器产出）。
     * `VU-2`：增 {{MEDIA_VISIBILITY}}（媒体可见性说明，四态见 `ReviewEvidenceAssembler#resolveMediaScope`），
     * 与模板 `## 随证据提供的图片` 段同批落地——模板加占位而实现未替换时，残留的
     * {@code {{…}}} 会被 {@code ReviewPromptRenderTest} 抓出来。
     * G-011 D7：增 {{CONSTRAINTS}} + {{UNCERTAINTIES}} 渲染（空时「（无）」），
     * 清偿 G-010 后置缺口③（审查侧 constraints 此前未消费）。
     * G-010 收口：增 {{REQUIRED_SKILLS}} 渲染——审查侧此前只拿到合并后的技能<b>能力</b>
     * （{@code mergeSkills} 注入 AgentTask.skills），看不到子任务<b>要求</b>哪些技能，
     * 因而无法核验「要求的交付形态是否出现」。
     *
     * <p>包可见：供 {@code ReviewPromptRenderTest} 断言「模板占位符 ↔ 渲染实现」零漂移
     * （模板新增占位符而实现未替换时，残留的 {@code {{…}}} 会被被测出）。</p>
     */
    String renderPrompt(SubTaskView subTask) {
        return renderPrompt(subTask, buildEvidenceView(subTask));
    }

    /** 证据面已装配版本：执行链路与冻结复判共用同一渲染（五段全部来自 {@link ReviewEvidenceView}）。 */
    private String renderPrompt(SubTaskView subTask, ReviewEvidenceView evidence) {
        ClassPathResource resource = new ClassPathResource(PROMPT_TEMPLATE_PATH);
        String template;
        try (InputStream in = resource.getInputStream()) {
            template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("读取核验 Prompt 模板失败: " + e.getMessage(), e);
        }
        return template
                .replace("{{SUB_TASK_TITLE}}", VerdictParser.nullToEmpty(subTask.title()))
                .replace("{{SUB_TASK_CONTENT}}", VerdictParser.nullToEmpty(subTask.content()))
                .replace("{{DELIVERABLE}}", VerdictParser.nullToEmpty(subTask.deliverable()))
                .replace("{{ACCEPTANCE}}", VerdictParser.nullToEmpty(subTask.acceptance()))
                .replace("{{CONSTRAINTS}}", renderConstraints(subTask))
                .replace("{{REVIEW_FOCUS}}", renderReviewFocus(subTask))
                .replace("{{CONSTRAINT_REFS}}", renderConstraintRefs(subTask))
                .replace("{{REQUIRED_SKILLS}}", renderRequiredSkills(subTask))
                .replace("{{UNCERTAINTIES}}", renderUncertainties(subTask))
                .replace("{{SELF_REVIEW_SIGNAL}}", evidence.selfReviewSignal())
                .replace("{{EXECUTION_OUTPUT}}", evidence.executionOutput())
                .replace("{{CODE_COMMITS}}", renderCodeCommits(subTask))
                .replace("{{EXECUTOR_WORK_DIR}}", renderExecutorWorkDir(subTask))
                .replace("{{CANDIDATE_SHA}}", evidence.candidateSha().isBlank()
                        ? "（无候选提交）" : evidence.candidateSha())
                .replace("{{BASE_SHA}}", evidence.baseSha().isBlank()
                        ? "（无基线）" : evidence.baseSha())
                .replace("{{CANDIDATE_DIFF}}", evidence.candidateDiff().isBlank()
                        ? "（无候选 diff）" : evidence.candidateDiff())
                .replace("{{CANDIDATE_WORK_DIR}}", evidence.candidateWorkDir().isBlank()
                        ? "（无候选工作目录）" : evidence.candidateWorkDir())
                .replace("{{ATTACHMENT_LIST}}", evidence.attachmentList())
                .replace("{{ATTACHMENT_CONTENT}}", evidence.attachmentContent())
                .replace("{{MECHANICAL_CHECK}}", blankToPlaceholder(evidence.mechanicalCheck(),
                        "（无机械预检结论）"))
                .replace("{{EVIDENCE_LEDGER}}", blankToPlaceholder(evidence.evidenceLedger(),
                        "（无附件注入台账）"))
                .replace("{{VERIFICATION_SIGNAL}}", evidence.verificationSignal())
                // `VU-2`：无媒体附件时给一句明确的「没有图」，而不是留空——
                // 留空会让模型把「本段为空」当成「平台忘了告诉我」，进而凭文件名猜图（不变量 I-4）
                .replace("{{MEDIA_VISIBILITY}}", blankToPlaceholder(evidence.mediaVisibility(),
                        "（本提交未附带图片附件）"))
                // `GT-6`②：非前端任务该段为空，给缺省文案而不是留空
                // （留空会让模型把「本段为空」当成「平台忘了说」，与 `VU-2` I-4 同一个坑）
                .replace("{{TEST_DIMENSION_SIGNAL}}", blankToPlaceholder(evidence.testDimensionSignal(),
                        "（本次交付物非前端 / 界面类，测试维度按常规处理）"));
    }

    /**
     * `GT-9`：把执行者工作目录告诉 reviewer。
     *
     * <p>外部 agent 的提交只在远端，平台已在 review 前取回到 exec 克隆；不注入路径时，
     * reviewer 只会看平台仓 `/workspace/repo`，把「没合并」误判成「没改」并驳回。</p>
     */
    private static String renderExecutorWorkDir(SubTaskView subTask) {
        GitDispatchPayload payload = GitDispatchPayload.from(subTask.context() == null
                ? null : subTask.context().get(GitDispatchPayload.KEY));
        if (payload == null || payload.workDir() == null || payload.workDir().isBlank()) {
            return "（本子任务未声明 gitDispatch.workDir；审核请以候选目录 {{CANDIDATE_WORK_DIR}} 为准）";
        }
        return "`" + payload.workDir() + "`（仅是执行者 clone，用于区分执行现场；审核与验收对象是候选目录 "
                + "{{CANDIDATE_WORK_DIR}}，勿以执行者 clone 为准）";
    }

    /**
     * `GT-4②`：阶段提交清单（reviewer 可见）。
     *
     * <p>只读 {@code sub_task.context.codeCommits}；空 / 非法形态给显式占位，不留空——
     * 留空会让模型把「本段为空」当成「平台忘了说」，与 `VU-2` / `GT-6②` 的占位口径一致。</p>
     */
    private static String renderCodeCommits(SubTaskView subTask) {
        Object raw = subTask.context() == null ? null
                : subTask.context().get(SubTaskContextKeys.CODE_COMMITS);
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return "（本子任务无阶段提交登记）";
        }
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            if (shown++ >= 20) {
                break;
            }
            sb.append("- sha=").append(map.get("sha"))
                    .append(" | note=").append(map.get("note"));
            Object paths = map.get("paths");
            if (paths instanceof List<?> pathList && !pathList.isEmpty()) {
                sb.append(" | paths=").append(pathList);
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    private static String blankToPlaceholder(String value, String placeholder) {
        return value == null || value.isBlank() ? placeholder : value;
    }

    /** D7：执行约束渲染——非空注入「执行约束：…」，空时「（无）」（G-010 缺口③清偿）。 */
    /** `SP-3`：只注入 draftRef 命中当前草案的计划级审查焦点；无则显式占位。 */
    private String renderReviewFocus(SubTaskView subTask) {
        TaskView task = taskService.getView(subTask.taskId());
        if (task == null || task.context() == null) {
            return "（无计划级审查焦点）";
        }
        Object raw = task.context().get(TaskContextKeys.REVIEW_FOCUS);
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return "（无计划级审查焦点）";
        }
        String ref = subTask.draftCode() != null && !subTask.draftCode().isBlank()
                ? subTask.draftCode() : String.valueOf(subTask.id());
        List<String> lines = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            String draftRef = String.valueOf(map.get("draftRef"));
            if (!ref.equals(draftRef)) {
                continue;
            }
            lines.add("- 条件：" + map.get("condition") + " → 预期：" + map.get("expectedBehavior"));
        }
        return lines.isEmpty() ? "（本草案无计划级审查焦点）" : String.join("；", lines);
    }

    private String renderConstraints(SubTaskView subTask) {
        return subTask.constraints() != null && !subTask.constraints().isBlank()
                ? subTask.constraints() : "（无）";
    }

    /**
     * G-037：约束文档引用渲染——非空逐项以「；」连接（{@code kind:ref[scope: ...]}），
     * 空列表/全非法项时「（无）」。只携带摘要，正文由执行侧 internal_load_constraint_doc 读取，
     * 审查侧不加载文档（fail-open：引用缺失不应阻断核验）。
     */
    private String renderConstraintRefs(SubTaskView subTask) {
        List<ConstraintRefView> refs = subTask.constraintRefs();
        if (refs == null || refs.isEmpty()) {
            return "（无）";
        }
        List<String> parts = new ArrayList<>();
        for (ConstraintRefView ref : refs) {
            if (ref == null || ref.ref() == null || ref.ref().isBlank()) {
                continue;
            }
            String kind = ref.kind() == null ? "" : ref.kind();
            if (ref.scope() == null || ref.scope().isEmpty()) {
                parts.add(kind + ":" + ref.ref());
            } else {
                parts.add(kind + ":" + ref.ref() + "[scope: " + String.join(",", ref.scope()) + "]");
            }
        }
        return parts.isEmpty() ? "（无）" : String.join("；", parts);
    }

    /**
     * G-010：技能要求渲染——非空逐项以「、」连接（过滤空白项），空时「（无）」。
     *
     * <p>只渲染<b>要求</b>（{@code sub_task.required_skills}），不渲染 Agent 实际持有的技能集：
     * 后者已由 {@code mergeSkills} 作为能力注入，审查侧需要的是「本该交付什么形态」的判据。</p>
     */
    private String renderRequiredSkills(SubTaskView subTask) {
        if (subTask.requiredSkills() == null || subTask.requiredSkills().isEmpty()) {
            return "（无）";
        }
        String joined = subTask.requiredSkills().stream()
                .filter(s -> s != null && !s.isBlank())
                .collect(Collectors.joining("、"));
        return joined.isEmpty() ? "（无）" : joined;
    }

    /**
     * 平台自审闸门信号（`SR-3` 观测回流）：把时间线上最近一次 `self_review_evidence_checked` /
     * `self_review_failed` 的结论注入核验 Prompt。
     *
     * <p><b>为什么需要</b>：自审闸门重跑耗尽后按既有口径「只留痕、不改出口」，`self_review_failed`
     * 只落在时间线；reviewer 看不到这条平台事实，就无法在「执行方自报证据与台账不一致」时从严
     * （真机样本：自报 digest 与台账两条记录均不符，reviewer 仍按附件正文判 `APPROVED`）。</p>
     *
     * <p><b>口径</b>：只注入事实与从严要求，<b>不直接改判定</b>——是否 pass 仍由 reviewer 按自己的
     * 独立证据决定；沙箱降级 / 闸门关闭 / 无自审记录均显式标注「不得视为已自审」。</p>
     *
     * <p>读取失败只降级为「状态不可读」，不影响核验主链路（时间线是旁路事实源）。
     * 同日多次执行（返工）取时间线中**最后一条**对应事件，避免用旧一轮的失败误伤新交付。</p>
     */
    String renderSelfReviewSignal(SubTaskView subTask) {
        if (subTask == null || subTask.id() == null) {
            return "（无子任务上下文，自审状态未知）";
        }
        if (!reviewProperties.isSelfReviewEnabled()) {
            // 回滚面：自审功能关闭时不注入失败语义，避免把「功能关闭」误读成「交付有问题」
            return "（自审未启用）";
        }
        List<TaskTimeline> events;
        try {
            events = taskTimelineService.listBySubTaskId(subTask.id());
        } catch (Exception e) {
            log.warn("自审信号读取失败（核验继续，按未知处理）: subTaskId={}, err={}",
                    subTask.id(), e.getMessage());
            return "（自审状态不可读：时间线查询失败，不得据此视为自审通过）";
        }
        int checkedIndex = -1;
        int failedIndex = -1;
        int size = events == null ? 0 : events.size();
        for (int i = 0; i < size; i++) {
            TaskTimeline event = events.get(i);
            if (event == null || event.getEventType() == null) {
                continue;
            }
            if (TimelineEventCode.SUB_TASK_EXECUTE_START.code().equals(event.getEventType())) {
                // 返工后只看**本轮**执行：上一轮的自审失败不得污染新交付的核验
                checkedIndex = -1;
                failedIndex = -1;
            } else if (TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code().equals(event.getEventType())) {
                checkedIndex = i;
            } else if (TimelineEventCode.SELF_REVIEW_FAILED.code().equals(event.getEventType())) {
                failedIndex = i;
            }
        }
        if (checkedIndex < 0 && failedIndex < 0) {
            return "（本轮无自审记录：执行器未走收尾自审轮，不得据此视为自审通过）";
        }
        TaskTimeline checked = checkedIndex >= 0 ? events.get(checkedIndex) : null;
        TaskTimeline failed = failedIndex >= 0 ? events.get(failedIndex) : null;
        Map<String, Object> checkedPayload = checked != null && checked.getPayload() != null
                ? checked.getPayload() : Map.of();
        Map<String, Object> failedPayload = failed != null && failed.getPayload() != null
                ? failed.getPayload() : Map.of();
        String tier = text(checkedPayload.get("gateTier"));
        String selfReview = text(checkedPayload.get("selfReview"));
        if ("degraded_no_sandbox".equals(selfReview) || "SKIPPED_NO_SANDBOX".equals(tier)) {
            return "（自审降级：沙箱未启用，未产生一手证据，不得视为已自审）";
        }
        if ("SKIPPED_DISABLED".equals(tier) || "SKIPPED_NO_SUB_TASK".equals(tier)) {
            return "（自审未执行：" + tier + "，不得据此视为自审通过）";
        }
        boolean failedLatest = failedIndex > checkedIndex;
        boolean passed = checked != null && Boolean.TRUE.equals(checkedPayload.get("gatePassed"));
        if (!failedLatest && passed) {
            return "（本轮自审已通过：gateTier=" + orUnknown(tier) + "，gatePassed=true）";
        }
        StringBuilder sb = new StringBuilder("⚠ 平台自审闸门未通过（平台时间线事实，不是执行方自述）：");
        sb.append("\n- 档位：").append(orUnknown(tier))
                .append("；证据对账=").append(orUnknown(selfReview));
        if (checkedPayload.get("claimedCount") != null || checkedPayload.get("ledgerCount") != null) {
            sb.append("（自报 ").append(orUnknown(checkedPayload.get("claimedCount")))
                    .append(" 条 / 台账 ").append(orUnknown(checkedPayload.get("ledgerCount")))
                    .append(" 条）");
        }
        if (failed != null) {
            sb.append("\n- 重跑：").append(orUnknown(failedPayload.get("retryCount")))
                    .append(" 次后仍不合格（self_review_failed 已落）");
        }
        List<String> reasons = asTextList(failed != null
                ? failedPayload.get("failures") : checkedPayload.get("mismatches"));
        if (!reasons.isEmpty()) {
            sb.append("\n- 失败原因：").append(String.join("；", reasons));
        }
        sb.append("\n核验要求：不得仅凭执行方 VERIFICATION 自报证据判 pass=true；")
                .append("必须用附件正文 / 沙箱 / 接口等你能独立看到的证据确认，")
                .append("无法确认时 pass=false 并在 issues 中写明。");
        return VerdictParser.summarize(sb.toString(), SELF_REVIEW_SIGNAL_MAX_CHARS);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String orUnknown(Object value) {
        String text = text(value);
        return text.isBlank() ? "?" : text;
    }

    private static List<String> asTextList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> texts = new ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                texts.add(String.valueOf(item));
            }
        }
        return texts;
    }

    /** D7：不确定性申报渲染——有 ref（U1/U4）时逐条「[ref][kind] note」，空时「（无）」（空白 note 条目跳过）。 */
    private String renderUncertainties(SubTaskView subTask) {
        if (subTask.uncertainties() == null || subTask.uncertainties().isEmpty()) {
            return "（无）";
        }
        StringBuilder sb = new StringBuilder();
        for (UncertaintyView u : subTask.uncertainties()) {
            if (u.note() == null || u.note().isBlank()) {
                continue;
            }
            sb.append("- [");
            // ref 必须进 Prompt：覆盖批评器优先按 ref 认定「已处理」，模型看不到编号就只能逐字复述长 note
            if (u.ref() != null && !u.ref().isBlank()) {
                sb.append(u.ref().trim()).append("][");
            }
            sb.append(u.kind()).append("] ").append(u.note()).append('\n');
        }
        return sb.length() > 0 ? sb.toString().trim() : "（无）";
    }
}
