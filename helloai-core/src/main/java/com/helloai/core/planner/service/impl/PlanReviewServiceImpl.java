package com.helloai.core.planner.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.planner.port.PlanDraftView;
import com.helloai.core.planner.port.PlanReviewView;
import com.helloai.core.planner.policy.ChangePlan;
import com.helloai.core.planner.policy.PlanCheckEvaluator;
import com.helloai.core.planner.policy.PlanSnapshot;
import com.helloai.core.planner.policy.RequirementCoverage;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.planner.service.PlanDraftService;
import com.helloai.core.planner.service.PlanReviewService;
import com.helloai.core.planner.support.PlanCheckContextProvider;
import com.helloai.core.planner.support.PlanDraftViewMapper;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.service.TaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * `RT-8` 只读投影实现：把规划输入区快照与暂存区草案汇聚成草案页可直接展示的摘要。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlanReviewServiceImpl implements PlanReviewService {

    private final TaskService taskService;
    private final PlanDraftService planDraftService;
    private final PlanCheckContextProvider planCheckContextProvider;

    @Override
    public PlanReviewView getByTaskId(Long taskId) {
        if (taskId == null) {
            throw new BizException(400, "任务不存在: null");
        }
        TaskView task = taskService.getView(taskId);
        if (task == null) {
            throw new BizException(400, "任务不存在: " + taskId);
        }
        List<PlanDraftView> drafts = planDraftService.listByTask(taskId);
        RequirementSpec spec = planCheckContextProvider.requirementSpecOf(task);
        PlanSnapshot snapshot = planCheckContextProvider.planSnapshotOf(task);
        List<SubTaskView> views = PlanDraftViewMapper.toSubTaskViews(drafts);
        return new PlanReviewView(
                taskId,
                specSource(spec, snapshot),
                snapshot == null ? null : snapshot.planVersion(),
                snapshot == null ? null : snapshot.plan(),
                snapshot == null ? null : snapshot.evidence(),
                coverage(spec, drafts),
                pendingDecisions(spec, snapshot == null ? null : snapshot.plan(), views),
                findings(drafts));
    }

    private static List<PlanReviewView.PendingDecision> pendingDecisions(
            RequirementSpec spec, ChangePlan plan,
            List<SubTaskView> views) {
        if (spec == null || spec.source() != RequirementSpec.Source.FINAL) {
            return List.of();
        }
        List<PlanReviewView.PendingDecision> pending = new ArrayList<>();
        for (PlanCheckEvaluator.UnknownStatus status
                : PlanCheckEvaluator.assessUnknowns(spec, plan, views)) {
            if (status.accepted()) {
                continue;
            }
            if (!status.owner() || status.highImpact()) {
                pending.add(new PlanReviewView.PendingDecision(status.id(), status.text(),
                        status.planQuestion(), status.highImpact()));
            }
        }
        return List.copyOf(pending);
    }

    private static String specSource(RequirementSpec spec, PlanSnapshot snapshot) {
        if (spec != null && spec.source() != null) {
            return spec.source().name();
        }
        return snapshot == null ? null : snapshot.specSource();
    }

    private static PlanReviewView.Coverage coverage(RequirementSpec spec, List<PlanDraftView> drafts) {
        if (spec == null || spec.source() != RequirementSpec.Source.FINAL) {
            return null;
        }
        Map<String, String> targetText = new LinkedHashMap<>();
        for (RequirementSpec.RequirementItem item : spec.requirements()) {
            targetText.put(item.id(), item.text());
        }
        for (RequirementSpec.RequirementItem item : spec.acceptanceCriteria()) {
            targetText.put(item.id(), item.text());
        }
        Map<String, PlanDraftView> byRef = new LinkedHashMap<>();
        List<RequirementCoverage.TaskCoverage> taskCoverages = new ArrayList<>();
        for (PlanDraftView draft : drafts) {
            String ref = draftRef(draft);
            byRef.put(ref, draft);
            Map<String, Object> context = draft.context() == null ? Map.of() : draft.context();
            taskCoverages.add(new RequirementCoverage.TaskCoverage(ref,
                    strings(context.get(SubTaskContextKeys.COVERS)),
                    text(context.get(SubTaskContextKeys.ENABLING_REASON))));
        }
        RequirementCoverage.Result result = RequirementCoverage.evaluate(spec, taskCoverages);
        List<PlanReviewView.Target> targets = new ArrayList<>();
        for (String id : spec.coverTargets()) {
            List<String> refs = result.coveredByRequirement().getOrDefault(id, List.of());
            targets.add(new PlanReviewView.Target(id, targetText.get(id), refs, !refs.isEmpty()));
        }
        List<PlanReviewView.TaskGap> gaps = new ArrayList<>();
        for (String ref : result.tasksWithoutCoverage()) {
            PlanDraftView draft = byRef.get(ref);
            gaps.add(new PlanReviewView.TaskGap(ref, draft == null ? null : draft.title()));
        }
        List<PlanReviewView.OpenQuestion> openQuestions = new ArrayList<>();
        for (RequirementSpec.RequirementItem item : spec.openQuestions()) {
            openQuestions.add(new PlanReviewView.OpenQuestion(item.id(), item.text()));
        }
        int covered = (int) targets.stream().filter(PlanReviewView.Target::covered).count();
        return new PlanReviewView.Coverage(spec.goal(), targets, result.uncoveredRequirementIds(), gaps,
                result.invalidIds(), openQuestions, targets.size(), covered);
    }

    private static List<DraftGateChecker.Finding> findings(List<PlanDraftView> drafts) {
        List<DraftGateChecker.Finding> findings = new ArrayList<>();
        for (PlanDraftView draft : drafts) {
            if (draft.context() == null) {
                continue;
            }
            findings.addAll(DraftGateChecker.findingsOf(
                    draft.context().get(SubTaskContextKeys.GATE_FINDINGS)));
        }
        return List.copyOf(findings);
    }

    private static String draftRef(PlanDraftView draft) {
        return draft.code() != null && !draft.code().isBlank()
                ? draft.code() : String.valueOf(draft.id());
    }

    private static List<String> strings(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof CharSequence chars && !chars.toString().isBlank()) {
                values.add(chars.toString().trim());
            }
        }
        return List.copyOf(values);
    }

    private static String text(Object raw) {
        if (raw == null) {
            return null;
        }
        return raw instanceof CharSequence chars ? chars.toString() : String.valueOf(raw);
    }
}
