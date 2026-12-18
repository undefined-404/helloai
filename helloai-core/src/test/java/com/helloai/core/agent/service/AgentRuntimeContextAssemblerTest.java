package com.helloai.core.agent.service;

import com.helloai.common.base.BizException;
import com.helloai.common.config.AgentExecutionProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.ExecutionStatus;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.core.agent.AgentLlmCredentialResolver;
import com.helloai.core.agent.domain.ExecutionCommand;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.event.AgentEventQueryService;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.event.AgentEventTraceItem;
import com.helloai.core.agent.event.RecoveryPoint;
import com.helloai.core.agent.quality.service.AgentQualityProfileService;
import com.helloai.core.agent.runtime.AgentContext;
import com.helloai.core.agent.runtime.AgentExecutionResult;
import com.helloai.core.agent.runtime.LocalProcessEnvironment;
import com.helloai.core.agent.runtime.loop.LoopCheckpoint;
import com.helloai.core.agent.runtime.loop.LoopCheckpointListener;
import com.helloai.core.agent.session.service.AgentSessionService;
import com.helloai.core.agent.skill.AgentSkillSpecService;
import com.helloai.core.agent.port.AttachmentPort;
import com.helloai.core.agent.port.AttachmentRef;
import com.helloai.core.agent.port.ChatAttachmentMediaPort;
import com.helloai.core.agent.port.ConstraintRefSnapshot;
import com.helloai.core.agent.port.ConversationMediaRefPort;
import com.helloai.core.agent.port.ConversationMediaRefPort.ScopedMediaRefs;
import com.helloai.core.agent.port.MediaRef;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.port.TaskRunningSpecPort;
import com.helloai.core.agent.port.TaskTimelinePort;
import com.helloai.core.agent.port.UncertaintySnapshot;
import com.helloai.core.agent.support.AgentChatModelResolver;
import com.helloai.core.agent.support.AttachmentMediaAssembler;
import com.helloai.core.agent.support.ImageInputCapabilityPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.model.ChatModel;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AgentRuntimeContextAssembler 单测（G-002 单轨装配器定向补测，2026-09-30）。
 *
 * <p>背景：装配器承接旧链 {@code SubTaskExecutionServiceImpl.executeOnce} 的装配职责（688 行），
 * 承载全链唯一 fail-close 点（真实模式 API Key 缺失即失败）；单轨硬切时未随迁专属测试
 * （Consumer 测试中为 {@code @Mock}，其内部逻辑零断言——审计 §11.4 风险 2）。本测试按
 * 审计 §11.7 建议补定向覆盖：① prompt 各段装配分支（spec/技能规范/历史画像/依赖/恢复/返工，
 * 空段零注入）② fail-close 四态 ③ best-effort 降级（画像/恢复上下文/对话流/依赖段均不阻断）
 * ④ 会话推进（含 checkpoint 回调装配与恢复段 loop 进度渲染）/ timeline / 工具并集边界。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AgentRuntimeContextAssembler（单轨装配器）")
class AgentRuntimeContextAssemblerTest {

    @Mock
    private AgentChatClientService agentChatClientService;

    @Mock
    private AgentLlmCredentialResolver agentLlmCredentialResolver;

    @Mock
    private TaskTimelinePort taskTimelinePort;

    @Mock
    private TaskRunningSpecPort taskRunningSpecPort;

    @Mock
    private AgentSkillSpecService agentSkillSpecService;

    @Mock
    private AgentQualityProfileService agentQualityProfileService;

    @Mock
    private AgentSessionService agentSessionService;

    @Mock
    private ConversationService conversationService;

    @Mock
    private AttachmentPort attachmentPort;

    /** VU-9：装配器只装 task 域产物图，本 mock 不被触达（由构造参数一致性要求带入）。 */
    @Mock
    private ChatAttachmentMediaPort chatAttachmentMediaPort;

    /** VU-8：任务关联会话的图片引用（执行面的用户输入源）。 */
    @Mock
    private ConversationMediaRefPort conversationMediaRefPort;

    /**
     * `VU-10`：图片能力闸（唯一判定在 {@code ImageInputCapabilityPolicy}）。
     *
     * <p><b>默认桩成「支持」</b>：本类绝大多数用例关心的是「媒体装载与合并」，与能力位正交。
     * 若不桩，Mockito 对 boolean 默认返回 false ⇒ 所有用例都走降级分支、既有的
     * {@code ConversationMedia} 断言会集体失败（那不是回归，是桩缺失）。能力闸本身
     * 由 {@code ImageCapabilityGate} 嵌套类专门断言。</p>
     */
    @Mock
    private ImageInputCapabilityPolicy imageInputCapabilityPolicy;

    @Mock
    private SubTaskQueryPort subTaskQueryPort;

    @Mock
    private AgentEventRecorder agentEventRecorder;

    @Mock
    private AgentEventQueryService agentEventQueryService;

    /** MA-8（2026-11-20）：敏感内容扫描挂点；本测试不断言扫描结果（仅防构造 NPE）。 */
    @Mock
    private com.helloai.core.agent.observability.SensitiveScanRecorder sensitiveScanRecorder;

    /** MA-10 改动 3（2026-11-20）：循环进展写点；本测试不断言写入（仅防构造 NPE）。 */
    @Mock
    private com.helloai.core.agent.runtime.ExecutionProgressRecorder executionProgressRecorder;

    @Mock
    private ChatModel mockChatModel;

    private AgentExecutionProperties properties;

    private AgentRuntimeContextAssembler assembler;

    @BeforeEach
    void setUp() {
        properties = new AgentExecutionProperties();
        properties.setMockMode(true);
        properties.setProvider("mock");
        assembler = new AgentRuntimeContextAssembler(properties,
                new AgentChatModelResolver(agentChatClientService, agentLlmCredentialResolver, properties),
                taskTimelinePort, taskRunningSpecPort, agentSkillSpecService, agentQualityProfileService,
                agentSessionService, conversationService, attachmentPort,
                new AttachmentMediaAssembler(attachmentPort, chatAttachmentMediaPort),
                conversationMediaRefPort, imageInputCapabilityPolicy, subTaskQueryPort,
                agentEventRecorder, agentEventQueryService, sensitiveScanRecorder, executionProgressRecorder,
                null);
        // 默认「模型支持看图」：让既有媒体装载用例不受能力闸干扰（能力闸另由专门用例覆盖）。
        // 必须 lenient —— 状态守卫 / fail-close 等用例根本不走到媒体装载，严格桩会报
        // UnnecessaryStubbing 而整类红。
        lenient().when(imageInputCapabilityPolicy.supportsImageInput(any())).thenReturn(true);
    }

    // #region 状态守卫

    @Nested
    @DisplayName("状态守卫：不可执行终态直接拒绝（fail-close，不产生半装配副作用）")
    class StatusGuard {

        @Test
        @DisplayName("DONE → BizException，且不触达任何装配依赖")
        void shouldRejectWhenDone() {
            SubTaskFixture subTask = subTask();
            subTask.setStatus(SubTaskStatus.DONE);

            assertThatThrownBy(() -> invokeAssemble(subTask, agent(), List.of(), List.of()))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("子任务不可执行");

            verify(taskRunningSpecPort, never()).buildExecutorPromptSection(any());
            verify(agentSessionService, never()).start(any(), any(), any(), anyInt(), anyInt(), any());
        }

        @Test
        @DisplayName("CANCELLED → BizException")
        void shouldRejectWhenCancelled() {
            SubTaskFixture subTask = subTask();
            subTask.setStatus(SubTaskStatus.CANCELLED);

            assertThatThrownBy(() -> invokeAssemble(subTask, agent(), List.of(), List.of()))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("子任务不可执行");
        }
    }

