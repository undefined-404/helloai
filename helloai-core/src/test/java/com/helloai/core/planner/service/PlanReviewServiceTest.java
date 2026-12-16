package com.helloai.core.planner.service;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.planner.port.PlanDraftView;
import com.helloai.core.planner.port.PlanReviewView;
import com.helloai.core.planner.policy.ChangePlan;
import com.helloai.core.planner.policy.PlanSnapshot;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.planner.service.impl.PlanReviewServiceImpl;
import com.helloai.core.planner.support.PlanCheckContextProvider;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PlanReviewService（RT-8）")
class PlanReviewServiceTest {

    private static final long TASK_ID = 100L;

    @Mock
    private TaskService taskService;
    @Mock
    private PlanDraftService planDraftService;
    @Mock
    private PlanCheckContextProvider planCheckContextProvider;

    private PlanReviewService service;

    @BeforeEach
    void setUp() {
        service = new PlanReviewServiceImpl(taskService, planDraftService, planCheckContextProvider);
    }

    @Test
    @DisplayName("FINAL：返回 Plan / 证据摘要 / 覆盖矩阵 / 缺口 / findings；不触发仓库勘查")
    void returnsPlanCoverageAndFindings() {
        TaskView task = task();
        RequirementSpec spec = RequirementSpec.fromPackage(RequirementPackageParser.parse(Map.of(
                "goal", "商品导入",
                "scope", List.of("导入商品", "发布商品"),
                "acceptanceCriteria", List.of("导入成功后商城可见"),
                "openQuestions", List.of("导入字段范围"))), task.title(), task.description());
        ChangePlan plan = new ChangePlan("商品导入", List.of("不做导出"), "复用导入入口",
                List.of(new ChangePlan.ImpactedModule("trade-mall", "新增导入接口", "abc:pom.xml:1")),
                List.of(), List.of(), "运行导入测试",
                List.of(new ChangePlan.OpenDecision("导入字段范围", "HIGH", "UNK-001")));
        PlanSnapshot snapshot = new PlanSnapshot("FINAL", 3,
                new PlanSnapshot.Evidence("abc", "READY", List.of("trade-ui")), plan);
        DraftGateChecker.Finding gap = new DraftGateChecker.Finding(
                DraftGateChecker.GATE_PLAN_CHECK, DraftGateChecker.G3A_COVERAGE_GAP,
                DraftGateChecker.SEVERITY_WARN, null, "covers", "AC-001 未覆盖",
                DraftGateChecker.FIX_B, DraftGateChecker.DISPOSITION_OPEN, DraftGateChecker.RULE_VERSION);
        DraftGateChecker.Finding shape = new DraftGateChecker.Finding(
                DraftGateChecker.GATE_SHAPE, DraftGateChecker.G5_PURE_DOC_DRAFT,
                DraftGateChecker.SEVERITY_WARN, "c1", "deliverable", "纯文档草案",
                DraftGateChecker.FIX_B, DraftGateChecker.DISPOSITION_OPEN, DraftGateChecker.RULE_VERSION);
        List<PlanDraftView> drafts = List.of(
                draft(1L, "c1", "导入商品", Map.of(
                        SubTaskContextKeys.COVERS, List.of("R-001", "R-999"),
                        SubTaskContextKeys.GATE_FINDINGS, DraftGateChecker.payload(List.of(gap, shape), "now"))),
                draft(2L, "c2", "发布商品", Map.of(SubTaskContextKeys.COVERS, List.of("R-002"))),
                draft(3L, "c3", "杂项任务", Map.of(SubTaskContextKeys.GATE_FINDINGS,
                        DraftGateChecker.emptyPayload("now"))));
        when(taskService.getView(TASK_ID)).thenReturn(task);
        when(planDraftService.listByTask(TASK_ID)).thenReturn(drafts);
        when(planCheckContextProvider.requirementSpecOf(task)).thenReturn(spec);
        when(planCheckContextProvider.planSnapshotOf(task)).thenReturn(snapshot);

        PlanReviewView view = service.getByTaskId(TASK_ID);

        assertThat(view.taskId()).isEqualTo(TASK_ID);
        assertThat(view.specSource()).isEqualTo("FINAL");
        assertThat(view.planVersion()).isEqualTo(3);
        assertThat(view.plan().goal()).isEqualTo("商品导入");
        assertThat(view.evidence().baseSha()).isEqualTo("abc");
        assertThat(view.evidence().missing()).containsExactly("trade-ui");
        assertThat(view.coverage().totalTargets()).isEqualTo(3);
        assertThat(view.coverage().coveredTargets()).isEqualTo(2);
        assertThat(view.coverage().uncoveredIds()).containsExactly("AC-001");
        assertThat(view.coverage().targets()).filteredOn(t -> t.id().equals("R-001"))
                .singleElement()
                .satisfies(t -> {
                    assertThat(t.covered()).isTrue();
                    assertThat(t.taskRefs()).containsExactly("c1");
                });
        assertThat(view.coverage().invalidCoverIds()).containsExactly("R-999");
        assertThat(view.coverage().unattributedTasks())
                .singleElement()
                .satisfies(g -> {
                    assertThat(g.draftRef()).isEqualTo("c3");
                    assertThat(g.title()).isEqualTo("杂项任务");
                });
        assertThat(view.coverage().openQuestions())
                .singleElement()
                .satisfies(q -> assertThat(q.id()).isEqualTo("UNK-001"));
        assertThat(view.pendingDecisions()).singleElement().satisfies(p -> {
            assertThat(p.requirementRef()).isEqualTo("UNK-001");
            assertThat(p.requirementText()).isEqualTo("导入字段范围");
            assertThat(p.planQuestion()).isEqualTo("导入字段范围");
            assertThat(p.highImpact()).isTrue();
        });
        assertThat(view.findings()).extracting(DraftGateChecker.Finding::ruleId)
                .containsExactly(DraftGateChecker.G3A_COVERAGE_GAP,
                        DraftGateChecker.G5_PURE_DOC_DRAFT);
        verify(planCheckContextProvider, never()).fromTask(task);
    }

