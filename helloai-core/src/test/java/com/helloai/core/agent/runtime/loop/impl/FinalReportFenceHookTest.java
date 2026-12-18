package com.helloai.core.agent.runtime.loop.impl;

import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.config.ReviewProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.port.TaskTimelinePort;
import com.helloai.core.agent.runtime.cancel.LoopCancellation;
import com.helloai.core.agent.runtime.sandbox.ExecuteResponse;
import com.helloai.core.agent.runtime.sandbox.SandboxCallLedger;
import com.helloai.core.agent.runtime.loop.AgentLoop;
import com.helloai.core.agent.runtime.loop.AgentLoopInput;
import com.helloai.core.agent.runtime.loop.AgentLoopResult;
import com.helloai.core.agent.tool.ToolExecutionResult;
import com.helloai.core.agent.tool.ToolExecutor;
import com.helloai.core.shared.util.VerificationFence;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * REF-8.4 ② 收尾轮（内部 LLM 自我审计）：{@link FinalReportFenceHook} 经 {@link ChatModelToolLoop}
 * 终止分发的有界无工具重跑。
 *
 * <p>语义：内部 LLM 提交前先自审（VERIFICATION/STATUS/NEXT_STEPS）；缺/不合格 ⇒ 恰好一次收尾轮
 * 自纠；外部 Agent 不参与；二次仍不合格不循环（交出口分类 fail-close）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("REF-8.4 ② 收尾轮 FinalReportFenceHook")
class FinalReportFenceHookTest {

    @Mock
    private ToolExecutor toolExecutor;

    private final AgentLoop loop =
            new ChatModelToolLoop(ContextCompactor.noop(), List.of(hook(new OpenSandboxProperties())));

    /** 构造被测钩子：默认沙箱关闭（既有用例零行为变更）+ 静默 timeline 端口。 */
    private static FinalReportFenceHook hook(OpenSandboxProperties properties) {
        TaskTimelinePort silentPort = (taskId, subTaskId, eventType, role, agentId, payload) -> { };
        return new FinalReportFenceHook(new SandboxCallLedger(), silentPort, properties,
                new ReviewProperties());
    }

    /** 构造被测钩子：指定台账 / 端口 / 沙箱与自审配置。 */
    private static FinalReportFenceHook hook(SandboxCallLedger ledger, TaskTimelinePort port,
                                             OpenSandboxProperties sandbox, ReviewProperties review) {
        return new FinalReportFenceHook(ledger, port, sandbox, review);
    }

    /** 自审配置：闸门开关 + 重跑上限 K。 */
    private static ReviewProperties selfReview(boolean enabled, int maxRetry) {
        ReviewProperties properties = new ReviewProperties();
        properties.setSelfReviewEnabled(enabled);
        properties.setSelfReviewMaxRetry(maxRetry);
        return properties;
    }