    // #endregion

    // #region Prompt 装配分支

    @Nested
    @DisplayName("Prompt 装配：各段注入与空段零注入")
    class PromptAssembly {

        @Test
        @DisplayName("全段注入：spec/技能规范/历史画像/四要素/约束/不确定性/恢复/返工/回填块齐全")
        void shouldAssembleAllSectionsWhenPresent() {
            SubTaskFixture subTask = subTask();
            subTask.setContent("完成 A 与 B");
            subTask.setDeliverable("report.md");
            subTask.setAcceptance("全部通过");
            subTask.setConstraints("不要动 X");
            subTask.setConstraintRefs(List.of(
                    new ConstraintRefSnapshot("DOCUMENT", "code-style", List.of("s5", "s6"))));
            subTask.setUncertainties(List.of(
                    new UncertaintySnapshot("ASSUMPTION", "假设可用", true),
                    new UncertaintySnapshot("UNCONFIRMED", "接口待确认", false)));
            subTask.setContext(Map.of("reviewHistory", List.of(Map.of(
                    "ts", "2026-09-30T04:00:00Z",
                    "issues", List.of("问题 A", "问题 B"),
                    "comment", "请修正",
                    "score", 3))));
            Agent agent = agent();

            when(taskRunningSpecPort.buildExecutorPromptSection(33L)).thenReturn("【运行规格段】");
            when(agentSkillSpecService.resolve(anyList())).thenReturn(new AgentSkillSpecService.ResolvedSpec(
                    List.of("eng-code-review"), List.of("eng-code-review"), "【技能规范段】",
                    Map.of(), List.of("web_search")));
            when(agentQualityProfileService.renderHistorySection(11L)).thenReturn("【历史画像段】");
            when(agentSessionService.findLatestInterrupted(22L)).thenReturn(new AgentSessionService.InterruptedSession(
                    100L, 11L, 1, 2, "ABORTED", "租约回收", Map.of("depCount", 0)));
            when(agentChatClientService.buildChatModel(any(), anyString(), any())).thenReturn(mockChatModel);

            AgentContext context = invokeAssemble(subTask, agent, List.of("pullTasks"), List.of("eng-code-review"));
            String prompt = context.getUserPrompt();

            assertThat(prompt)
                    .contains("【运行规格段】", "【技能规范段】", "【历史画像段】")
                    .contains("## 当前任务")
                    .contains("任务标题: 测试子任务")
                    .contains("任务描述: 完成 A 与 B")
                    .contains("交付物要求: report.md")
                    .contains("验收标准: 全部通过")
                    .contains("执行约束（不许改的事）: 不要动 X")
                    .contains("约束文档引用（正文用 internal_load_constraint_doc 读取）: DOCUMENT:code-style[scope: s5,s6]")
                    .contains("[ASSUMPTION] 假设可用（可自行验证，推翻即上报）")
                    .contains("[UNCONFIRMED] 接口待确认（须先验证再动手，无法验证则 BLOCKED 上报）")
                    .contains("验收事实回源")
                    .contains("## 执行恢复上下文（接续执行）")
                    .contains("会话 ID：100")
                    .contains("step=2（上下文装配已完成，LLM 调用尚未开始）")
                    .contains("ABORTED（租约过期被回收中断）")
                    .contains("中断原因摘要：租约回收")
                    .contains("上次执行上下文装配事实：")
                    .contains("## 返工修正指引（第 1 轮驳回）")
                    .contains("问题 A")
                    .contains("审核评分: 3 / 5")
                    .contains("## 产出回填要求")
                    .contains("## EXECUTION_RECORD")
                    // REF-8.2.2：验证证据围栏（与评审侧 fail-close 同源：只判 contains("VERIFICATION:")）
                    .contains("## 验证证据围栏（必须放在全文最后）")
                    .contains("VERIFICATION:")
                    .contains("STATUS: DONE | PARTIAL | BLOCKED")
                    .contains("NEXT_STEPS:");

            assertThat(context.getRunId()).isEqualTo("run-33-1");
            assertThat(context.getTaskId()).isEqualTo(33L);
            assertThat(context.getSubTaskId()).isEqualTo(22L);
            assertThat(context.getAgentId()).isEqualTo(11L);
            assertThat(context.getTurn()).isEqualTo(1);
            assertThat(context.getStep()).isZero();
            assertThat(context.getSkills()).containsExactly("eng-code-review");
            assertThat(context.getTools()).containsExactly("pullTasks", "web_search");
            assertThat(context.getChatModel()).isSameAs(mockChatModel);
            // REF-8.2 动作①：systemPrompt 不再为空——填角色 + 内部 LLM 工具指引 + 输出契约
            // REF-8.1.1 / REF-8.2.2：工具指引含「做不到」通道；输出契约含验证证据围栏
            assertThat(context.getSystemPrompt())
                    .contains("子任务执行者")
                    .contains("进程内工具集")
                    .contains("internal_get_sub_task_detail")
                    .contains("internal_report_blocked")
                    .contains("输出契约")
                    .contains("VERIFICATION:");
        }

        @Test
        @DisplayName("RT-9：任务包需求 / Plan / 证据引用注入 userPrompt；旧任务缺键零注入")
        void shouldInjectTaskPacketRefs() {
            SubTaskFixture subTask = subTask();
            subTask.setContext(Map.of(
                    SubTaskContextKeys.REQUIREMENT_REFS, List.of("R-001", "AC-001"),
                    SubTaskContextKeys.PLAN_REFS, Map.of("planVersion", 2, "baseSha", "abc123"),
                    SubTaskContextKeys.EVIDENCE_REFS, List.of("abc:pom.xml:1")));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("需求引用: R-001, AC-001")
                    .contains("计划引用: planVersion=2, baseSha=abc123")
                    .contains("证据引用: abc:pom.xml:1");
        }

        @Test
        @DisplayName("REF-8.1.2 persona 槽位：默认为空 ⇒ 身份行后直接空行（行为与改造前逐字一致）")
        void shouldNotInjectPersonaByDefault() {
            AgentContext context = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(context.getSystemPrompt())
                    .startsWith("你是 HelloAI 平台的子任务执行者")
                    .contains("完成并交付可核验的成果。\n\n");
        }

        @Test
        @DisplayName("REF-8.1.2 persona 槽位：部署级 prefix/suffix 注入（prefix 在身份行后、suffix 在末尾）")
        void shouldInjectDeploymentPersona() {
            properties.setPersonaPrefix("你是资深后端工程师，风格严谨，先看约束再动手。");
            properties.setPersonaSuffix("（本会话结束前必须回填验证证据围栏。）");

            String prompt = invokeAssemble(subTask(), agent(), List.of(), List.of()).getSystemPrompt();

            assertThat(prompt)
                    .contains("你是资深后端工程师，风格严谨，先看约束再动手。")
                    .endsWith("（本会话结束前必须回填验证证据围栏。）");
            // prefix 必须落在身份行之后、工具指引之前（对齐 DSH 槽位序：identity → persona prefix → guidance）
            assertThat(prompt.indexOf("你是资深后端工程师")).isGreaterThan(prompt.indexOf("子任务执行者"));
            assertThat(prompt.indexOf("你是资深后端工程师")).isLessThan(prompt.indexOf("进程内工具集"));
        }

