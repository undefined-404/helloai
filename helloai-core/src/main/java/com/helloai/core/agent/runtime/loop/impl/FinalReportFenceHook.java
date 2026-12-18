package com.helloai.core.agent.runtime.loop.impl;

import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.config.ReviewProperties;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.chat.ChatResponseContentExtractor;
import com.helloai.core.agent.port.TaskTimelinePort;
import com.helloai.core.agent.runtime.cancel.AgentCancelledException;
import com.helloai.core.agent.runtime.cancel.CancellableToolExecutor;
import com.helloai.core.agent.runtime.cancel.CancellationToken;
import com.helloai.core.agent.runtime.loop.AgentUsage;
import com.helloai.core.agent.tool.ToolExecutionResult;
import com.helloai.core.agent.tool.ToolExecutor;
import com.helloai.core.agent.tool.impl.ToolCallbackToolExecutor;
import com.helloai.core.agent.runtime.loop.AgentLoopResult;
import com.helloai.core.agent.tool.ToolInvocationContext;
import com.helloai.core.agent.runtime.sandbox.SandboxCallLedger;
import com.helloai.core.agent.runtime.sandbox.SandboxExecutionToolContributor;
import com.helloai.core.shared.util.DeliverableDraft;
import com.helloai.core.shared.util.VerificationFence;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Locale;
import java.util.HashSet;

/**
 * 内部 LLM 提交前自我审计的收尾轮（REF-8.4 ②，{@link LoopHook} 的 {@code beforeTerminate} 首条实现）。
 *
 * <p>内部 LLM 提交产物前须自审，{@code VERIFICATION/STATUS/NEXT_STEPS} 围栏是其「已核对交付物」的声明；
 * 缺/不合格围栏 ⇒ 恰好一次无工具重跑（追加式保留草稿正文、末尾补围栏），不重入、不循环。
 * 只对内部 LLM 生效（外部 Agent 走平台 reviewer）；产出是否真符合仍归 reviewer 审核。
 * 出口分类 ④（`D-2026-10-13-6` 口径 A）用宽松 {@code containsMarker}，完全无 {@code VERIFICATION:} 痕迹才 fail-close。</p>
 *
 * <p><b>判定落出口而非 prompt 指令</b>：模型可能不遵从「保留草稿正文」，故收尾轮产出若不含草稿正文
 * （{@link #preservesDraftBody} 空白无关比对）一律回退「原草稿 + 围栏段」。例外：草稿剔空白后低于
 * {@link #NEAR_BLANK_DRAFT_CHARS}（200 字符）视为无实质内容可丢，围栏合格即直接采信，避免丢掉唯一完整交付物。</p>
 *
 * <p>只改 {@link AgentLoopResult}（循环出口），不碰 {@code SubTaskStatus} 状态机与 {@link AgentLoopTermination#messages()}。</p>
 */
@Slf4j
@Component
public class FinalReportFenceHook implements LoopHook {

    /**
     * 收尾轮放开的沙箱命令执行工具（`SR-1`）。
     *
     * <p>与 {@link SandboxExecutionToolContributor#TOOL_INTERNAL_RUN_IN_SANDBOX} 同一常量，
     * 不写字面量：工具改名/迁移时两处一起改，防白名单静默失效。沙箱未启用时该工具本就不在
     * {@code enabledToolCallbacks} 里（可用性声明在贡献者侧），故此处不需要第二份开关判断。</p>
     */
    static final String SANDBOX_TOOL_NAME = SandboxExecutionToolContributor.TOOL_INTERNAL_RUN_IN_SANDBOX;

    /**
     * 收尾轮放开的台账查询工具（`SL-5`）。
     *
     * <p><b>为什么要放开</b>：`SL-5` 的 {@code EVIDENCE} 改为引用 {@code callId}，而模型未必记得
     * 历史轮次返回的 ID；不允许它查询就只能瞎填或放弃证据。查询本身零执行、零副作用
     * （只读内存台账），故<b>不</b>消耗 {@link #FINALIZE_SANDBOX_MAX_CALLS} 预算。</p>
     */
    static final String LIST_CALLS_TOOL_NAME = SandboxExecutionToolContributor.TOOL_INTERNAL_LIST_SANDBOX_CALLS;

    /**
     * 收尾轮沙箱调用上限（`SR-1`，N=3）。
     *
     * <p><b>按基线差值计</b>：计数器在进入收尾轮时从 0 起，只统计<b>本轮</b>调用——
     * 历史 turn 已调用 5 次也不消耗本预算（`sandboxToolCallCount(messages)` 是整轮累计，
     * 直接拿它比会「一进收尾轮即超限」）。</p>
     *
     * <p><b>为什么上限做在回调里</b>：收尾轮是 {@code chatModel.call(...)} 直呼，不走
     * {@code ChatModelToolLoop}，没有「每次工具调用」的钩子时机 ⇒ 只能由计数装饰器
     * （{@link BudgetedSandboxCallback}）在第 N+1 次直接回错误 ToolResponse。</p>
     */
    static final int FINALIZE_SANDBOX_MAX_CALLS = 3;

    /**
     * 围栏第四条：可机读证据（`SR-2` / `SL-5`，收尾指令共用同一文案，防漂移）。
     *
     * <p>`SL-5` 起证据改为<b>引用台账条目</b>：模型只填 {@code callId}，命令 / 退出码 / 截断标志
     * 全部由平台台账提供——模型少填三项事实，就少三处可编造的面。旧四字段格式仍被解析器兼容
     * 一版（见 {@link SelfReviewEvidenceParser}）。</p>
     */
    static final String EVIDENCE_LINE_TEMPLATE =
            "EVIDENCE: [{\"kind\":\"sandbox_exec\",\"callId\":\"<c17>\"}]";

    /**
     * 沙箱未启用时的自审标签（`SR-4`）。
     *
     * <p><b>为什么必须是独立标签而不是 {@code missing}</b>：{@code missing} 的含义是
     * 「模型该给证据却没给」，属自审不合格；{@code degraded_no_sandbox} 的含义是
     * 「平台没给模型一手证据的机会」，属环境降级。两者混在一个标签里，统计上就会把
     * 「沙箱关着的自述」算进「已自审」——正是本项要禁止的口径污染。</p>
     */
    static final String DEGRADED_NO_SANDBOX = "degraded_no_sandbox";

    /**
     * 收尾指令（追加式）：让模型对照任务要求核验草稿，但<b>原样保留草稿正文</b>、仅在末尾追加围栏四行——
     * 不重写草稿（防丢细节，而 ④ 只查 containsMarker 会上当），收敛输出面、稳上下文。
     */
    private static final String FINALIZE_HEADER_INSTRUCTION =
            "请对照上面的【本轮任务要求】对《报告草稿》做一次自我审计。"
                    + "要求：原样保留草稿正文，不得改写、删减或扩写草稿内容；"
                    + "如需一手证据，可在本轮调用 " + SANDBOX_TOOL_NAME
                    + " 做验证（最多 " + FINALIZE_SANDBOX_MAX_CALLS + " 次，超出会被平台拒绝）；"
                    + "返回值与 " + LIST_CALLS_TOOL_NAME + " 都会给出条目 ID（callId）；"
                    + "仅在草稿末尾追加如下围栏四行（不要省略；EVIDENCE 只引用真实执行过的 callId，未执行则填 []）：\n"
                    + "VERIFICATION:\n- <针对交付物是否满足本轮需求要点的核实说明>\n"
                    + "STATUS: <DONE 或 BLOCKED>\n"
                    + "NEXT_STEPS: <如已全部完成则填 无，否则列出下一步>\n"
                    + EVIDENCE_LINE_TEMPLATE;

