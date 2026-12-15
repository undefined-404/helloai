package com.helloai.core.review.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.config.ReviewProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.AgentStatus;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskContextKeys;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.domain.AgentTask;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.service.ConversationService;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.agent.support.ImageInputCapabilityPolicy;
import com.helloai.core.review.service.SubTaskReviewService;
import com.helloai.core.task.entity.TaskTimeline;
import com.helloai.core.task.port.ConstraintRefView;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ReviewExecutionEngine} 埋点单测：`RV-1` 判定静态校验（Warn 档）、
 * `RV-3` 静态覆盖批评接线与 `RV-4` 调用失败可观测。
 *
 * <p>守三类契约：</p>
 * <ol>
 *   <li><b>失败不再静默</b>：异常 / 结果失败 / 不可解析三条「返回 null」路径，时间线上必须能区分
 *       （{@code reason=exception|result_failed|null_result}，{@code channel} 标明单审/双审/抽检）；</li>
 *   <li><b>Warn 档不改判定</b>：校验器命中只记 {@code payload.enforced=false} 的告警事件，
 *       返回的 verdict 与未开启校验时<b>完全一致</b>（实施计划 §0④：Warn 档不得宣称契约已强制）；</li>
 *   <li><b>Block 只发信号不改写判定</b>：{@code RV-2}/{@code RV-3} 的 BLOCK 命中 ⇒
 *       {@code inconclusive=true} 且 {@code enforced=true}，但 {@code verdict.pass} 保持模型原值，
 *       落 {@code INCONCLUSIVE} 与否由调用方决定（引擎「不改状态不落库」边界不破）。</li>
 * </ol>
 */
@DisplayName("ReviewExecutionEngine 埋点（RV-1 / RV-3 / RV-4）")
class ReviewExecutionEngineTest {

    private static final Long TASK_ID = 100L;
    private static final Long SUB_TASK_ID = 200L;
    private static final Long REVIEWER_ID = 7L;

    private static final String ACCEPTANCE = "① 接口清单覆盖全部端点；② 每个端点标注请求参数";

    private PlatformAgentExecutionService platformAgentExecutionService;
    private ConversationService conversationService;
    private TaskTimelineService taskTimelineService;
    private ReviewEvidenceAssembler reviewEvidenceAssembler;
    private SubTaskService subTaskService;
    private TaskService taskService;
    private ReviewEvidenceMaterializer evidenceMaterializer;
    /**
     * 图片输入能力判据（`VU-2`）。
     *
     * <p>提为字段而不是每次 {@code newEngine} 里现造 mock：`G-055` ① 起「能否看图」是
     * <b>能力位 AND 模型元数据</b>两侧判据，用例必须能分别 stub 两者才不会把两处判定混成一个。</p>
     */
    private ImageInputCapabilityPolicy imageInputCapabilityPolicy;

    @BeforeEach
    void setUp() {
        platformAgentExecutionService = mock(PlatformAgentExecutionService.class);
        conversationService = mock(ConversationService.class);
        taskTimelineService = mock(TaskTimelineService.class);
        reviewEvidenceAssembler = mock(ReviewEvidenceAssembler.class);
        subTaskService = mock(SubTaskService.class);
        taskService = mock(TaskService.class);
        evidenceMaterializer = mock(ReviewEvidenceMaterializer.class);
        imageInputCapabilityPolicy = mock(ImageInputCapabilityPolicy.class);
        // 物化：默认「关闭」空结果，避免既有用例的 prompt 断言被物化段干扰
        //（新用例显式 stub 成已就位/失败/异常三种形态）
        lenient().when(evidenceMaterializer.materialize(anyLong(), anyLong()))
                .thenReturn(ReviewEvidenceMaterializer.MaterializationResult.disabled("单测默认关闭"));
        // renderPrompt 会用返回值做 String.replace，null 会 NPE ⇒ 全部给占位串
        lenient().when(reviewEvidenceAssembler.extractExecutionOutput(any())).thenReturn("（产出）");
        lenient().when(reviewEvidenceAssembler.buildAttachmentList(any())).thenReturn("（清单）");
        // VU-2：实现改调两参入口（带上「能否看图」），桩点须同步——只桩单参时 mock 返回 null
        lenient().when(reviewEvidenceAssembler.buildEvidenceContent(any(), anyBoolean())).thenReturn(
                new ReviewEvidenceAssembler.EvidenceContent("（正文）", "（台账）", "（机械预检）"));
        lenient().when(reviewEvidenceAssembler.extractRawOutput(any())).thenReturn("（原始输出）");
        lenient().when(reviewEvidenceAssembler.verificationSignal(anyString())).thenReturn("（证据信号）");
        lenient().when(subTaskService.mergeSkills(anyLong())).thenReturn(List.of());
        lenient().when(taskTimelineService.listBySubTaskId(any())).thenReturn(List.of());
    }

