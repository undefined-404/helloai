package com.helloai.core.planner.policy;

import java.util.List;

/**
 * 需求规格的拆解 Prompt 渲染（`{{REQUIREMENT_PACKAGE}}`，`RT-2`）。
 *
 * <p>标签与既有 {@link RequirementPackageParser#render(RequirementPackage)} 保持一致；
 * 区别是每个可引用条目带稳定 ID（`[R-001]` / `[AC-001]` / ...），供任务 `covers`
 * 机械对齐。只有 FINAL 规格走本渲染；RAW / 空需求包仍用旧占位文案，保持既有行为。</p>
 */
public final class RequirementSpecRenderer {

    private RequirementSpecRenderer() {
    }

    public static String render(RequirementSpec spec) {
        if (spec == null || spec.source() != RequirementSpec.Source.FINAL) {
            return RequirementPackageParser.render(RequirementPackage.EMPTY);
        }
        StringBuilder sb = new StringBuilder();
        if (!isBlank(spec.goal())) {
            sb.append("- 目标：").append(spec.goal()).append('\n');
        }
        appendItems(sb, "范围", spec.requirements());
        appendItems(sb, "明确不做（outOfScope）", spec.outOfScope());
        appendItems(sb, "反目标（antiGoals：做了也算失败）", spec.antiGoals());
        appendApproaches(sb, spec.approaches(), spec.selectedApproach());
        appendDecisions(sb, spec.decisions());
        appendItems(sb, "任务级验收标准（acceptanceCriteria）", spec.acceptanceCriteria());
        appendItems(sb, "关键假设（推断项，须标注）", spec.assumptions());
        // PlanCheck 接受口径同源：用户已决策/显式假设接受的 UNK 不再作为待确认事项注入 Planner。
        List<RequirementSpec.RequirementItem> unresolved = spec.openQuestions().stream()
                .filter(item -> !spec.acceptsUnknown(item))
                .toList();
        appendItems(sb, "待确认事项（openQuestions）", unresolved);
        return sb.toString().trim();
    }

    private static void appendItems(StringBuilder sb, String label,
                                     List<RequirementSpec.RequirementItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        sb.append("- ").append(label).append("：\n");
        for (RequirementSpec.RequirementItem item : items) {
            if (item == null || isBlank(item.id()) || isBlank(item.text())) {
                continue;
            }
            sb.append("  - [").append(item.id()).append("] ").append(item.text()).append('\n');
        }
    }

    private static void appendApproaches(StringBuilder sb, List<RequirementSpec.ApproachItem> approaches,
                                         RequirementSpec.SelectedApproach selected) {
        if (approaches == null || approaches.isEmpty()) {
            return;
        }
        sb.append("- 候选方案：\n");
        for (RequirementSpec.ApproachItem approach : approaches) {
            sb.append("  - [").append(approach.id()).append("] ")
                    .append(approach.name());
            if (!isBlank(approach.summary())) {
                sb.append("：").append(approach.summary());
            }
            if (approach.tradeoffs() != null && !approach.tradeoffs().isEmpty()) {
                sb.append("（取舍：").append(String.join("；", approach.tradeoffs())).append("）");
            }
            sb.append('\n');
        }
        if (selected != null && (!isBlank(selected.id())
                || RequirementPackage.SOURCE_USER_CUSTOM.equals(selected.source()))) {
            String label = isBlank(selected.id()) ? "自定义" : "[" + selected.id() + "]";
            sb.append("- 已选方案：").append(label)
                    .append("（").append(sourceLabel(selected.source())).append("）");
            if (!isBlank(selected.reason())) {
                sb.append("；理由：").append(selected.reason());
            }
            sb.append('\n');
        }
    }

    private static void appendDecisions(StringBuilder sb, List<RequirementSpec.DecisionItem> decisions) {
        if (decisions == null || decisions.isEmpty()) {
            return;
        }
        sb.append("- 已定决策：\n");
        for (RequirementSpec.DecisionItem decision : decisions) {
            if (decision == null || isBlank(decision.id())) {
                continue;
            }
            sb.append("  - [").append(decision.id()).append("] ")
                    .append(decision.topic()).append(" → ").append(decision.choice());
            if (!isBlank(decision.reason())) {
                sb.append("（理由：").append(decision.reason()).append("）");
            }
            sb.append('\n');
        }
    }

    private static String sourceLabel(String source) {
        if (RequirementPackage.SOURCE_USER_SELECTED.equals(source)) {
            return "用户选择";
        }
        if (RequirementPackage.SOURCE_USER_CUSTOM.equals(source)) {
            return "用户自定义";
        }
        return "推断，可否决";
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