    /** 收尾轮模型调用有界重试次数（覆盖瞬时故障，如网络 / 429 抖动）。 */
    private static final int FINALIZE_MAX_ATTEMPTS = 2;

    /**
     * 空草稿收尾指令（增补）。
     *
     * <p><b>为什么不能沿用 {@link #FINALIZE_HEADER_INSTRUCTION}</b>：那条指令是「原样保留草稿正文、
     * 只在末尾追加围栏」。草稿为空时它等价于「给一份空文档做审计」——实测 MiniMax 直接回
     * 「草稿为空、无法核实」的 BLOCKED 自述，被 ③b 采信后变成<b>假成功</b>（success=true 但零交付物）。
     * 空草稿场景真正需要的是「依据任务要求 + 已做的调研，从头写出正文」。</p>
     */
    private static final String FINALIZE_WRITE_INSTRUCTION =
            "《报告草稿》当前为空——你此前的轮次已用于工具调研，但**正文从未写出**。"
                    + "现在请直接依据上面的【本轮任务要求】与下方的调研结果，"
                    + "写出**完整交付物正文**（Markdown，覆盖全部验收要点；不要写开场白、不要只给自述）。"
                    + "如需一手证据，可调用 " + SANDBOX_TOOL_NAME
                    + " 做验证（最多 " + FINALIZE_SANDBOX_MAX_CALLS + " 次，超出会被平台拒绝）；"
                    + "返回值与 " + LIST_CALLS_TOOL_NAME + " 都会给出条目 ID（callId）。"
                    + "正文末尾附围栏四行（EVIDENCE 只引用真实执行过的 callId，未执行则填 []）：\n"
                    + "VERIFICATION:\n- <针对交付物是否满足本轮需求要点的核实说明>\n"
                    + "STATUS: <DONE 或 BLOCKED>\n"
                    + "NEXT_STEPS: <如已全部完成则填 无，否则列出下一步>\n"
                    + EVIDENCE_LINE_TEMPLATE;

    /**
     * 自审不合格重跑指令（`SR-3`）。
     *
     * <p>两个占位符：{@code %s} = 闸门失败摘要，{@code %d} = 本轮沙箱调用上限。
     * 指令只要求<b>补证据</b>、明确要求保持正文不变 —— 重跑的目的是让一手证据到位，
     * 不是再要一篇新正文（的「收尾轮顶替正文」回归不得借道重跑复活）。</p>
     */
    private static final String SELF_REVIEW_RETRY_INSTRUCTION =
            "自审未通过：%s\n"
                    + "请只补齐上述一手证据（可调用 " + SANDBOX_TOOL_NAME
                    + " 实际执行验证，本轮最多 %d 次；用 " + LIST_CALLS_TOOL_NAME
                    + " 可查已执行条目的 callId），并保持上面已提交的正文与围栏结构不变后重新提交；"
                    + "确实无法验证时，把 STATUS 改为 BLOCKED 并写明原因，不要伪造 EVIDENCE。";

    /** 空草稿收尾轮注入的调研摘要：单条工具输出截断上限（字符）。 */
    static final int RESEARCH_DIGEST_PER_TOOL_CHARS = 4000;

    /** 空草稿收尾轮注入的调研摘要：总长度上限（字符）。 */
    static final int RESEARCH_DIGEST_MAX_CHARS = 12000;

    /**
     * 「近空白草稿」字符阈值（③b）。
     *
     * <p>草稿剔除全部空白后长度低于本值 <b>且不含 Markdown 标题标记</b>（{@link #looksLikeDraftBody}）
     * ⇒ 视为<b>无实质内容可丢</b>（首轮执行者 MAX_ITERATIONS 硬终止时实测只写下一句开场白，
     * 51~98 字符；返工轮 MiniMax 也只写「I'll start...」开场白 + 围栏声称，outputTokens 仅 47~74），
     * 收尾轮完整产出直接采信、不再做「原样保留」比对。
     * 200 字符远小于任何文档类验收的字数下限（本事故验收要求 1800~2400 字）。
     * <b>必须叠加「不含 Markdown 标题」</b>：实测「# 手册 - 最终整合报告\n\n## 执行摘要…」剔除空白后
     * 仅 30 余字符，但它是 的「有实质内容草稿」——只按字符数会误判成近空白、
     * 导致完整草稿被收尾轮顶替（回归）。标题标记是「草稿已有交付物骨架」的最廉价信号。</p>
     */
    static final int NEAR_BLANK_DRAFT_CHARS = 200;

    /**
     * 轮数耗尽时「草稿已构成完整正文」的篇幅门槛（字符，去空白）。
     *
     * <p>取 1500 的理由：文档类子任务验收下限普遍 ≥1800 字（本事故 1800~2300），
     * 草稿若已有 1500+ 字符<b>且带标题骨架</b>，说明正文确实写在对话里、不是进度叙述，
     * 此时追加收尾轮只会用缩水版顶替完整草稿（回归）。
     * 低于此值一律视为「正文不在草稿区」，交由收尾轮救。</p>
     *
     * <p><b>唯一事实源已迁至 {@link DeliverableDraft#MIN_BODY_CHARS}</b>：
     * 同一判据现被「turn 末沙箱文件回传」（{@code LocalExecutionCommandConsumer}）共用，
     * 两处各写一份必然漂移（一处调 200、另一处 1500 ⇒ 一边回传、一边又判不值得救）。
     * 此处仅保留常量别名，数值不得独立修改。</p>
     */
    static final int EXHAUSTED_DELIVERABLE_MIN_CHARS = DeliverableDraft.MIN_BODY_CHARS;

    /**
     * 「可疑 STOP」的沙箱调用次数门槛（`LOG-20261025-009` 实测形态）。
     *
     * <p><b>为什么按「沙箱调用次数」而不是「总工具调用次数」</b>：假成功的病因很具体——
     * <b>正文写进了沙箱文件、没贴回对话</b>（实测 20 轮 / 23 次工具调用，绝大部分是
     * {@code internal_run_in_sandbox} 里的 {@code cat > /workspace/draft.md}）。总调用次数是粗指标：
     * 用它会误伤「调了几次查询工具、然后用 350 字正常作答」的短交付类验收
     * （本事故同批任务验收就是 300~400 字，全被误判成假成功就会白烧一轮 LLM）。
     * 沙箱调用次数是这条病理的<b>签名</b>：真写了文件才会被回传，也才值得救。</p>
     *
     * <p>取 3：一次可能只是「试着跑个命令」，两次可能只是「校验一下」，三次以上基本就是在
     * 反复改写文件正文了。</p>
     */
    static final int SUSPICIOUS_STOP_MIN_SANDBOX_CALLS = 3;

    /** 沙箱工具名片段（{@code internal_run_in_sandbox}；按片段匹配防工具改名后判据静默失效）。 */
    private static final String SANDBOX_TOOL_NAME_FRAGMENT = "sandbox";

