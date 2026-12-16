package com.helloai.core.planner.policy;

import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.UncertaintyView;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * `RT-7` / 第 4 版 §3.6：`G5_*` 六条形态规则（首版全部 warn，只展示不拦确认）。
 *
 * <p>只在 GIT + BUILD 的 FINAL 新链上产出，全部判定确定性 / 启发式，不调用 LLM；同类任务
 * 的“是否真的交付、是否真的覆盖需求”留给语义审查，不在这里假装判断。</p>
 */
public final class PlanShapeLinter {

    private static final Pattern DOC_DELIVERABLE =
            Pattern.compile("文档|说明|清单|报告|契约|方案|手册|指南|readme", Pattern.CASE_INSENSITIVE);
    private static final Pattern STATIC_ACCEPTANCE =
            Pattern.compile("存在|出现|包含|关键字|grep|文件数|实体类|类文件|文件存在|≥\\s*\\d+\\s*个文件");
    private static final List<String> PARALLEL_HINTS = List.of(
            "并行", "独立执行者", "多服务", "跨服务", "服务间", "多模块", "多组件", "前后端");

    private PlanShapeLinter() {
    }

    public static List<DraftGateChecker.Finding> lint(List<SubTaskView> drafts, PlanCheckContext context) {
        if (context == null || drafts == null || drafts.isEmpty()
                || !context.gitRepo() || context.archetype() != TaskArchetype.BUILD
                || context.requirementSpec() == null
                || context.requirementSpec().source() != RequirementSpec.Source.FINAL) {
            return List.of();
        }
        List<DraftGateChecker.Finding> findings = new ArrayList<>();
        pureDocDraft(drafts, findings);
        overSplit(drafts, context, findings);
        contractUnnecessary(drafts, context, findings);
        staticAcceptance(drafts, findings);
        duplicateUncertainty(drafts, findings);
        inlineConstraintCopy(drafts, findings);
        return List.copyOf(findings);
    }

    private static void pureDocDraft(List<SubTaskView> drafts, List<DraftGateChecker.Finding> findings) {
        for (SubTaskView draft : drafts) {
            if (isContract(draft) || hasFileScope(draft)) {
                continue;
            }
            AcceptanceKind kind = acceptanceKind(draft);
            boolean docKind = kind == AcceptanceKind.STRUCTURAL
                    || kind == AcceptanceKind.REVIEWED || kind == AcceptanceKind.ATTESTED;
            String deliverable = orEmpty(draft.deliverable());
            if (!docKind && !DOC_DELIVERABLE.matcher(deliverable).find()) {
                continue;
            }
            findings.add(warning(DraftGateChecker.G5_PURE_DOC_DRAFT, refOf(draft), "deliverable",
                    "草案《" + orEmpty(draft.title()) + "》交付物为文档且无文件改动；"
                            + "同域实现任务可按需承载说明 / 测试，建议并入实现任务"));
        }
    }

    private static void overSplit(List<SubTaskView> drafts, PlanCheckContext context,
                                  List<DraftGateChecker.Finding> findings) {
        int limit = PlanShapePolicy.effectiveMax(context);
        if (drafts.size() > limit) {
            findings.add(warning(DraftGateChecker.G5_OVER_SPLIT, null, "drafts",
                    "草案共 " + drafts.size() + " 条，超过当前形态建议上限 " + limit
                            + "；建议按独立交付结果合并同域任务"));
        }
        for (int i = 0; i < drafts.size(); i++) {
            for (int j = i + 1; j < drafts.size(); j++) {
                SubTaskView a = drafts.get(i);
                SubTaskView b = drafts.get(j);
                if (PlanShapePolicy.sameDomain(a, b)) {
                    findings.add(warning(DraftGateChecker.G5_OVER_SPLIT, refOf(a), "sameDomain",
                            "草案 " + refOf(a) + " / " + refOf(b)
                                    + " 同域（父目录重叠或串行依赖）；建议评估合并为一条垂直切片"));
                }
            }
        }
    }

    private static void contractUnnecessary(List<SubTaskView> drafts, PlanCheckContext context,
                                            List<DraftGateChecker.Finding> findings) {
        if (drafts.stream().noneMatch(PlanShapeLinter::isContract)) {
            return;
        }
        boolean reconAvailable = context.evidencePack() != null;
        int moduleCount = reconAvailable ? context.evidencePack().moduleNames().size() : 0;
        String description = context.taskDescription().toLowerCase(Locale.ROOT);
        boolean parallel = PARALLEL_HINTS.stream().anyMatch(description::contains);
        if (reconAvailable && moduleCount > 1 && parallel) {
            return;
        }
        for (SubTaskView draft : drafts) {
            if (!isContract(draft)) {
                continue;
            }
            String why = !reconAvailable ? "缺少仓库勘查证据"
                    : moduleCount <= 1 ? "勘查显示单模块" : "描述无跨服务 / 独立执行者并行信号";
            findings.add(warning(DraftGateChecker.G5_CONTRACT_UNNECESSARY, refOf(draft), "contract",
                    "契约子任务" + why + "，契约草案非必需；建议把接口说明并入首条实现任务"));
        }
    }