    private ReviewExecutionEngine newEngine(ReviewProperties properties) {
        return new ReviewExecutionEngine(platformAgentExecutionService, conversationService,
                taskTimelineService, new VerdictParser(new ObjectMapper()),
                reviewEvidenceAssembler, subTaskService, taskService, properties, evidenceMaterializer,
                // VU-2：默认 mock 返回 false ⇒ 媒体走「看不到图」降级分支，与既有用例的
                // 「无媒体附件」前提一致（用例要测看图须显式 stub）
                imageInputCapabilityPolicy);
    }

    private SubTaskView subTask() {
        return new SubTaskView(SUB_TASK_ID, TASK_ID, SubTaskStatus.REVIEW, null, 0, "写接口文档", "整理 REST 接口清单", "接口文档", ACCEPTANCE, null, Map.of(), List.of());
    }

    private AgentProfileSnapshot reviewer() {
        return AgentProfileSnapshot.builder()
                .id(REVIEWER_ID)
                .name("reviewer")
                .role(AgentRole.REVIEWER)
                .accessType(AgentAccessType.API_KEY_LLM)
                .status(AgentStatus.ACTIVE)
                .score(90)
                .modelType("deepseek")
                .localExecutionCapable(true)
                .build();
    }

    /** 同上，但显式声明「运营勾了支持看图」（`G-055` ① 的能力位）。 */
    private AgentProfileSnapshot reviewerWithImageCapability() {
        return AgentProfileSnapshot.builder()
                .id(REVIEWER_ID)
                .name("reviewer")
                .role(AgentRole.REVIEWER)
                .accessType(AgentAccessType.API_KEY_LLM)
                .status(AgentStatus.ACTIVE)
                .score(90)
                .modelType("deepseek")
                .localExecutionCapable(true)
                .imageUnderstandable(true)
                .build();
    }

    // ── G-055 ①：能力位必须真的进判定链（此前只写不读） ─────────────────────

    @Test
    @DisplayName("G-055① 能力位 true + 模型支持 ⇒ mediaVisible=true（图送进证据装配）")
    void shouldEnableMediaWhenCapabilityAndModelAgree() {
        when(imageInputCapabilityPolicy.supportsImageInputByModelType("deepseek")).thenReturn(true);

        newEngine(new ReviewProperties()).execute(subTask(), reviewerWithImageCapability());

        verify(reviewEvidenceAssembler).buildEvidenceContent(any(), eq(true));
    }

    @Test
    @DisplayName("G-055① 能力位 false（运营未勾/已撤销）+ 模型支持 ⇒ mediaVisible=false（声明必须生效）")
    void shouldDisableMediaWhenCapabilityMissing() {
        when(imageInputCapabilityPolicy.supportsImageInputByModelType("deepseek")).thenReturn(true);

        newEngine(new ReviewProperties()).execute(subTask(), reviewer());

        // 这正是缺陷本体：改前这里会是 true —— 运营取消勾选对链路毫无影响
        verify(reviewEvidenceAssembler).buildEvidenceContent(any(), eq(false));
    }

    @Test
    @DisplayName("G-055① 能力位 true + 模型不支持 ⇒ mediaVisible=false（provider 拒收图是硬约束）")
    void shouldDisableMediaWhenModelDoesNotSupport() {
        when(imageInputCapabilityPolicy.supportsImageInputByModelType("deepseek")).thenReturn(false);

        newEngine(new ReviewProperties()).execute(subTask(), reviewerWithImageCapability());

        verify(reviewEvidenceAssembler).buildEvidenceContent(any(), eq(false));
    }

    @Test
    @DisplayName("VU-6b 有图看不到 + 判通过 ⇒ inconclusive（且不改写模型判定）")
    void shouldMarkInconclusiveWhenUnviewableImagesPassed() {
        mockUnviewableImages(2);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"看起来没问题\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(quietProperties())
                .execute(subTask(), reviewer());

        assertThat(outcome.inconclusive()).isTrue();
        assertThat(outcome.blockFindings())
                .extracting(ReviewVerdictValidator.Finding::code)
                .contains(ReviewEvidenceUnavailability.VISUAL_UNAVAILABLE);
        // 引擎边界不破：只发信号，不把模型判定改成失败（落 INCONCLUSIVE 是服务侧的事）
        assertThat(outcome.verdict().getPass()).isTrue();
    }

    @Test
    @DisplayName("VU-6b 反证：无不可见图 + 判通过 ⇒ 不拦（不能凭空造一条阻断）")
    void shouldNotMarkInconclusiveWhenAllImagesVisible() {
        mockUnviewableImages(0);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"看到图了\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(quietProperties())
                .execute(subTask(), reviewer());

        assertThat(outcome.inconclusive()).isFalse();
    }