    @Test
    @DisplayName("需求决策已接受后：同一 UNK 不再出现在待拍板列表")
    void resolvedUnknownIsNotPending() {
        TaskView task = task();
        RequirementSpec spec = RequirementSpec.fromPackage(RequirementPackageParser.parse(Map.of(
                "goal", "商品导入",
                "openQuestions", List.of("导入字段范围"),
                "decisions", List.of(Map.of(
                        "topic", "导入字段范围", "choice", "按 product 表现有字段",
                        "reason", "[user] UNK-001")))), task.title(), task.description());
        ChangePlan plan = new ChangePlan("商品导入", List.of(), "复用导入入口",
                List.of(), List.of(), List.of(), "运行导入测试",
                List.of(new ChangePlan.OpenDecision("导入字段范围", "HIGH", "UNK-001")));
        PlanSnapshot snapshot = new PlanSnapshot("FINAL", 1,
                new PlanSnapshot.Evidence("abc", "READY", List.of()), plan);
        when(taskService.getView(TASK_ID)).thenReturn(task);
        when(planDraftService.listByTask(TASK_ID)).thenReturn(List.of());
        when(planCheckContextProvider.requirementSpecOf(task)).thenReturn(spec);
        when(planCheckContextProvider.planSnapshotOf(task)).thenReturn(snapshot);

        PlanReviewView view = service.getByTaskId(TASK_ID);

        assertThat(view.pendingDecisions()).isEmpty();
    }

    @Test
    @DisplayName("RAW / 无需求包：coverage 为 null，不误显仓库信息")
    void returnsNullCoverageForRawTask() {
        TaskView task = task();
        RequirementSpec raw = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(Map.of()), task.title(), task.description());
        when(taskService.getView(TASK_ID)).thenReturn(task);
        when(planDraftService.listByTask(TASK_ID)).thenReturn(List.of());
        when(planCheckContextProvider.requirementSpecOf(task)).thenReturn(raw);
        when(planCheckContextProvider.planSnapshotOf(task)).thenReturn(null);

        PlanReviewView view = service.getByTaskId(TASK_ID);