        @Test
        @DisplayName("REF-8.1.2 persona 遮蔽：agent.labels 优先于部署级默认（部署给默认、单 Agent 可覆盖）")
        void shouldLetAgentLabelsShadowDeploymentPersona() {
            properties.setPersonaPrefix("部署级默认人设");
            Agent withOverride = agent();
            withOverride.setLabels(Map.of("personaPrefix", "该 Agent 专属人设（遮蔽部署默认）"));

            String prompt = invokeAssemble(subTask(), withOverride, List.of(), List.of()).getSystemPrompt();

            assertThat(prompt)
                    .contains("该 Agent 专属人设（遮蔽部署默认）")
                    .doesNotContain("部署级默认人设");
        }

        @Test
        @DisplayName("空段零注入：无 spec/技能/画像/依赖/恢复/返工时仅保留四要素与固定块")
        void shouldSkipOptionalSectionsWhenAbsent() {
            SubTaskFixture subTask = subTask();

            AgentContext context = invokeAssemble(subTask, agent(), List.of(), List.of());
            String prompt = context.getUserPrompt();

            assertThat(prompt)
                    .contains("## 当前任务")
                    .contains("任务标题: 测试子任务")
                    .contains("验收事实回源")
                    .contains("## 产出回填要求")
                    .doesNotContain("任务描述: ")
                    .doesNotContain("交付物要求: ")
                    .doesNotContain("验收标准: ")
                    .doesNotContain("执行约束（不许改的事）")
                    .doesNotContain("约束文档引用")
                    .doesNotContain("不确定性申报")
                    .doesNotContain("## 依赖产出参考")
                    .doesNotContain("## 执行恢复上下文")
                    .doesNotContain("## 返工修正指引");
            assertThat(context.getTools()).isEmpty();
        }

        @Test
        @DisplayName("不确定性分级：blank note 跳过，ASSUMPTION/UNCONFIRMED 后缀各自渲染")
        void shouldRenderUncertaintySuffixesAndSkipBlankNote() {
            SubTaskFixture subTask = subTask();
            subTask.setUncertainties(List.of(
                    new UncertaintySnapshot("ASSUMPTION", "可用性假设", true),
                    new UncertaintySnapshot("UNCONFIRMED", "对外接口", false),
                    new UncertaintySnapshot("ASSUMPTION", "   ", true)));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("[ASSUMPTION] 可用性假设（可自行验证，推翻即上报）")
                    .contains("[UNCONFIRMED] 对外接口（须先验证再动手，无法验证则 BLOCKED 上报）")
                    .containsOnlyOnce("- [ASSUMPTION]");
        }

        @Test
        @DisplayName("返工上下文（REF-8.2.1 替换语义）：只铺开最近一轮，历史轮次压成一行摘要")
        void shouldRenderReworkContextFromReviewHistory() {
            SubTaskFixture subTask = subTask();
            subTask.setContext(Map.of("reviewHistory", List.of(
                    Map.of("ts", "2026-09-29T01:00:00Z", "issues", List.of("一轮问题"),
                            "comment", "一轮评语", "score", 2, "executorDoneIssues", List.of("一轮自认修复")),
                    Map.of("issues", "二轮问题", "comment", "二轮评语", "score", 3,
                            "executorDoneIssues", List.of("二轮自认修复")))));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    // 最近一轮：明细铺开
                    .contains("## 返工修正指引（第 2 轮驳回）")
                    .contains("审核问题: 二轮问题")
                    .contains("审核评语: 二轮评语")
                    .contains("审核评分: 3 / 5")
                    .contains("上一轮你已自认修复（不必重复改动）: 二轮自认修复")
                    // 历史轮次：只留一行摘要 + 显式「已被取代」
                    .contains("此前 1 轮意见**已被本轮取代**")
                    .contains("第 1 轮: 一轮问题")
                    // 历史轮次正文不得再进 prompt（增量有界的回归断言）
                    .doesNotContain("### 第 1 轮")
                    .doesNotContain("审核评语: 一轮评语")
                    .doesNotContain("审核评分: 2 / 5")
                    .contains("请只针对**本轮**未自认修复的问题修正后重新提交");
        }

        @Test
        @DisplayName("返工上下文（REF-8.2.1）：多轮返工时历史段增量保持一行（≥4 轮封顶 3 条 + 省略号）")
        void shouldBoundSupersededSummary() {
            SubTaskFixture subTask = subTask();
            subTask.setContext(Map.of("reviewHistory", List.of(
                    Map.of("issues", List.of("问题一")),
                    Map.of("issues", List.of("问题二")),
                    Map.of("issues", List.of("问题三")),
                    Map.of("issues", List.of("问题四")),
                    Map.of("issues", List.of("问题五")))));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("## 返工修正指引（第 5 轮驳回）")
                    .contains("此前 4 轮意见**已被本轮取代**")
                    .contains("第 1 轮: 问题一")
                    .contains("第 3 轮: 问题三")
                    .contains("…")
                    .doesNotContain("问题四")
                    .contains("- 问题五");
        }

        @Test
        @DisplayName("返工上下文兼容：无 reviewHistory 时回退 lastAutoReview 单轮")
        void shouldFallbackToLegacyLastAutoReview() {
            SubTaskFixture subTask = subTask();
            subTask.setContext(Map.of("lastAutoReview", Map.of("comment", "旧格式评语", "issues", List.of("I1"))));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("## 返工修正指引（第 1 轮驳回）")
                    .contains("旧格式评语");
        }

        @Test
        @DisplayName("依赖段：前置内容装载 + 超 64000 字符截断 + 统计进 timeline")
        void shouldBuildDependencySectionWithTruncation() {
            SubTaskFixture subTask = subTask();
            subTask.setDependsOn(List.of(7L));
            SubTaskFixture dep = new SubTaskFixture();
            dep.setId(7L);
            dep.setTitle("上游子任务");
            dep.setStatus(SubTaskStatus.DONE);
            dep.setContext(Map.of("lastExecution", Map.of("output", "x".repeat(70000))));
            when(subTaskQueryPort.listByIds(anyList())).thenReturn(List.of(dep.toSnapshot()));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("## 依赖产出参考（直接前置）")
                    .contains("### 前置 1：上游子任务（状态：DONE）")
                    .contains("[TRUNCATED] shown=64000 total=70000 reason=dep_content_limit")
                    .contains("必须在交付物中显式声明缺失项");
            Map<String, Object> payload = captureTimelinePayload("sub_task_spec_context_loaded");
            assertThat(payload)
                    .containsEntry("depCount", 1)
                    .containsEntry("loadedCount", 1)
                    .containsEntry("truncatedCount", 1)
                    .containsEntry("degraded", false);
        }

