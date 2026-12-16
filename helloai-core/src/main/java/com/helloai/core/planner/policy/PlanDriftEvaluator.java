package com.helloai.core.planner.policy;

import com.helloai.common.constant.ReviewResult;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.planner.port.ProgressLedgerView.PlanDriftSignal;
import com.helloai.core.task.port.ReviewSummary;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.TaskView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * `RT-9` 计划漂移候选评估：只做确定性 / 可解释的投影，不自动创建派生任务。
 *
 * <p>覆盖已有数据可判定的信号：baseSha 前进、Plan 版本与任务引用不一致、需求包相对
 * 需求规格快照变化、执行期已进入重构、最新验收被驳回。语义型根因（「方案不成立」还是
 * 「执行质量」）仍需人判断；确认后走既有 `ADR-008` 派生 / 重构入口，不静默改写任务。</p>
 */
public final class PlanDriftEvaluator {

    public static final String BASE_SHA_CHANGED = "BASE_SHA_CHANGED";
    public static final String PLAN_VERSION_CHANGED = "PLAN_VERSION_CHANGED";
    public static final String REQUIREMENT_SPEC_CHANGED = "REQUIREMENT_SPEC_CHANGED";
    public static final String RESTRUCTURE_IN_PROGRESS = "RESTRUCTURE_IN_PROGRESS";
    public static final String REVIEW_REJECTED = "REVIEW_REJECTED";

    private PlanDriftEvaluator() {
    }

    public static List<PlanDriftSignal> evaluate(TaskView task,
                                                 RequirementSpec spec,
                                                 PlanSnapshot snapshot,
                                                 List<SubTaskView> subTasks,
                                                 Map<Long, ReviewSummary> reviews) {
        if (task == null) {
            return List.of();
        }
        List<PlanDriftSignal> signals = new ArrayList<>();
        String plannedBase = snapshot == null || snapshot.evidence() == null
                ? null : blankToNull(snapshot.evidence().baseSha());
        String currentBase = blankToNull(RepoDeclaration.fromContext(task.context()).baseSha());
        if (plannedBase != null && currentBase != null && !plannedBase.equals(currentBase)) {
            signals.add(new PlanDriftSignal(BASE_SHA_CHANGED,
                    "Plan 证据基线为 " + shortSha(plannedBase) + "，任务当前声明基线为 "
                            + shortSha(currentBase) + "；请确认是否走既有派生 / 重构"));
        }

        List<SubTaskView> views = subTasks == null ? List.of() : subTasks;
        if (snapshot != null && snapshot.planVersion() > 0) {
            List<String> mismatched = new ArrayList<>();
            for (SubTaskView view : views) {
                Integer version = planVersionOf(view.context());
                if (version != null && version != snapshot.planVersion()) {
                    mismatched.add(view.title() == null ? String.valueOf(view.id()) : view.title());
                }
            }
            if (!mismatched.isEmpty()) {
                signals.add(new PlanDriftSignal(PLAN_VERSION_CHANGED,
                        "任务当前 Plan 版本为 v" + snapshot.planVersion()
                                + "，以下任务仍引用旧版本：" + String.join("、", mismatched)));
            }
        }

        if (spec != null && spec.source() == RequirementSpec.Source.FINAL
                && (task.depth() == null || task.depth() == 0)
                && requirementPackagePresent(task.context())) {
            RequirementSpec latest = RequirementSpec.fromPackage(
                    RequirementPackageParser.fromContext(task.context()), task.title(), task.description());
            if (!latest.equals(spec)) {
                signals.add(new PlanDriftSignal(REQUIREMENT_SPEC_CHANGED,
                        "需求包相对当前需求规格快照已变化；旧任务覆盖结论需重新检查，走既有重拆 / 派生入口"));
            }
        }

        List<String> rejected = new ArrayList<>();
        List<String> restructuring = new ArrayList<>();
        for (SubTaskView view : views) {
            if (view.status() == SubTaskStatus.RESTRUCTURING
                    || view.status() == SubTaskStatus.AWAITING_DERIVED) {
                restructuring.add(view.title() == null ? String.valueOf(view.id()) : view.title());
            }
            ReviewSummary review = reviews == null || view.id() == null ? null : reviews.get(view.id());
            if (review != null && review.result() == ReviewResult.REJECTED) {
                rejected.add(view.title() == null ? String.valueOf(view.id()) : view.title());
            }
        }
        if (!restructuring.isEmpty()) {
            signals.add(new PlanDriftSignal(RESTRUCTURE_IN_PROGRESS,
                    "以下任务已进入既有重构 / 派生等待态：" + String.join("、", restructuring)));
        }
        if (!rejected.isEmpty()) {
            signals.add(new PlanDriftSignal(REVIEW_REJECTED,
                    "以下任务最新验收未通过：" + String.join("、", rejected)
                            + "；请人工判断根因是否方案不成立，再决定是否走既有重构入口"));
        }
        return List.copyOf(signals);
    }

    private static Integer planVersionOf(Map<String, Object> context) {
        if (context == null || !(context.get(SubTaskContextKeys.PLAN_REFS) instanceof Map<?, ?> refs)) {
            return null;
        }
        Object raw = refs.get("planVersion");
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw instanceof CharSequence text && !text.toString().isBlank()) {
            try {
                return Integer.parseInt(text.toString().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean requirementPackagePresent(Map<String, Object> context) {
        if (context == null) {
            return false;
        }
        Object raw = context.get(com.helloai.common.constant.TaskContextKeys.REQUIREMENT_PACKAGE);
        return raw instanceof Map<?, ?> map && !map.isEmpty();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String shortSha(String sha) {
        String value = sha.toLowerCase(Locale.ROOT);
        return value.length() > 12 ? value.substring(0, 12) : value;
    }
}
