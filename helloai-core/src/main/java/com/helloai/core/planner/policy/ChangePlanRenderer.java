package com.helloai.core.planner.policy;

import java.util.List;

/**
 * Plan（ChangePlan）→ 拆解 Prompt 的方案段（`RT-5`）。
 *
 * <p>只做摘要展示；没有 evidenceRef 的技术断言显式标「未知 / 待查」，避免被下游当作事实。</p>
 */
public final class ChangePlanRenderer {

    /** Prompt 内方案段上限，防止 LLM 方案把上下文撑爆。 */
    public static final int MAX_CHARS = 6000;

    private ChangePlanRenderer() {
    }

    public static String render(ChangePlan plan) {
        if (plan == null) {
            return "（无方案层）";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("- 目标：").append(orEmpty(plan.goal())).append('\n');
        appendStrings(sb, "非目标（不得写成任务目标）", plan.nonGoals());
        sb.append("- 方案：").append(orEmpty(plan.approach())).append('\n');
        appendModules(sb, plan.impactedModules());
        appendContractChanges(sb, plan.contractChanges());
        appendRisks(sb, plan.risks());
        if (plan.verificationStrategy() != null && !plan.verificationStrategy().isBlank()) {
            sb.append("- 验证策略：").append(plan.verificationStrategy()).append('\n');
        }
        appendOpenDecisions(sb, plan.openDecisions());
        String text = sb.toString().trim();
        return text.length() <= MAX_CHARS ? text : text.substring(0, MAX_CHARS) + "\n…（方案摘要已截断）";
    }

    private static void appendStrings(StringBuilder sb, String label, List<String> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        sb.append("- ").append(label).append("：\n");
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                sb.append("  - ").append(value).append('\n');
            }
        }
    }

    private static void appendModules(StringBuilder sb, List<ChangePlan.ImpactedModule> modules) {
        if (modules == null || modules.isEmpty()) {
            return;
        }
        sb.append("- 影响面：\n");
        for (ChangePlan.ImpactedModule module : modules) {
            sb.append("  - ").append(orEmpty(module.name()))
                    .append("：").append(orEmpty(module.impact()))
                    .append(evidenceSuffix(module.evidenceRef())).append('\n');
        }
    }

    private static void appendContractChanges(StringBuilder sb, List<ChangePlan.ContractChange> changes) {
        if (changes == null || changes.isEmpty()) {
            return;
        }
        sb.append("- 契约变更：\n");
        for (ChangePlan.ContractChange change : changes) {
            sb.append("  - [").append(orEmpty(change.kind())).append("] ")
                    .append(orEmpty(change.description()))
                    .append(evidenceSuffix(change.evidenceRef())).append('\n');
        }
    }

    private static void appendRisks(StringBuilder sb, List<ChangePlan.Risk> risks) {
        if (risks == null || risks.isEmpty()) {
            return;
        }
        sb.append("- 风险 / 前提：\n");
        for (ChangePlan.Risk risk : risks) {
            sb.append("  - ").append(orEmpty(risk.description()));
            if (risk.mitigation() != null && !risk.mitigation().isBlank()) {
                sb.append("（缓解：").append(risk.mitigation()).append("）");
            }
            sb.append(evidenceSuffix(risk.evidenceRef())).append('\n');
        }
    }

    private static void appendOpenDecisions(StringBuilder sb, List<ChangePlan.OpenDecision> decisions) {
        if (decisions == null || decisions.isEmpty()) {
            return;
        }
        sb.append("- 未决项（不得静默假设）：\n");
        for (ChangePlan.OpenDecision decision : decisions) {
            sb.append("  - ").append(orEmpty(decision.question()))
                    .append("（影响：").append(orEmpty(decision.impact())).append("）");
            if (decision.requirementRef() != null && !decision.requirementRef().isBlank()) {
                sb.append(" [").append(decision.requirementRef()).append("]");
            }
            sb.append('\n');
        }
    }

    private static String evidenceSuffix(String evidenceRef) {
        if (evidenceRef == null || evidenceRef.isBlank()) {
            return "（未知 / 待查）";
        }
        return "（证据：" + evidenceRef + "）";
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