        @Test
        @DisplayName("依赖段：多附件正序拼接并带来源标题行（P-1：不再只取倒序第一个附件）")
        void shouldConcatenateAllAttachmentsInCreationOrder() {
            SubTaskFixture subTask = subTask();
            subTask.setDependsOn(List.of(7L));
            SubTaskFixture dep = new SubTaskFixture();
            dep.setId(7L);
            dep.setTitle("上游子任务");
            dep.setStatus(SubTaskStatus.DONE);
            when(subTaskQueryPort.listByIds(anyList())).thenReturn(List.of(dep.toSnapshot()));

            // listActive 按 createTime 倒序返回：附录（晚创建）在前——修复前下游只拿到附录
            AttachmentRef appendix = new AttachmentRef(2L, "appendix.md", null, null, null, null, true);
            AttachmentRef main = new AttachmentRef(1L, "main.md", null, null, null, null, true);
            when(attachmentPort.listActive(7L)).thenReturn(List.of(appendix, main));
            when(attachmentPort.loadContent(2L)).thenReturn("附录正文".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            when(attachmentPort.loadContent(1L)).thenReturn("主文件正文".getBytes(java.nio.charset.StandardCharsets.UTF_8));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("【文件：main.md】\n主文件正文")
                    .contains("【文件：appendix.md】\n附录正文");
            assertThat(prompt.indexOf("main.md")).isLessThan(prompt.indexOf("appendix.md"));
        }

        @Test
        @DisplayName("依赖段：主附件超预算时次附件仍可见（R2 配额渲染，不再被单点截断整体吃掉）")
        void shouldKeepMinorAttachmentVisibleWhenMainOversized() {
            SubTaskFixture subTask = subTask();
            subTask.setDependsOn(List.of(7L));
            SubTaskFixture dep = new SubTaskFixture();
            dep.setId(7L);
            dep.setTitle("上游子任务");
            dep.setStatus(SubTaskStatus.DONE);
            when(subTaskQueryPort.listByIds(anyList())).thenReturn(List.of(dep.toSnapshot()));

            AttachmentRef appendix = new AttachmentRef(2L, "appendix.md", null, null, null, null, true);
            AttachmentRef main = new AttachmentRef(1L, "main.md", null, null, null, null, true);
            when(attachmentPort.listActive(7L)).thenReturn(List.of(appendix, main));
            // 放大到超 64000 预算：主文件 80000 + 附录 19294 ≈ 99K 字符——
            // 修复前单点截断 4000 时附录整体不可见（审计 §15.4）
            when(attachmentPort.loadContent(2L))
                    .thenReturn("A".repeat(19294).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            when(attachmentPort.loadContent(1L))
                    .thenReturn("M".repeat(80000).getBytes(java.nio.charset.StandardCharsets.UTF_8));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            // 次附件最低配额 500 仍可见 + 逐附件 [TRUNCATED] file= 标注可机读
            assertThat(prompt)
                    .contains("【文件：main.md】")
                    .contains("【文件：appendix.md】")
                    .contains("A".repeat(500))
                    // 2026-10-10 起标注行含可寻址 ref（id=<attachmentId>），消费侧据此回取全文
                    .contains("[TRUNCATED] file=appendix.md id=2 shown=500 total=19294 reason=dep_content_limit");
            // R2 统计口径：附件路径逐附件截断并入 truncatedCount（顶层未触发）
            Map<String, Object> payload = captureTimelinePayload("sub_task_spec_context_loaded");
            assertThat(payload)
                    .containsEntry("depCount", 1)
                    .containsEntry("loadedCount", 1)
                    .containsEntry("truncatedCount", 1);
        }

        @Test
        @DisplayName("依赖段：超限截断回退到行边界（回退窗口内最近换行，不拦腰切断）")
        void shouldTruncateAtLineBoundary() {
            SubTaskFixture subTask = subTask();
            subTask.setDependsOn(List.of(7L));
            SubTaskFixture dep = new SubTaskFixture();
            dep.setId(7L);
            dep.setTitle("上游子任务");
            dep.setStatus(SubTaskStatus.DONE);
            // 换行在 63800（回退窗口 floor=63488 与上限 64000 之间）→ 截点回退到 63800
            dep.setContext(Map.of("lastExecution", Map.of("output", "x".repeat(63800) + "\n" + "y".repeat(3000))));
            when(subTaskQueryPort.listByIds(anyList())).thenReturn(List.of(dep.toSnapshot()));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("[TRUNCATED] shown=63800 total=66801 reason=dep_content_limit")
                    .doesNotContain("y".repeat(100));
        }

        @Test
        @DisplayName("依赖段降级：查询异常不阻断装配，degraded=true 零注入")
        void shouldDegradeWhenDependencyQueryFails() {
            SubTaskFixture subTask = subTask();
            subTask.setDependsOn(List.of(7L));
            when(subTaskQueryPort.listByIds(anyList())).thenThrow(new RuntimeException("db down"));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt).doesNotContain("## 依赖产出参考");
            Map<String, Object> payload = captureTimelinePayload("sub_task_spec_context_loaded");
            assertThat(payload)
                    .containsEntry("depCount", 1)
                    .containsEntry("degraded", true);
        }
    }

    // #endregion

    // #region Prompt 装配：git 任务的工作目录注入（GT-8 丙形态）

    @Nested
    @DisplayName("Prompt 装配：git 任务工作目录")
    class GitWorkDirInjection {

        @Test
        @DisplayName("gitDispatch 带 workDir → 正文里给出该目录 + 禁 git 约束")
        void shouldInjectWorkDirWhenGitDispatchPresent() {
            SubTaskFixture subTask = subTask();
            subTask.setContent("新增 EnvUtils");
            subTask.setContext(Map.of("gitDispatch", Map.of(
                    "repoUrl", "https://example.com/repo.git",
                    "baseSha", "ce02f81e",
                    "branchName", "helloai/t1-s2-a1",
                    "startFrom", "fresh",
                    "workDir", "/workspace/exec/s2/repo")));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("工作目录: /workspace/exec/s2/repo")
                    .contains("沙箱内禁止执行任何 git 命令");
        }

        @Test
        @DisplayName("非 git 任务（无 gitDispatch）→ 零注入，不出现工作目录段")
        void shouldNotInjectWhenNotGitTask() {
            SubTaskFixture subTask = subTask();
            subTask.setContent("普通子任务");
            subTask.setContext(Map.of());

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .doesNotContain("工作目录:")
                    .doesNotContain("沙箱内禁止执行任何 git 命令");
        }

        @Test
        @DisplayName("gitDispatch 存在但缺 workDir（旧四字段载荷）→ 零注入")
        void shouldNotInjectWhenWorkDirAbsent() {
            SubTaskFixture subTask = subTask();
            subTask.setContent("旧任务");
            subTask.setContext(Map.of("gitDispatch", Map.of(
                    "repoUrl", "https://example.com/repo.git",
                    "baseSha", "ce02f81e",
                    "branchName", "helloai/t1-s2-a1",
                    "startFrom", "fresh")));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt).doesNotContain("工作目录:");
        }
    }

    // #endregion

    // #region 恢复上下文

    @Nested
    @DisplayName("恢复上下文：中断摘要注入与查询异常降级")
    class RecoveryContext {

        @Test
        @DisplayName("最小注入：step=4/FAILED/无快照/无 error 时仍渲染中断行")
        void shouldInjectMinimalRecoveryWhenSnapshotEmpty() {
            SubTaskFixture subTask = subTask();
            when(agentSessionService.findLatestInterrupted(22L)).thenReturn(new AgentSessionService.InterruptedSession(
                    100L, 11L, 1, 4, "FAILED", null, Map.of()));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("## 执行恢复上下文（接续执行）")
                    .contains("step=4（LLM 调用已完成，结果回写前中断）")
                    .contains("FAILED（上次执行失败）")
                    .doesNotContain("上次执行上下文装配事实")
                    .doesNotContain("中断原因摘要");
        }

        @Test
        @DisplayName("查询异常降级：findLatestInterrupted 抛异常 → 零注入零阻断")
        void shouldDegradeWhenRecoveryQueryThrows() {
            SubTaskFixture subTask = subTask();
            when(agentSessionService.findLatestInterrupted(anyLong())).thenThrow(new RuntimeException("db down"));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt).doesNotContain("## 执行恢复上下文");
            Map<String, Object> payload = captureTimelinePayload("sub_task_spec_context_loaded");
            assertThat(payload).containsEntry("recoveryInjected", false);
        }