        assertThat(view.specSource()).isEqualTo("RAW");
        assertThat(view.coverage()).isNull();
        assertThat(view.plan()).isNull();
        assertThat(view.evidence()).isNull();
        assertThat(view.findings()).isEmpty();
    }

    @Test
    @DisplayName("读取持久化 JSONB Map 形态的 gateFindings")
    void readsPersistedFindingMaps() {
        TaskView task = task();
        RequirementSpec raw = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(Map.of()), task.title(), task.description());
        Map<String, Object> finding = new HashMap<>();
        finding.put("gate", DraftGateChecker.GATE_SHAPE);
        finding.put("ruleId", DraftGateChecker.G5_PURE_DOC_DRAFT);
        finding.put("severity", DraftGateChecker.SEVERITY_WARN);
        finding.put("draftRef", "c1");
        finding.put("evidence", "纯文档草案");
        Map<String, Object> payload = new HashMap<>();
        payload.put("findings", List.of(finding));
        payload.put("ruleVersion", DraftGateChecker.RULE_VERSION);
        List<PlanDraftView> drafts = List.of(draft(1L, "c1", "文档", Map.of(
                SubTaskContextKeys.GATE_FINDINGS, payload)));
        when(taskService.getView(TASK_ID)).thenReturn(task);
        when(planDraftService.listByTask(TASK_ID)).thenReturn(drafts);
        when(planCheckContextProvider.requirementSpecOf(task)).thenReturn(raw);
        when(planCheckContextProvider.planSnapshotOf(task)).thenReturn(null);

        PlanReviewView view = service.getByTaskId(TASK_ID);

        assertThat(view.findings()).singleElement().satisfies(f -> {
            assertThat(f.gate()).isEqualTo(DraftGateChecker.GATE_SHAPE);
            assertThat(f.ruleId()).isEqualTo(DraftGateChecker.G5_PURE_DOC_DRAFT);
            assertThat(f.draftRef()).isEqualTo("c1");
        });
    }

    @Test
    @DisplayName("无当前草案：仍可返回 Plan / 覆盖缺口，不抛异常")
    void returnsPlanWhenNoDrafts() {
        TaskView task = task();
        RequirementSpec spec = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(Map.of("goal", "导入", "scope", List.of("导入商品"))),
                task.title(), task.description());
        PlanSnapshot snapshot = new PlanSnapshot("FINAL", 1,
                new PlanSnapshot.Evidence("abc", "READY", List.of()),
                new ChangePlan("导入", List.of(), "短方案", List.of(), List.of(), List.of(),
                        "验证", List.of()));
        when(taskService.getView(TASK_ID)).thenReturn(task);
        when(planDraftService.listByTask(TASK_ID)).thenReturn(List.of());
        when(planCheckContextProvider.requirementSpecOf(task)).thenReturn(spec);
        when(planCheckContextProvider.planSnapshotOf(task)).thenReturn(snapshot);

        PlanReviewView view = service.getByTaskId(TASK_ID);

        assertThat(view.plan().approach()).isEqualTo("短方案");
        assertThat(view.coverage().totalTargets()).isEqualTo(1);
        assertThat(view.coverage().coveredTargets()).isZero();
        assertThat(view.coverage().uncoveredIds()).containsExactly("R-001");
        assertThat(view.coverage().unattributedTasks()).isEmpty();
    }

    @Test
    @DisplayName("任务不存在：400")
    void rejectsMissingTask() {
        when(taskService.getView(TASK_ID)).thenReturn(null);

        assertThatThrownBy(() -> service.getByTaskId(TASK_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(400);
    }

    private static TaskView task() {
        return new TaskView(TASK_ID, "商品导入", "给 trade-cloud 加导入", null, null, null, null,
                null, TaskStatus.AWAITING_PLAN_CONFIRM, null, null, Map.of(), List.of(), null, null,
                TaskArchetype.BUILD);
    }

    private static PlanDraftView draft(long id, String code, String title, Map<String, Object> context) {
        return new PlanDraftView(id, TASK_ID, code, 1, 1, title, "内容", "交付", "验收",
                null, null, 0, List.of(), null, List.of(), List.of(), new HashMap<>(context), null);
    }
}