    /**
     * 不触发收尾轮的业务面 scene（`TD-9` 事故修复）。
     *
     * <p>收尾轮语义 = 「子任务交付物提交前自证」（VERIFICATION 围栏），只对<b>子任务执行链</b>
     * 生效（{@code scene == null}）。业务面循环（{@code BusinessSurfaceLoopRunner}）产出的是
     * JSON 结构化结果（拆解草案数组 / 审查判定 / 终报告），不是需自证的交付物——追加围栏会
     * 污染输出导致解析失败（实测：planner_decompose 的 JSON 数组被收尾轮改写成
     * {@code VERIFICATION:...} 前缀文本，`parseDraftItems` 解析失败回退 PENDING）。</p>
     *
     * <p>白名单与 {@code AgentExecutionProperties.businessLoopScenes} 默认值同源；
     * 新增进循环 scene 时必须同步本清单（变更边界走 REF-8.5 新裁定）。</p>
     */
    private static final Set<String> BUSINESS_SCENES_EXCLUDED_FROM_FENCE = Set.of(
            "planner_decompose",
            "planner_regenerate",
            "subtask_review",
            "task_final_report",
            "task_final_report_review");

    /** `SR-2` 自审证据的事实源（平台侧沙箱调用台账）。 */
    private final SandboxCallLedger sandboxCallLedger;

    /** `SR-2` 证据核对事件的写入端口（agent → task 端口反转，避免反向依赖）。 */
    private final TaskTimelinePort taskTimelinePort;

    /** 沙箱启用事实源（`SR-1`：未启用时不向收尾轮注入任何工具）。 */
    private final OpenSandboxProperties sandboxProperties;

    /**
     * 自审闸门配置（`SR-3`：开关 + 重跑上限 {@code K}）。
     *
     * <p>落点在 {@code helloai-common} 的 {@code ReviewProperties} 而非 review 域：
     * 本钩子在 agent 域，按域依赖链 {@code review > … > agent} 不得反向 import
     * {@code core.review.*}，而 common 的配置类是各域共享的（同 {@link OpenSandboxProperties}）。</p>
     */
    private final ReviewProperties reviewProperties;

    public FinalReportFenceHook(SandboxCallLedger sandboxCallLedger, TaskTimelinePort taskTimelinePort,
                                OpenSandboxProperties sandboxProperties, ReviewProperties reviewProperties) {
        this.sandboxCallLedger = sandboxCallLedger;
        this.taskTimelinePort = taskTimelinePort;
        this.sandboxProperties = sandboxProperties;
        this.reviewProperties = reviewProperties;
    }

    @Override
    public AgentLoopResult beforeTerminate(AgentLoopTermination termination) {
        AgentLoopResult draft = termination.draft();
        // 只对内部 LLM 生效（外部 Agent 自审走自身工作空间/沙箱 + 平台 reviewer）
        if (!termination.internalLlm()) {
            return null;
        }
        // `TD-9` 事故修复：业务面循环（JSON 结构化产出）不得追加 VERIFICATION 围栏——
        // 仅子任务执行链（scene == null）触发收尾轮
        if (termination.scene() != null
                && BUSINESS_SCENES_EXCLUDED_FROM_FENCE.contains(termination.scene())) {
            return null;
        }
        // 只在「自然 STOP」的草稿上触发收尾轮（MAX_ITERATIONS / ERROR 属硬终态，不给自纠机会）。
        // ★例外（MiniMax 轮数耗尽事故）：轮次耗尽**且**已有工具调研**且**草稿近空白时，
        // 追加一次收尾成文——见 {@link #isExhaustedDraftWorthFinalizing} 的条件收紧说明。
        // ★二次例外（同日 #009 实测）：**STOP 也会假成功**——见 {@link #isSuspiciousStopWithoutDeliverable}。
        if (draft == null) {
            return null;
        }
        boolean naturalStop = draft.success() && "STOP".equals(draft.finishReason());
        boolean suspiciousStop = isSuspiciousStopWithoutDeliverable(draft, termination.messages());
        boolean exhaustedRescue = isExhaustedDraftWorthFinalizing(draft);
        if (!naturalStop && !suspiciousStop && !exhaustedRescue) {
            return null;
        }
        // 围栏已合格 ⇒ 不再追加成文调用（自审已完成）。
        // ★但「可疑 STOP」不认围栏：实测 MiniMax 的假成功恰好是「604 字节写作过程叙述 + 围栏
        // 声称 DONE」——围栏本身是它自证完成的方式，拿围栏当放行依据正好被它绕过。
        //
        // `SR-3` 接线修复（真机实测）：原实现在这里直接 return，导致「模型自然写出三行
        // 合格围栏」这条最正常的路径**从不产生** {@code self_review_evidence_checked}，也从不核对
        // EVIDENCE 与台账——本地真实任务的 3 条子任务全部命中该缺口（0 条证据核对事件、6 条沙箱
        // 台账事件）。闸门评估本身零 token：通过 ⇒ 零额外调用；不通过 ⇒ 才追加一次补证据重跑。
        if (!suspiciousStop && VerificationFence.parse(draft.text()).adequate()) {
            SelfReviewGate.Result gate = observeAndGate(termination, draft.text(),
                    SelfReviewGate.deliverableDeclaration(firstUserText(termination.messages())));
            if (gate.passed()) {
                return null;
            }
            log.info("FinalReportFenceHook: 围栏合格但自审闸门不通过，追加补证据重跑: subTaskId={}, tier={}, failures={}",
                    termination.subTaskId(), gate.tier(), gate.summary());
            return tryFinalizeRound(termination, draft, false);
        }
        // 两条救援路径的草稿都「不是可交付正文」（耗尽判据与可疑 STOP 判据都蕴含这一点）⇒
        // 一律走「从头写正文」而非「审计这份草稿」：对过程叙述做审计只会换来更工整的自我表扬。
        return tryFinalizeRound(termination, draft, suspiciousStop || exhaustedRescue);
    }

    /**
     * 「STOP 但没交出正文」的假成功判据（增补，`LOG-20261025-009`）。
     *
     * <p><b>为什么单靠 {@link #isExhaustedDraftWorthFinalizing} 不够</b>：它只认
     * {@code finishReason == MAX_ITERATIONS}。实测 MiniMax 两次执行都是<b>正常 STOP</b>
     * （模型自己判断「做完了」），20 轮 / 23 次工具调用全花在 {@code internal_run_in_sandbox}
     * 上，正文写在 {@code /workspace/draft.md} 里，对话正文只有 604 字节的
     * <b>写作过程自言自语</b>（「先写第一段…」「已补足到 1800 字」）。这条路径完全绕过兜底：
     * {@code success=true} + 围栏齐全 ⇒ 直接进评审 ⇒ 3 轮全 REJECTED ⇒ 死信。
     * 用户看到的是「执行成功」，实际零交付物——比崩溃更难排查。</p>
     *
     * <p><b>判据 = 三个「且」</b>：① 终态 STOP 且 success；② 本轮<b>沙箱工具调用 ≥
     * {@value #SUSPICIOUS_STOP_MIN_SANDBOX_CALLS} 次</b>（病理签名 = 正文写进沙箱文件，
     * 用总工具调用次数会误伤「调查询工具 + 350 字正常作答」的短交付类验收）；
     * ③ 草稿不构成可交付正文（{@link DeliverableDraft#isDeliverable}，已剔自检围栏——
     * 围栏里的 {@code - 核实说明} 会被误判成正文骨架）。三条同时成立才判可疑。</p>
     *
     * <p><b>处置</b>：与轮数耗尽同等对待（追加一次无工具成文轮），并在收尾轮里改用
     * <b>「从头写正文」指令</b>而非「原样保留草稿」——对一份过程叙述做「审计」只会让它
     * 更工整地重申自己完成了。</p>
     *
     * @param draft    本轮草稿
     * @param messages 本轮消息史（用于识别「本轮是否在沙箱里写过东西」）
     */
    static boolean isSuspiciousStopWithoutDeliverable(AgentLoopResult draft, List<Message> messages) {
        if (draft == null || !draft.success() || !"STOP".equals(draft.finishReason())) {
            return false;
        }
        if (sandboxToolCallCount(messages) < SUSPICIOUS_STOP_MIN_SANDBOX_CALLS) {
            return false;
        }
        return !DeliverableDraft.isDeliverable(draft.text());
    }