    private static void staticAcceptance(List<SubTaskView> drafts,
                                         List<DraftGateChecker.Finding> findings) {
        for (SubTaskView draft : drafts) {
            String declared = declaredKind(draft);
            if (!AcceptanceKind.AUTOMATED.name().equalsIgnoreCase(declared)) {
                continue;
            }
            String acceptance = orEmpty(draft.acceptance());
            if (!STATIC_ACCEPTANCE.matcher(acceptance).find()) {
                continue;
            }
            AcceptanceCommand command = draft.context() == null ? null
                    : AcceptanceCommand.parse(draft.context().get(AcceptanceCommand.CONTEXT_KEY));
            boolean noBehaviorCommand = command == null
                    || Boolean.FALSE.equals(command.verifiesCodeDeclared());
            if (!noBehaviorCommand) {
                continue;
            }
            findings.add(warning(DraftGateChecker.G5_STATIC_ACCEPTANCE, refOf(draft), "acceptance",
                    command == null
                            ? "验收仅静态断言；请补行为级可执行命令（单测 / 接口断言）"
                            : "现有命令仅为静态兜底，请另补验证代码行为的命令，静态检查保留为次选"));
        }
    }

    private static void duplicateUncertainty(List<SubTaskView> drafts,
                                             List<DraftGateChecker.Finding> findings) {
        List<UncertaintyGroup> groups = new ArrayList<>();
        for (SubTaskView draft : drafts) {
            if (draft.uncertainties() == null) {
                continue;
            }
            for (UncertaintyView uncertainty : draft.uncertainties()) {
                if (uncertainty == null || uncertainty.note() == null || uncertainty.note().isBlank()) {
                    continue;
                }
                String normalized = normalize(uncertainty.note());
                UncertaintyGroup matched = null;
                for (UncertaintyGroup group : groups) {
                    if (similarity(group.normalized(), normalized) >= 0.85d) {
                        matched = group;
                        break;
                    }
                }
                if (matched == null) {
                    matched = new UncertaintyGroup(normalized, uncertainty.note());
                    groups.add(matched);
                }
                matched.draftRefs().add(refOf(draft));
            }
        }
        for (UncertaintyGroup group : groups) {
            if (group.draftRefs().size() < 2) {
                continue;
            }
            String refs = String.join(" / ", group.draftRefs());
            findings.add(warning(DraftGateChecker.G5_DUPLICATE_UNCERTAINTY, group.draftRefs().iterator().next(),
                    "uncertainties",
                    "不确定性「" + group.note() + "」在草案 " + refs
                            + " 重复出现；保留最相关一条并以 blockedBy 标影响面"));
        }
    }

    private static void inlineConstraintCopy(List<SubTaskView> drafts,
                                             List<DraftGateChecker.Finding> findings) {
        for (SubTaskView draft : drafts) {
            if (!PlatformInlineConstraintSanitizer.containsCopiedLine(draft.constraints())) {
                continue;
            }
            findings.add(warning(DraftGateChecker.G5_INLINE_CONSTRAINT_COPY, refOf(draft), "constraints",
                    "constraints 仍含平台级内联约束正文；平台统一约束不得复制进任务特有约束"));
        }
    }

    private static DraftGateChecker.Finding warning(String ruleId, String draftRef,
                                                    String subject, String evidence) {
        return new DraftGateChecker.Finding(DraftGateChecker.GATE_SHAPE, ruleId,
                DraftGateChecker.SEVERITY_WARN, draftRef, subject, evidence,
                DraftGateChecker.FIX_B, DraftGateChecker.DISPOSITION_OPEN, DraftGateChecker.RULE_VERSION);
    }

    private static boolean hasFileScope(SubTaskView draft) {
        if (draft.context() == null) {
            return false;
        }
        Object raw = draft.context().get(SubTaskContextKeys.FILE_SCOPE);
        if (!(raw instanceof Map<?, ?> scope)) {
            return false;
        }
        return hasItems(scope.get("create")) || hasItems(scope.get("modify"));
    }

    private static boolean hasItems(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return false;
        }
        return list.stream().anyMatch(item -> item instanceof CharSequence text
                && !text.toString().isBlank());
    }

    private static boolean isContract(SubTaskView draft) {
        return draft.isContract() != null && draft.isContract() > 0;
    }

    private static AcceptanceKind acceptanceKind(SubTaskView draft) {
        return draft.acceptanceKind() != null ? draft.acceptanceKind() : AcceptanceKind.AUTOMATED;
    }

    private static String declaredKind(SubTaskView draft) {
        if (draft.context() != null) {
            Object raw = draft.context().get(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED);
            if (raw != null && !raw.toString().isBlank()) {
                return raw.toString();
            }
        }
        return draft.acceptanceKind() == null ? null : draft.acceptanceKind().name();
    }

    private static String refOf(SubTaskView draft) {
        return draft.draftCode() != null && !draft.draftCode().isBlank()
                ? draft.draftCode() : String.valueOf(draft.id());
    }

    private static String normalize(String value) {
        return value == null ? "" : value.replaceAll("[\\s\\p{Punct}，。；：、！？（）【】《》“”‘’·—…]", "")
                .toLowerCase(Locale.ROOT);
    }

    private static double similarity(String a, String b) {
        if (a.equals(b)) {
            return 1.0d;
        }
        int max = Math.max(a.length(), b.length());
        if (max == 0) {
            return 1.0d;
        }
        int distance = levenshtein(a, b);
        return 1.0d - (double) distance / max;
    }

    private static int levenshtein(String a, String b) {
        int[] previous = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            int[] current = new int[b.length() + 1];
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1),
                        previous[j - 1] + cost);
            }
            previous = current;
        }
        return previous[b.length()];
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static final class UncertaintyGroup {
        private final String normalized;
        private final String note;
        private final Set<String> draftRefs = new LinkedHashSet<>();

        private UncertaintyGroup(String normalized, String note) {
            this.normalized = normalized;
            this.note = note;
        }

        private String normalized() {
            return normalized;
        }

        private String note() {
            return note;
        }

        private Set<String> draftRefs() {
            return draftRefs;
        }
    }
}