    @Test
    @DisplayName("内部 LLM 缺围栏 ⇒ 恰好一次无工具收尾轮，结果含围栏，iterations+1")
    void internalMissingFence_runsOnceFinalizeAndSucceeds() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("已完成步骤，但没写围栏"))
                .enqueue(text(withFence("已完成步骤")));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(VerificationFence.parse(result.text()).adequate()).isTrue();
        assertThat(result.iterations()).isEqualTo(2);     // 草稿 1 + 收尾 1
        assertThat(model.callCount()).isEqualTo(2);       // 有界恒一次
        verifyNoInteractions(toolExecutor);               // 收尾轮不重入工具
    }

    @Test
    @DisplayName("内部 LLM 围栏已合格 ⇒ 零额外调用（自审已完成）")
    void internalAdequateFence_zeroExtraCall() {
        StubChatModel model = new StubChatModel().enqueue(text(withFence("done")));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(model.callCount()).isEqualTo(1);        // 无收尾轮
        assertThat(result.iterations()).isEqualTo(1);
    }

    @Test
    @DisplayName("非内部（外部 Agent）缺围栏 ⇒ 不触发收尾轮（其自审走自身工作空间 + reviewer）")
    void externalMissingFence_notGated() {
        StubChatModel model = new StubChatModel().enqueue(text("外部 agent 的自由报告，无围栏"));

        AgentLoopResult result = loop.run(input(model, null));

        assertThat(result.success()).isTrue();
        assertThat(model.callCount()).isEqualTo(1);        // 无收尾轮
        assertThat(result.text()).isEqualTo("外部 agent 的自由报告，无围栏");
    }

    @Test
    @DisplayName("收尾轮重跑抛异常 ⇒ 沿用草稿（交出口分类 fail-close，不阻断）")
    void finalizeThrows_keepsDraft() {
        StubChatModel model = new StubChatModel();
        model.enqueue(text("无围栏草稿"));
        model.throwOnCall(2, new RuntimeException("finalize boom"));   // 第 1 次草稿，第 2 次收尾抛

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("无围栏草稿");       // 沿用草稿
        assertThat(result.iterations()).isEqualTo(1);
    }

    @Test
    @DisplayName("收尾轮后仍缺围栏 ⇒ 返回修订结果但不循环（有界恒一次）")
    void stillMissingAfterFinalize_doesNotLoop() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("第一次没围栏"))
                .enqueue(text("第二次还是没围栏"));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(model.callCount()).isEqualTo(2);        // 有界：草稿 + 恰一次收尾，不第三次
        assertThat(result.iterations()).isEqualTo(2);
    }

    @Test
    @DisplayName("② 收尾轮空产出 ⇒ 沿用草稿（防止交付物被清空）")
    void finalizeEmptyOutput_keepsDraft() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("真实交付正文，无围栏"))
                .enqueue(text(""));   // 收尾轮返回空正文（推理模型只回 reasoning，无 getResults）

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("真实交付正文，无围栏");   // 沿用草稿，未被清空
        assertThat(result.iterations()).isEqualTo(1);
    }

    @Test
    @DisplayName("★ 收尾轮只回围栏、丢弃草稿正文 ⇒ 回退「草稿 + 围栏段」，交付物不被顶替（2026-10-16 实测事故）")
    void finalizeDropsDraftBody_keepsDraftAndFence() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("# 手册 - 最终整合报告\n\n## 执行摘要\n主线论点若干…"))       // 草稿：真报告，无围栏
                .enqueue(text("VERIFICATION:\n- 已核对\nSTATUS: DONE\nNEXT_STEPS: 无"));  // 收尾轮只回围栏

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(result.text()).contains("## 执行摘要");                          // 交付物正文保住
        assertThat(VerificationFence.parse(result.text()).adequate()).isTrue();    // 围栏同时具备
        assertThat(result.iterations()).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 近空白草稿 + 收尾轮完整产出 ⇒ 采信收尾轮（2026-10-25 死信事故回归：3 子任务同构复现）")
    void nearBlankDraft_finalizeProducesFullDeliverable_adopted() {
        // 事故现场：首轮执行者 MAX_ITERATIONS 硬终止，草稿只有一句开场白（65 字符）；
        // 收尾轮产出 5120 字符完整报告（含全部验收证据、STATUS: DONE），此前被「未保留草稿」回退丢弃
        // → 近空白空壳 + BLOCKED 围栏 → 审查判空 → 返工 3 次 → 死信。
        StubChatModel model = new StubChatModel()
                .enqueue(text("I'll start by checking the task details and the available skills."))   // 近空白草稿
                .enqueue(text("## 5. 企业级 RAG 知识库方案\n\n### 5.1 知识接入\n..."
                        + "\n\nVERIFICATION:\n- 证据1：RAG 独立标题为 5.1~5.8\n- 证据2：MCP 独立条目为 6.1~6.9\n"
                        + "STATUS: DONE\nNEXT_STEPS:\n- 无"));                                         // 收尾轮完整产出

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        // 采信收尾轮完整交付物（不再回退成近空白开场白 + BLOCKED 围栏）
        assertThat(result.text()).contains("5.1 知识接入");
        assertThat(result.text()).doesNotContain("I'll start by checking");
        assertThat(VerificationFence.parse(result.text()).adequate()).isTrue();
        assertThat(result.iterations()).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 近空白草稿 + 收尾轮产出但围栏不合格 ⇒ 仍回退「草稿 + 围栏段」（防采信垃圾）")
    void nearBlankDraft_finalizeFenceInadequate_stillFallback() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("开场白而已"))
                .enqueue(text("VERIFICATION:\n- 无 STATUS 的残缺围栏"));   // 围栏不合格（无 STATUS）

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        // 采信条件不满足（围栏不 adequate）⇒ 走原回退：近空白草稿 + 围栏段
        assertThat(result.text()).contains("开场白而已");
        assertThat(result.text()).contains("VERIFICATION:");
        assertThat(VerificationFence.parse(result.text()).adequate()).isFalse();
    }

    @Test
    @DisplayName("★ 近空白草稿 + 收尾轮产出且围栏合格 ⇒ 采信（不重复拼开场白）")
    void nearBlankDraft_finalizeAdequate_adoptedAsIs() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("准备开始撰写方案"))
                .enqueue(text("完整报告正文……\n\nVERIFICATION:\n- 已核实\nSTATUS: DONE\nNEXT_STEPS: 无"));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(result.text()).isEqualTo("完整报告正文……\n\nVERIFICATION:\n- 已核实\nSTATUS: DONE\nNEXT_STEPS: 无");
        assertThat(result.text()).doesNotContain("准备开始撰写方案");
    }

    @Test
    @DisplayName("★ 短但含 Markdown 标题的草稿被收尾顶替 ⇒ 仍回退（2026-10-16 反例：防误判近空白）")
    void shortButStructuredDraft_droppedByFinalize_stillFallback() {
        // 反例：草稿剔除空白后 < 200 字符，但含 "#" 标题骨架（真实交付物），
        // 不能被近空白例外误判采信——否则完整草稿被收尾轮顶替（2026-10-16 事故回归）。
        StubChatModel model = new StubChatModel()
                .enqueue(text("# 手册 - 最终整合报告\n\n## 执行摘要\n主线论点若干…"))       // 短但有标题骨架
                .enqueue(text("VERIFICATION:\n- 已核对\nSTATUS: DONE\nNEXT_STEPS: 无"));  // 收尾轮只回围栏

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(result.text()).contains("## 执行摘要");                          // 交付物正文保住（回退）
        assertThat(VerificationFence.parse(result.text()).adequate()).isTrue();    // 围栏同时具备
    }

    @Test
    @DisplayName("收尾轮原样保留草稿正文（仅换行差异）⇒ 直接采用收尾产物，不重复追加")
    void finalizePreservesDraftBody_adoptedAsIs() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿：正文A"))
                .enqueue(text(withFence("\n无围栏草稿：正文A\n")));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.text()).isEqualTo(withFence("\n无围栏草稿：正文A\n"));    // 未被二次拼接
    }

    @Test
    @DisplayName("③ 收尾轮 prompt 含系统提示 + 原任务要求（哨兵守卫，堵「断言命中常量」假绿）")
    void finalizePromptIncludesTaskRequirement() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done")));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(result.text()).contains("VERIFICATION:");
        String joined = model.lastPrompt().stream()
                .map(Message::getText).filter(Objects::nonNull)
                .reduce("", (a, b) -> a + "\n" + b);
        // 哨兵只可能来自被测来源（system / userPrompt），杜绝「断言命中指令常量自身」的同类假绿
        assertThat(joined).contains(SENTINEL_SYSTEM);   // 兑现「系统提示」在收尾 prompt
        assertThat(joined).contains(SENTINEL_TASK);     // 只可能来自 taskText，真守卫
    }

    @Test
    @DisplayName("③a 收尾轮：收尾那一轮的 token 计入累计")
    void finalizeAccumulatesTokens() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))                       // 收尾前无 token
                .enqueue(textWithUsage(withFence("done"), 15));   // 收尾轮 15 token

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(VerificationFence.parse(result.text()).adequate()).isTrue();
        assertThat(result.tokenUsage()).isEqualTo(15);            // 收尾轮 token 已计入
    }

    @Test
    @DisplayName("③c 收尾轮：iterations 与 maxIterations 取 min，不超配置上限")
    void finalizeIterationsCappedByMaxIterations() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))                       // 草稿（iterations=1）
                .enqueue(text(withFence("done")));                 // 收尾轮

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM, 1));

        assertThat(result.success()).isTrue();
        // maxIterations=1 ⇒ 收尾轮计 iterations 被截断到 1，而不是 2（2 = 草稿 1 + 收尾 1）
        assertThat(result.iterations()).isEqualTo(1);
    }

    @Test
    @DisplayName("★ 业务面 scene=planner_decompose 缺围栏 ⇒ 不触发收尾轮（JSON 结构化产出，TD-9 事故回归）")
    void businessScene_plannerDecompose_skipsFinalizeRound() {
        // 事故现场：拆解 LLM 正常输出 JSON 数组（无 VERIFICATION 围栏），此前被收尾轮改写成
        // "VERIFICATION:..." 前缀文本 → parseDraftItems JSON 解析失败 → 拆解回退 PENDING。
        StubChatModel model = new StubChatModel().enqueue(text(
                "[{\"title\":\"子任务A\",\"content\":\"内容\",\"deliverable\":\"交付物\","
                        + "\"acceptance\":\"验收标准\",\"acceptanceKind\":\"AUTOMATED\","
                        + "\"priority\":\"HIGH\",\"dependsOn\":[],\"contract\":false,"
                        + "\"requiredSkills\":[],\"constraints\":\"\",\"uncertainties\":[]}]"));

        AgentLoopResult result = loop.run(inputWithScene(model, AgentAccessType.API_KEY_LLM, "planner_decompose"));

        assertThat(result.success()).isTrue();
        assertThat(model.callCount()).isEqualTo(1);                  // 零额外调用，不收尾轮
        assertThat(result.text()).startsWith("[{\"title\"");        // JSON 数组原样保留
        verifyNoInteractions(toolExecutor);
    }

    @Test
    @DisplayName("★ 业务面 scene=subtask_review 缺围栏 ⇒ 不触发收尾轮（审查判定 JSON，同源保护）")
    void businessScene_subtaskReview_skipsFinalizeRound() {
        StubChatModel model = new StubChatModel().enqueue(text(
                "{\"pass\":true,\"score\":90,\"analysis\":\"逐条核验通过\"}"));

        AgentLoopResult result = loop.run(inputWithScene(model, AgentAccessType.API_KEY_LLM, "subtask_review"));

        assertThat(result.success()).isTrue();
        assertThat(model.callCount()).isEqualTo(1);
        assertThat(result.text()).startsWith("{\"pass\":true");     // JSON 判定原样保留
    }

    @Test
    @DisplayName("★ 执行链 scene=null 缺围栏 ⇒ 仍触发收尾轮（既有契约不回归）")
    void executionChain_nullScene_stillRunsFinalize() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("已完成步骤，但没写围栏"))
                .enqueue(text(withFence("已完成步骤")));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.success()).isTrue();
        assertThat(model.callCount()).isEqualTo(2);                 // 草稿 + 收尾（执行链契约保持）
        assertThat(VerificationFence.parse(result.text()).adequate()).isTrue();
    }

    private static String withFence(String body) {
        return body + "\nVERIFICATION:\n- 已验证\nSTATUS: DONE\nNEXT_STEPS: 无";
    }

    // ==============================================================
    // 2026-10-25 MiniMax 轮数耗尽事故：耗尽 + 有调研 + 草稿近空白 ⇒ 追加一次收尾成文
    // ==============================================================

    @Test
    @DisplayName("★ 轮数耗尽 + 有工具调用 + 草稿近空白 ⇒ 追加收尾轮把正文写出来（MiniMax 事故回归）")
    void exhaustedWithToolCallsAndBlankDraft_triggersFinalize() {
        StubChatModel model = new StubChatModel()
                .enqueue(toolCall("c1"))
                .enqueue(toolCall("c2"))
                .enqueue(toolCall("c3"))
                .enqueue(text(withFence("## C07 业务场景卡集\n\nSC-01 知识问答……")));
        when(toolExecutor.execute(anyString(), anyString()))
                .thenReturn(ToolExecutionResult.success("t", "{}"));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM, 3));

        // 事故现场：3 轮全用于工具、正文一字未出 ⇒ MAX_ITERATIONS 失败、交付物为空
        // 修复口径：耗尽后仍有一次收尾成文（第 4 次调用），终态救回 STOP + 正文
        assertThat(model.callCount()).isEqualTo(4);
        assertThat(result.success()).isTrue();
        assertThat(result.finishReason()).isEqualTo("STOP");
        assertThat(result.text()).contains("业务场景卡集");
        assertThat(result.toolCallCount()).isEqualTo(3);   // 收尾轮不重入工具
    }

    @Test
    @DisplayName("轮数耗尽但草稿已有实质正文 ⇒ 不追加收尾轮（沿用硬终态口径，不再多烧一次调用）")
    void exhaustedWithRealDraft_noFinalize() {
        String body = "## C01 企业现状与挑战\n\n" + "现状描述与挑战分析。".repeat(40);
        StubChatModel model = new StubChatModel()
                .enqueue(toolCallWithText("c1", body))
                .enqueue(toolCallWithText("c2", body))
                .enqueue(toolCallWithText("c3", body));
        when(toolExecutor.execute(anyString(), anyString()))
                .thenReturn(ToolExecutionResult.success("t", "{}"));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM, 3));

        assertThat(model.callCount()).isEqualTo(3);        // 不追加收尾
        assertThat(result.success()).isFalse();
        assertThat(result.finishReason()).isEqualTo("MAX_ITERATIONS");
    }

    @Test
    @DisplayName("兜底判据三态：无工具调用 / 非 MAX_ITERATIONS / 有正文 ⇒ 均不救")
    void isExhaustedDraftWorthFinalizing_predicate() {
        assertThat(FinalReportFenceHook.isExhaustedDraftWorthFinalizing(null)).isFalse();
        // 无工具调用 ⇒ 纯空转，喂空草稿也写不出东西
        assertThat(FinalReportFenceHook.isExhaustedDraftWorthFinalizing(
                AgentLoopResult.maxIterations("", 5, 0, null))).isFalse();
        // 非 MAX_ITERATIONS（自然 STOP）⇒ 走既有收尾轮分支，不由本判据决定
        assertThat(FinalReportFenceHook.isExhaustedDraftWorthFinalizing(
                AgentLoopResult.stop("正文", null, 5, 3, null))).isFalse();
        // 草稿已含标题骨架 ⇒ 有内容可丢，不救
        assertThat(FinalReportFenceHook.isExhaustedDraftWorthFinalizing(
                AgentLoopResult.maxIterations("## 标题\n正文", 5, 3, null))).isFalse();
        // 三重条件全满足 ⇒ 救
        assertThat(FinalReportFenceHook.isExhaustedDraftWorthFinalizing(
                AgentLoopResult.maxIterations("", 5, 3, null))).isTrue();
        assertThat(FinalReportFenceHook.isExhaustedDraftWorthFinalizing(
                AgentLoopResult.maxIterations("I'll start by checking…", 5, 17, null))).isTrue();
    }

    @Test
    @DisplayName("★7443 事故回归锁：草稿是「逐轮进度叙述」而非正文 ⇒ 必须救（正文在沙箱，平台零收获）")
    void isExhaustedDraftWorthFinalizing_shouldRescueProgressNarrativeDraft() {
        // 实测形态：模型 20 轮都在沙箱里削字数，对话里只剩进度叙述（几百字符、无 `#` 骨架）
        String narrative = "已完成本轮压缩，当前正文去空白字数（不含 mermaid 代码块）为 3022 字。"
                + "分章统计：C01 企业现状与挑战 680 字、C02 目标及原则 801 字、C03 总体蓝图 1541 字，合计 3022 字。"
                + "验收上限为 2300 字，因此还需要继续删减约 722 字。下一轮计划优先处理 C03 的关键链路段落，"
                + "把七条链路由逐条展开改为合并表述，预计可压缩 400 字左右，然后再处理 C02 的原则部分。"
                + "另外 mermaid 代码块单独统计为 1025 字，按契约不应计入正文字数，但仍需确认评审口径。"
                + "沙箱内文件路径为 /workspace/part1.md，每轮修改后都用 python 脚本重新统计，确保没有引入结构问题。";
        assertThat(narrative.replaceAll("\\s", "").length()).isGreaterThan(200);   // 旧门槛会漏判
        assertThat(FinalReportFenceHook.isExhaustedDraftWorthFinalizing(
                AgentLoopResult.maxIterations(narrative, 20, 21, null))).isTrue();
        // 反向锁：草稿已有标题骨架 ⇒ 仍按 2026-10-16 防护不救
        assertThat(FinalReportFenceHook.isExhaustedDraftWorthFinalizing(
                AgentLoopResult.maxIterations("# C01 现状\n" + narrative, 20, 21, null))).isFalse();
    }

    @Test
    @DisplayName("★STOP 假成功（#009）：STOP + 沙箱调用≥3 + 无交付正文 ⇒ 必须救；三条件缺一不救")
    void isSuspiciousStopWithoutDeliverable_predicate() {
        // 实测形态（review_record 第 1/2 轮驳回原文）：几行过程自述 + 围栏，正文零内容；
        // 注意围栏里的「- 核实说明」是列表符，**不剥围栏**就会被判成「有骨架 ⇒ 可交付」。
        String narrative = "Only saved 1 char. Let me make real deletions: remove the intro's second clause.\n\n"
                + "VERIFICATION:\n- 核实说明：草稿正文不含 OA 接入 AI 的实质说明\n"
                + "STATUS: BLOCKED\nNEXT_STEPS: 继续删减到 300~400 字";
        AgentLoopResult stopDraft = AgentLoopResult.stop(narrative, null, 20, 23, null);

        // ② 沙箱调用 0 次 ⇒ 不是「正文写在沙箱里」这条病理，不得误伤短交付类验收
        assertThat(FinalReportFenceHook.isSuspiciousStopWithoutDeliverable(stopDraft, List.of())).isFalse();
        assertThat(FinalReportFenceHook.sandboxToolCallCount(null)).isZero();
        assertThat(FinalReportFenceHook.sandboxToolCallCount(List.of())).isZero();
        // 三条件全满足 ⇒ 救
        assertThat(FinalReportFenceHook.sandboxToolCallCount(sandboxMessages(3))).isEqualTo(3);
        assertThat(FinalReportFenceHook.isSuspiciousStopWithoutDeliverable(stopDraft, sandboxMessages(3))).isTrue();
        // ③ 已交出正文（有骨架）⇒ 不救
        String realBody = "# OA 接入 AI 的落地顺序说明\n\n## 一、先 RAG\n" + "正文".repeat(200);
        assertThat(FinalReportFenceHook.isSuspiciousStopWithoutDeliverable(
                AgentLoopResult.stop(realBody, null, 20, 23, null), sandboxMessages(3))).isFalse();
        // ① 非 STOP（轮数耗尽）⇒ 由 isExhaustedDraftWorthFinalizing 负责，不在本判据
        assertThat(FinalReportFenceHook.isSuspiciousStopWithoutDeliverable(
                AgentLoopResult.maxIterations(narrative, 20, 23, null), sandboxMessages(3))).isFalse();
    }

    /** 造 n 条「沙箱工具已执行」的返回消息（{@code internal_run_in_sandbox}）。 */
    private static List<Message> sandboxMessages(int sandboxCalls) {
        List<ToolResponseMessage.ToolResponse> responses = new java.util.ArrayList<>();
        for (int i = 0; i < sandboxCalls; i++) {
            responses.add(new ToolResponseMessage.ToolResponse("c" + i, "internal_run_in_sandbox", "written 3008 chars"));
        }
        return List.of(ToolResponseMessage.builder().responses(responses).build());
    }

    @Test
    @DisplayName("★ 空草稿收尾：改用「从头写正文」指令并注入调研摘要（不是审计空草稿）")
    void blankDraftFinalize_usesWriteInstructionAndResearchDigest() {
        StubChatModel model = new StubChatModel()
                .enqueue(toolCall("c1"))
                .enqueue(toolCall("c2"))
                .enqueue(toolCall("c3"))
                .enqueue(text(withFence("# C07 业务场景卡集\n\nSC-01 知识问答……")));
        when(toolExecutor.execute(anyString(), anyString()))
                .thenReturn(ToolExecutionResult.success("t", "DIGEST-SENTINEL-XYZ"));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM, 3));

        String finalizePrompt = model.lastPrompt().stream()
                .map(Message::getText).filter(Objects::nonNull)
                .reduce((a, b) -> b).orElse("");
        // 关键：不能再走「审计《报告草稿》」（空草稿下只会换来 BLOCKED 自述）
        assertThat(finalizePrompt).contains("当前为空");
        assertThat(finalizePrompt).doesNotContain("做一次自我审计");
        // 关键：调研结果摘要必须喂进去（空草稿的唯一素材来源）
        assertThat(finalizePrompt).contains("DIGEST-SENTINEL-XYZ");
        assertThat(result.success()).isTrue();
        assertThat(result.text()).contains("业务场景卡集");
    }

    @Test
    @DisplayName("★ 空草稿 + 收尾只回围栏 ⇒ 不采信为成功（防「假成功」）")
    void blankDraftFinalize_onlyFence_keepsFailure() {
        StubChatModel model = new StubChatModel()
                .enqueue(toolCall("c1"))
                .enqueue(toolCall("c2"))
                .enqueue(toolCall("c3"))
                .enqueue(text(withFence("")));          // 只回围栏、无正文（实测形态）
        when(toolExecutor.execute(anyString(), anyString()))
                .thenReturn(ToolExecutionResult.success("t", "{}"));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM, 3));

        // 假成功（success=true 但零交付物）比失败更糟：评审必驳回且掩盖真因
        assertThat(result.success()).isFalse();
        assertThat(result.finishReason()).isEqualTo("MAX_ITERATIONS");
    }

    @Test
    @DisplayName("researchDigest：只取工具返回、单条截断、总量封顶")
    void researchDigest_extractsToolResponsesOnly() {
        String longData = "x".repeat(FinalReportFenceHook.RESEARCH_DIGEST_PER_TOOL_CHARS + 500);
        List<Message> messages = List.of(
                new AssistantMessage("模型自述不应进入摘要"),
                ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse("id1", "internal_get_sub_task_detail",
                                "SUBTASK-DATA"),
                        new ToolResponseMessage.ToolResponse("id2", "internal_get_deps_summary",
                                longData))).build());

        String digest = FinalReportFenceHook.researchDigest(messages);

        assertThat(digest).contains("internal_get_sub_task_detail").contains("SUBTASK-DATA");
        assertThat(digest).doesNotContain("模型自述不应进入摘要");
        // 单条截断：超长的那条不得整段进摘要
        assertThat(digest.length())
                .isLessThanOrEqualTo(FinalReportFenceHook.RESEARCH_DIGEST_MAX_CHARS + 200);
        assertThat(FinalReportFenceHook.researchDigest(null)).isEmpty();
        assertThat(FinalReportFenceHook.researchDigest(List.of())).isEmpty();
    }

    // ==============================================================
    // `SR-1`：收尾轮放开受限沙箱工具（仅 internal_run_in_sandbox，N=3 按轮内基线差值）
    // ==============================================================

    @Test
    @DisplayName("SR-1 沙箱启用 ⇒ 收尾轮只注入 internal_run_in_sandbox，且内部执行开启")
    void sr1_sandboxEnabled_injectsOnlySandboxTool() {
        AtomicInteger sandboxCalls = new AtomicInteger();
        AgentLoop loopWithSandbox = loopWith(sandboxEnabled());

        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done")));

        loopWithSandbox.run(input(model, AgentAccessType.API_KEY_LLM,
                List.of(sandboxTool(sandboxCalls), namedTool("internal_get_sub_task_detail"))));

        DefaultToolCallingChatOptions options = model.lastOptions();
        assertThat(options).isNotNull();
        assertThat(options.getToolCallbacks()).hasSize(1);
        assertThat(options.getToolCallbacks().get(0).getToolDefinition().name())
                .isEqualTo(FinalReportFenceHook.SANDBOX_TOOL_NAME);
        assertThat(options.getInternalToolExecutionEnabled()).isTrue();
        // 注入 != 自动调用：收尾轮自己不触发工具
        assertThat(sandboxCalls.get()).isZero();
    }

    @Test
    @DisplayName("SR-1 沙箱启用但本轮未暴露沙箱工具 ⇒ 收尾轮不注入任何工具")
    void sr1_sandboxEnabledWithoutSandboxTool_noInjection() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done")));

        loopWith(sandboxEnabled()).run(input(model, AgentAccessType.API_KEY_LLM,
                List.of(namedTool("internal_get_sub_task_detail"))));

        DefaultToolCallingChatOptions options = model.lastOptions();
        assertThat(options.getToolCallbacks()).isEmpty();
        assertThat(options.getInternalToolExecutionEnabled()).isFalse();
    }

    @Test
    @DisplayName("SR-1 沙箱关闭 ⇒ 即便清单含沙箱工具也不注入（启用事实源兜底）")
    void sr1_sandboxDisabled_noInjection() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done")));

        // 默认 loop：沙箱关闭；调用方仍把沙箱工具塞进清单 ⇒ 必须被过滤掉
        loop.run(input(model, AgentAccessType.API_KEY_LLM,
                List.of(sandboxTool(new AtomicInteger()))));

        DefaultToolCallingChatOptions options = model.lastOptions();
        assertThat(options.getToolCallbacks()).isEmpty();
        assertThat(options.getInternalToolExecutionEnabled()).isFalse();
    }

    @Test
    @DisplayName("SR-1 收尾轮沙箱预算 N=3：前 3 次透传，第 4 次回错误不触达真实工具")
    void sr1_finalizeSandboxBudget_rejectsFourthCall() {
        AtomicInteger sandboxCalls = new AtomicInteger();
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done")));

        loopWith(sandboxEnabled()).run(input(model, AgentAccessType.API_KEY_LLM,
                List.of(sandboxTool(sandboxCalls))));

        ToolCallback budgeted = model.lastOptions().getToolCallbacks().get(0);
        assertThat(budgeted.call("{\"command\":\"true\"}")).isEqualTo("ok");
        assertThat(budgeted.call("{\"command\":\"true\"}")).isEqualTo("ok");
        assertThat(budgeted.call("{\"command\":\"true\"}")).isEqualTo("ok");
        assertThat(sandboxCalls.get()).isEqualTo(3);

        String rejected = budgeted.call("{\"command\":\"true\"}");
        assertThat(rejected).contains(FinalReportFenceHook.BudgetedSandboxCallback.REJECTION_CODE);
        assertThat(sandboxCalls.get()).isEqualTo(3);      // 第 4 次未触达真实工具
    }

    @Test
    @DisplayName("SR-1 历史 turn 已调用沙箱 5 次 ⇒ 收尾轮仍有完整 3 次预算（基线差值）")
    void sr1_historySandboxCalls_doNotConsumeFinalizeBudget() {
        AtomicInteger sandboxCalls = new AtomicInteger();
        StubChatModel model = new StubChatModel()
                .enqueue(sandboxToolCall("c1"))
                .enqueue(sandboxToolCall("c2"))
                .enqueue(sandboxToolCall("c3"))
                .enqueue(sandboxToolCall("c4"))
                .enqueue(sandboxToolCall("c5"))
                .enqueue(text(withFence("## 正文\n\n完整交付")));   // 收尾成文
        when(toolExecutor.execute(anyString(), anyString()))
                .thenReturn(ToolExecutionResult.success("t", "{}"));

        // maxIterations=5：5 轮全用于沙箱工具（耗尽）⇒ 触发收尾成文
        AgentLoopResult result = loopWith(sandboxEnabled()).run(
                input(model, AgentAccessType.API_KEY_LLM, 5, List.of(sandboxTool(sandboxCalls))));

        assertThat(result.success()).isTrue();
        assertThat(model.callCount()).isEqualTo(6);       // 5 轮 + 收尾 1
        assertThat(result.toolCallCount()).isEqualTo(5);  // 历史确实已调用沙箱 5 次

        ToolCallback budgeted = model.lastOptions().getToolCallbacks().get(0);
        // 预算只在收尾轮内计数：历史 5 次不消耗 ⇒ 仍有完整 3 次
        assertThat(budgeted.call("{}")).isEqualTo("ok");
        assertThat(budgeted.call("{}")).isEqualTo("ok");
        assertThat(budgeted.call("{}")).isEqualTo("ok");
        assertThat(budgeted.call("{}"))
                .contains(FinalReportFenceHook.BudgetedSandboxCallback.REJECTION_CODE);
        assertThat(sandboxCalls.get()).isEqualTo(3);
    }

    // ==============================================================
    // HRD-9：收尾轮取消直通 / 超时 / allowlist / usage 分量
    // ==============================================================

    @Test
    @DisplayName("★ HRD-9 收尾轮模型调用抛出取消异常 ⇒ 直接透传（不被重试 / 兜底吞掉）")
    void hrd9_finalizeCancellationPropagates() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"));
        model.throwOnCall(2, new com.helloai.core.agent.runtime.cancel.AgentCancelledException("cancelled"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> loopWith(sandboxEnabled()).run(input(model, AgentAccessType.API_KEY_LLM)))
                .isInstanceOf(com.helloai.core.agent.runtime.cancel.AgentCancelledException.class)
                .hasMessageContaining("cancelled");
    }

    @Test
    @DisplayName("★ HRD-9 收尾轮 401/403 确定性错误不重试（只调用一次）")
    void hrd9_finalizeDeterministicErrorNotRetried() {
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"));
        model.throwOnCall(2, new RuntimeException("401 Unauthorized"));

        AgentLoopResult result = loopWith(sandboxEnabled()).run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.text()).isEqualTo("无围栏草稿");
        // 主循环 1 次 + 收尾轮 1 次（旧行为会重试第二次收尾 → 3 次）
        assertThat(model.callCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("★ HRD-9 收尾轮工具经统一执行器：已取消 token ⇒ 抛取消异常")
    void hrd9_finalizeToolCancellationPropagates() {
        AtomicInteger calls = new AtomicInteger();
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done")));
        com.helloai.core.agent.runtime.cancel.CancellationToken.Mutable token =
                com.helloai.core.agent.runtime.cancel.CancellationToken.mutable();
        FinalReportFenceHook hook = new FinalReportFenceHook(new SandboxCallLedger(),
                (taskId, subTaskId, eventType, role, agentId, payload) -> { },
                sandboxEnabled(), selfReview(true, 0));
        AgentLoopResult draft = AgentLoopResult.stop("无围栏草稿", null, 1, 0);
        AgentLoopTermination termination = new AgentLoopTermination(model, List.of(
                new org.springframework.ai.chat.messages.SystemMessage(SENTINEL_SYSTEM),
                new org.springframework.ai.chat.messages.UserMessage(SENTINEL_TASK)),
                true, draft, 5, null, List.of(sandboxTool(calls)), 1L, 10L,
                token, 5000L, com.helloai.core.agent.runtime.loop.AgentUsage.empty());
        token.cancel("user cancelled");

        final AgentLoopResult[] holder = new AgentLoopResult[1];
        // beforeTerminate 需要模型返回；先让草稿无围栏触发收尾（模型返回带围栏），再由取出的回调验证取消
        holder[0] = hook.beforeTerminate(termination);
        ToolCallback callback = model.lastOptions().getToolCallbacks().get(0);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> callback.call("{}"))
                .isInstanceOf(com.helloai.core.agent.runtime.cancel.AgentCancelledException.class);
        assertThat(calls.get()).isZero();
    }

    @Test
    @DisplayName("★ HRD-9 收尾轮单工具超时生效：返回 tool_timeout，不无限等待")
    void hrd9_finalizeToolTimeout() {
        AtomicInteger calls = new AtomicInteger();
        ToolCallback slowListCalls = new ToolCallback() {
            private final ToolDefinition definition = new DefaultToolDefinition(
                    FinalReportFenceHook.LIST_CALLS_TOOL_NAME, "list calls", "{}");

            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                calls.incrementAndGet();
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "late";
            }
        };
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done")));
        FinalReportFenceHook hook = new FinalReportFenceHook(new SandboxCallLedger(),
                (taskId, subTaskId, eventType, role, agentId, payload) -> { },
                sandboxEnabled(), selfReview(true, 0));
        AgentLoopTermination termination = new AgentLoopTermination(model, List.of(
                new org.springframework.ai.chat.messages.SystemMessage(SENTINEL_SYSTEM),
                new org.springframework.ai.chat.messages.UserMessage(SENTINEL_TASK)),
                true, AgentLoopResult.stop("无围栏草稿", null, 1, 0), 5, null,
                List.of(slowListCalls), 1L, 10L,
                com.helloai.core.agent.runtime.cancel.CancellationToken.NONE, 50L,
                com.helloai.core.agent.runtime.loop.AgentUsage.empty());

        hook.beforeTerminate(termination);

        ToolCallback callback = model.lastOptions().getToolCallbacks().get(0);
        String result = callback.call("{}");
        assertThat(result).contains("tool_timeout");
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("★ HRD-9 收尾轮工具 allowlist：不在允许集合内的工具被拒，不触达执行器")
    void hrd9_finalizeGuardedCallbackRejectsNotAllowed() {
        AtomicInteger calls = new AtomicInteger();
        ToolCallback secret = countingTool("secret_tool", calls);
        ToolExecutor executor = (name, args) -> ToolExecutionResult.success(name, "should not run");
        FinalReportFenceHook.GuardedFinalizeCallback guarded = new FinalReportFenceHook.GuardedFinalizeCallback(
                secret, executor, java.util.Set.of(FinalReportFenceHook.SANDBOX_TOOL_NAME));

        String result = guarded.call("{}");

        assertThat(result).contains("tool_not_allowed");
        assertThat(calls.get()).isZero();
    }

    @Test
    @DisplayName("★ HRD-9 收尾轮 usage 分量并入互斥账本（input/output/total 合计一致）")
    void hrd9_finalizeUsageComponentsAccumulated() {
        StubChatModel model = new StubChatModel()
                .enqueue(usageText("无围栏草稿", 10, 2, 12))
                .enqueue(usageText(withFence("done"), 5, 3, 8));

        AgentLoopResult result = loop.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(result.usage()).isNotNull();
        assertThat(result.usage().inputTokens()).isEqualTo(15);
        assertThat(result.usage().outputTokens()).isEqualTo(5);
        assertThat(result.usage().totalTokens()).isEqualTo(20);
        assertThat(result.tokenUsage()).isEqualTo(20);
    }

    private static ChatResponse usageText(String content, int prompt, int completion, int total) {
        return new ChatResponse(List.of(new Generation(
                AssistantMessage.builder().content(content).build())),
                org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                        .usage(new org.springframework.ai.chat.metadata.DefaultUsage(prompt, completion, total))
                        .build());
    }

    @Test
    @DisplayName("SL-5 沙箱启用 ⇒ 收尾轮同时注入沙箱执行与台账查询；只有执行工具受 N=3 预算")
    void sl5_finalizeInjectsListToolWithoutBudget() {
        AtomicInteger sandboxCalls = new AtomicInteger();
        AtomicInteger listCalls = new AtomicInteger();
        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done")));

        loopWith(sandboxEnabled()).run(input(model, AgentAccessType.API_KEY_LLM,
                List.of(sandboxTool(sandboxCalls),
                        countingTool(FinalReportFenceHook.LIST_CALLS_TOOL_NAME, listCalls))));

        List<ToolCallback> callbacks = model.lastOptions().getToolCallbacks();
        assertThat(callbacks).hasSize(2);
        ToolCallback listTool = callbacks.stream()
                .filter(callback -> FinalReportFenceHook.LIST_CALLS_TOOL_NAME
                        .equals(callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();
        for (int i = 0; i < 5; i++) {
            assertThat(listTool.call("{}")).isEqualTo("ok");
        }
        assertThat(listCalls.get()).isEqualTo(5);   // 查询只读 ⇒ 不消耗沙箱预算
        assertThat(sandboxCalls.get()).isZero();
    }

    @Test
    @DisplayName("★ HRD-10 引用 reviewer 成功条目 ⇒ 不再放行（追加收尾轮），观测 payload 仍回填来源与 note")
    void sl5_referenceEvidenceRecordedInPayload() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        SandboxCallLedger.Entry recorded = ledger.record(10L, "pwd",
                new ExecuteResponse("/workspace", 0, false),
                com.helloai.core.agent.runtime.sandbox.SandboxCallOrigin.REVIEWER, 1);
        List<String> codes = new java.util.ArrayList<>();
        List<Map<String, Object>> payloads = new java.util.ArrayList<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, collectingPort(codes, payloads), sandboxEnabled(), selfReview(true, 1))));

        StubChatModel model = new StubChatModel().enqueue(text(withFence("正文")
                + "\nEVIDENCE: [{\"kind\":\"sandbox_exec\",\"callId\":\"" + recorded.callId() + "\"}]"));

        loopWithLedger.run(documentTaskInput(model));

        // HRD-10：非作者（reviewer）证据不得为作者交付物背书 ⇒ 闸门不通过 ⇒ 追加收尾轮；
        // 首轮观测 payload 仍照常记录来源与 note（只观测，不改写来源事实）。
        assertThat(model.callCount()).isGreaterThan(1);
        Map<String, Object> payload = payloads.get(0);
        assertThat(payload).containsEntry("selfReview", "verified");
        assertThat(payload.get("evidenceCallIds")).isEqualTo(List.of(recorded.callId()));
        assertThat(payload.get("evidenceOrigins")).isEqualTo(List.of("reviewer"));
        assertThat(String.valueOf(payload.get("evidenceNotes")))
                .contains("evidence_origin_non_author");
    }

    // ==============================================================
    // `SR-2`：自审证据围栏与平台台账对账（纯观测事件）
    // ==============================================================

    @Test
    @DisplayName("SR-2 自报 exitCode=0 而台账为 1 ⇒ 事件 selfReview=mismatch")
    void sr2_recordsMismatchAgainstLedger() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        ledger.record(10L, "python check.py", new ExecuteResponse("boom", 1, false));
        AtomicReference<String> eventCode = new AtomicReference<>();
        AtomicReference<Map<String, Object>> payloadRef = new AtomicReference<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, capturingPort(eventCode, payloadRef), sandboxEnabled(),
                        selfReview(false, 1))));

        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done") + "\nEVIDENCE: [{\"kind\":\"sandbox_exec\","
                        + "\"command\":\"python check.py\",\"exitCode\":0,\"truncated\":false,"
                        + "\"digest\":\"\"}]"));

        loopWithLedger.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(eventCode.get()).isEqualTo(TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code());
        assertThat(payloadRef.get()).containsEntry("selfReview", "mismatch");
        assertThat(payloadRef.get()).containsEntry("claimedCount", 1);
        assertThat(payloadRef.get()).containsEntry("ledgerCount", 1);
        assertThat(payloadRef.get()).containsEntry("gateTier", "SKIPPED_DISABLED");
        assertThat((List<?>) payloadRef.get().get("mismatches")).hasSize(1);
    }

    @Test
    @DisplayName("SR-2 自报证据与台账一致 ⇒ 事件 selfReview=verified")
    void sr2_recordsVerifiedAgainstLedger() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        ledger.record(10L, "pwd", new ExecuteResponse("ok", 0, false));
        AtomicReference<String> eventCode = new AtomicReference<>();
        AtomicReference<Map<String, Object>> payloadRef = new AtomicReference<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, capturingPort(eventCode, payloadRef), sandboxEnabled(),
                        selfReview(true, 1))));

        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done") + "\nEVIDENCE: [{\"kind\":\"sandbox_exec\","
                        + "\"command\":\"pwd\",\"exitCode\":0,\"truncated\":false,\"digest\":\"\"}]"));

        loopWithLedger.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(eventCode.get()).isEqualTo(TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code());
        assertThat(payloadRef.get()).containsEntry("selfReview", "verified");
        assertThat(payloadRef.get()).doesNotContainKey("mismatches");
        // `SR-3`：自报了证据 ⇒ 档 1；台账有成功记录且对账一致 ⇒ 闸门通过、不重跑
        assertThat(payloadRef.get()).containsEntry("gateTier", "SANDBOX_REQUIRED");
        assertThat(payloadRef.get()).containsEntry("gatePassed", true);
        assertThat(model.callCount()).isEqualTo(2);
    }

    private static TaskTimelinePort capturingPort(AtomicReference<String> eventCode,
                                                  AtomicReference<Map<String, Object>> payloadRef) {
        return (taskId, subTaskId, eventType, role, agentId, payload) -> {
            eventCode.set(eventType);
            payloadRef.set(payload);
        };
    }

    // ==============================================================
    // `SR-3`：自审闸门 + 有界内容重跑（K）；`SR-4`：沙箱未启用的降级留痕
    // ==============================================================

    @Test
    @DisplayName("SR-3 首轮自报证据与台账不一致 ⇒ 恰好一次重跑，二轮补对后通过（无失败事件）")
    void sr3_rerunsOnceAndPasses() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        ledger.record(10L, "pwd", new ExecuteResponse("/workspace", 0, false));
        List<String> codes = new java.util.ArrayList<>();
        List<Map<String, Object>> payloads = new java.util.ArrayList<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, collectingPort(codes, payloads), sandboxEnabled(),
                        selfReview(true, 1))));

        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withEvidence("python check.py", 0)))   // 台账里没有这条 ⇒ mismatch
                .enqueue(text(withEvidence("pwd", 0)));               // 补上真实执行过的命令

        AgentLoopResult result = loopWithLedger.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(model.callCount()).isEqualTo(3);                   // 草稿 + 首轮收尾 + 重跑
        assertThat(codes).containsExactly(
                TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code());
        assertThat(payloads.get(0)).containsEntry("selfReview", "mismatch")
                .containsEntry("gateTier", "SANDBOX_REQUIRED")
                .containsEntry("gatePassed", false);
        assertThat(payloads.get(1)).containsEntry("selfReview", "verified")
                .containsEntry("gatePassed", true);
        // 重跑指令必须带上「上一轮已采纳正文」与「自审未通过」——否则模型无从知道要补什么证据
        assertThat(model.lastPrompt()).anyMatch(message ->
                message instanceof org.springframework.ai.chat.messages.UserMessage
                        && message.getText().contains("自审未通过"));
        assertThat(model.lastPrompt()).anyMatch(message ->
                message instanceof AssistantMessage && message.getText().contains("python check.py"));
        assertThat(result.text()).contains("pwd");
        assertThat(result.success()).isTrue();
    }

    @Test
    @DisplayName("SR-3 重跑仍不合格 ⇒ 记 self_review_failed（retryCount=1）且不丢已采纳产出")
    void sr3_rerunExhausted_recordsFailureWithoutLosingDeliverable() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        ledger.record(10L, "pwd", new ExecuteResponse("/workspace", 0, false));
        List<String> codes = new java.util.ArrayList<>();
        List<Map<String, Object>> payloads = new java.util.ArrayList<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, collectingPort(codes, payloads), sandboxEnabled(),
                        selfReview(true, 1))));

        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withEvidence("python check.py", 0)))
                .enqueue(text(withEvidence("python another.py", 0)));   // 重跑仍自报未执行的命令

        AgentLoopResult result = loopWithLedger.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(model.callCount()).isEqualTo(3);                   // 有界：K=1 ⇒ 不第三次
        assertThat(codes).containsExactly(
                TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                TimelineEventCode.SELF_REVIEW_FAILED.code());
        Map<String, Object> failure = payloads.get(2);
        assertThat(failure).containsEntry("gateTier", "SANDBOX_REQUIRED").containsEntry("retryCount", 1);
        assertThat((List<?>) failure.get("failures")).hasSize(1);
        // 只留痕、不改出口：重跑轮的产出照常交付（不退回草稿）
        assertThat(result.text()).contains("python another.py");
        assertThat(result.success()).isTrue();
    }

    @Test
    @DisplayName("SR-3 K=0 ⇒ 闸门失败也不重跑，失败事件 retryCount=0")
    void sr3_zeroRetry_neverReruns() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        ledger.record(10L, "pwd", new ExecuteResponse("/workspace", 0, false));
        List<String> codes = new java.util.ArrayList<>();
        List<Map<String, Object>> payloads = new java.util.ArrayList<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, collectingPort(codes, payloads), sandboxEnabled(),
                        selfReview(true, 0))));

        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withEvidence("python check.py", 0)));

        loopWithLedger.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(model.callCount()).isEqualTo(2);                   // 无重跑
        assertThat(codes).containsExactly(
                TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                TimelineEventCode.SELF_REVIEW_FAILED.code());
        assertThat(payloads.get(1)).containsEntry("retryCount", 0);
    }

    @Test
    @DisplayName("SR-3 内层重试 × 外层重跑相乘：最坏 1 + 2×(1+K) = 5 次模型调用")
    void sr3_worstCaseMultipliesInnerRetriesByOuterReruns() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        ledger.record(10L, "pwd", new ExecuteResponse("/workspace", 0, false));
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, silentRecordingPort(), sandboxEnabled(), selfReview(true, 1))));

        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withEvidence("python check.py", 0)))
                .enqueue(text(withEvidence("pwd", 0)));
        // 每个收尾轮的「成文调用」先失败一次（网络/429），由内层 FINALIZE_MAX_ATTEMPTS=2 兜住
        model.throwOnCall(2, new IllegalStateException("timeout"));
        model.throwOnCall(4, new IllegalStateException("429"));

        AgentLoopResult result = loopWithLedger.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(model.callCount()).isEqualTo(5);   // 草稿 1 + (内层 2 次 × 收尾 2 轮)
        assertThat(result.text()).contains("pwd");
    }

    @Test
    @DisplayName("SR-3 文档类交付物 + 空证据数组 ⇒ EVIDENCE_FORM_ONLY，不拦截、不重跑")
    void sr3_documentDeliverableIsNotIntercepted() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        List<String> codes = new java.util.ArrayList<>();
        List<Map<String, Object>> payloads = new java.util.ArrayList<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, collectingPort(codes, payloads), sandboxEnabled(),
                        selfReview(true, 1))));

        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                .enqueue(text(withFence("done") + "\nEVIDENCE: []"));

        loopWithLedger.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(model.callCount()).isEqualTo(2);
        assertThat(codes).containsExactly(TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code());
        assertThat(payloads.get(0)).containsEntry("gateTier", "EVIDENCE_FORM_ONLY")
                .containsEntry("gatePassed", true)
                .containsEntry("selfReview", "missing");
    }

    @Test
    @DisplayName("SR-4 沙箱未启用 ⇒ 事件必发且 selfReview=degraded_no_sandbox，闸门不判也不重跑")
    void sr4_sandboxDisabled_degradesAndNeverClaimsSelfReview() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        List<String> codes = new java.util.ArrayList<>();
        List<Map<String, Object>> payloads = new java.util.ArrayList<>();
        OpenSandboxProperties disabledSandbox = new OpenSandboxProperties();
        disabledSandbox.setEnabled(false);
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, collectingPort(codes, payloads), disabledSandbox,
                        selfReview(true, 1))));

        StubChatModel model = new StubChatModel()
                .enqueue(text("无围栏草稿"))
                // 自报了「执行过」的证据：沙箱关着 ⇒ 既不能算 verified，也不能判成模型自审造假
                .enqueue(text(withEvidence("python check.py", 0)));

        loopWithLedger.run(input(model, AgentAccessType.API_KEY_LLM));

        assertThat(codes).containsExactly(TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code());
        Map<String, Object> payload = payloads.get(0);
        assertThat(payload).containsEntry("selfReview", FinalReportFenceHook.DEGRADED_NO_SANDBOX)
                .containsEntry("sandboxEnabled", false)
                .containsEntry("gateTier", "SKIPPED_NO_SANDBOX")
                .containsEntry("gatePassed", true);
        // 关键口径：降级标签不得被算进「已自审」——即绝不能是 verified / mismatch
        assertThat(payload.get("selfReview")).isNotIn("verified", "mismatch", "malformed");
        assertThat(model.callCount()).isEqualTo(2);                  // 降级档不重跑
    }

    /** 围栏 + 一条自报沙箱证据（`SR-2` 契约）。 */
    private static String withEvidence(String command, int exitCode) {
        return withFence("done") + "\nEVIDENCE: [{\"kind\":\"sandbox_exec\",\"command\":\"" + command
                + "\",\"exitCode\":" + exitCode + ",\"truncated\":false,\"digest\":\"\"}]";
    }

    @Test
    @DisplayName("SR-3 接线：围栏合格 + 文档类交付物 ⇒ 零额外调用，但必须产生证据核对事件")
    void sr3_adequateFenceStillRecordsEvidenceObservation() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        ledger.record(10L, "pwd", new ExecuteResponse("/workspace", 0, false));
        List<String> codes = new java.util.ArrayList<>();
        List<Map<String, Object>> payloads = new java.util.ArrayList<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, collectingPort(codes, payloads), sandboxEnabled(), selfReview(true, 1))));

        StubChatModel model = new StubChatModel().enqueue(text(withFence("正文")));

        AgentLoopResult result = loopWithLedger.run(input(model, AgentAccessType.API_KEY_LLM));

        // 围栏合格 ⇒ 仍不追加成文调用（闸门评估零 token）
        assertThat(model.callCount()).isEqualTo(1);
        // 但证据核对事件必须发：原实现在此直接 return，导致最正常路径完全不产生观测
        assertThat(codes).containsExactly(TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code());
        assertThat(payloads.get(0)).containsEntry("gateTier", "EVIDENCE_FORM_ONLY")
                .containsEntry("gatePassed", true);
        assertThat(result.text()).isEqualTo(withFence("正文"));
    }

    @Test
    @DisplayName("SR-3 接线：围栏合格但脚本类交付物无证据 ⇒ 追加一次补证据重跑，二轮合格")
    void sr3_adequateFenceButScriptDeliverableRerunsForEvidence() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        ledger.record(10L, "pwd", new ExecuteResponse("/workspace", 0, false));
        List<String> codes = new java.util.ArrayList<>();
        List<Map<String, Object>> payloads = new java.util.ArrayList<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, collectingPort(codes, payloads), sandboxEnabled(), selfReview(true, 1))));

        StubChatModel model = new StubChatModel()
                .enqueue(text(withFence("脚本已写好")))
                .enqueue(text(withEvidence("pwd", 0)));

        AgentLoopResult result = loopWithLedger.run(scriptTaskInput(model));

        assertThat(model.callCount()).isEqualTo(2);                    // 草稿 + 一次收尾
        assertThat(codes).containsExactly(
                TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code());   // 草稿侧 + 收尾侧各一次，无失败事件
        assertThat(payloads.get(0)).containsEntry("gateTier", "SANDBOX_REQUIRED")
                .containsEntry("gatePassed", false);
        assertThat(payloads.get(1)).containsEntry("gatePassed", true);
        assertThat(result.text()).contains("pwd");
    }

    @Test
    @DisplayName("SR-3 接线：脚本类重跑后仍无证据 ⇒ self_review_failed（retryCount=1），产出不丢")
    void sr3_adequateFenceScriptDeliverableExhaustsRetry() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        ledger.record(10L, "pwd", new ExecuteResponse("/workspace", 0, false));
        List<String> codes = new java.util.ArrayList<>();
        List<Map<String, Object>> payloads = new java.util.ArrayList<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, collectingPort(codes, payloads), sandboxEnabled(), selfReview(true, 1))));

        StubChatModel model = new StubChatModel()
                .enqueue(text(withFence("脚本已写好")))
                .enqueue(text(withFence("补了说明但仍无证据")))
                .enqueue(text(withFence("还是没证据")));

        AgentLoopResult result = loopWithLedger.run(scriptTaskInput(model));

        assertThat(model.callCount()).isEqualTo(3);                    // K=1：不第四次
        assertThat(codes).containsExactly(
                TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                TimelineEventCode.SELF_REVIEW_FAILED.code());
        assertThat(payloads.get(3)).containsEntry("gateTier", "SANDBOX_REQUIRED")
                .containsEntry("retryCount", 1);
        // 不丢交付物：重跑轮未保留草稿正文 ⇒ 回退「草稿 + 围栏段」，原草稿正文仍在
        assertThat(result.text()).contains("脚本已写好");
        assertThat(result.success()).isTrue();
    }

    @Test
    @DisplayName("SR-3 接线：只按「交付物要求」行判形态——提示词正文含「脚本」不把文档类误判成档 1")
    void sr3_tierIsDecidedByDeliverableLineOnly() {
        SandboxCallLedger ledger = new SandboxCallLedger();
        List<String> codes = new java.util.ArrayList<>();
        List<Map<String, Object>> payloads = new java.util.ArrayList<>();
        AgentLoop loopWithLedger = new ChatModelToolLoop(ContextCompactor.noop(),
                List.of(hook(ledger, collectingPort(codes, payloads), sandboxEnabled(), selfReview(true, 1))));

        StubChatModel model = new StubChatModel().enqueue(text(withFence("正文")));

        loopWithLedger.run(documentTaskInput(model));

        assertThat(model.callCount()).isEqualTo(1);                    // 档 2 通过 ⇒ 不追加收尾轮
        assertThat(codes).containsExactly(TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code());
        assertThat(payloads.get(0)).containsEntry("gateTier", "EVIDENCE_FORM_ONLY")
                .containsEntry("gatePassed", true);
    }

    /** 任务要求含「交付物要求: 可执行校验脚本」⇒ `SR-3` 判 {@code SANDBOX_REQUIRED}（档 1）。 */
    private AgentLoopInput scriptTaskInput(StubChatModel model) {
        return new AgentLoopInput(model, SENTINEL_SYSTEM,
                "交付物要求: 可执行校验脚本\n另：平台提示正文里也会出现「脚本」字样，但不构成交付物形态",
                toolExecutor, List.of(),
                AgentLoopInput.DEFAULT_MAX_ITERATIONS, "run-1-1", 1L, 10L, 1, 3L, null, null,
                AgentAccessType.API_KEY_LLM);
    }

    /** 文档类交付物，但提示词正文（非声明行）含「脚本」字样 ⇒ 仍应判档 2。 */
    private AgentLoopInput documentTaskInput(StubChatModel model) {
        return new AgentLoopInput(model, SENTINEL_SYSTEM,
                "平台提示：如需验证可运行脚本、写沙箱文件\n交付物要求: 最终说明正文（≤120 汉字）\nSTATUS 按契约填写",
                toolExecutor, List.of(),
                AgentLoopInput.DEFAULT_MAX_ITERATIONS, "run-1-1", 1L, 10L, 1, 3L, null, null,
                AgentAccessType.API_KEY_LLM);
    }

    /** 累计所有事件（SR-3 一轮收尾会发多条事件，单值捕获端口不够用）。 */
    private static TaskTimelinePort collectingPort(List<String> codes, List<Map<String, Object>> payloads) {
        return (taskId, subTaskId, eventType, role, agentId, payload) -> {
            codes.add(eventType);
            payloads.add(payload);
        };
    }

    private static TaskTimelinePort silentRecordingPort() {
        return (taskId, subTaskId, eventType, role, agentId, payload) -> { };
    }

    private static AgentLoop loopWith(OpenSandboxProperties properties) {
        return new ChatModelToolLoop(ContextCompactor.noop(), List.of(hook(properties)));
    }

    private static OpenSandboxProperties sandboxEnabled() {
        OpenSandboxProperties properties = new OpenSandboxProperties();
        properties.setEnabled(true);
        return properties;
    }

    /** 名为 {@code internal_run_in_sandbox} 的工具回调（委托计数用）。 */
    private static ToolCallback sandboxTool(AtomicInteger delegateCalls) {
        return new ToolCallback() {
            private final ToolDefinition definition = new DefaultToolDefinition(
                    FinalReportFenceHook.SANDBOX_TOOL_NAME, "run a command in the sandbox", "{}");

            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                delegateCalls.incrementAndGet();
                return "ok";
            }
        };
    }

    /** 指定名字的工具回调（委托调用计数用，`SL-5` 台账查询）。 */
    private static ToolCallback countingTool(String name, AtomicInteger delegateCalls) {
        return new ToolCallback() {
            private final ToolDefinition definition = new DefaultToolDefinition(name, "test tool", "{}");

            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                delegateCalls.incrementAndGet();
                return "ok";
            }
        };
    }

    /** 其它工具（白名单过滤的反例）。 */
    private static ToolCallback namedTool(String name) {
        return new ToolCallback() {
            private final ToolDefinition definition = new DefaultToolDefinition(name, "test tool", "{}");

            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                return "ok";
            }
        };
    }

    /** 名为 {@code internal_run_in_sandbox} 的工具调用（无正文，耗尽场景用）。 */
    private static ChatResponse sandboxToolCall(String id) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(
                        id, "function", FinalReportFenceHook.SANDBOX_TOOL_NAME, "{}")))
                .build())), null);
    }

    /** 只有工具调用、无正文（MiniMax 耗尽轮的实测形态）。 */
    private static ChatResponse toolCall(String id) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", "t", "{}")))
                .build())), null);
    }

    /** 工具调用 + 实质正文（耗尽但已有交付物的形态）。 */
    private static ChatResponse toolCallWithText(String id, String body) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                .content(body)
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", "t", "{}")))
                .build())), null);
    }

    /** 唯一哨兵（system / userPrompt），供收尾自审依据断言——只可能来自被测来源。 */
    private static final String SENTINEL_SYSTEM = "SYS-SENTINEL-7";
    private static final String SENTINEL_TASK = "TASK-SENTINEL-9";

    private AgentLoopInput input(StubChatModel model, AgentAccessType accessType) {
        return input(model, accessType, AgentLoopInput.DEFAULT_MAX_ITERATIONS);
    }

    private AgentLoopInput input(StubChatModel model, AgentAccessType accessType, int maxIterations) {
        // 默认可见目录含测试工具名 t：allowlist 要求模型请求的工具在本轮回调集合内
        return new AgentLoopInput(model, SENTINEL_SYSTEM, SENTINEL_TASK, toolExecutor, List.of(namedTool("t")),
                maxIterations, "run-1-1", 1L, 10L, 1, 3L, null, null, accessType);
    }

    /** 携带模型可见工具清单的输入（`SR-1` 白名单注入用例）。 */
    private AgentLoopInput input(StubChatModel model, AgentAccessType accessType,
                                 List<ToolCallback> callbacks) {
        return input(model, accessType, AgentLoopInput.DEFAULT_MAX_ITERATIONS, callbacks);
    }

    private AgentLoopInput input(StubChatModel model, AgentAccessType accessType, int maxIterations,
                                 List<ToolCallback> callbacks) {
        return new AgentLoopInput(model, SENTINEL_SYSTEM, SENTINEL_TASK, toolExecutor, callbacks,
                maxIterations, "run-1-1", 1L, 10L, 1, 3L, null, null, accessType,
                LoopCancellation.none(), null);
    }

    /** 携带业务面 scene 的输入（TD-9 事故修复回归用；走全量 16 参构造）。 */
    private AgentLoopInput inputWithScene(StubChatModel model, AgentAccessType accessType, String scene) {
        return new AgentLoopInput(model, "", SENTINEL_TASK, toolExecutor, List.of(namedTool("t")),
                AgentLoopInput.DEFAULT_MAX_ITERATIONS, "run-1-1", 1L, null, 1, 3L,
                null, null, accessType, LoopCancellation.none(), scene);
    }

    private static ChatResponse text(String content) {
        return new ChatResponse(List.of(new Generation(
                AssistantMessage.builder().content(content).build())), null);
    }

    private static ChatResponse textWithUsage(String content, int totalTokens) {
        return new ChatResponse(List.of(new Generation(
                AssistantMessage.builder().content(content).build())),
                org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                        .usage(new org.springframework.ai.chat.metadata.DefaultUsage(1, 1, totalTokens))
                        .build());
    }

    /** 确定性 ChatModel stub：可编程响应队列 + 调用计数 + 失败注入。 */
    private static final class StubChatModel implements ChatModel {
        private final Queue<ChatResponse> responses = new LinkedList<>();
        private final java.util.Map<Integer, RuntimeException> throwPlan = new java.util.HashMap<>();
        private int calls = 0;
        private List<Message> lastPrompt = java.util.Collections.emptyList();
        private Prompt lastPromptObject;

        StubChatModel enqueue(ChatResponse response) {
            responses.offer(response);
            return this;
        }

        /** 指定第 N 次调用抛异常（N 从 1 起）；用于模拟「收尾轮重跑失败」。 */
        StubChatModel throwOnCall(int n, RuntimeException ex) {
            throwPlan.put(n, ex);
            return this;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            calls++;
            lastPromptObject = prompt;
            lastPrompt = prompt.getInstructions();
            RuntimeException ex = throwPlan.remove(calls);
            if (ex != null) {
                throw ex;
            }
            return responses.poll();
        }

        int callCount() {
            return calls;
        }

        /** 最近一次调用的 prompt 指令（收尾 prompt 自审依据断言用）。 */
        List<Message> lastPrompt() {
            return lastPrompt;
        }

        /** 最近一次调用的工具选项（`SR-1` 注入 / 预算断言用）；非工具选项返回 null。 */
        DefaultToolCallingChatOptions lastOptions() {
            ChatOptions options = lastPromptObject == null ? null : lastPromptObject.getOptions();
            return options instanceof DefaultToolCallingChatOptions toolOptions ? toolOptions : null;
        }
    }
}