    /**
     * 统计本轮「沙箱工具」被调用的次数（{@link ToolResponseMessage} 里名为
     * {@code internal_run_in_sandbox} 的响应条数）。
     *
     * <p>用工具返回消息而不是 assistant 的工具调用意图：只统计<b>真的执行过</b>的调用，
     * 被拒绝/未执行的调用不算（否则「调用失败 10 次」也会被判成写过文件）。</p>
     */
    static int sandboxToolCallCount(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (Message message : messages) {
            if (!(message instanceof ToolResponseMessage toolResponse)
                    || toolResponse.getResponses() == null) {
                continue;
            }
            for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
                if (response != null && response.name() != null
                        && response.name().toLowerCase(java.util.Locale.ROOT)
                        .contains(SANDBOX_TOOL_NAME_FRAGMENT)) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * 轮数耗尽但「有调研、无正文」的兜底判据（增补，同日二次修正）。
     *
     * <p><b>为什么放宽既有「MAX_ITERATIONS 不给自纠机会」</b>：MiniMax 实测把 14 轮全部花在
     * 「沙箱写文件 + 反复跑校验脚本」上（`toolCalls=17`、`outputTokens=24563`），
     * 正文只存在于沙箱临时文件里，平台一条都没收到——此形态下草稿**没有任何交付物可丢**，
     * 而工具调研成果就在 messages 里。追加一次「无工具、只喂任务要求 + 草稿」的有界收尾轮，
     * 是把「执行失败」救成「有正文可评审」的唯一低成本手段（一次 LLM 调用，不重入工具）。</p>
     *
     * <p><b>★ 二次修正（7443 第 6 次事故）：原判据判错了对象</b>。
     * 原第 3 条要求「草稿近空白（&lt;200 字符且无标题骨架）」，判的是「草稿<b>有没有内容</b>」；
     * 但耗尽场景该判的是「草稿<b>是不是可交付正文</b>」。实测本次 20 轮耗尽时草稿区是逐轮
     * **进度叙述**（「已压缩至 3022 字」之类，超过 200 字符、带 markdown 记号）⇒ 被判「有正文、不必救」，
     * 而 3008 字真正文仍在沙箱 `/workspace/part1.md` 里，平台一个字没收到。**兜底被自己的判据挡在门外。**</p>
     *
     * <p>现判据 =「草稿<b>无标题骨架</b> 且 篇幅不足 {@value #EXHAUSTED_DELIVERABLE_MIN_CHARS} 字符」⇒ 救。
     * 之所以把无骨架一侧的门槛从 200 放宽到 1500：耗尽时草稿区常是逐轮<b>进度叙述</b>
     * （「已压缩至 3022 字」之类，几百字符），旧门槛把它误判成「有正文、不必救」；
     * 而「有标题骨架 ⇒ 不救」这条 2026-10-16 回归防护保持不变。</p>
     *
     * <p><b>成本口径</b>：多一次无工具收尾调用（草稿上限 {@value #RESEARCH_DIGEST_MAX_CHARS} 字符）。
     * 对比一次 20 轮耗尽的执行（122378 tokens / 3 分 51 秒）与随后的重派，这次调用便宜两个数量级。</p>
     */
    static boolean isExhaustedDraftWorthFinalizing(AgentLoopResult draft) {
        if (draft == null || !"MAX_ITERATIONS".equals(draft.finishReason())) {
            return false;
        }
        if (draft.toolCallCount() <= 0) {
            return false;
        }
        String text = draft.text() != null ? draft.text() : "";
        // 判据 =「**无标题骨架** 且 篇幅不足一篇」⇒ 正文不在草稿区，救。
        // 保留「有标题骨架就不会近空白」这条 2026-10-16 回归防护（完整草稿被收尾轮顶替）；
        // 放宽的是**无骨架**一侧的门槛：200 → 1500 字符。本次 20 轮耗尽时草稿区是逐轮进度叙述
        // （「已压缩至 3022 字」之类，几百字符、无 `#` 骨架），旧门槛把它判成「有正文、不必救」。
        // 判据实现已收敛到 DeliverableDraft（同一事实源，turn 末沙箱回传共用）。
        return !DeliverableDraft.isDeliverable(text);
    }

    /**
     * 收尾轮编排：一次成文 + `SR-3` 闸门 + 有界内容重跑（{@code K}）。
     *
     * <p><b>两层重试是不同性质的东西，不要混为一谈</b>：{@link #FINALIZE_MAX_ATTEMPTS} 是
     * <b>单次成文调用内部</b>的网络 / 429 重试（不改变内容，只重试同一条指令）；本方法的
     * {@code K} 是<b>内容不合格</b>后的重跑（追加「自审未通过 + 上一轮产出」再要一次）。
     * 最坏模型调用数 = {@code 2 × (1 + K)}（默认 K=1 ⇒ 4 次），该乘数已由单测锁定。</p>
     *
     * <p><b>重跑失败不丢交付物</b>：重跑那一轮如果调用失败 / 空产出 / 只回围栏，一律<b>沿用上一轮
     * 已采纳的产出</b>（而不是退回草稿）——上一轮内容已被判定合格可交付，重跑只是补证据，
     * 补不上不能把已有的弄丢。</p>
     */
    private AgentLoopResult tryFinalizeRound(AgentLoopTermination termination, AgentLoopResult draft,
                                             boolean forceWriteFromScratch) {
        FinalizeRound round = finalizeOnce(termination, draft, forceWriteFromScratch, null);
        if (round == null) {
            return draft;
        }
        int maxRetry = Math.max(0, reviewProperties.getSelfReviewMaxRetry());
        int retried = 0;
        while (!round.gate().passed() && retried < maxRetry) {
            retried++;
            log.info("FinalReportFenceHook: 自审闸门不通过，重跑第 {} 轮: subTaskId={}, tier={}, failures={}",
                    retried, termination.subTaskId(), round.gate().tier(), round.gate().summary());
            FinalizeRound again = finalizeOnce(termination, draft, forceWriteFromScratch, round);
            if (again == null) {
                break;
            }
            round = again;
        }
        if (!round.gate().passed()) {
            recordSelfReviewFailure(termination, round, retried);
        }
        return AgentLoopResult.stop(round.effectiveText(), round.thinking(),
                Math.min(draft.iterations() + 1 + retried, termination.maxIterations()),
                draft.toolCallCount(), round.tokenUsage())
                .withUsage(round.usage());
    }

    /**
     * 单轮收尾产出（{@code null} 表示该轮<b>不采信</b>：调用失败 / 空产出 / 只回围栏）。
     *
     * @param effectiveText 平台采纳的正文（可能已按 ③ 回退为「草稿 + 围栏段」）
     * @param thinking      思考过程（收尾轮无思考时沿用草稿）
     * @param tokenUsage    截至本轮的累计 token（含此前所有收尾轮）
     * @param gate          本轮自审闸门结论
     * @param usage         截至本轮的互斥分量用量账本（HRD-9：收尾轮在主循环用量上累加）
     */
    private record FinalizeRound(String effectiveText, String thinking, Integer tokenUsage,
                                 SelfReviewGate.Result gate, AgentUsage usage) {
    }

    /**
     * 有界一次无工具重跑：喂「system + 原user(任务要求) + 追加式草稿」，返回本轮采纳结果；
     * 调用失败 / 空产出 / 只回围栏返回 null（由 {@link #tryFinalizeRound} 决定退回草稿还是沿用上一轮）。
     *
     * @param forceWriteFromScratch 草稿「不是可交付正文」（进度叙述 / 开场白 / 空）时置 true：
     *                              改用「从头写正文 + 调研摘要」指令，而不是「审计这份草稿」——
     *                              对过程叙述做审计只会换来更工整的自我表扬（`LOG-20261025-009`）
     * @param previous              上一轮采纳结果（非 null 即 {@code SR-3} 的内容重跑，
     *                              追加「自审未通过 + 上一轮产出」两段消息）
     */
    private FinalizeRound finalizeOnce(AgentLoopTermination termination, AgentLoopResult draft,
                                       boolean forceWriteFromScratch, FinalizeRound previous) {
        String draftText = draft.text() != null ? draft.text() : "";
        List<Message> messages = termination.messages();
        // 精简、有界、且保留自审依据：system(身份/输出契约) + 首个 UserMessage(原任务要求) + 草稿；
        // 不喂中间的工具调用史 —— 既有对照依据、又不因大上下文溢出（③b 治本 + 防劣化）。
        String systemText = firstSystemText(messages);
        String taskText = firstUserText(messages);
        StringBuilder body = new StringBuilder();
        if (StringUtils.hasText(taskText)) {
            body.append("【本轮任务要求】\n").append(taskText).append("\n\n");
        }
        // 空草稿分支：改用「从头写正文」指令 + 注入调研摘要——
        // 否则「审计空草稿」只会换来 BLOCKED 自述，被 ③b 采信即假成功。
        // 判据用「真的一字未出」（hasText=false），**不用** NEAR_BLANK 阈值：后者是
        // ③b「有无内容可丢」的判据，对「短但有实质内容」的草稿（如已有骨架的短稿）
        // 会误判成空，导致丢弃既有正文 + 围栏（/ LOG-050 两个反例均依赖旧路径）。
        // ★2026-10-25 扩展：{@code forceWriteFromScratch} 覆盖「非空但不是正文」的情况
        // （STOP 假成功的 604 字节过程叙述），此时草稿必须**不作为**审计对象喂进去。
        boolean blankDraft = !StringUtils.hasText(draftText);
        boolean writeFromScratch = blankDraft || forceWriteFromScratch;
        if (writeFromScratch) {
            body.append(FINALIZE_WRITE_INSTRUCTION);
            String digest = researchDigest(messages);
            if (StringUtils.hasText(digest)) {
                body.append("\n\n【已获得的调研结果（截断摘要，可直接作为撰写依据）】\n").append(digest);
            }
            if (!blankDraft) {
                // 过程叙述保留下来仅作「已知进度」参考，明确标注不是正文——
                // 否则模型会把「我已写到第 3 节」当成已完成的交付物继续复述。
                body.append("\n\n【此前轮次的过程记录（**不是交付物**，仅示意进度，不要照抄、不要复述）】\n")
                        .append(draftText);
            }
        } else {
            body.append(FINALIZE_HEADER_INSTRUCTION).append("\n\n《报告草稿》\n").append(draftText);
        }
        List<Message> lean = new ArrayList<>(4);
        if (StringUtils.hasText(systemText)) {
            lean.add(new SystemMessage(systemText));
        }
        lean.add(new UserMessage(body.toString()));
        if (previous != null) {
            // `SR-3` 内容重跑：把上一轮<b>已采纳</b>的产出作为助手消息回灌，再追加「自审未通过」指令。
            // 回灌采纳文本而不是模型原始输出：③ 回退后采纳文本才是平台真正要交付的东西，
            // 让模型在它之上补证据，才不会又写一份新的正文顶替掉。
            lean.add(new AssistantMessage(previous.effectiveText()));
            lean.add(new UserMessage(String.format(SELF_REVIEW_RETRY_INSTRUCTION,
                    previous.gate().summary(), FINALIZE_SANDBOX_MAX_CALLS)));
        }
        ChatModel chatModel = termination.chatModel();
        ChatResponse response = null;
        RuntimeException lastEx = null;
        List<ToolCallback> finalizeTools = finalizeToolCallbacks(termination);
        for (int attempt = 0; attempt < FINALIZE_MAX_ATTEMPTS && response == null; attempt++) {
            try {
                DefaultToolCallingChatOptions options = new DefaultToolCallingChatOptions();
                if (finalizeTools.isEmpty()) {
                    // 无白名单工具（沙箱未启用 / 本轮未暴露）⇒ 收尾轮只产文本（原行为）
                    options.setInternalToolExecutionEnabled(false);
                } else {
                    // `SR-1`：只放开 internal_run_in_sandbox，且每次尝试使用独立的计数装饰器
                    //（重试是一次新的模型调用，不应消耗上一次尝试的预算）
                    options.setToolCallbacks(budgetedSandboxCallbacks(
                            guardedFinalizeCallbacks(finalizeTools, termination)));
                    options.setInternalToolExecutionEnabled(true);
                }
                response = chatModel.call(new Prompt(lean, options));
            } catch (AgentCancelledException e) {
                // HRD-9：取消是独立终态，收尾轮的重试与兜底都不得吞掉
                throw e;
            } catch (RuntimeException e) {
                lastEx = e;
                if (!isTransientFinalizeError(e)) {
                    // 401 / 403 / 400 等确定性错误不重试（与主循环 HRD-5 同口径）
                    break;
                }
            }
        }
        if (response == null) {
            log.warn("FinalReportFenceHook: 收尾轮失败，本轮不采信（首轮⇒沿用原草稿；重跑⇒沿用上一轮产出，"
                    + "交出口分类按口径 A 宽判 / reviewer 大环兜底）: err={}",
                    lastEx == null ? "unknown" : lastEx.getMessage());
            return null;
        }
        ChatResponseContentExtractor.ExtractedContent extracted =
                ChatResponseContentExtractor.extract(response);
        String text = extracted.text();
        // ② 防空产出清空交付物：收尾轮返回空正文（推理模型只回 reasoning_content / getResults 空，
        // extract 返回 "" 而非 null）⇒ 沿用原草稿，不把既有报告抹掉。贴合口径 A：草稿即便只在
        // 围栏不完整（如已含 VERIFICATION 缺 STATUS）也本应放行交 reviewer，绝不能被收尾清成空。
        if (text == null || text.isBlank()) {
            log.warn("FinalReportFenceHook: 收尾轮空产出，本轮不采信（防交付物被清空）");
            return null;
        }
        // ③ 防「收尾轮改写丢正文」：指令虽写明「原样保留草稿正文、
        // 仅在末尾追加围栏三行」，但模型可能只回围栏三行 —— 此时若直接采用收尾轮正文，
        // 整篇交付物被 793 字节的自检段顶替（task 2110984337513603074 的整合报告即此形态）。
        // 「说了」不等于「强制」：判定权必须落在出口，不能交给模型自觉。
        // 处置：改为「原草稿正文 + 收尾轮围栏段」——既保住交付物，又照样给出围栏
        // （不新增拒绝面：围栏仍在，出口分类口径 A 的语义不变）。
        String effectiveText = text;
        // ③d 只回围栏不算产出：模型会回「VERIFICATION / STATUS: BLOCKED」
        // 自述充当产出——那不是交付物，采信即「假成功」（success=true 但零交付物，评审必驳回，
        // 等于把失败伪装成成功）。判定 = 本轮走「从头写正文」**且** 收尾轮剔除围栏后一个字都没有。
        // 用「有无正文」而非字符阈值：短但真实的正文（如已有骨架的短稿）必须被采信，
        // 阈值会把它误判成自述（/ LOG-050 两个反例依赖被采信）。
        if (writeFromScratch && !StringUtils.hasText(stripFence(text))) {
            log.warn("FinalReportFenceHook: 要求「从头写正文」但收尾轮只回了围栏（{} 字符，正文近空白），"
                    + "本轮不采信", text.length());
            return null;
        }
        if (writeFromScratch) {
            // ③b' 从头写正文场景（空草稿 / STOP 假成功）：成功标准只有一个 ——
            // 收尾轮**真的写出了正文**。此处不得比对「是否原样保留草稿」：草稿本就不是正文
            // （空 / 604 字节过程叙述），比对必然失败并回退成「过程叙述 + 围栏」= 假成功复现。
            log.info("FinalReportFenceHook: 从头成文场景，采信收尾轮产出（正文 {} 字符，原草稿 {} 字符且非正文）",
                    compact(stripFence(text)).length(), compact(draftText).length());
        } else if (compact(draftText).length() < NEAR_BLANK_DRAFT_CHARS
                && !looksLikeDraftBody(draftText)
                && VerificationFence.parse(text).adequate()) {
            // ③b 近空白草稿例外：草稿无实质内容可丢（仅开场白 / 极短残句，
            // 无 Markdown 标题骨架）⇒ 不判「未保留草稿」回退——收尾轮完整产出即交付物（否则唯一合格
            // 报告被丢弃 → 近空白空壳 + BLOCKED 围栏 → 审查判空 → 返工 3 次死信，3 子任务同构复现）。
            // 收尾产出仍须围栏合格才采信（防采信垃圾）；2026-10-16「完整草稿被围栏顶替」不受影响
            // （草稿长于阈值或含 Markdown 标题，仍走下方 preservesDraftBody 回退）。判错方向保守：
            // 只会空壳变完整，不会丢内容。
            log.info("FinalReportFenceHook: 草稿近空白（{} 字符，无标题骨架），采信收尾轮完整产出（{} 字符）",
                    compact(draftText).length(), text.length());
        } else if (!preservesDraftBody(draftText, text)) {
            String fence = extractFenceBlock(text);
            effectiveText = fence.isBlank() ? draftText : draftText + "\n\n" + fence;
            log.warn("FinalReportFenceHook: 收尾轮未原样保留草稿正文（草稿 {} 字符 → 收尾 {} 字符），"
                            + "回退「草稿 + 围栏段」防交付物被顶替",
                    draftText.length(), text.length());
        }
        String thinking = extracted.thinking() != null && !extracted.thinking().isBlank()
                ? extracted.thinking()
                : draft.thinking();
        // ③a：收尾那一轮的 token 计入累计（复用 delta 累加逻辑；重跑轮在上一轮累计上继续累加）
        Integer tokens = ChatModelToolLoop.accumulateUsage(response,
                previous == null ? draft.tokenUsage() : previous.tokenUsage());
        // HRD-9：收尾轮用量并入互斥分量账本（input / output / cache），与主循环一致
        AgentUsage baseUsage = previous != null ? previous.usage()
                : (termination.usage() != null ? termination.usage() : AgentUsage.empty());
        AgentUsage accumulatedUsage = ChatModelToolLoop.accumulateUsage(response, baseUsage);
        // `SR-2` / `SR-3`：解析证据 → 与台账对账 → 判闸门 → 记观测事件（纯观测失败不阻断）
        SelfReviewGate.Result gate = observeAndGate(termination, text, taskText);
        return new FinalizeRound(effectiveText, thinking, tokens, gate, accumulatedUsage);
    }

    /**
     * 收尾轮的错误分类（HRD-9，与主循环 HRD-5 同口径）：只有瞬态错误才有限重试；
     * 取消（{@link AgentCancelledException}）由调用方直接重抛；其余确定性错误（401 / 403 / 400）
     * 不重试，收尾轮本轮不采信。
     */
    static boolean isTransientFinalizeError(Throwable error) {
        if (error == null) {
            return false;
        }
        String[] signs = {"timeout", "timed out", "429", "rate limit", "too many requests",
                "temporarily unavailable", "connection reset", "connection refused", "connection closed",
                "502", "503", "504", "overloaded", "service unavailable"};
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 8) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                for (String sign : signs) {
                    if (lower.contains(sign)) {
                        return true;
                    }
                }
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * HRD-9：收尾轮的沙箱工具回调统一走主链路同一执行器（{@link ToolCallbackToolExecutor} +
     * {@link CancellableToolExecutor}）与同一 allowlist（{@link ToolInvocationContext}）。
     *
     * <p>此前收尾轮直接调用裸 {@link ToolCallback}，绕过了单工具超时、取消与 allowlist。
     * 现在只将白名单回调包装成「经由执行器调用」的适配器：执行前把允许集合限定为本轮注入的工具，
     * 执行后还原；取消由 {@link CancellableToolExecutor} 透传，超时作为工具失败回给模型。</p>
     */
    private static List<ToolCallback> guardedFinalizeCallbacks(List<ToolCallback> tools,
                                                                AgentLoopTermination termination) {
        if (tools.isEmpty()) {
            return List.of();
        }
        ToolCallbackToolExecutor inner = new ToolCallbackToolExecutor(() -> tools.toArray(new ToolCallback[0]));
        ToolExecutor guarded = new CancellableToolExecutor(inner,
                termination.cancellationToken() == null ? CancellationToken.NONE : termination.cancellationToken(),
                termination.toolTimeoutMillis());
        Set<String> allowed = new HashSet<>();
        for (ToolCallback tool : tools) {
            if (tool != null && tool.getToolDefinition() != null) {
                allowed.add(tool.getToolDefinition().name());
            }
        }
        List<ToolCallback> wrapped = new ArrayList<>(tools.size());
        for (ToolCallback tool : tools) {
            wrapped.add(new GuardedFinalizeCallback(tool, guarded, allowed));
        }
        return wrapped;
    }

    /** 收尾轮工具回调适配器：allowlist → 主链路执行器（超时 / 取消）→ 字符串 result。 */
    static final class GuardedFinalizeCallback implements ToolCallback {
        private final ToolCallback definitionSource;
        private final ToolExecutor executor;
        private final Set<String> allowed;

        GuardedFinalizeCallback(ToolCallback definitionSource, ToolExecutor executor, Set<String> allowed) {
            this.definitionSource = definitionSource;
            this.executor = executor;
            this.allowed = allowed;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return definitionSource.getToolDefinition();
        }

        @Override
        public String call(String toolInput) {
            return execute(toolInput);
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            return execute(toolInput);
        }

        private String execute(String toolInput) {
            String name = getToolDefinition().name();
            Set<String> previous = ToolInvocationContext.allowedTools();
            ToolInvocationContext.restrictTools(allowed);
            try {
                if (!ToolInvocationContext.isToolAllowed(name)) {
                    return "ERROR: tool_not_allowed: " + name;
                }
                ToolExecutionResult result = executor.execute(name, toolInput);
                return result.success() ? result.output() : "ERROR: " + result.errorMessage();
            } finally {
                ToolInvocationContext.restrictTools(previous);
            }
        }
    }

    /**
     * `SR-2` 观测 + `SR-3` 判定 + `SR-4` 降级留痕（一轮收尾产出的三件事合成一次读取）。
     *
     * <p><b>事实源</b>：证据真伪以 {@link SandboxCallLedger} 的平台侧记录为准，模型自填仅作对照。
     * 事件写入失败只降级告警，闸门结论仍返回（观测不得影响判定，判定也不得依赖观测写入成功）。</p>
     *
     * <p><b>{@code SR-4} 降级口径</b>：沙箱未启用时 {@code selfReview=degraded_no_sandbox}
     * （无沙箱降级），<b>不写</b> verified / mismatch —— 该档位的自审<b>不得统计为「已自审」</b>。
     * 此时闸门也不判（没有一手证据可对账，强行判只会把「沙箱没开」伪装成「模型自审造假」）。</p>
     */
    private SelfReviewGate.Result observeAndGate(AgentLoopTermination termination, String text,
                                                 String taskText) {
        Long subTaskId = termination.subTaskId();
        boolean sandboxEnabled = sandboxProperties.isEnabled();
        boolean gateEnabled = reviewProperties.isSelfReviewEnabled();
        List<SandboxCallLedger.Entry> ledger = subTaskId == null
                ? List.of() : sandboxCallLedger.recent(subTaskId);
        SelfReviewEvidenceParser.Parsed parsed = SelfReviewEvidenceParser.parse(text);
        // `SL-5`：带上当前轮次——旧格式匹配优先本轮条目，跨轮命中只记告警
        SelfReviewEvidenceVerifier.Result verified = SelfReviewEvidenceVerifier.verify(
                parsed, ledger, ToolInvocationContext.currentRound());
        SelfReviewGate.Result gate = gateEnabled
                ? SelfReviewGate.evaluate(sandboxEnabled, subTaskId != null, parsed, verified, ledger, taskText)
                : SelfReviewGate.disabled();
        recordEvidenceObservation(termination, sandboxEnabled, verified, gate);
        return gate;
    }

    /**
     * 写一条自审证据核对事件（{@code self_review_evidence_checked}）。
     *
     * <p>payload 同时带闸门结论（{@code gateTier} / {@code gatePassed}），使「这一轮自审跑没跑、
     * 判成什么档、拦没拦」在时间线一条事件里可读全。</p>
     */
    private void recordEvidenceObservation(AgentLoopTermination termination, boolean sandboxEnabled,
                                           SelfReviewEvidenceVerifier.Result verified,
                                           SelfReviewGate.Result gate) {
        Long subTaskId = termination.subTaskId();
        if (subTaskId == null) {
            return;
        }
        try {
            Map<String, Object> payload = new HashMap<>();
            // `SR-4`：沙箱未启用 ⇒ 显式降级标签，不产出 verified / mismatch（不得统计为「已自审」）
            payload.put("selfReview", sandboxEnabled
                    ? verified.outcome().name().toLowerCase(java.util.Locale.ROOT)
                    : DEGRADED_NO_SANDBOX);
            payload.put("claimedCount", verified.claimedCount());
            payload.put("ledgerCount", verified.ledgerCount());
            payload.put("sandboxEnabled", sandboxEnabled);
            payload.put("gateTier", gate.tier().name());
            payload.put("gatePassed", gate.passed());
            if (!verified.mismatches().isEmpty()) {
                payload.put("mismatches", verified.mismatches());
            }
            if (!verified.matched().isEmpty()) {
                // `SL-5`：被证实的条目坐标与来源——自审到底引用了谁的证据，时间线上可追溯
                payload.put("evidenceCallIds",
                        verified.matched().stream().map(SandboxCallLedger.Entry::callId).toList());
                payload.put("evidenceOrigins",
                        verified.matched().stream().map(SandboxCallLedger.Entry::origin).toList());
            }
            if (!verified.notes().isEmpty()) {
                payload.put("evidenceNotes", verified.notes());
            }
            if (verified.outcome() == SelfReviewEvidenceVerifier.Outcome.MISMATCH && sandboxEnabled) {
                log.warn("FinalReportFenceHook: 自审证据与台账不一致（self_reported_mismatch）: subTaskId={}, "
                        + "claimed={}, ledger={}, detail={}", subTaskId, verified.claimedCount(),
                        verified.ledgerCount(), verified.mismatches());
            }
            taskTimelinePort.recordEvent(termination.taskId(), subTaskId,
                    TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(), AgentRole.SYSTEM, null, payload);
        } catch (Exception e) {
            log.warn("FinalReportFenceHook: 自审证据核对失败（观测降级，不阻断）: subTaskId={}, err={}",
                    subTaskId, e.getMessage());
        }
    }

    /**
     * `SR-3` 闸门重跑耗尽后的失败留痕（{@code self_review_failed}）。
     *
     * <p><b>只留痕、不改出口</b>：重跑耗尽后仍按既有出口分类收尾（BLOCKED / 交 reviewer 大环），
     * 本钩子无权改 {@code SubTaskStatus}（红线：只改 {@link AgentLoopResult}）。</p>
     */
    private void recordSelfReviewFailure(AgentLoopTermination termination, FinalizeRound round, int retried) {
        Long subTaskId = termination.subTaskId();
        if (subTaskId == null) {
            return;
        }
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("gateTier", round.gate().tier().name());
            payload.put("failures", round.gate().failures());
            payload.put("retryCount", retried);
            payload.put("sandboxEnabled", sandboxProperties.isEnabled());
            taskTimelinePort.recordEvent(termination.taskId(), subTaskId,
                    TimelineEventCode.SELF_REVIEW_FAILED.code(), AgentRole.SYSTEM, null, payload);
        } catch (Exception e) {
            log.warn("FinalReportFenceHook: 自审失败事件写入失败（观测降级，不阻断）: subTaskId={}, err={}",
                    subTaskId, e.getMessage());
        }
        log.warn("FinalReportFenceHook: 自审闸门重跑耗尽仍不合格: subTaskId={}, tier={}, retried={}, failures={}",
                subTaskId, round.gate().tier(), retried, round.gate().summary());
    }

    /**
     * `SR-1` / `SL-5`：从本轮可见工具里**白名单过滤**出可注入收尾轮的工具。
     *
     * <p>白名单 = 沙箱命令执行（消耗预算）+ 台账查询（只读，不消耗预算）。沙箱未启用 ⇒ 空清单
     * （不注入）；即便调用方把工具塞进清单，也再按启用事实源兜一层 fail-closed（双保险不是
     * 重复逻辑：前者是「模型可见性」，后者是「本钩子要不要放开」）。</p>
     */
    private List<ToolCallback> finalizeToolCallbacks(AgentLoopTermination termination) {
        // `SR-3` 回滚面①：闸门关闭 ⇒ 收尾轮回到「只产文本」（不放开任何工具）
        if (!reviewProperties.isSelfReviewEnabled()) {
            return List.of();
        }
        if (!sandboxProperties.isEnabled() || termination.availableToolCallbacks().isEmpty()) {
            return List.of();
        }
        List<ToolCallback> tools = new ArrayList<>(2);
        for (ToolCallback callback : termination.availableToolCallbacks()) {
            if (callback == null || callback.getToolDefinition() == null) {
                continue;
            }
            String name = callback.getToolDefinition().name();
            if (SANDBOX_TOOL_NAME.equals(name) || LIST_CALLS_TOOL_NAME.equals(name)) {
                tools.add(callback);
            }
        }
        return tools;
    }

    /**
     * 给每次收尾尝试包一层独立计数装饰器（重试 = 新预算，不与上一次尝试共享）。
     *
     * <p>只包装沙箱命令执行：台账查询零执行、零副作用，包进去只会让模型误以为查询也要省。</p>
     */
    private static List<ToolCallback> budgetedSandboxCallbacks(List<ToolCallback> tools) {
        List<ToolCallback> wrapped = new ArrayList<>(tools.size());
        for (ToolCallback tool : tools) {
            ToolDefinition definition = tool.getToolDefinition();
            if (definition != null && SANDBOX_TOOL_NAME.equals(definition.name())) {
                wrapped.add(new BudgetedSandboxCallback(tool, FINALIZE_SANDBOX_MAX_CALLS));
            } else {
                wrapped.add(tool);
            }
        }
        return wrapped;
    }

    /**
     * 收尾轮沙箱工具的计数装饰器（`SR-1`，上限 {@link #FINALIZE_SANDBOX_MAX_CALLS}）。
     *
     * <p>第 N+1 次调用不再触达真实工具，直接返回结构化错误 ToolResponse（模型可见，
     * 可自行收敛为「不再验证、直接成文」）；计数按<b>本实例</b>累计，故天然只覆盖收尾轮，
     * 历史 turn 的调用不消耗本预算（基线差值口径）。</p>
     */
    static final class BudgetedSandboxCallback implements ToolCallback {

        /** 超预算时回给模型的错误载荷（与真实工具返回同为字符串 ToolResponse）。 */
        static final String REJECTION_CODE = "sandbox_call_budget_exceeded";

        private final ToolCallback delegate;
        private final int maxCalls;
        private final AtomicInteger calls = new AtomicInteger();

        BudgetedSandboxCallback(ToolCallback delegate, int maxCalls) {
            this.delegate = delegate;
            this.maxCalls = maxCalls;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return delegate.getToolDefinition();
        }

        @Override
        public String call(String toolInput) {
            String rejection = acquire();
            return rejection != null ? rejection : delegate.call(toolInput);
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            String rejection = acquire();
            return rejection != null ? rejection : delegate.call(toolInput, toolContext);
        }

        /** 占用一次预算；返回非 null 即超限（值为回给模型的错误载荷）。 */
        String acquire() {
            int used = calls.incrementAndGet();
            if (used <= maxCalls) {
                return null;
            }
        return "{\"error\":\"" + REJECTION_CODE + "\",\"limit\":" + maxCalls
                    + ",\"attempt\":" + used + ",\"message\":\"收尾轮沙箱调用已达上限，请停止验证并直接完成交付物\"}";
        }
    }

    /**
     * 收尾轮正文是否<b>原样保留</b>了草稿正文（③ 出口判定的纯函数）。
     *
     * <p>比对前剔除全部空白字符（含换行 / 制表 / 全角空格外的常规空白），只比对字符序列 ——
     * 使「模型仅调整了换行或缩进」不被误判为丢正文，而「只回围栏三行」必然判为丢正文。
     * 空草稿视为保留（无正文可丢）。判定方向为<b>保守</b>：判错时回退原草稿，只会让围栏缺失，
     * 不会丢掉交付物。</p>
     *
     * @param draftText    首轮草稿正文（{@code null} / 空白 ⇒ true）
     * @param finalizeText 收尾轮正文（{@code null} / 空白 ⇒ false）
     * @return 收尾轮正文是否包含草稿正文的完整字符序列
     */
    static boolean preservesDraftBody(String draftText, String finalizeText) {
        if (draftText == null || draftText.isBlank()) {
            return true;
        }
        if (finalizeText == null || finalizeText.isBlank()) {
            return false;
        }
        return compact(finalizeText).contains(compact(draftText));
    }

    /** 从收尾轮正文中取围栏段（自最后一个 {@code VERIFICATION:} 标记起）；无标记返回空串。 */
    static String extractFenceBlock(String finalizeText) {
        return VerificationFence.fenceBlock(finalizeText);
    }

    /** 剔除围栏段（{@code VERIFICATION:} 起）后剩下的正文本体；无标记返回原文。 */
    static String stripFence(String finalizeText) {
        if (finalizeText == null) {
            return "";
        }
        int idx = finalizeText.lastIndexOf(VerificationFence.MARKER);
        return idx < 0 ? finalizeText : finalizeText.substring(0, idx);
    }

    /**
     * 从本轮 messages 里提取工具调研结果摘要——空草稿收尾轮的<b>唯一素材来源</b>。
     *
     * <p>空草稿意味着「调研做了、正文没写」，此时既不能喂草稿（空），也不能什么都不喂
     * （模型只能回 BLOCKED 自述）。故按「每条截断 + 总量封顶」注入已拿到的工具输出
     * （子任务详情 / 依赖产物正文等）：给足撰写依据，又不把收尾轮本身拖进溢出分支。
     * 只取 {@link ToolResponseMessage}（工具返回），不取 assistant 自述。</p>
     */
    static String researchDigest(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Message message : messages) {
            if (!(message instanceof ToolResponseMessage toolResponse)
                    || toolResponse.getResponses() == null) {
                continue;
            }
            for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
                if (response == null || !StringUtils.hasText(response.responseData())) {
                    continue;
                }
                if (sb.length() >= RESEARCH_DIGEST_MAX_CHARS) {
                    return sb.append("\n…（调研结果已截断）").toString();
                }
                sb.append("### ").append(response.name()).append('\n');
                String data = response.responseData();
                sb.append(data, 0, Math.min(data.length(), RESEARCH_DIGEST_PER_TOOL_CHARS)).append("\n\n");
            }
        }
        return sb.toString().trim();
    }

    /** 剔除全部空白字符（空白无关比对用）。实现已收敛到 {@link DeliverableDraft#compact}。 */
    private static String compact(String s) {
        return DeliverableDraft.compact(s);
    }

    /**
     * 草稿是否已具备「交付物骨架」（③b 判据补充）。
     *
     * <p><b>实现已迁至 {@link DeliverableDraft#looksLikeDraftBody}</b>：
     * 同一判据现被「turn 末沙箱文件回传」共用，两处各写一份必分叉。此处保留为委托，
     * 使本类既有调用点与单测无需改签名。</p>
     */
    static boolean looksLikeDraftBody(String draftText) {
        return DeliverableDraft.looksLikeDraftBody(draftText);
    }

    /** 取消息历史中的 system 提示（首个 SystemMessage 的文本；缺失返回 null）。 */
    private static String firstSystemText(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        Message first = messages.get(0);
        if (first instanceof SystemMessage sm) {
            return sm.getText();
        }
        return null;
    }

    /** 取首个 UserMessage 的文本（即原任务要求；缺失返回 null）。 */
    private static String firstUserText(List<Message> messages) {
        if (messages == null) {
            return null;
        }
        for (Message message : messages) {
            if (message instanceof UserMessage um) {
                return um.getText();
            }
        }
        return null;
    }
}
