package com.helloai.core.planner.port;

import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.planner.policy.ChangePlan;
import com.helloai.core.planner.policy.PlanSnapshot;

import java.util.List;

/**
 * `RT-8` 草案评审只读投影：Plan 摘要 + 需求覆盖 + PlanCheck findings。
 *
 * <p>这里只返回可读结论与 ID，不返回 EvidencePack 原文件内容 / 密钥 / 凭据。
 * 证据仅以 {@link PlanSnapshot.Evidence} 的 baseSha / status / missing 摘要形式出现；
 * 覆盖矩阵使用 {@code R-xxx} / {@code AC-xxx} 稳定 ID，与 drafts 的 context 同源。</p>
 */
public record PlanReviewView(
        Long taskId,
        String specSource,
        Integer planVersion,
        ChangePlan plan,
        PlanSnapshot.Evidence evidence,
        Coverage coverage,
        List<PendingDecision> pendingDecisions,
        List<DraftGateChecker.Finding> findings) {

    public PlanReviewView {
        pendingDecisions = pendingDecisions == null ? List.of() : List.copyOf(pendingDecisions);
        findings = findings == null ? List.of() : List.copyOf(findings);
    }

    /**
     * 需求覆盖矩阵 / 缺口；只有 FINAL 需求包才返回非 null（RAW / 存量任务不展示覆盖承诺）。
     */
    public record Coverage(
            String goal,
            List<Target> targets,
            List<String> uncoveredIds,
            List<TaskGap> unattributedTasks,
            List<String> invalidCoverIds,
            List<OpenQuestion> openQuestions,
            int totalTargets,
            int coveredTargets) {

        public Coverage {
            targets = targets == null ? List.of() : List.copyOf(targets);
            uncoveredIds = uncoveredIds == null ? List.of() : List.copyOf(uncoveredIds);
            unattributedTasks = unattributedTasks == null ? List.of() : List.copyOf(unattributedTasks);
            invalidCoverIds = invalidCoverIds == null ? List.of() : List.copyOf(invalidCoverIds);
            openQuestions = openQuestions == null ? List.of() : List.copyOf(openQuestions);
        }
    }

    /** 单条覆盖目标：`taskRefs` 为认领该 ID 的草案 code（稳定位置身份）。 */
    public record Target(String id, String text, List<String> taskRefs, boolean covered) {
        public Target {
            taskRefs = taskRefs == null ? List.of() : List.copyOf(taskRefs);
        }
    }

    /** 没有 covers 也没有 enablingReason 的草案；title 供页面直接显示，不要求调用方再 join。 */
    public record TaskGap(String draftRef, String title) {
    }

    /** 需求规格中的开放问题（`UNK-xxx`），与 Plan.openDecisions / 任务 uncertainties 互为归属信息。 */
    public record OpenQuestion(String id, String text) {
    }

    /**
     * 当前仍阻断确认、可由用户拍板或显式接受的未决项。
     *
     * <p>归属信息来自 Plan.openDecisions / 任务 uncertainties；接受口径与
     * PlanCheckEvaluator 的 {@code accepted} 判定相同，不另造第二套规则。</p>
     */
    public record PendingDecision(String requirementRef, String requirementText,
                                  String planQuestion, boolean highImpact) {
    }
}