        @Test
        @DisplayName("循环进度注入：snapshot.loop 渲染已完成轮数/工具执行/已执行工具")
        void shouldInjectLoopProgressFromSnapshot() {
            SubTaskFixture subTask = subTask();
            when(agentSessionService.findLatestInterrupted(22L)).thenReturn(new AgentSessionService.InterruptedSession(
                    100L, 11L, 2, 4, "FAILED", "llm timeout", Map.of(
                            "loop", Map.of("iteration", 2, "toolCallCount", 3, "messageCount", 6,
                                    "executedTools", List.of("pullTasks", "submitResult")))));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("上次循环进度：已完成 2 轮 LLM 调用、3 次工具执行")
                    .contains("已执行工具：pullTasks、submitResult");
        }

        @Test
        @DisplayName("事件流事实注入：渲染已完成 Step 槽位与工具结果摘要（B3 Resume）")
        void shouldInjectCompletedFactsFromEventTrace() {
            SubTaskFixture subTask = subTask();
            when(agentSessionService.findLatestInterrupted(22L)).thenReturn(new AgentSessionService.InterruptedSession(
                    100L, 11L, 2, 4, "FAILED", "llm timeout", Map.of(
                            "loop", Map.of("iteration", 2, "toolCallCount", 1,
                                    "executedTools", List.of("pullTasks")))));
            when(agentEventQueryService.traceBySubTaskId(22L)).thenReturn(List.of(
                    AgentEventTraceItem.builder().turn(2).step(2).eventType("context_built").build(),
                    AgentEventTraceItem.builder().turn(2).step(3).eventType("tool_call_started").build(),
                    AgentEventTraceItem.builder().turn(2).step(4).eventType("tool_call_completed")
                            .payload(Map.of("tool", "pullTasks", "success", true,
                                    "output", "任务列表已拉取\n第二行忽略")).build()));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("### 已完成的事实（无需重复）")
                    .contains("本 Turn 已记录的 Step 事件：context_built、tool_call_started、tool_call_completed")
                    .contains("已成功工具调用（按执行序，结果摘要）")
                    .contains("pullTasks（成功）：任务列表已拉取")
                    .doesNotContain("第二行忽略");
        }

        @Test
        @DisplayName("事件流为空：不渲染已完成事实块（零注入）")
        void shouldSkipCompletedFactsWhenTraceEmpty() {
            SubTaskFixture subTask = subTask();
            when(agentSessionService.findLatestInterrupted(22L)).thenReturn(new AgentSessionService.InterruptedSession(
                    100L, 11L, 1, 4, "FAILED", "boom", Map.of()));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("## 执行恢复上下文（接续执行）")
                    .doesNotContain("### 已完成的事实");
        }

