package com.helloai.core.planner.service;

import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.ReviewResult;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskContextKeys;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.planner.policy.ChangePlan;
import com.helloai.core.planner.policy.PlanDriftEvaluator;
import com.helloai.core.planner.policy.PlanSnapshot;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.planner.port.ProgressLedgerView;
import com.helloai.core.planner.service.impl.ProgressLedgerServiceImpl;
import com.helloai.core.planner.support.PlanCheckContextProvider;
import com.helloai.core.task.port.ReviewPort;
import com.helloai.core.task.port.ReviewSummary;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.port.TaskTimelineDigest;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskDerivationService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProgressLedgerService（RT-9）")
class ProgressLedgerServiceTest {

    private static final long TASK_ID = 100L;

    @Mock
    private TaskService taskService;
    @Mock
    private SubTaskService subTaskService;
    @Mock
    private ReviewPort reviewPort;
    @Mock
    private TaskDerivationService taskDerivationService;
    @Mock
    private PlanCheckContextProvider planCheckContextProvider;
    @Mock
    private TaskTimelineService taskTimelineService;

    private ProgressLedgerService service;

    @BeforeEach
    void setUp() {
        service = new ProgressLedgerServiceImpl(taskService, subTaskService, reviewPort,
                taskDerivationService, planCheckContextProvider, taskTimelineService);
    }

    @Test
    @DisplayName("从需求 ID 追到任务、验收结果、证据与派生任务，并带 PlanCheck / 漂移投影")
    void projectsRequirementToTaskAndProgress() {
        RequirementSpec spec = spec();
        ChangePlan plan = new ChangePlan("商品导入", List.of(), "复用导入入口", List.of(), List.of(),
                List.of(), "运行导入测试", List.of());
        PlanSnapshot snapshot = new PlanSnapshot("FINAL", 2,
                new PlanSnapshot.Evidence("aaa", "READY", List.of()), plan);
        DraftGateChecker.Finding gap = new DraftGateChecker.Finding(
                DraftGateChecker.GATE_PLAN_CHECK, DraftGateChecker.G3A_COVERAGE_GAP,
                DraftGateChecker.SEVERITY_WARN, null, "covers", "AC-001 未覆盖",
                DraftGateChecker.FIX_B, DraftGateChecker.DISPOSITION_OPEN, DraftGateChecker.RULE_VERSION);
        Map<String, Object> taskContext = Map.of(
                "baseSha", "bbb",
                TaskContextKeys.PLAN_CHECK, DraftGateChecker.payload(List.of(gap), "now"));
        TaskView task = new TaskView(TASK_ID, "商品导入", "描述", null, null, null, null, null,
                TaskStatus.IN_PROGRESS, null, null, taskContext, List.of(), null, null, TaskArchetype.BUILD);
        SubTaskView importTask = subTask(11L, "导入", SubTaskStatus.DONE,
                Map.of(SubTaskContextKeys.COVERS, List.of("R-001"),
                        SubTaskContextKeys.EVIDENCE_REFS, List.of("aaa:pom.xml:1"),
                        SubTaskContextKeys.PLAN_REFS, Map.of("planVersion", 1),
                        SubTaskContextKeys.DERIVED_TASK_ID, 71L));
        SubTaskView publishTask = subTask(12L, "发布", SubTaskStatus.BLOCKED,
                Map.of(SubTaskContextKeys.COVERS, List.of("R-002")));
        TaskView derived = new TaskView(71L, "导入派生", "描述", null, null, null, null, null,
                TaskStatus.PENDING, null, null, Map.of(), List.of(), null, null, TaskArchetype.BUILD,
                1, TASK_ID, null, null, 11L, "PLAN", 1);
        Map<Long, ReviewSummary> reviews = Map.of(
                11L, new ReviewSummary(ReviewResult.APPROVED, 95, "ok"),
                12L, new ReviewSummary(ReviewResult.REJECTED, 40, "需要返工"));
        when(taskService.getView(TASK_ID)).thenReturn(task);
        when(planCheckContextProvider.requirementSpecOf(task)).thenReturn(spec);
        when(planCheckContextProvider.planSnapshotOf(task)).thenReturn(snapshot);
        when(subTaskService.listViewsByTaskId(TASK_ID)).thenReturn(List.of(importTask, publishTask));
        when(reviewPort.latestReviewSummaries(anyList())).thenReturn(reviews);
        when(taskDerivationService.listDerivedTasks(TASK_ID)).thenReturn(List.of(derived));
        when(taskTimelineService.latestEventByTaskId(TASK_ID)).thenReturn(
                new TaskTimelineDigest(9L, TASK_ID, 11L, "sub_task_started", "EXECUTOR", null));

        ProgressLedgerView view = service.getByTaskId(TASK_ID);

        assertThat(view.planVersion()).isEqualTo(2);
        assertThat(view.latestTimelineEvent().eventType()).isEqualTo("sub_task_started");
        assertThat(view.summary().totalSubTasks()).isEqualTo(2);
        assertThat(view.summary().doneSubTasks()).isEqualTo(1);
        assertThat(view.summary().stuckSubTasks()).isEqualTo(1);
        assertThat(view.summary().derivedTaskCount()).isEqualTo(1);
        assertThat(view.summary().requirementTargets()).isEqualTo(3);
        assertThat(view.summary().coveredRequirementTargets()).isEqualTo(2);
        assertThat(view.requirements())
                .filteredOn(requirement -> requirement.id().equals("R-001"))
                .singleElement()
                .satisfies(requirement -> {
                    assertThat(requirement.covered()).isTrue();
                    assertThat(requirement.tasks()).singleElement().satisfies(taskRef -> {
                        assertThat(taskRef.id()).isEqualTo(11L);
                        assertThat(taskRef.latestReviewResult()).isEqualTo("APPROVED");
                        assertThat(taskRef.latestReviewScore()).isEqualTo(95);
                        assertThat(taskRef.evidenceRefs()).containsExactly("aaa:pom.xml:1");
                    });
                });
        assertThat(view.requirements())
                .filteredOn(requirement -> requirement.id().equals("AC-001"))
                .singleElement()
                .satisfies(requirement -> assertThat(requirement.covered()).isFalse());
        assertThat(view.tasks())
                .filteredOn(taskProgress -> taskProgress.id().equals(11L))
                .singleElement()
                .satisfies(taskProgress -> {
                    assertThat(taskProgress.acceptanceKind()).isEqualTo("AUTOMATED");
                    assertThat(taskProgress.derivedTaskId()).isEqualTo(71L);
                    assertThat(taskProgress.latestReviewResult()).isEqualTo("APPROVED");
                });
        assertThat(view.derivedTasks()).singleElement().satisfies(derivedProgress -> {
            assertThat(derivedProgress.id()).isEqualTo(71L);
            assertThat(derivedProgress.parentSubTaskId()).isEqualTo(11L);
            assertThat(derivedProgress.derivationReason()).isEqualTo("PLAN");
        });
        assertThat(view.planCheckFindings()).extracting(DraftGateChecker.Finding::ruleId)
                .containsExactly(DraftGateChecker.G3A_COVERAGE_GAP);
        assertThat(view.driftSignals()).extracting(ProgressLedgerView.PlanDriftSignal::code)
                .contains(PlanDriftEvaluator.BASE_SHA_CHANGED,
                        PlanDriftEvaluator.PLAN_VERSION_CHANGED,
                        PlanDriftEvaluator.REVIEW_REJECTED);
    }

