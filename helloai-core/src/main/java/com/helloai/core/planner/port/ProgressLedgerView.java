package com.helloai.core.planner.port;

import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.planner.policy.PlanSnapshot;
import com.helloai.core.task.port.TaskTimelineDigest;

import java.util.List;
import java.util.Map;

/**
 * `RT-9` ProgressLedger 只读投影：需求 → 任务 → 验收结果 / 证据 / 派生任务的可读视图。
 *
 * <p>不新建文件账本、表或状态：所有字段都从现有 `Task` / `SubTask` 状态、审查结果、
 * 派生任务与任务规划输入快照实时投影。`planCheckFindings` 是确认时留存的检查结论快照，
 * 不是当前门禁输入；`driftSignals` 只是重规划候选信号，是否走派生 / 重构仍由既有
 * `ADR-008` 入口和人工确认决定。</p>
 */
public record ProgressLedgerView(
        Long taskId,
        String title,
        String status,
        String specSource,
        Integer planVersion,
        String requirementGoal,
        String planApproach,
        PlanSnapshot.Evidence evidence,
        TaskTimelineDigest latestTimelineEvent,
        List<RequirementProgress> requirements,
        List<TaskProgress> tasks,
        List<DerivedTaskProgress> derivedTasks,
        List<DraftGateChecker.Finding> planCheckFindings,
        List<PlanDriftSignal> driftSignals,
        Summary summary) {

    public ProgressLedgerView {
        requirements = requirements == null ? List.of() : List.copyOf(requirements);
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
        derivedTasks = derivedTasks == null ? List.of() : List.copyOf(derivedTasks);
        planCheckFindings = planCheckFindings == null ? List.of() : List.copyOf(planCheckFindings);
        driftSignals = driftSignals == null ? List.of() : List.copyOf(driftSignals);
    }

    /** 单条需求 / 验收条目的投影：`covered` 为纯结构判断（有任务引用该 ID）。 */
    public record RequirementProgress(
            String id,
            String text,
            boolean covered,
            List<RequirementTask> tasks) {

        public RequirementProgress {
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
        }
    }

    /** 需求条目下的一条任务：可追到状态、验收结论与证据引用。 */
    public record RequirementTask(
            Long id,
            String title,
            String status,
            String latestReviewResult,
            Integer latestReviewScore,
            List<String> evidenceRefs) {

        public RequirementTask {
            evidenceRefs = evidenceRefs == null ? List.of() : List.copyOf(evidenceRefs);
        }
    }

    /** 一条执行任务的进度投影；`derivedTaskId` 来自既有 `sub_task.context.derivedTaskId`。 */
    public record TaskProgress(
            Long id,
            String title,
            String status,
            String acceptance,
            String acceptanceKind,
            Map<String, Object> acceptanceCommand,
            List<String> requirementRefs,
            List<String> evidenceRefs,
            Long derivedTaskId,
            String latestReviewResult,
            Integer latestReviewScore) {

        public TaskProgress {
            requirementRefs = requirementRefs == null ? List.of() : List.copyOf(requirementRefs);
            evidenceRefs = evidenceRefs == null ? List.of() : List.copyOf(evidenceRefs);
        }
    }

    /** 派生任务投影（ADR-008 血缘与轮次）。 */
    public record DerivedTaskProgress(
            Long id,
            String title,
            String status,
            Long parentTaskId,
            Long parentSubTaskId,
            String derivationReason,
            Integer derivationRound) {
    }

    /**
     * 计划漂移候选信号；这是「建议人工判断是否重规划」的投影，不自动改写任务。
     * 语义根因（方案不成立 / 执行质量）仍由人确认后走既有派生 / 重构入口。
     */
    public record PlanDriftSignal(String code, String detail) {
    }

    /** 进度汇总（均为投影计数，不落库）。 */
    public record Summary(
            int totalSubTasks,
            int doneSubTasks,
            int stuckSubTasks,
            int derivedTaskCount,
            int requirementTargets,
            int coveredRequirementTargets) {
    }
}