        @Test
        @DisplayName("事件流查询异常：降级零注入，恢复上下文照常渲染")
        void shouldDegradeWhenTraceQueryThrows() {
            SubTaskFixture subTask = subTask();
            when(agentSessionService.findLatestInterrupted(22L)).thenReturn(new AgentSessionService.InterruptedSession(
                    100L, 11L, 1, 2, "ABORTED", "租约回收", Map.of()));
            when(agentEventQueryService.traceBySubTaskId(anyLong())).thenThrow(new RuntimeException("db down"));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("## 执行恢复上下文（接续执行）")
                    .doesNotContain("### 已完成的事实");
        }
    }

    @Nested
    @DisplayName("Recovery 消费面：会话表无中断记录时以事件流恢复点兜底")
    class RecoveryEventFallback {

        @Test
        @DisplayName("会话表无记录 + 事件流未闭合 → 注入事件来源恢复上下文（recoverySource=event）")
        void shouldFallbackToEventStreamWhenSessionHasNoInterrupt() {
            SubTaskFixture subTask = subTask();
            // 会话表无可用中断记录（场景：进程执行中途被中断，该行停在 ACTIVE 或根本不存在）
            when(agentSessionService.findLatestInterrupted(22L)).thenReturn(null);
            when(agentEventQueryService.projectRecoveryPoint(22L)).thenReturn(RecoveryPoint.builder()
                    .unfinished(true)
                    .unfinishedTurn(2)
                    .danglingTool("internal_read_attachment")
                    .completedTools(List.of("pullTasks", "submitResult"))
                    .lastEventType("tool_call_started")
                    .lastEventSequence(7L)
                    .lastEventAt(OffsetDateTime.now())
                    .terminalEventSeen(false)
                    .build());

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt)
                    .contains("## 执行恢复上下文（接续执行）")
                    .contains("事实来源：执行事件流（append-only），会话表无可用中断记录")
                    .contains("未闭合轮次：第 2 轮")
                    .contains("中断点：工具「internal_read_attachment」已开始、未见完成")
                    .contains("该轮已完成工具：pullTasks、submitResult")
                    .contains("事件流最后事件：tool_call_started")
                    // 不编造会话侧字段（无来源的信息不注入）
                    .doesNotContain("会话 ID：")
                    .doesNotContain("中断状态：");
            Map<String, Object> payload = captureTimelinePayload("sub_task_spec_context_loaded");
            assertThat(payload)
                    .containsEntry("recoveryInjected", true)
                    .containsEntry("recoverySource", "event");
        }

        @Test
        @DisplayName("会话表有中断记录 → 事件流投影不被查询（会话表优先，不产生额外查询）")
        void shouldNotQueryEventStreamWhenSessionInterruptPresent() {
            SubTaskFixture subTask = subTask();
            when(agentSessionService.findLatestInterrupted(22L)).thenReturn(new AgentSessionService.InterruptedSession(
                    100L, 11L, 1, 4, "FAILED", "boom", Map.of()));

            invokeAssemble(subTask, agent(), List.of(), List.of());

            verify(agentEventQueryService, never()).projectRecoveryPoint(anyLong());
            Map<String, Object> payload = captureTimelinePayload("sub_task_spec_context_loaded");
            assertThat(payload).containsEntry("recoverySource", "session");
        }

        @Test
        @DisplayName("会话表无记录 + 事件流已闭合 → 零注入（unfinished=false 不产生恢复上下文）")
        void shouldNotInjectWhenEventStreamClosed() {
            SubTaskFixture subTask = subTask();
            when(agentSessionService.findLatestInterrupted(22L)).thenReturn(null);
            when(agentEventQueryService.projectRecoveryPoint(22L)).thenReturn(RecoveryPoint.none());

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt).doesNotContain("## 执行恢复上下文");
            Map<String, Object> payload = captureTimelinePayload("sub_task_spec_context_loaded");
            assertThat(payload)
                    .containsEntry("recoveryInjected", false)
                    .containsEntry("recoverySource", null);
        }

        @Test
        @DisplayName("事件流投影查询异常 → 零注入零阻断（best-effort 降级）")
        void shouldDegradeWhenEventProjectionThrows() {
            SubTaskFixture subTask = subTask();
            when(agentSessionService.findLatestInterrupted(22L)).thenReturn(null);
            when(agentEventQueryService.projectRecoveryPoint(anyLong()))
                    .thenThrow(new RuntimeException("db down"));

            String prompt = invokeAssemble(subTask, agent(), List.of(), List.of()).getUserPrompt();

            assertThat(prompt).doesNotContain("## 执行恢复上下文");
            Map<String, Object> payload = captureTimelinePayload("sub_task_spec_context_loaded");
            assertThat(payload).containsEntry("recoveryInjected", false);
        }
    }

    // #endregion

    // #region 凭据 fail-close

    @Nested
    @DisplayName("凭据 fail-close（全链唯一）：真实模式 API Key 缺失即失败")
    class CredentialFailClose {

        @Test
        @DisplayName("mock 模式：跳过凭据解析，模型直接构建成功")
        void shouldSkipCredentialResolutionInMockMode() {
            when(agentChatClientService.buildChatModel(any(), anyString(), any())).thenReturn(mockChatModel);

            AgentContext context = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(context.getChatModel()).isSameAs(mockChatModel);
            verify(agentLlmCredentialResolver, never()).resolveApiKey(any());
        }

        @Test
        @DisplayName("真实模式 + requireVault + 无 Key → BizException，且不启动会话/不记录 timeline")
        void shouldFailCloseWhenRealModeApiKeyMissing() {
            properties.setMockMode(false);
            properties.setRequireVault(true);

            assertThatThrownBy(() -> invokeAssemble(subTask(), agent(), List.of(), List.of()))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("未配置可用的平台级或 Agent 级 API Key");

            verify(agentChatClientService, never()).buildChatModel(any(), anyString(), any());
            verify(agentSessionService, never()).start(any(), any(), any(), anyInt(), anyInt(), any());
            verify(taskTimelinePort, never()).recordEvent(any(), any(), anyString(), any(), any(), any());
        }

        @Test
        @DisplayName("真实模式 + requireVault + 有 Key → 按 provider 构建真实模型")
        void shouldBuildRealModelWhenApiKeyPresent() {
            properties.setMockMode(false);
            properties.setRequireVault(true);
            Agent agent = agent();
            agent.setModelType("deepseek:deepseek-chat");
            when(agentLlmCredentialResolver.resolveApiKey(agent)).thenReturn("sk-test");
            when(agentChatClientService.buildChatModel(agent, "deepseek", "sk-test")).thenReturn(mockChatModel);

            AgentContext context = invokeAssemble(subTask(), agent, List.of(), List.of());

            assertThat(context.getChatModel()).isSameAs(mockChatModel);
            verify(agentChatClientService).buildChatModel(agent, "deepseek", "sk-test");
        }

        @Test
        @DisplayName("真实模式 + 不要求 Vault + 无 Key → 兼容全局 Provider 配置，放行")
        void shouldAllowRealModeWhenVaultNotRequired() {
            properties.setMockMode(false);
            when(agentChatClientService.buildChatModel(any(), anyString(), isNull())).thenReturn(mockChatModel);

            AgentContext context = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(context.getChatModel()).isSameAs(mockChatModel);
        }
    }

    // #endregion

    // #region best-effort 降级

    @Nested
    @DisplayName("best-effort 降级：副链路异常不阻断执行主链路")
    class BestEffortDegradation {

        @Test
        @DisplayName("历史画像异常 → 空串零注入，装配继续")
        void shouldDegradeWhenHistoryProfileThrows() {
            when(agentQualityProfileService.renderHistorySection(anyLong())).thenThrow(new RuntimeException("db"));

            AgentContext context = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(context.getUserPrompt()).doesNotContain("【历史");
            Map<String, Object> payload = captureTimelinePayload("sub_task_spec_context_loaded");
            assertThat(payload).containsEntry("historySummary", false);
        }

        @Test
        @DisplayName("对话流落库异常 → 不阻断，上下文照常返回")
        void shouldNotBlockWhenConversationPersistFails() {
            when(conversationService.addMessage(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString()))
                    .thenThrow(new RuntimeException("db"));

            AgentContext context = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(context).isNotNull();
            assertThat(context.getUserPrompt()).isNotBlank();
        }
    }

    // #endregion

    // #region 会话 / 事件 / 工具并集

    @Nested
    @DisplayName("会话推进 / timeline / 工具并集")
    class SessionAndEvents {

        @Test
        @DisplayName("装配完成：session.start(step=2) 携装配快照，timeline 两事件按序落库")
        void shouldStartSessionWithSnapshotAndRecordTimeline() {
            SubTaskFixture subTask = subTask();
            subTask.setReworkCount(2);

            invokeAssemble(subTask, agent(), List.of("pullTasks"), List.of("eng-code-review"));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Object>> snapshotCaptor = ArgumentCaptor.forClass(Map.class);
            verify(agentSessionService).start(eq(33L), eq(22L), eq(11L), eq(3), eq(2), snapshotCaptor.capture());
            assertThat(snapshotCaptor.getValue())
                    .containsEntry("agentId", 11L)
                    .containsEntry("tools", List.of("pullTasks"))
                    .containsEntry("environment", "local-process")
                    .containsEntry("depCount", 0);

            verify(taskTimelinePort).recordEvent(any(), any(), eq("sub_task_spec_context_loaded"),
                    eq(AgentRole.EXECUTOR), eq(11L), any());
            verify(taskTimelinePort).recordEvent(any(), any(), eq("sub_task_llm_call_start"),
                    eq(AgentRole.EXECUTOR), eq(11L), any());
            verify(conversationService).addMessage(eq(22L), eq(11L), eq("user"), eq("agent"), anyString(),
                    eq("sub_task_execute_user_prompt"));
        }

        @Test
        @DisplayName("afterTurn：advance(step=4) + llm_call_end 携带 success/finishReason/tokens")
        void shouldAdvanceSessionAndRecordLlmEnd() {
            assembler.afterTurn(subTask().toSnapshot(), agent(), 1, AgentExecutionResult.builder()
                    .status(ExecutionStatus.SUCCESS).finishReason("STOP").tokenUsage(123).build());

            verify(agentSessionService).advance(22L, 11L, 1, 4);
            Map<String, Object> payload = captureTimelinePayload("sub_task_llm_call_end");
            assertThat(payload)
                    .containsEntry("success", true)
                    .containsEntry("finishReason", "STOP")
                    .containsEntry("tokens", 123);
        }

        @Test
        @DisplayName("afterTurn 降级：advance 异常被吞掉，timeline 仍记录")
        void shouldSwallowAdvanceFailureButStillRecordTimeline() {
            doThrow(new RuntimeException("db")).when(agentSessionService).advance(anyLong(), anyLong(), anyInt(), anyInt());

            assembler.afterTurn(subTask().toSnapshot(), agent(), 1, AgentExecutionResult.builder()
                    .status(ExecutionStatus.FAILED).build());

            verify(taskTimelinePort).recordEvent(any(), any(), eq("sub_task_llm_call_end"),
                    any(), any(), any());
        }

        @Test
        @DisplayName("工具并集：命令 tools ∪ 技能 requiredTools（去重保序），空技能零变化")
        void shouldMergeCommandToolsWithSkillRequiredTools() {
            when(agentSkillSpecService.resolve(anyList())).thenReturn(new AgentSkillSpecService.ResolvedSpec(
                    List.of("eng-code-review"), List.of("eng-code-review"), "【技能规范段】",
                    Map.of(), List.of("web_search", "pullTasks")));

            AgentContext context = invokeAssemble(subTask(), agent(),
                    List.of("pullTasks", "submitResult"), List.of("eng-code-review"));

            // REF-1.3：装配侧只产出「请求集」（AgentContext.tools），生效形态
            // （条件可用摘除 + 动态描述）的唯一接线点是 RuntimeTurnExecutor——
            // 故此处不再断言 ToolRegistry.resolve（原断言已由 RuntimeTurnExecutorTest 覆盖）。
            assertThat(context.getTools()).containsExactly("pullTasks", "submitResult", "web_search");
        }

        @Test
        @DisplayName("checkpoint 回调装配：ctx 携带 listener，触发即转 saveLoopCheckpoint(subTaskId, turn)")
        void shouldWireLoopCheckpointListenerToSessionService() {
            AgentContext context = invokeAssemble(subTask(), agent(), List.of(), List.of());

            LoopCheckpointListener listener = context.getLoopCheckpointListener();
            assertThat(listener).isNotNull();

            LoopCheckpoint checkpoint = new LoopCheckpoint(2, 3, 6, List.of("pullTasks", "submitResult"));
            listener.onCheckpoint(checkpoint);

            verify(agentSessionService).saveLoopCheckpoint(22L, 1, checkpoint);
        }
    }

    // #endregion

    // #region 测试夹具

    private AgentContext invokeAssemble(SubTaskFixture subTask, Agent agent,
                                        List<String> tools, List<String> declaredSkills) {
        return assembler.assemble(command(declaredSkills, tools), subTask.toSnapshot(), agent, tools,
                new LocalProcessEnvironment());
    }

    /**
     * 桩：会话图片端口按「作用域取到了」返回（`G-042`）。
     *
     * <p>等价于「本子任务声明了附件且命中」——这是绝大多数用例想表达的语义。需要表达
     * <b>回落</b>（未声明 / 声明失效）的用例必须显式用 {@link #stubFallbackImages}，
     * 因为回落会往 prompt 追加一句说明，用它当默认桩会让不相关的用例也带上那句话。</p>
     */
    private void stubScopedImages(MediaRef... refs) {
        when(conversationMediaRefPort.listScopedImages(any(), any(), any()))
                .thenReturn(ScopedMediaRefs.ofScoped(List.of(refs)));
    }

    /** 桩：会话图片端口按「回落会话全量」返回（`G-042`），带一句回落原因。 */
    private void stubFallbackImages(String note, MediaRef... refs) {
        when(conversationMediaRefPort.listScopedImages(any(), any(), any()))
                .thenReturn(ScopedMediaRefs.ofFallback(List.of(refs), note));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> captureTimelinePayload(String eventType) {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(taskTimelinePort).recordEvent(any(), any(), eq(eventType), any(), any(), captor.capture());
        return captor.getValue();
    }

    private static ExecutionCommand command(List<String> declaredSkills, List<String> tools) {
        return ExecutionCommand.builder()
                .recordId(44L)
                .eventId("evt-1")
                .subTaskId(22L)
                .agentId(11L)
                .trigger("assigned")
                .accessType(AgentAccessType.API_KEY_LLM)
                .requiredSkills(declaredSkills)
                .tools(tools)
                .build();
    }

    private static SubTaskFixture subTask() {
        SubTaskFixture fixture = new SubTaskFixture();
        fixture.setId(22L);
        fixture.setTaskId(33L);
        fixture.setAssignedAgentId(11L);
        fixture.setStatus(SubTaskStatus.ASSIGNED);
        fixture.setTitle("测试子任务");
        fixture.setReworkCount(0);
        fixture.setAttemptTotal(0);
        return fixture;
    }

    private static Agent agent() {
        Agent agent = new Agent();
        agent.setId(11L);
        agent.setName("test-agent");
        agent.setAccessType(AgentAccessType.API_KEY_LLM);
        agent.setModelType("mock:helloai-mock-executor");
        return agent;
    }

    // #region `VU-8` 会话图片（执行面的用户输入源）

    @Nested
    @DisplayName("VU-8 会话图片：用户上传的图必须进 AgentContext.media")
    class ConversationMedia {

        @Test
        @DisplayName("端口返回会话图 ⇒ 装载进 media 且带正确 MIME（端到端到请求体的前一跳）")
        void shouldIncludeConversationImages() {
            stubScopedImages(com.helloai.core.agent.port.MediaRef.ofChatAttachment(
                    88L, "shot.png", "image/png", 10L));
            when(chatAttachmentMediaPort.loadChatAttachmentContent(88L)).thenReturn(new byte[]{1, 2, 3});

            AgentContext ctx = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(ctx.getMedia()).hasSize(1);
            assertThat(ctx.getMedia().get(0).getMimeType().toString()).isEqualTo("image/png");
            assertThat(ctx.getMedia().get(0).getName()).isEqualTo("shot.png");
        }

        @Test
        @DisplayName("端口返回空表 ⇒ media 为空（纯文本链路行为与改造前逐字一致）")
        void shouldBeEmptyWhenNoConversationImages() {
            stubScopedImages();

            assertThat(invokeAssemble(subTask(), agent(), List.of(), List.of()).getMedia()).isEmpty();
        }

        @Test
        @DisplayName("端口实现违约抛异常 ⇒ 降级为无图，不阻断装配（fail-open）")
        void shouldDegradeWhenPortThrows() {
            when(conversationMediaRefPort.listScopedImages(any(), any(), any()))
                    .thenThrow(new IllegalStateException("planner 侧查询失败"));

            AgentContext ctx = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(ctx.getMedia()).isEmpty();
            assertThat(ctx.getUserPrompt()).isNotBlank();
        }

        // ── `G-042`：作用域回落必须在 prompt 里显式说明 ──────────────────

        /**
         * ★本组两条是 `G-042` 的核心判据：<b>回落不能是静默的</b>。
         *
         * <p>只改「取哪几张图」而不告知模型「这些其实是全量」，等于让模型把「看到 8 张」
         * 当成「这 8 张都与我相关」——那正是本项要修的缺陷换个形式重现。判断「是否回落」
         * 与「生成说明」出自同一个返回值（{@link ScopedMediaRefs}），所以不可能分叉。</p>
         */
        @Test
        @DisplayName("G-042：端口报告「回落会话全量」⇒ 必须把回落原因追加进 userPrompt")
        void shouldAppendFallbackNoteWhenScopedFallsBack() {
            stubFallbackImages("（拆解时未声明本子任务需要哪些附件，已带上会话里全部 2 张图，请自行判断哪几张相关。）",
                    MediaRef.ofChatAttachment(88L, "a.png", "image/png", 10L),
                    MediaRef.ofChatAttachment(89L, "b.png", "image/png", 10L));
            when(imageInputCapabilityPolicy.supportsImageInput(any())).thenReturn(true);
            when(chatAttachmentMediaPort.loadChatAttachmentContent(any()))
                    .thenReturn(new byte[]{1, 2, 3});

            AgentContext ctx = invokeAssemble(subTask(), agent(), List.of(), List.of());

            // 图照送（回落不等于不给图）
            assertThat(ctx.getMedia()).hasSize(2);
            // 但必须告知：模型要知道「这是全量，不是本子任务专属」
            assertThat(ctx.getUserPrompt()).contains("未声明本子任务需要哪些附件");
            assertThat(ctx.getUserPrompt()).contains("请自行判断哪几张相关");
        }

        @Test
        @DisplayName("G-042：严格按作用域取到 ⇒ prompt 不得出现任何回落文案（零噪声）")
        void shouldNotAppendAnyNoteWhenStrictlyScoped() {
            stubScopedImages(MediaRef.ofChatAttachment(88L, "a.png", "image/png", 10L));
            when(imageInputCapabilityPolicy.supportsImageInput(any())).thenReturn(true);
            when(chatAttachmentMediaPort.loadChatAttachmentContent(any()))
                    .thenReturn(new byte[]{1, 2, 3});

            AgentContext ctx = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(ctx.getMedia()).hasSize(1);
            assertThat(ctx.getUserPrompt()).doesNotContain("请自行判断哪几张相关");
            // ★不能断言 "doesNotContain(\"未声明\")"：执行器 prompt 模板自身就含这句
            // （「历史兼容行为不得在未声明的情况下「优化」移除」），断言一个模板里本来就有的
            // 子串会永久假绿——它永远成立，缺陷真出现时也不会转红。
            assertThat(ctx.getUserPrompt()).doesNotContain("未声明本子任务需要哪些附件");
        }

        @Test
        @DisplayName("G-042：能力闸关图与回落说明并存时两段都要在（不许互相覆盖）")
        void shouldKeepBothNotesWhenBlindAndFallenBack() {
            when(imageInputCapabilityPolicy.supportsImageInput(any())).thenReturn(false);
            stubFallbackImages("（拆解时未声明本子任务需要哪些附件，已带上会话里全部 1 张图，请自行判断哪几张相关。）",
                    MediaRef.ofChatAttachment(88L, "a.png", "image/png", 10L));

            AgentContext ctx = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(ctx.getMedia()).isEmpty();
            // 两段说明出自两个独立判定，都必须保留：一段说「本来该看几张」，
            // 一段说「你看不到图」。互相覆盖会让模型漏掉其中一个事实。
            assertThat(ctx.getUserPrompt()).contains("请自行判断哪几张相关");
            assertThat(ctx.getUserPrompt()).contains("无法查看图像内容");
        }
    }

    @Nested
    @DisplayName("VU-10 执行面能力闸：模型不支持图片时不送图且显式告知")
    class ImageCapabilityGate {

        /**
         * 能力闸的核心用例：`VU-1` 只让执行器「能」收图，但从未问过「这个模型收不收」。
         * DB 里 `deepseek-v4-pro` 只声明 `["text"]`，local 默认 `deepseek-flash` 才有
         * `image` ⇒ 换模型就会把图发给不支持的 provider，换来一个与真实原因无关的 400。
         */
        @Test
        @DisplayName("模型不支持 + 有会话图 ⇒ 一张都不送，且 prompt 追加「看不到图」说明")
        void shouldDropMediaAndWarnWhenModelCannotSeeImages() {
            when(imageInputCapabilityPolicy.supportsImageInput(any())).thenReturn(false);
            stubScopedImages(com.helloai.core.agent.port.MediaRef.ofChatAttachment(
                    88L, "shot.png", "image/png", 10L));

            AgentContext ctx = invokeAssemble(subTask(), agent(), List.of(), List.of());

            // 图不送（送了必 400）
            assertThat(ctx.getMedia()).isEmpty();
            // 但必须显式告知，禁止模型凭文件名编造图片内容（不变量 I-4）
            assertThat(ctx.getUserPrompt()).contains("无法查看图像内容");
            assertThat(ctx.getUserPrompt()).contains("推测图片内容");
            // 能力闸在装载之前 ⇒ 字节一次都不读（省掉无收益的 MinIO / 库往返）
            verify(chatAttachmentMediaPort, never()).loadChatAttachmentContent(88L);
        }

        @Test
        @DisplayName("模型不支持 + 无任何图 ⇒ prompt 逐字不变（不给纯文本链路加噪声）")
        void shouldNotTouchPromptWhenNoMediaAtAll() {
            when(imageInputCapabilityPolicy.supportsImageInput(any())).thenReturn(false);
            stubScopedImages();

            AgentContext ctx = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(ctx.getMedia()).isEmpty();
            // 「本来就没图」与「有图但看不到」是两回事，后者才需要告知
            assertThat(ctx.getUserPrompt()).doesNotContain("无法查看图像内容");
        }

        @Test
        @DisplayName("模型支持 ⇒ 正常装载，且 prompt 不被追加任何说明")
        void shouldLoadNormallyWhenModelSupportsImages() {
            when(imageInputCapabilityPolicy.supportsImageInput(any())).thenReturn(true);
            stubScopedImages(com.helloai.core.agent.port.MediaRef.ofChatAttachment(
                    88L, "shot.png", "image/png", 10L));
            when(chatAttachmentMediaPort.loadChatAttachmentContent(88L)).thenReturn(new byte[]{1, 2, 3});

            AgentContext ctx = invokeAssemble(subTask(), agent(), List.of(), List.of());

            assertThat(ctx.getMedia()).hasSize(1);
            assertThat(ctx.getUserPrompt()).doesNotContain("无法查看图像内容");
        }

        @Test
        @DisplayName("能力判定与 prompt 追加出自同一次判定（不得「送了图又说看不到」）")
        void shouldNeverSendMediaAndNoteTogether() {
            when(imageInputCapabilityPolicy.supportsImageInput(any())).thenReturn(false);
            stubScopedImages(com.helloai.core.agent.port.MediaRef.ofChatAttachment(
                    88L, "shot.png", "image/png", 10L));

            AgentContext ctx = invokeAssemble(subTask(), agent(), List.of(), List.of());

            boolean sentMedia = !ctx.getMedia().isEmpty();
            boolean claimedBlind = ctx.getUserPrompt().contains("无法查看图像内容");
            // 两种状态互斥：这正是把 media 与 note 收进同一个 record 的目的
            assertThat(sentMedia && claimedBlind).isFalse();
        }
    }

    // #endregion

    /**
     * 测试内部可变夹具：保留原 task 实体 {@code SubTask} 的同名 setter，使测试方法体零改动；
     * {@link #toSnapshot()} 以 {@link SubTaskSnapshot#builder()} 产出 agent 域不可变快照
     * （W11 端口化后装配器只接收快照，测试侧以夹具承接原实体的可变写法）。
     */
    private static final class SubTaskFixture {

        private Long id;
        private SubTaskStatus status;
        private Long taskId;
        private Long assignedAgentId;
        private Map<String, Object> context;
        private String title;
        private String content;
        private String deliverable;
        private String acceptance;
        private String constraints;
        private List<Long> dependsOn;
        private List<UncertaintySnapshot> uncertainties;
        private List<ConstraintRefSnapshot> constraintRefs;
        private Integer reworkCount;
        private Integer attemptTotal;

        void setId(Long id) {
            this.id = id;
        }

        void setStatus(SubTaskStatus status) {
            this.status = status;
        }

        void setTaskId(Long taskId) {
            this.taskId = taskId;
        }

        void setAssignedAgentId(Long assignedAgentId) {
            this.assignedAgentId = assignedAgentId;
        }

        void setContext(Map<String, Object> context) {
            this.context = context;
        }

        void setTitle(String title) {
            this.title = title;
        }

        void setContent(String content) {
            this.content = content;
        }

        void setDeliverable(String deliverable) {
            this.deliverable = deliverable;
        }

        void setAcceptance(String acceptance) {
            this.acceptance = acceptance;
        }

        void setConstraints(String constraints) {
            this.constraints = constraints;
        }

        void setDependsOn(List<Long> dependsOn) {
            this.dependsOn = dependsOn;
        }

        void setUncertainties(List<UncertaintySnapshot> uncertainties) {
            this.uncertainties = uncertainties;
        }

        void setConstraintRefs(List<ConstraintRefSnapshot> constraintRefs) {
            this.constraintRefs = constraintRefs;
        }

        void setReworkCount(Integer reworkCount) {
            this.reworkCount = reworkCount;
        }

        void setAttemptTotal(Integer attemptTotal) {
            this.attemptTotal = attemptTotal;
        }

        SubTaskSnapshot toSnapshot() {
            return SubTaskSnapshot.builder()
                    .id(id)
                    .status(status)
                    .taskId(taskId)
                    .assignedAgentId(assignedAgentId)
                    .context(context)
                    .title(title)
                    .content(content)
                    .deliverable(deliverable)
                    .acceptance(acceptance)
                    .constraints(constraints)
                    .reworkCount(reworkCount)
                    .attemptTotal(attemptTotal)
                    .dependsOn(dependsOn)
                    .uncertainties(uncertainties)
                    .constraintRefs(constraintRefs)
                    .build();
        }
    }

    // #endregion
}