    @Test
    @DisplayName("VU-6b 安全边界：判定校验开关关闭也照样拦（fail-close 不可被质量开关关掉）")
    void shouldStillBlockVisualEvidenceWhenValidatorDisabled() {
        ReviewProperties properties = quietProperties();
        properties.setVerdictValidatorEnabled(false);
        mockUnviewableImages(1);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"似乎可以\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(properties)
                .execute(subTask(), reviewer());

        // 这条用例是「开关之外」这段设计的反证：把视觉判定挪进 isVerdictValidatorEnabled 分支，
        // 本用例立刻转红——而那正是最容易被顺手做掉的「统一收口」改动
        assertThat(outcome.inconclusive()).isTrue();
        assertThat(outcome.blockFindings())
                .extracting(ReviewVerdictValidator.Finding::code)
                .contains(ReviewEvidenceUnavailability.VISUAL_UNAVAILABLE);
    }

    /**
     * 关掉覆盖批评的开关：本类要测的是<b>视觉证据</b>这一条判定，而
     * {@code coverageCritic} 对「宣称通过但无覆盖声明」也会给 BLOCK——它一开，
     * 反证用例就分不清「被视觉判定拦下」还是「被覆盖批评拦下」，断言也就失去了针对性。
     */
    private static ReviewProperties quietProperties() {
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        return properties;
    }

    /** 让证据装配返回「有 N 张图但本次没送」的产物（`VU-6b`）。 */
    private void mockUnviewableImages(int count) {
        when(reviewEvidenceAssembler.buildEvidenceContent(any(), anyBoolean())).thenReturn(
                new ReviewEvidenceAssembler.EvidenceContent("（正文）", "（台账）", "",
                        count > 0 ? "本提交含 " + count + " 个媒体附件，无法随消息提供" : "", List.of(), count));
    }

    @Test
    @DisplayName("LLM 调用抛异常 → 返回 null，并记 execution_failed（reason=exception，channel=SINGLE）")
    void shouldRecordExecutionFailureOnException() {
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenThrow(new IllegalStateException("boom"));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(new ReviewProperties())
                .execute(subTask(), reviewer());

        assertThat(outcome.verdict()).isNull();
        assertThat(outcome.inconclusive()).isFalse();
        Map<String, Object> payload = captureSingleEvent(
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_EXECUTION_FAILED.code());
        assertThat(payload.get("channel")).isEqualTo("SINGLE");
        assertThat(payload.get("reason")).isEqualTo("exception");
        assertThat((String) payload.get("error")).contains("IllegalStateException").contains("boom");
    }

    @Test
    @DisplayName("LLM 返回失败结果 → 返回 null，并记 execution_failed（reason=result_failed，带原始错误）")
    void shouldRecordExecutionFailureOnResultFailed() {
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.failure("provider timeout", "STOP", "executor"));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(new ReviewProperties())
                .execute(subTask(), reviewer());

