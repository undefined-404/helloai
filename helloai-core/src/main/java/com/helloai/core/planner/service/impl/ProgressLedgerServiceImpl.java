package com.helloai.core.planner.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.planner.policy.PlanDriftEvaluator;
import com.helloai.core.planner.policy.PlanSnapshot;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.planner.policy.TaskContextKeys;
import com.helloai.core.planner.port.ProgressLedgerView;
import com.helloai.core.planner.service.ProgressLedgerService;
import com.helloai.core.planner.support.PlanCheckContextProvider;
import com.helloai.core.task.port.ReviewPort;
import com.helloai.core.task.port.ReviewSummary;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskDerivationService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * `RT-9` ProgressLedger 只读投影实现。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProgressLedgerServiceImpl implements ProgressLedgerService {

    private final TaskService taskService;
    private final SubTaskService subTaskService;
    private final ReviewPort reviewPort;
    private final TaskDerivationService taskDerivationService;
    private final PlanCheckContextProvider planCheckContextProvider;
    private final TaskTimelineService taskTimelineService;

    @Override
    public ProgressLedgerView getByTaskId(Long taskId) {
        if (taskId == null) {
            throw new BizException(400, "任务不存在: null");
        }
        TaskView task = taskService.getView(taskId);
        if (task == null) {
            throw new BizException(400, "任务不存在: " + taskId);
        }
        RequirementSpec spec = planCheckContextProvider.requirementSpecOf(task);
        PlanSnapshot snapshot = planCheckContextProvider.planSnapshotOf(task);
        List<SubTaskView> subTasks = subTaskService.listViewsByTaskId(taskId);
        List<Long> subTaskIds = subTasks.stream().map(SubTaskView::id).filter(java.util.Objects::nonNull).toList();
        Map<Long, ReviewSummary> reviews = subTaskIds.isEmpty()
                ? Map.of() : reviewPort.latestReviewSummaries(subTaskIds);
        Long rootTaskId = task.rootTaskId() != null ? task.rootTaskId() : task.id();
        List<TaskView> derived = taskDerivationService.listDerivedTasks(rootTaskId);

        List<ProgressLedgerView.RequirementProgress> requirements = requirements(spec, subTasks, reviews);
        List<ProgressLedgerView.TaskProgress> tasks = tasks(subTasks, reviews);
        List<ProgressLedgerView.DerivedTaskProgress> derivedProgress = derived.stream()
                .map(ProgressLedgerServiceImpl::derivedTask)
                .toList();
        List<DraftGateChecker.Finding> planCheckFindings = task.context() == null
                ? List.of()
                : DraftGateChecker.findingsOf(task.context().get(TaskContextKeys.PLAN_CHECK));
        List<ProgressLedgerView.PlanDriftSignal> driftSignals =
                PlanDriftEvaluator.evaluate(task, spec, snapshot, subTasks, reviews);
        int covered = (int) requirements.stream()
                .filter(ProgressLedgerView.RequirementProgress::covered)
                .count();
        int done = (int) subTasks.stream()
                .filter(view -> view.status() == SubTaskStatus.DONE).count();
        int stuck = (int) subTasks.stream().filter(ProgressLedgerServiceImpl::stuck).count();

        return new ProgressLedgerView(
                task.id(),
                task.title(),
                task.status() == null ? null : task.status().name(),
                specSource(spec, snapshot),
                snapshot == null ? null : snapshot.planVersion(),
                spec == null ? null : spec.goal(),
                snapshot == null || snapshot.plan() == null ? null : snapshot.plan().approach(),
                snapshot == null ? null : snapshot.evidence(),
                taskTimelineService.latestEventByTaskId(taskId),
                requirements,
                tasks,
                derivedProgress,
                planCheckFindings,
                driftSignals,
                new ProgressLedgerView.Summary(subTasks.size(), done, stuck, derived.size(),
                        requirements.size(), covered));
    }

    private static List<ProgressLedgerView.RequirementProgress> requirements(
            RequirementSpec spec, List<SubTaskView> subTasks, Map<Long, ReviewSummary> reviews) {
        if (spec == null || spec.source() != RequirementSpec.Source.FINAL) {
            return List.of();
        }
        Map<String, String> targetText = new LinkedHashMap<>();
        for (RequirementSpec.RequirementItem item : spec.requirements()) {
            targetText.put(item.id(), item.text());
        }
        for (RequirementSpec.RequirementItem item : spec.acceptanceCriteria()) {
            targetText.put(item.id(), item.text());
        }
        Map<String, List<ProgressLedgerView.RequirementTask>> byTarget = new LinkedHashMap<>();
        for (String id : spec.coverTargets()) {
            byTarget.put(id, new ArrayList<>());
        }
        for (SubTaskView view : subTasks) {
            List<String> refs = requirementRefs(view);
            ReviewSummary review = view.id() == null ? null : reviews.get(view.id());
            for (String ref : refs) {
                List<ProgressLedgerView.RequirementTask> owners = byTarget.get(ref);
                if (owners == null) {
                    continue;
                }
                owners.add(new ProgressLedgerView.RequirementTask(
                        view.id(), view.title(),
                        view.status() == null ? null : view.status().name(),
                        reviewName(review), reviewScore(review), evidenceRefs(view)));
            }
        }
        List<ProgressLedgerView.RequirementProgress> out = new ArrayList<>();
        for (String id : spec.coverTargets()) {
            List<ProgressLedgerView.RequirementTask> owners = byTarget.getOrDefault(id, List.of());
            out.add(new ProgressLedgerView.RequirementProgress(
                    id, targetText.get(id), !owners.isEmpty(), owners));
        }
        return List.copyOf(out);
    }

    private static List<ProgressLedgerView.TaskProgress> tasks(
            List<SubTaskView> subTasks, Map<Long, ReviewSummary> reviews) {
        List<ProgressLedgerView.TaskProgress> out = new ArrayList<>();
        for (SubTaskView view : subTasks) {
            Map<String, Object> context = view.context() == null ? Map.of() : view.context();
            ReviewSummary review = view.id() == null ? null : reviews.get(view.id());
            AcceptanceCommand command = AcceptanceCommand.parse(
                    context.get(SubTaskContextKeys.ACCEPTANCE_COMMAND));
            out.add(new ProgressLedgerView.TaskProgress(
                    view.id(),
                    view.title(),
                    view.status() == null ? null : view.status().name(),
                    view.acceptance(),
                    acceptanceKind(view),
                    command == null ? null : command.toMap(),
                    requirementRefs(view),
                    evidenceRefs(view),
                    longValue(context.get(SubTaskContextKeys.DERIVED_TASK_ID)),
                    reviewName(review),
                    reviewScore(review)));
        }
        return List.copyOf(out);
    }

    private static ProgressLedgerView.DerivedTaskProgress derivedTask(TaskView task) {
        return new ProgressLedgerView.DerivedTaskProgress(
                task.id(), task.title(), task.status() == null ? null : task.status().name(),
                task.parentTaskId(), task.parentSubTaskId(), task.derivationReason(), task.derivationRound());
    }

    private static List<String> requirementRefs(SubTaskView view) {
        Map<String, Object> context = view.context() == null ? Map.of() : view.context();
        List<String> refs = strings(context.get(SubTaskContextKeys.REQUIREMENT_REFS));
        return refs.isEmpty() ? strings(context.get(SubTaskContextKeys.COVERS)) : refs;
    }

    private static List<String> evidenceRefs(SubTaskView view) {
        Map<String, Object> context = view.context() == null ? Map.of() : view.context();
        return strings(context.get(SubTaskContextKeys.EVIDENCE_REFS));
    }

    private static String acceptanceKind(SubTaskView view) {
        if (view.acceptanceKind() != null) {
            return view.acceptanceKind().name();
        }
        Object raw = view.context() == null ? null
                : view.context().get(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED);
        return raw == null ? null : String.valueOf(raw);
    }

    private static List<String> strings(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof CharSequence text && !text.toString().isBlank()) {
                values.add(text.toString().trim());
            }
        }
        return List.copyOf(values);
    }

    private static Long longValue(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof CharSequence text && !text.toString().isBlank()) {
            try {
                return Long.parseLong(text.toString().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String reviewName(ReviewSummary review) {
        return review == null || review.result() == null ? null : review.result().name();
    }

    private static Integer reviewScore(ReviewSummary review) {
        return review == null ? null : review.score();
    }

    private static boolean stuck(SubTaskView view) {
        return view.status() == SubTaskStatus.BLOCKED
                || view.status() == SubTaskStatus.DEAD_LETTER
                || view.status() == SubTaskStatus.PAUSED
                || view.status() == SubTaskStatus.RESTRUCTURING
                || view.status() == SubTaskStatus.AWAITING_DERIVED;
    }

    private static String specSource(RequirementSpec spec, PlanSnapshot snapshot) {
        if (spec != null && spec.source() != null) {
            return spec.source().name();
        }
        return snapshot == null ? null : snapshot.specSource();
    }
}
