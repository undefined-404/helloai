package com.helloai.core.planner.policy;

import com.helloai.common.constant.ReviewResult;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskStatus;
import com.helloai.core.planner.port.ProgressLedgerView;
import com.helloai.core.task.port.ReviewSummary;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.TaskView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PlanDriftEvaluator（RT-9）")
class PlanDriftEvaluatorTest {

    private static final long TASK_ID = 100L;

    @Test
    @DisplayName("baseSha / Plan 版本 / 验收驳回 / 重构中形成可解释漂移信号")
    void reportsDeterministicAndCandidateSignals() {
        TaskView task = task(Map.of("baseSha", "bbb"), "商品导入");
        PlanSnapshot snapshot = snapshot("aaa", 2);
        SubTaskView restructuring = subTask(11L, "导入", SubTaskStatus.RESTRUCTURING,
                Map.of(SubTaskContextKeys.PLAN_REFS, Map.of("planVersion", 1)));
        SubTaskView rejected = subTask(12L, "发布", SubTaskStatus.REWORK, Map.of());

        List<ProgressLedgerView.PlanDriftSignal> signals = PlanDriftEvaluator.evaluate(
                task, spec("商品导入"), snapshot, List.of(restructuring, rejected),
                Map.of(11L, new ReviewSummary(ReviewResult.APPROVED, 90, "ok"),
                        12L, new ReviewSummary(ReviewResult.REJECTED, 40, "方案假设不成立")));

        assertThat(signals).extracting(ProgressLedgerView.PlanDriftSignal::code)
                .contains(PlanDriftEvaluator.BASE_SHA_CHANGED,
                        PlanDriftEvaluator.PLAN_VERSION_CHANGED,
                        PlanDriftEvaluator.RESTRUCTURE_IN_PROGRESS,
                        PlanDriftEvaluator.REVIEW_REJECTED);
    }

    @Test
    @DisplayName("需求包变化与旧需求规格快照不一致 → REQUIREMENT_SPEC_CHANGED")
    void reportsRequirementPackageChange() {
        Map<String, Object> newPackage = Map.of(
                "goal", "新需求", "scope", List.of("新增范围"));
        TaskView task = task(Map.of(RequirementPackageParser.CONTEXT_KEY_REQUIREMENT_PACKAGE, newPackage),
                "商品导入");

        List<ProgressLedgerView.PlanDriftSignal> signals = PlanDriftEvaluator.evaluate(
                task, spec("商品导入"), null, List.of(), Map.of());

        assertThat(signals).extracting(ProgressLedgerView.PlanDriftSignal::code)
                .containsExactly(PlanDriftEvaluator.REQUIREMENT_SPEC_CHANGED);
    }

    @Test
    @DisplayName("一致基线且无驳回 / 重构时无漂移信号")
    void cleanTaskHasNoSignals() {
        TaskView task = task(Map.of("baseSha", "aaa"), "商品导入");

        List<ProgressLedgerView.PlanDriftSignal> signals = PlanDriftEvaluator.evaluate(
                task, spec("商品导入"), snapshot("aaa", 1),
                List.of(subTask(11L, "导入", SubTaskStatus.DONE,
                        Map.of(SubTaskContextKeys.PLAN_REFS, Map.of("planVersion", 1)))),
                Map.of(11L, new ReviewSummary(ReviewResult.APPROVED, 100, "ok")));

        assertThat(signals).isEmpty();
    }

    private static TaskView task(Map<String, Object> context, String title) {
        return new TaskView(TASK_ID, title, "描述", null, null, null, null, null,
                TaskStatus.IN_PROGRESS, null, null, context, List.of(), null, null, TaskArchetype.BUILD);
    }

    private static PlanSnapshot snapshot(String baseSha, int version) {
        return new PlanSnapshot("FINAL", version,
                new PlanSnapshot.Evidence(baseSha, "READY", List.of()),
                new ChangePlan("商品导入", List.of(), "复用导入入口", List.of(), List.of(),
                        List.of(), "验证", List.of()));
    }

    private static RequirementSpec spec(String goal) {
        return RequirementSpec.fromPackage(RequirementPackageParser.parse(Map.of(
                "goal", goal, "scope", List.of("导入商品"))), "商品导入", "描述");
    }

    private static SubTaskView subTask(long id, String title, SubTaskStatus status,
                                       Map<String, Object> context) {
        return new SubTaskView(id, TASK_ID, status, null, 0, title, "内容", "交付",
                "运行导入测试输出预期结果", null, context, List.of());
    }
}