        assertThat(outcome.verdict()).isNull();
        Map<String, Object> payload = captureSingleEvent(
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_EXECUTION_FAILED.code());
        assertThat(payload.get("reason")).isEqualTo("result_failed");
        assertThat(payload.get("error")).isEqualTo("provider timeout");
    }

    @Test
    @DisplayName("命中静态校验（缺 analysis）→ 记 verdict_warn（enforced=false），判定结果保持原样")
    void shouldRecordWarnFindingsWithoutChangingVerdict() {
        // 本例只验 RV-1 Warn 档：关掉 RV-3 覆盖批评，避免「无 coverage」的 BLOCK 混进同一条断言
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 5, \"issues\": \"无\", \"comment\": \"很好\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(properties)
                .execute(subTask(), reviewer());
        SubTaskReviewService.ReviewVerdict verdict = outcome.verdict();

        // Warn 档不拦截：原判定原样返回
        assertThat(outcome.inconclusive()).isFalse();
        assertThat(verdict).isNotNull();
        assertThat(verdict.getPass()).isTrue();
        assertThat(verdict.getScore()).isEqualTo(5);

        Map<String, Object> payload = captureSingleEvent(
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_VERDICT_WARN.code());
        assertThat(payload.get("enforced")).isEqualTo(false);
        assertThat(payload.get("channel")).isEqualTo("SINGLE");
        assertThat(payload.get("pass")).isEqualTo(true);
        assertThat(payload.get("score")).isEqualTo(5);
        assertThat(payload.get("looseParse")).isEqualTo(false);
        assertThat(payload.get("blockCount")).isEqualTo(0L);
        assertThat(payload.get("warnCount")).isEqualTo(1L);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> findings = (List<Map<String, Object>>) payload.get("findings");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).get("severity")).isEqualTo("WARN");
        assertThat(findings.get(0).get("code")).isEqualTo(ReviewVerdictValidator.ANALYSIS_MISSING);
    }

    @Test
    @DisplayName("校验器开关关闭 → 无 verdict_warn 事件（回滚口径：关配置即回原行为）")
    void shouldNotRecordWarnWhenValidatorDisabled() {
        ReviewProperties properties = new ReviewProperties();
        properties.setVerdictValidatorEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 5, \"issues\": \"无\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(properties)
                .execute(subTask(), reviewer());

        assertThat(outcome.verdict()).isNotNull();
        assertThat(outcome.inconclusive()).isFalse();
        verify(taskTimelineService, never()).recordEvent(any(), any(),
                eq(TimelineEventCode.SUB_TASK_AUTO_REVIEW_VERDICT_WARN.code()),
                any(), any(), any());
    }

    @Test
    @DisplayName("RV-2：命中 BLOCK（驳回却满分）→ outcome.inconclusive=true，事件 enforced=true")
    void shouldMarkInconclusiveOnBlockFinding() {
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": false, \"score\": 5, \"issues\": \"[defect] 缺端点\", \"comment\": \"驳回\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(new ReviewProperties())
                .execute(subTask(), reviewer());

        assertThat(outcome.inconclusive()).isTrue();
        assertThat(outcome.blockFindings()).hasSize(1);
        assertThat(outcome.blockFindings().get(0).code())
                .isEqualTo(ReviewVerdictValidator.REJECT_WITH_FULL_SCORE);
        Map<String, Object> payload = captureSingleEvent(
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_VERDICT_WARN.code());
        assertThat(payload.get("enforced")).isEqualTo(true);
        assertThat(payload.get("blockCount")).isEqualTo(1L);
    }

    @Test
    @DisplayName("RV-2：校验器开关关闭时 BLOCK 规则不生效 → outcome.inconclusive=false，判定原样返回")
    void shouldNotMarkInconclusiveWhenValidatorDisabled() {
        ReviewProperties properties = new ReviewProperties();
        properties.setVerdictValidatorEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": false, \"score\": 5, \"issues\": \"[defect] 缺端点\", \"comment\": \"驳回\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(properties)
                .execute(subTask(), reviewer());

        assertThat(outcome.inconclusive()).isFalse();
        assertThat(outcome.verdict()).isNotNull();
        assertThat(outcome.verdict().getPass()).isFalse();
    }

    @Test
    @DisplayName("RV-3：通过判定缺 coverage 清单 → inconclusive=true，事件 enforced=true")
    void shouldMarkInconclusiveOnMissingCoverage() {
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\", \"coverage\": []}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(new ReviewProperties())
                .execute(subTask(), reviewer());

        assertThat(outcome.inconclusive()).isTrue();
        assertThat(outcome.blockFindings()).hasSize(1);
        assertThat(outcome.blockFindings().get(0).code())
                .isEqualTo(ReviewCoverageCritic.COVERAGE_ABSENT);
        // 判定本身不被改写：由调用方落 INCONCLUSIVE，而非引擎静默改 pass
        assertThat(outcome.verdict().getPass()).isTrue();
        Map<String, Object> payload = captureSingleEvent(
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_VERDICT_WARN.code());
        assertThat(payload.get("enforced")).isEqualTo(true);
        assertThat(payload.get("blockCount")).isEqualTo(1L);
        assertThat(payload.get("warnCount")).isEqualTo(0L);
    }

    @Test
    @DisplayName("RV-3：逐条验收点都有附件/沙箱合格覆盖 → 零 finding、零事件")
    void shouldRecordNothingWhenCoverageIsComplete() {
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success("""
                        {"pass": true, "score": 4, "analysis": "逐条对照已完成",
                         "coverage": [
                           {"criterionRef": "接口清单覆盖全部端点", "status": "covered", "method": "attachment"},
                           {"criterionRef": "每个端点标注请求参数", "status": "covered", "method": "sandbox"}
                         ]}
                        """, "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(new ReviewProperties())
                .execute(subTask(), reviewer());

        assertThat(outcome.inconclusive()).isFalse();
        assertThat(outcome.findings()).isEmpty();
        verify(taskTimelineService, never()).recordEvent(any(), any(),
                eq(TimelineEventCode.SUB_TASK_AUTO_REVIEW_VERDICT_WARN.code()),
                any(), any(), any());
    }

    @Test
    @DisplayName("RV-7：交付正文含 GBK 双重解码乱码 → 记 output_encoding_corrupted（WARN，不改判定）")
    void shouldRecordEncodingFindingWithoutChangingVerdict() {
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        when(reviewEvidenceAssembler.extractExecutionOutput(any())).thenReturn("EXECUTION_RECORD：瀹炴祴");
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(properties)
                .execute(subTask(), reviewer());

        assertThat(outcome.inconclusive()).isFalse();
        assertThat(outcome.verdict()).isNotNull();
        assertThat(outcome.verdict().getPass()).isTrue();
        assertThat(outcome.findings())
                .extracting(ReviewVerdictValidator.Finding::code)
                .contains(ReviewEncodingDetector.OUTPUT_ENCODING_CORRUPTED);
        Map<String, Object> payload = captureSingleEvent(
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_VERDICT_WARN.code());
        assertThat(payload.get("enforced")).isEqualTo(false);
        assertThat(payload.get("pass")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> findings = (List<Map<String, Object>>) payload.get("findings");
        assertThat(findings).extracting(f -> f.get("code"))
                .contains(ReviewEncodingDetector.OUTPUT_ENCODING_CORRUPTED);
        assertThat(findings).extracting(f -> f.get("severity")).containsOnly("WARN");
    }

    @Test
    @DisplayName("RV-7：编码检测开关关闭 → 乱码不再产 finding（独立回滚面）")
    void shouldNotRecordEncodingFindingWhenDisabled() {
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        properties.setEncodingDetectionEnabled(false);
        when(reviewEvidenceAssembler.extractExecutionOutput(any())).thenReturn("EXECUTION_RECORD：瀹炴祴");
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(properties)
                .execute(subTask(), reviewer());

        assertThat(outcome.findings()).isEmpty();
        verify(taskTimelineService, never()).recordEvent(any(), any(),
                eq(TimelineEventCode.SUB_TASK_AUTO_REVIEW_VERDICT_WARN.code()),
                any(), any(), any());
    }

    @Test
    @DisplayName("SR-3 信号：自审未通过 → 核验 Prompt 注入平台事实与从严要求")
    void shouldInjectSelfReviewFailureSignal() {
        when(taskTimelineService.listBySubTaskId(any())).thenReturn(List.of(
                timeline(1L, TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                        Map.of("gateTier", "SANDBOX_REQUIRED", "gatePassed", false,
                                "selfReview", "self_reported_mismatch",
                                "claimedCount", 1, "ledgerCount", 2,
                                "mismatches", List.of("自报 command=... 在台账中无匹配记录"))),
                timeline(2L, TimelineEventCode.SELF_REVIEW_FAILED.code(),
                        Map.of("gateTier", "SANDBOX_REQUIRED", "retryCount", 1,
                                "failures", List.of("自报证据与平台台账不一致（self_reported_mismatch）")))));
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        newEngine(properties).execute(subTask(), reviewer());

        String prompt = capturedPrompt();
        assertThat(prompt)
                .contains("平台自审闸门未通过")
                .contains("self_reported_mismatch")
                .contains("自报 1 条 / 台账 2 条")
                .contains("重跑：1 次")
                .contains("不得仅凭执行方 VERIFICATION 自报证据判 pass=true")
                .doesNotContain("{{SELF_REVIEW_SIGNAL}}");
    }

    @Test
    @DisplayName("SR-3 信号：自审通过 → 明确标注已通过，不注入从严要求")
    void shouldInjectSelfReviewPassedSignal() {
        when(taskTimelineService.listBySubTaskId(any())).thenReturn(List.of(
                timeline(1L, TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                        Map.of("gateTier", "EVIDENCE_FORM_ONLY", "gatePassed", true,
                                "selfReview", "verified"))));
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        newEngine(properties).execute(subTask(), reviewer());

        assertThat(capturedPrompt())
                .contains("本轮自审已通过")
                .doesNotContain("平台自审闸门未通过");
    }

    @Test
    @DisplayName("SR-3 信号：自审开关关闭 → 只标注未启用，不注入失败语义")
    void shouldNotInjectFailureSignalWhenSelfReviewDisabled() {
        when(taskTimelineService.listBySubTaskId(any())).thenReturn(List.of(
                timeline(1L, TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                        Map.of("gateTier", "SANDBOX_REQUIRED", "gatePassed", false,
                                "selfReview", "self_reported_mismatch")),
                timeline(2L, TimelineEventCode.SELF_REVIEW_FAILED.code(), Map.of("retryCount", 1))));
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        properties.setSelfReviewEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        newEngine(properties).execute(subTask(), reviewer());

        assertThat(capturedPrompt())
                .contains("自审未启用")
                .doesNotContain("平台自审闸门未通过");
    }

    @Test
    @DisplayName("SR-3 信号：返工后只看本轮——上一轮自审失败不得污染新交付")
    void shouldIgnorePreviousAttemptSelfReviewFailure() {
        when(taskTimelineService.listBySubTaskId(any())).thenReturn(List.of(
                timeline(1L, TimelineEventCode.SUB_TASK_EXECUTE_START.code(), Map.of()),
                timeline(2L, TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                        Map.of("gateTier", "SANDBOX_REQUIRED", "gatePassed", false,
                                "selfReview", "self_reported_mismatch")),
                timeline(3L, TimelineEventCode.SELF_REVIEW_FAILED.code(), Map.of("retryCount", 1)),
                timeline(4L, TimelineEventCode.SUB_TASK_EXECUTE_START.code(), Map.of())));
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        newEngine(properties).execute(subTask(), reviewer());

        assertThat(capturedPrompt())
                .contains("本轮无自审记录")
                .doesNotContain("平台自审闸门未通过");
    }

    @Test
    @DisplayName("SR-3 信号：沙箱降级 → 标注「不得视为已自审」，不冒充通过")
    void shouldInjectSelfReviewDegradedSignal() {
        when(taskTimelineService.listBySubTaskId(any())).thenReturn(List.of(
                timeline(1L, TimelineEventCode.SELF_REVIEW_EVIDENCE_CHECKED.code(),
                        Map.of("gateTier", "SKIPPED_NO_SANDBOX", "gatePassed", true,
                                "selfReview", "degraded_no_sandbox"))));
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        newEngine(properties).execute(subTask(), reviewer());

        assertThat(capturedPrompt())
                .contains("自审降级")
                .doesNotContain("本轮自审已通过");
    }

    // ══════════════════════════════════════════════════════════════
    //  不可解析即时重试（2026-11-15 真机暴露：两场景各命中一次不可解析，
    //  原实现只能等 L3 孤儿兜底 60s，且可能停在 REVIEW）
    // ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("★不可解析即时重试：首轮非 JSON、重试拿到判定 ⇒ 不落 unparseable，调用 2 次")
    void shouldRetryOnceWhenFirstOutputUnparseable() {
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success("我先看看附件内容，再给出结论。", "STOP", "executor", 10))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(properties).execute(subTask(), reviewer());

        assertThat(outcome.verdict()).isNotNull();
        assertThat(outcome.verdict().getPass()).isTrue();
        verify(platformAgentExecutionService, times(2)).executeSync(anyLong(), any());
        // 重试成功不落「核验异常」：否则时间线会同时出现「异常」与「通过」，看起来自相矛盾
        verify(taskTimelineService, never()).recordEvent(anyLong(), anyLong(),
                eq(TimelineEventCode.SUB_TASK_AUTO_REVIEW_UNPARSEABLE.code()),
                any(), any(), anyMap());
    }

    @Test
    @DisplayName("★重试 prompt 追加输出契约强化段（只重申格式，不改判定规则）")
    void shouldAppendOutputContractToRetryPrompt() {
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success("没有 JSON。", "STOP", "executor", 10))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        newEngine(properties).execute(subTask(), reviewer());

        ArgumentCaptor<AgentTask> captor = ArgumentCaptor.forClass(AgentTask.class);
        verify(platformAgentExecutionService, times(2)).executeSync(anyLong(), captor.capture());
        String retryPrompt = captor.getAllValues().get(1).getUserPrompt();
        assertThat(retryPrompt)
                .contains("上一轮你的输出无法解析为核验判定")
                .contains("首个字符必须是 `{`")
                .contains("不得因为「只是重述格式」而改变结论");
    }

    @Test
    @DisplayName("★两轮都不可解析 ⇒ 落 unparseable 且 attempts=2，判定仍为 null")
    void shouldRecordUnparseableWithAttemptsWhenRetryAlsoFails() {
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success("我先看看附件内容，再给出结论。", "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(properties).execute(subTask(), reviewer());

        assertThat(outcome.verdict()).isNull();
        verify(platformAgentExecutionService, times(2)).executeSync(anyLong(), any());
        Map<String, Object> payload = captureSingleEvent(
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_UNPARSEABLE.code());
        assertThat(payload.get("attempts")).isEqualTo(2);
        assertThat((String) payload.get("rawOutput")).contains("我先看看附件内容");
    }

    @Test
    @DisplayName("★回滚面：关闭重试开关 ⇒ 只调 1 次即落 unparseable（attempts=1，行为回到改造前）")
    void shouldNotRetryWhenRetryDisabled() {
        ReviewProperties properties = new ReviewProperties();
        properties.setCoverageCriticEnabled(false);
        properties.setUnparseableRetryEnabled(false);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success("我先看看附件内容，再给出结论。", "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome = newEngine(properties).execute(subTask(), reviewer());

        assertThat(outcome.verdict()).isNull();
        verify(platformAgentExecutionService, times(1)).executeSync(anyLong(), any());
        Map<String, Object> payload = captureSingleEvent(
                TimelineEventCode.SUB_TASK_AUTO_REVIEW_UNPARSEABLE.code());
        assertThat(payload.get("attempts")).isEqualTo(1);
    }

    @Test
    @DisplayName("G-037 约束文档引用：非空逐项渲染进审查 Prompt（kind:ref[scope]），空值渲染「（无）」")
    void shouldRenderConstraintRefsIntoPrompt() {
        when(evidenceMaterializer.materialize(anyLong(), anyLong())).thenReturn(
                new ReviewEvidenceMaterializer.MaterializationResult(true, null, List.of(), List.of(), 1, 120));
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));
        SubTaskView withRefs = new SubTaskView(
                SUB_TASK_ID, TASK_ID, SubTaskStatus.REVIEW, null, 0, "写接口文档",
                "整理 REST 接口清单", "接口文档", ACCEPTANCE, null, "不许动 X", Map.of(),
                List.of(), null, null, null, null, null, null, null, null, null, null,
                null, null, null,
                List.of(new ConstraintRefView("DOCUMENT", "code-style", List.of("s5", "s6"))));

        newEngine(new ReviewProperties()).execute(withRefs, reviewer());

        assertThat(capturedPrompt())
                .contains("约束文档引用：DOCUMENT:code-style[scope: s5,s6]");
    }

    @Test
    @DisplayName("G-037 约束文档引用：无引用时渲染「（无）」占位（存量行为一致，零注入差异）")
    void shouldRenderConstraintRefsPlaceholderWhenAbsent() {
        when(evidenceMaterializer.materialize(anyLong(), anyLong())).thenReturn(
                new ReviewEvidenceMaterializer.MaterializationResult(true, null, List.of(), List.of(), 1, 120));
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        newEngine(new ReviewProperties()).execute(subTask(), reviewer());

        assertThat(capturedPrompt())
                .contains("约束文档引用：（无）");
    }

    @Test
    @DisplayName("RV-15 当前证据路径：证据物化清单段拼进 Prompt（含就位路径）")
    void shouldAppendMaterializationNoteToPrompt() {
        ReviewEvidenceMaterializer.MaterializationResult result =
                new ReviewEvidenceMaterializer.MaterializationResult(true, null, List.of(
                        new ReviewEvidenceMaterializer.MaterializedAttachment(
                                300L, "check_data.py", "/tmp/staged/300-check_data.py",
                                120, "abc123", ReviewEvidenceMaterializer.Status.MATERIALIZED, null)),
                        List.of(), 1, 120);
        when(evidenceMaterializer.materialize(anyLong(), anyLong())).thenReturn(result);
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        newEngine(new ReviewProperties()).execute(subTask(), reviewer());

        String prompt = capturedPrompt();
        assertThat(prompt)
                .contains("**证据物化清单（平台自动注入")
                .contains("/tmp/staged/300-check_data.py")
                .contains("sha256=abc123");
    }

    @Test
    @DisplayName("RV-15 fail-open：物化器抛异常不阻断核验，Prompt 注入降级提示段")
    void shouldNotBlockReviewWhenMaterializerThrows() {
        when(evidenceMaterializer.materialize(anyLong(), anyLong()))
                .thenThrow(new IllegalStateException("minio down"));
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome =
                newEngine(new ReviewProperties()).execute(subTask(), reviewer());

        assertThat(outcome.verdict()).isNotNull();
        assertThat(outcome.verdict().getPass()).isTrue();
        assertThat(capturedPrompt()).contains("**证据物化失败**");
    }

    @Test
    @DisplayName("RV-15 F3：冻结证据复判（executeWithEvidence 带 evidence）跳过物化")
    void shouldSkipMaterializationOnFrozenEvidence() {
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));
        ReviewEvidenceView frozen = new ReviewEvidenceView("（产出）", "（清单）", "（正文）",
                "（信号）", "（自审）", "（机械）", "（台账）");

        newEngine(new ReviewProperties()).executeWithEvidence(
                subTask(), reviewer(), ReviewChannel.SINGLE, frozen);

        verify(evidenceMaterializer, never()).materialize(anyLong(), anyLong());
    }

    // ══════════════════════════════════════════════════════════════
    //  B4-2：审核对象绑定候选（candidateSha / base..candidate diff / 候选目录）
    // ══════════════════════════════════════════════════════════════

    private SubTaskView gitSubTask() {
        Map<String, Object> ctx = Map.of("gitDispatch", Map.of(
                "repoUrl", "https://gitee.com/acme/repo.git",
                "baseSha", "base-0001",
                "branchName", "helloai/t100-s200-a1",
                "startFrom", "fresh",
                "workDir", "/workspace/exec/s200/repo"));
        return new SubTaskView(SUB_TASK_ID, TASK_ID, SubTaskStatus.REVIEW, null, 0,
                "改代码", "实现接口", "代码", ACCEPTANCE, null, ctx, List.of());
    }

    private void stubTaskDelivery(Map<String, Object> delivery) {
        when(taskService.getView(TASK_ID)).thenReturn(new TaskView(
                TASK_ID, "t", "d", null, null, null, null, null,
                null, null, null, Map.of(TaskContextKeys.GIT_DELIVERY, delivery),
                null, null, null, null, null, null));
    }

    @Test
    @DisplayName("★B4-2: git 子任务候选绑定注入核验 Prompt（候选 sha / 基线 / diff / 候选目录）")
    void shouldInjectCandidateBindingIntoReviewPrompt() {
        stubTaskDelivery(Map.of(
                "candidateSha", "cand1234567890",
                "verifiedSha", "cand1234567890",
                "baseSha", "base9876543210",
                "candidateDiff", "diff --git a/Foo.java b/Foo.java\n+int x = 1;",
                "candidateWorkDir", "/workspace/integration/repo"));
        when(platformAgentExecutionService.executeSync(anyLong(), any())).thenReturn(
                AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome =
                newEngine(quietProperties()).execute(gitSubTask(), reviewer());

        assertThat(outcome.verdict()).isNotNull();
        assertThat(outcome.verdict().getPass()).isTrue();
        String prompt = capturedPrompt();
        assertThat(prompt)
                .contains("cand1234567890")
                .contains("base9876543210")
                .contains("+int x = 1;")
                .contains("/workspace/integration/repo")
                .doesNotContain("{{CANDIDATE_SHA}}")
                .doesNotContain("{{BASE_SHA}}")
                .doesNotContain("{{CANDIDATE_DIFF}}")
                .doesNotContain("{{CANDIDATE_WORK_DIR}}");
    }

    @Test
    @DisplayName("★B4-2 fail-close: git 子任务无候选（无 gitDelivery）⇒ 不调用 LLM、返回空 outcome")
    void shouldFailCloseGitTaskWithoutCandidate() {
        ReviewExecutionEngine.ExecutionOutcome outcome =
                newEngine(quietProperties()).execute(gitSubTask(), reviewer());

        assertThat(outcome.verdict()).isNull();
        assertThat(outcome.inconclusive()).isFalse();
        verify(platformAgentExecutionService, never()).executeSync(anyLong(), any());
    }

    @Test
    @DisplayName("★B4-2 fail-close: candidateSha 与 verifiedSha 不一致 ⇒ 不进入审核判定")
    void shouldFailCloseWhenCandidateShaDiffersFromVerifiedSha() {
        stubTaskDelivery(Map.of(
                "candidateSha", "cand-a",
                "verifiedSha", "cand-b",
                "baseSha", "base-0001",
                "candidateWorkDir", "/workspace/integration/repo"));

        ReviewExecutionEngine.ExecutionOutcome outcome =
                newEngine(quietProperties()).execute(gitSubTask(), reviewer());

        assertThat(outcome.verdict()).isNull();
        verify(platformAgentExecutionService, never()).executeSync(anyLong(), any());
    }

    @Test
    @DisplayName("★B4-2 fail-close: verifiedSha 缺失（仅有 candidateSha）⇒ 不进入审核判定")
    void shouldFailCloseWhenVerifiedShaMissing() {
        stubTaskDelivery(Map.of(
                "candidateSha", "cand-a",
                "baseSha", "base-0001",
                "candidateWorkDir", "/workspace/integration/repo"));

        ReviewExecutionEngine.ExecutionOutcome outcome =
                newEngine(quietProperties()).execute(gitSubTask(), reviewer());

        assertThat(outcome.verdict()).isNull();
        verify(platformAgentExecutionService, never()).executeSync(anyLong(), any());
    }

    @Test
    @DisplayName("★S1: 文档档 acceptanceStatus=NOT_APPLICABLE 且 verifiedSha 缺失（仅 candidateSha）⇒ 正常进入审核")
    void shouldAllowDocKindCandidateWithoutVerifiedSha() {
        stubTaskDelivery(Map.of(
                "candidateSha", "cand-a",
                "acceptanceStatus", "NOT_APPLICABLE",
                "baseSha", "base-0001",
                "candidateWorkDir", "/workspace/integration/repo"));
        when(platformAgentExecutionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(
                        "{\"pass\": true, \"score\": 4, \"analysis\": \"逐条对照已完成\"}",
                        "STOP", "executor", 10));

        ReviewExecutionEngine.ExecutionOutcome outcome =
                newEngine(quietProperties()).execute(gitSubTask(), reviewer());

        assertThat(outcome.verdict()).isNotNull();
        assertThat(outcome.verdict().getPass()).isTrue();
        verify(platformAgentExecutionService, times(1)).executeSync(anyLong(), any());
    }

    private String capturedPrompt() {
        ArgumentCaptor<AgentTask> captor = ArgumentCaptor.forClass(AgentTask.class);
        verify(platformAgentExecutionService).executeSync(anyLong(), captor.capture());
        return captor.getValue().getUserPrompt();
    }

    private static TaskTimeline timeline(long id, String eventType, Map<String, Object> payload) {
        TaskTimeline event = new TaskTimeline();
        event.setId(id);
        event.setEventType(eventType);
        event.setPayload(payload);
        return event;
    }

    private Map<String, Object> captureSingleEvent(String eventCode) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(taskTimelineService).recordEvent(eq(TASK_ID), eq(SUB_TASK_ID), eq(eventCode),
                eq(AgentRole.REVIEWER), eq(REVIEWER_ID), payloadCaptor.capture());
        return payloadCaptor.getValue();
    }
}
