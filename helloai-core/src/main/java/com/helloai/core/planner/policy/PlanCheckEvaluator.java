package com.helloai.core.planner.policy;

import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.UncertaintyImpact;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.agent.runtime.recon.EvidencePack;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.UncertaintyView;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * `RT-7` PlanCheck：在既有 G1~G4 之外补「需求覆盖 / 边界 / 证据 / 未决项」，并编排
 * 第 4 版 `G5_*` 形态规则。
 *
 * <p>这里全部是确定性 / 有限启发式判定，不调用 LLM；语义结论只 warn。高影响未决项的
 * block 依据是「需求 UNK 在既有全部归属位置都没有被用户决策 / 假设接受」这一确定性事实，
 * 模型自报的 impact 只用于把未闭环项标为高影响提示，不单独构成唯一阻断依据。</p>
 */
public final class PlanCheckEvaluator {

    private static final Pattern TECHNICAL_TEXT = Pattern.compile(
            "表结构|建表|数据库表|表字段|字段|列定义|接口|API|路由|Controller|Mapper|Entity|DTO|DDL|迁移|migration|"
                    + "pom\\.xml|package\\.json|数据库|SQL|测试命令|构建|依赖|框架|Redis|Kafka|MyBatis|Spring|Vue|React",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> NEGATIVE_WORDS = List.of("不得", "禁止", "不允许", "避免", "不能", "防止");

    private PlanCheckEvaluator() {
    }

    public static List<DraftGateChecker.Finding> evaluate(List<SubTaskView> drafts, PlanCheckContext context) {
        if (context == null || context.requirementSpec() == null
                || context.requirementSpec().source() != RequirementSpec.Source.FINAL) {
            return List.of();
        }
        List<SubTaskView> views = drafts == null ? List.of() : drafts;
        RequirementSpec spec = context.requirementSpec();
        List<DraftGateChecker.Finding> findings = new ArrayList<>();
        coverage(views, spec, findings);
        boundaries(views, spec, findings);
        evidence(views, context, findings);
        unknowns(views, spec, context.changePlan(), findings);
        findings.addAll(PlanShapeLinter.lint(views, context));
        return List.copyOf(findings);
    }

    // ── 覆盖 ────────────────────────────────────────────────────────

    private static void coverage(List<SubTaskView> drafts, RequirementSpec spec,
                                 List<DraftGateChecker.Finding> findings) {
        List<RequirementCoverage.TaskCoverage> tasks = new ArrayList<>();
        for (SubTaskView draft : drafts) {
            tasks.add(new RequirementCoverage.TaskCoverage(refOf(draft), covers(draft), enablingReason(draft)));
        }
        RequirementCoverage.Result result = RequirementCoverage.evaluate(spec, tasks);
        for (String id : result.uncoveredRequirementIds()) {
            findings.add(planFinding(DraftGateChecker.G3A_COVERAGE_GAP, DraftGateChecker.SEVERITY_WARN,
                    null, "covers", "需求 " + id + " 未被任何子任务 covers 覆盖"));
        }
        for (String taskKey : result.tasksWithoutCoverage()) {
            findings.add(planFinding(DraftGateChecker.G3A_TASK_UNATTRIBUTED, DraftGateChecker.SEVERITY_WARN,
                    taskKey, "covers", "草案 " + taskKey + " 既没有 covers，也没有 enablingReason"));
        }
        Set<String> valid = new LinkedHashSet<>(spec.coverTargets());
        for (SubTaskView draft : drafts) {
            for (String cover : covers(draft)) {
                if (!valid.contains(cover)) {
                    findings.add(planFinding(DraftGateChecker.G3A_COVER_ID_UNKNOWN,
                            DraftGateChecker.SEVERITY_WARN, refOf(draft), "covers",
                            "covers 引用了当前需求规格不存在的 ID: " + cover));
                }
            }
        }
    }

    // ── 边界 / 约束 ─────────────────────────────────────────────────

    private static void boundaries(List<SubTaskView> drafts, RequirementSpec spec,
                                   List<DraftGateChecker.Finding> findings) {
        for (RequirementSpec.RequirementItem item : spec.outOfScope()) {
            String needle = normalize(item.text());
            if (needle.isEmpty()) {
                continue;
            }
            for (SubTaskView draft : drafts) {
                String scopeText = normalize(orEmpty(draft.title()) + " " + orEmpty(draft.content())
                        + " " + orEmpty(draft.deliverable()));
                if (scopeText.contains(needle)) {
                    findings.add(planFinding(DraftGateChecker.G6_OOS_LEAK, DraftGateChecker.SEVERITY_WARN,
                            refOf(draft), "outOfScope", "排除项 [" + item.id() + "] 进入任务目标 / 范围 / 交付物: "
                                    + item.text()));
                }
            }
        }
        for (RequirementSpec.RequirementItem item : spec.antiGoals()) {
            String needle = normalize(item.text());
            boolean covered = needle.isEmpty() || drafts.stream().anyMatch(draft ->
                    hasNegativeAcceptance(draft, needle));
            if (!covered) {
                findings.add(planFinding(DraftGateChecker.G6_ANTI_GOAL_UNCOVERED,
                        DraftGateChecker.SEVERITY_WARN, null, "antiGoals",
                        "反目标 [" + item.id() + "] 未找到对应的否定验收判据: " + item.text()));
            }
        }
        for (RequirementSpec.DecisionItem decision : spec.decisions()) {
            String topic = normalize(decision.topic());
            String choice = normalize(decision.choice());
            boolean inherited = (topic.isEmpty() && choice.isEmpty()) || drafts.stream().anyMatch(draft -> {
                String text = normalize(taskText(draft));
                return matches(topic, text) || matches(choice, text);
            });
            if (!inherited) {
                findings.add(planFinding(DraftGateChecker.G6_DECISION_NOT_INHERITED,
                        DraftGateChecker.SEVERITY_WARN, null, "decisions",
                        "已定决策 [" + decision.id() + "] 未被任何任务继承: "
                                + orEmpty(decision.topic()) + " → " + orEmpty(decision.choice())));
            }
        }
    }

    private static boolean hasNegativeAcceptance(SubTaskView draft, String needle) {
        String acceptance = normalize(orEmpty(draft.acceptance()));
        if (!acceptance.contains(needle)) {
            return false;
        }
        return NEGATIVE_WORDS.stream().anyMatch(acceptance::contains);
    }

    // ── 证据 ─────────────────────────────────────────────────────────

    private static void evidence(List<SubTaskView> drafts, PlanCheckContext context,
                                 List<DraftGateChecker.Finding> findings) {
        EvidencePack pack = context.evidencePack();
        Set<String> validRefs = pack == null ? null : new LinkedHashSet<>(pack.allEvidenceRefs());
        for (SubTaskView draft : drafts) {
            List<String> refs = evidenceRefs(draft);
            if (validRefs != null) {
                for (String ref : refs) {
                    if (!validRefs.contains(ref)) {
                        findings.add(planFinding(DraftGateChecker.G6_EVIDENCE_REF_UNKNOWN,
                                DraftGateChecker.SEVERITY_WARN, refOf(draft), "evidenceRefs",
                                "evidenceRefs 引用了当前 EvidencePack 不存在的证据: " + ref));
                    }
                }
            }
            if (context.gitRepo() && refs.isEmpty() && looksTechnical(draft)) {
                findings.add(planFinding(DraftGateChecker.G6_EVIDENCE_MISSING,
                        DraftGateChecker.SEVERITY_WARN, refOf(draft), "evidenceRefs",
                        "GIT 任务包含技术断言但 evidenceRefs 为空；请补证据或在文本中标「未知 / 待查」"));
            }
        }
    }

    private static boolean looksTechnical(SubTaskView draft) {
        String text = taskText(draft) + " " + orEmpty(draft.acceptance());
        return TECHNICAL_TEXT.matcher(text).find();
    }

    // ── 未决项 ───────────────────────────────────────────────────────

    /** 单条未决项的归属 / 接受 / 高影响状态；供 PlanCheck 与方案审阅页共用同一判定。 */
    public record UnknownStatus(String id, String text, boolean owner, boolean accepted,
                                boolean highImpact, String planQuestion) {
    }

    /** 计算需求包每条 openQuestion 的当前状态；不落库、不改变规划输入。 */
    public static List<UnknownStatus> assessUnknowns(RequirementSpec spec, ChangePlan plan,
                                                     List<SubTaskView> drafts) {
        if (spec == null || spec.source() != RequirementSpec.Source.FINAL) {
            return List.of();
        }
        List<SubTaskView> safeDrafts = drafts == null ? List.of() : drafts;
        List<UnknownStatus> statuses = new ArrayList<>();
        for (RequirementSpec.RequirementItem unknown : spec.openQuestions()) {
            if (unknown == null) {
                continue;
            }
            String needle = normalize(unknown.text());
            boolean accepted = spec.acceptsUnknown(unknown);
            boolean owner = accepted;
            boolean highImpact = false;
            String planQuestion = null;

            if (plan != null && plan.openDecisions() != null) {
                for (ChangePlan.OpenDecision decision : plan.openDecisions()) {
                    if (ownerByRefOrText(unknown, decision.requirementRef(), decision.question())) {
                        owner = true;
                        highImpact |= isHigh(decision.impact());
                        if (planQuestion == null && decision.question() != null
                                && !decision.question().isBlank()) {
                            planQuestion = decision.question();
                        }
                    }
                }
            }
            for (SubTaskView draft : safeDrafts) {
                if (draft.uncertainties() == null) {
                    continue;
                }
                for (UncertaintyView uncertainty : draft.uncertainties()) {
                    if (uncertainty != null && matches(needle, normalize(uncertainty.note()))) {
                        owner = true;
                        highImpact |= isHigh(uncertainty.impact());
                    }
                }
            }
            statuses.add(new UnknownStatus(unknown.id(), unknown.text(), owner, accepted,
                    highImpact, planQuestion));
        }
        return List.copyOf(statuses);
    }

    private static void unknowns(List<SubTaskView> drafts, RequirementSpec spec, ChangePlan plan,
                                 List<DraftGateChecker.Finding> findings) {
        for (UnknownStatus status : assessUnknowns(spec, plan, drafts)) {
            if (!status.owner()) {
                findings.add(planFinding(DraftGateChecker.G6_UNK_UNOWNED, DraftGateChecker.SEVERITY_BLOCK,
                        null, "openQuestions", "未决项 [" + status.id() + "] 没有归属到 Plan.openDecisions / "
                                + "任务 uncertainties / decisions: " + status.text()));
            } else if (!status.accepted() && status.highImpact()) {
                findings.add(planFinding(DraftGateChecker.G6_UNK_HIGH_IMPACT,
                        DraftGateChecker.SEVERITY_BLOCK, null, "openQuestions",
                        "高影响未决项 [" + status.id() + "] 未被用户决策或显式假设接受: " + status.text()));
            } else if (!status.accepted()) {
                findings.add(planFinding(DraftGateChecker.G6_UNK_UNRESOLVED,
                        DraftGateChecker.SEVERITY_WARN, null, "openQuestions",
                        "未决项 [" + status.id() + "] 仍停留在 Plan.openDecisions / 任务 uncertainties: "
                                + status.text()));
            }
        }
    }

    private static boolean ownerByRefOrText(RequirementSpec.RequirementItem unknown,
                                            String requirementRef, String question) {
        if (requirementRef != null && requirementRef.trim().equalsIgnoreCase(unknown.id())) {
            return true;
        }
        return matches(normalize(unknown.text()), normalize(question));
    }

    private static boolean matches(String needle, String haystack) {
        if (needle.isEmpty() || haystack.isEmpty()) {
            return false;
        }
        return haystack.contains(needle) || needle.contains(haystack);
    }

    private static boolean isHigh(String impact) {
        return UncertaintyImpact.parse(impact) == UncertaintyImpact.HIGH;
    }

    // ── 读取 / 输出辅助 ─────────────────────────────────────────────

    private static List<String> covers(SubTaskView draft) {
        return strings(draft.context() == null ? null : draft.context().get(SubTaskContextKeys.COVERS));
    }

    private static String enablingReason(SubTaskView draft) {
        if (draft.context() == null) {
            return null;
        }
        Object raw = draft.context().get(SubTaskContextKeys.ENABLING_REASON);
        return raw == null ? null : String.valueOf(raw);
    }

    private static List<String> evidenceRefs(SubTaskView draft) {
        return strings(draft.context() == null ? null : draft.context().get(SubTaskContextKeys.EVIDENCE_REFS));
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

    private static String taskText(SubTaskView draft) {
        return orEmpty(draft.title()) + " " + orEmpty(draft.content()) + " "
                + orEmpty(draft.deliverable()) + " " + orEmpty(draft.acceptance()) + " "
                + orEmpty(draft.constraints());
    }

    private static String refOf(SubTaskView draft) {
        return draft.draftCode() != null && !draft.draftCode().isBlank()
                ? draft.draftCode() : String.valueOf(draft.id());
    }

    private static DraftGateChecker.Finding planFinding(String ruleId, String severity, String draftRef,
                                                        String subject, String evidence) {
        return new DraftGateChecker.Finding(DraftGateChecker.GATE_PLAN_CHECK, ruleId, severity,
                draftRef, subject, evidence, DraftGateChecker.FIX_B,
                DraftGateChecker.DISPOSITION_OPEN, DraftGateChecker.RULE_VERSION);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.replaceAll("[\\s\\p{Punct}，。；：、！？（）【】《》“”‘’·—…]", "")
                .toLowerCase(Locale.ROOT);
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
