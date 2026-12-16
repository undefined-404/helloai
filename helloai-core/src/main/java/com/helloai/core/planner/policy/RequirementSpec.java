package com.helloai.core.planner.policy;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 需求规格（`RT-2` / `TD-13 S0`）：把终稿需求包归一化为带稳定 ID 的可引用条目。
 *
 * <p><b>事实源不变</b>：本对象只是 {@link RequirementPackage} 的派生视图，不反向改写
 * `final_package`；任务上下文的规划输入副本可由用户决策 / 证据回答追加
 * `decisions` / `assumptions` 后重建本快照，并记录时间线审计。ID 只在该规划输入内稳定；
 * 需求内容变化时应生成新的规划输入快照。</p>
 *
 * <p><b>ID 只做确定性分配</b>：不调用 LLM 抽取需求，也不猜「用户没写但可能想要」的条目。
 * 没有需求包时（{@link Source#RAW}）只把任务标题 / 描述作为原始要求，保留既有拆解行为；
 * {@link Source#LEGACY} 为存量草案的显式占位，不参与新链的覆盖承诺。</p>
 */
public record RequirementSpec(
        Source source,
        String goal,
        List<RequirementItem> requirements,
        List<RequirementItem> acceptanceCriteria,
        List<RequirementItem> outOfScope,
        List<RequirementItem> antiGoals,
        List<RequirementItem> assumptions,
        List<RequirementItem> openQuestions,
        List<ApproachItem> approaches,
        SelectedApproach selectedApproach,
        List<DecisionItem> decisions) {

    /** 需求来源：终稿需求包 / 无需求包的原始任务文本 / 存量占位。 */
    public enum Source {
        FINAL,
        RAW,
        LEGACY
    }

    public record RequirementItem(String id, String text) {
    }

    public record DecisionItem(String id, String topic, String choice, String reason) {
    }

    public record ApproachItem(String id, String name, String summary, List<String> tradeoffs) {
    }

    public record SelectedApproach(String id, String source, String reason) {
    }

    public static final RequirementSpec EMPTY =
            new RequirementSpec(Source.LEGACY, null, List.of(), List.of(), List.of(), List.of(),
                    List.of(), List.of(), List.of(), null, List.of());

    /**
     * 由澄清终稿需求包生成需求规格；需求包为空时生成 RAW 规格。
     *
     * @param pkg         需求包（可为 null）
     * @param taskTitle   任务标题（RAW 兜底）
     * @param taskDescription 任务描述（RAW 兜底）
     */
    public static RequirementSpec fromPackage(RequirementPackage pkg, String taskTitle, String taskDescription) {
        RequirementPackage source = pkg == null ? RequirementPackage.EMPTY : pkg;
        if (source.isEmpty()) {
            return raw(taskTitle, taskDescription);
        }
        Map<String, String> approachIds = new LinkedHashMap<>();
        List<ApproachItem> approaches = new ArrayList<>();
        int approachIndex = 1;
        for (RequirementPackage.Approach approach : source.approaches()) {
            if (approach == null || isBlank(approach.name())) {
                continue;
            }
            String id = String.format("APR-%03d", approachIndex++);
            if (!isBlank(approach.id())) {
                approachIds.putIfAbsent(approach.id(), id);
            }
            approaches.add(new ApproachItem(id, approach.name(), approach.summary(),
                    approach.tradeoffs() == null ? List.of() : List.copyOf(approach.tradeoffs())));
        }
        SelectedApproach selected = selectedApproach(source.selectedApproach(), approachIds);
        return new RequirementSpec(
                Source.FINAL,
                source.goal(),
                items("R", source.scope()),
                items("AC", source.acceptanceCriteria()),
                items("OOS", source.outOfScope()),
                items("AG", source.antiGoals()),
                items("ASM", source.assumptions()),
                items("UNK", source.openQuestions()),
                List.copyOf(approaches),
                selected,
                decisionItems(source.decisions()));
    }

    private static RequirementSpec raw(String taskTitle, String taskDescription) {
        String title = taskTitle == null ? "" : taskTitle.trim();
        String desc = taskDescription == null ? "" : taskDescription.trim();
        String text;
        if (!title.isEmpty() && !desc.isEmpty()) {
            text = title + "：" + desc;
        } else if (!title.isEmpty()) {
            text = title;
        } else {
            text = desc;
        }
        List<RequirementItem> requirements = text.isEmpty()
                ? List.of()
                : List.of(new RequirementItem("R-001", text));
        return new RequirementSpec(Source.RAW,
                title.isEmpty() ? null : title,
                requirements, List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), null, List.of());
    }

    private static List<RequirementItem> items(String prefix, List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<RequirementItem> result = new ArrayList<>(texts.size());
        int index = 1;
        for (String text : texts) {
            if (isBlank(text)) {
                continue;
            }
            result.add(new RequirementItem(String.format("%s-%03d", prefix, index++), text));
        }
        return List.copyOf(result);
    }

    private static List<DecisionItem> decisionItems(List<RequirementPackage.Decision> decisions) {
        if (decisions == null || decisions.isEmpty()) {
            return List.of();
        }
        List<DecisionItem> result = new ArrayList<>(decisions.size());
        int index = 1;
        for (RequirementPackage.Decision decision : decisions) {
            if (decision == null || isBlank(decision.topic()) || isBlank(decision.choice())) {
                continue;
            }
            result.add(new DecisionItem(String.format("DEC-%03d", index++),
                    decision.topic(), decision.choice(), decision.reason()));
        }
        return List.copyOf(result);
    }

    private static SelectedApproach selectedApproach(RequirementPackage.SelectedApproach selected,
                                                     Map<String, String> approachIds) {
        if (selected == null) {
            return null;
        }
        String id = selected.id();
        if (!isBlank(id) && approachIds.containsKey(id)) {
            id = approachIds.get(id);
        }
        return new SelectedApproach(id, selected.source(), selected.reason());
    }

    /** 覆盖目标 ID（仅范围要求和任务级验收条目可被任务直接 covers）。 */
    public Set<String> coverIds() {
        Set<String> ids = new LinkedHashSet<>(coverTargets());
        return Collections.unmodifiableSet(ids);
    }

    /** 覆盖目标 ID 的稳定顺序：先范围要求，再验收条目。 */
    public List<String> coverTargets() {
        List<String> ids = new ArrayList<>();
        for (RequirementItem item : requirements) {
            if (item != null) {
                ids.add(item.id());
            }
        }
        for (RequirementItem item : acceptanceCriteria) {
            if (item != null) {
                ids.add(item.id());
            }
        }
        return List.copyOf(ids);
    }

    /** 是否是可被任务 covers 的稳定 ID。 */
    public boolean isCoverId(String id) {
        return id != null && coverIds().contains(id);
    }

    /**
     * 未决项是否已被需求级 `decisions` / `assumptions` 回答或显式接受（`RT-7` 的 accepted 口径）。
     *
     * <p>与 `PlanCheckEvaluator` 的文本匹配保持一致：去空白 / 标点后包含即可，避免用户
     * 在方案审阅页补充的决策因措辞略有差异仍被重复阻断。</p>
     */
    @JsonIgnore
    public boolean acceptsUnknown(RequirementItem unknown) {
        if (unknown == null) {
            return false;
        }
        String needle = normalize(unknown.text());
        if (needle.isEmpty()) {
            return false;
        }
        for (DecisionItem decision : decisions) {
            if (decision != null
                    && (matches(needle, normalize(decision.topic()))
                    || matches(needle, normalize(decision.choice())))) {
                return true;
            }
        }
        for (RequirementItem assumption : assumptions) {
            if (assumption != null && matches(needle, normalize(assumption.text()))) {
                return true;
            }
        }
        return false;
    }

    /** 是否有任何可引用的需求内容（RAW 空文本时为 true 也视为空规格）。 */
    @JsonIgnore
    public boolean isEmpty() {
        return (goal == null || goal.isBlank())
                && requirements.isEmpty()
                && acceptanceCriteria.isEmpty()
                && outOfScope.isEmpty()
                && antiGoals.isEmpty()
                && assumptions.isEmpty()
                && openQuestions.isEmpty()
                && approaches.isEmpty()
                && selectedApproach == null
                && decisions.isEmpty();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String normalize(String value) {
        return value == null ? "" : value
                .replaceAll("[\\s\\p{Punct}，。；：、！？（）【】《》“”‘’·—…]", "")
                .toLowerCase(Locale.ROOT);
    }

    private static boolean matches(String needle, String haystack) {
        if (needle.isEmpty() || haystack.isEmpty()) {
            return false;
        }
        return haystack.contains(needle) || needle.contains(haystack);
    }
}