    @Test
    @DisplayName("RAW / 无需求包：不伪造需求覆盖，仍可读任务状态")
    void rawTaskHasNoRequirementProjection() {
        TaskView task = new TaskView(TASK_ID, "任务", "描述", null, null, null, null, null,
                TaskStatus.IN_PROGRESS, null, null, Map.of(), List.of(), null, null, TaskArchetype.BUILD);
        RequirementSpec raw = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(Map.of()), task.title(), task.description());
        when(taskService.getView(TASK_ID)).thenReturn(task);
        when(planCheckContextProvider.requirementSpecOf(task)).thenReturn(raw);
        when(planCheckContextProvider.planSnapshotOf(task)).thenReturn(null);
        when(subTaskService.listViewsByTaskId(TASK_ID)).thenReturn(List.of());
        when(taskDerivationService.listDerivedTasks(TASK_ID)).thenReturn(List.of());

        ProgressLedgerView view = service.getByTaskId(TASK_ID);

        assertThat(view.specSource()).isEqualTo("RAW");
        assertThat(view.requirements()).isEmpty();
        assertThat(view.summary().requirementTargets()).isZero();
        assertThat(view.planCheckFindings()).isEmpty();
    }

    private static RequirementSpec spec() {
        return RequirementSpec.fromPackage(RequirementPackageParser.parse(Map.of(
                "goal", "商品导入",
                "scope", List.of("导入商品", "发布商品"),
                "acceptanceCriteria", List.of("导入成功后商城可见"))), "商品导入", "描述");
    }

    private static SubTaskView subTask(long id, String title, SubTaskStatus status,
                                       Map<String, Object> context) {
        return new SubTaskView(id, TASK_ID, status, null, 0, title, "内容", "交付",
                "运行导入测试输出预期结果", AcceptanceKind.AUTOMATED, "约束", context, List.of(),
                List.of(), null, "MEDIUM", null, List.of(), null, null, null, null, null, null, null,
                "code-" + id, null);
    }
}
