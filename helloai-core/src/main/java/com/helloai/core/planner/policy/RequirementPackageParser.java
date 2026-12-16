package com.helloai.core.planner.policy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code requirement_conversation.final_package} / {@code task.context.requirementPackage}
 * JSONB 的静态解析与渲染工具（G-011 需求包，同 {@code TaskAgentPolicy} 防御式模式）。
 *
 * <p>全部读取 / 判定统一收口到本类，避免各处散落 Map 取值与防御式类型转换。
 * 键结构与默认值语义（设计 D1 压缩版 + P1 修订补回任务级验收条目）：
 * <ul>
 *   <li>{@code goal}：可验收目标（字符串，缺失 / 类型异常为 null）；</li>
 *   <li>{@code scope} / {@code outOfScope} / {@code acceptanceCriteria} / {@code assumptions} /
 *       {@code openQuestions}：字符串数组（缺失 / 类型异常为空列表，元素非字符串丢弃）。</li>
 * </ul>
 * 所有解析均为防御式：source 为 null、键缺失、类型异常时一律回落空集合 / null，
 * 与旧数据「无需求包」行为完全一致（拆解渲染占位文案）。解析不抛异常、不阻断主流程
 * （LLM 输出防御模式，同 contract / requiredSkills / constraints）。</p>
 */
public final class RequirementPackageParser {

    private static final Logger log = LoggerFactory.getLogger(RequirementPackageParser.class);

    private RequirementPackageParser() {
    }

    /** 需求包键：可验收目标（一句话）。 */
    public static final String KEY_GOAL = "goal";

    /** 需求包键：需求范围条目（字符串数组）。 */
    public static final String KEY_SCOPE = "scope";

    /** 需求包键：明确不做项（字符串数组，拆解侧边界硬约束）。 */
    public static final String KEY_OUT_OF_SCOPE = "outOfScope";

    /** 需求包键：反目标（做了也算失败的项，字符串数组）。 */
    public static final String KEY_ANTI_GOALS = "antiGoals";

    /** 需求包键：候选方案（对象数组，见 {@link RequirementPackage.Approach}）。 */
    public static final String KEY_APPROACHES = "approaches";

    /** 需求包键：已选方案（对象，见 {@link RequirementPackage.SelectedApproach}）。 */
    public static final String KEY_SELECTED_APPROACH = "selectedApproach";

    /** 需求包键：已定决策（对象数组，见 {@link RequirementPackage.Decision}）。 */
    public static final String KEY_DECISIONS = "decisions";

    /** 需求包键：任务级验收条目（字符串数组，拆解侧封闭覆盖校验 + 子任务 acceptance 回溯锚点）。 */
    public static final String KEY_ACCEPTANCE_CRITERIA = "acceptanceCriteria";

    /** 需求包键：关键假设 / 推断项（字符串数组）。 */
    public static final String KEY_ASSUMPTIONS = "assumptions";

    /** 需求包键：待确认 / 阻断项（字符串数组）。 */
    public static final String KEY_OPEN_QUESTIONS = "openQuestions";

    /** context 键：task.context 内需求包键名（拆解链读取点，与 runningSpec 键隔离）。 */
    public static final String CONTEXT_KEY_REQUIREMENT_PACKAGE =
            com.helloai.common.constant.TaskContextKeys.REQUIREMENT_PACKAGE;

    /**
     * 需求包键：交付物原型（TD-4，六值：BUILD / DOCUMENT / RESEARCH / DATA / OPERATE / DECIDE）。
     * 存于 final_package / task.context.requirementPackage 的顶层，与五字段并列。
     * 判不出 / 未给 / 非法值 → {@code TaskArchetype.parse} 回落 BUILD（不做猜测性判定）。
     */
    public static final String CONTEXT_KEY_ARCHETYPE = "archetype";

    /**
     * 防御式六字段读取：source 为 null / 键缺失 / 类型异常回落空集合（goal 回落 null），
     * 永不抛异常。数组元素仅保留字符串，其余类型丢弃。
     *
     * @param source 需求包 JSONB 反序列化后的 Map（可为 null）
     * @return 解析结果；六字段全无内容时等价于 {@link RequirementPackage#EMPTY}
     */
    public static RequirementPackage parse(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return RequirementPackage.EMPTY;
        }
        List<RequirementPackage.Approach> approaches = parseApproaches(source.get(KEY_APPROACHES));
        return new RequirementPackage(
                asString(source.get(KEY_GOAL)),
                asStringList(source.get(KEY_SCOPE)),
                asStringList(source.get(KEY_OUT_OF_SCOPE)),
                asStringList(source.get(KEY_ANTI_GOALS)),
                asStringList(source.get(KEY_ACCEPTANCE_CRITERIA)),
                asStringList(source.get(KEY_ASSUMPTIONS)),
                asStringList(source.get(KEY_OPEN_QUESTIONS)),
                approaches,
                parseSelectedApproach(source.get(KEY_SELECTED_APPROACH), approaches),
                parseDecisions(source.get(KEY_DECISIONS)));
    }

    /**
     * 从 task.context 读取需求包（拆解链读取点）：context 为 null、
     * 键缺失或值非 Map 时回落 EMPTY（旧任务/未走澄清链路行为零变化）。
     *
     * @param context task.context JSONB 反序列化后的 Map（可为 null）
     * @return 解析结果；无需求包时为空需求包
     */
    public static RequirementPackage fromContext(Map<String, Object> context) {
        if (context == null || context.isEmpty()) {
            return RequirementPackage.EMPTY;
        }
        Object raw = context.get(CONTEXT_KEY_REQUIREMENT_PACKAGE);
        if (!(raw instanceof Map<?, ?> rawMap)) {
            return RequirementPackage.EMPTY;
        }
        Map<String, Object> packageMap = new LinkedHashMap<>();
        rawMap.forEach((k, v) -> packageMap.put(String.valueOf(k), v));
        return parse(packageMap);
    }

    /**
     * 需求包段渲染（拆解 Prompt 占位符 {@code {{REQUIREMENT_PACKAGE}}}）：六字段逐项列表，
     * 空数组字段不渲染（防提示词膨胀）；全空需求包渲染占位文案。
     *
     * @param pkg 需求包（可为 null，按空需求包处理）
     * @return Markdown 逐项列表；无需求包时返回占位文案「（本任务未经过澄清链路，无结构化需求包——按任务描述拆解）」
     */
    public static String render(RequirementPackage pkg) {
        RequirementPackage source = pkg == null ? RequirementPackage.EMPTY : pkg;
        if (source.isEmpty()) {
            return "（本任务未经过澄清链路，无结构化需求包——按任务描述拆解）";
        }
        StringBuilder sb = new StringBuilder();
        if (source.goal() != null && !source.goal().isBlank()) {
            sb.append("- 目标：").append(source.goal()).append('\n');
        }
        appendList(sb, "范围", source.scope());
        appendList(sb, "明确不做（outOfScope）", source.outOfScope());
        appendList(sb, "反目标（antiGoals：做了也算失败）", source.antiGoals());
        appendApproaches(sb, source.approaches(), source.selectedApproach());
        appendDecisions(sb, source.decisions());
        appendList(sb, "任务级验收标准（acceptanceCriteria）", source.acceptanceCriteria());
        appendList(sb, "关键假设（推断项，须标注）", source.assumptions());
        appendList(sb, "待确认事项（openQuestions）", source.openQuestions());
        return sb.toString().trim();
    }

    /** 渲染辅助：数组字段非空时输出「- 字段名：」+ 逐条子列表，空数组不渲染。 */
    private static void appendList(StringBuilder sb, String label, List<String> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        sb.append("- ").append(label).append("：\n");
        for (String item : items) {
            if (item != null && !item.isBlank()) {
                sb.append("  - ").append(item).append('\n');
            }
        }
    }

    /** 渲染候选方案与已选方案（无候选时不渲染；选中项做 source 标注）。 */
    private static void appendApproaches(StringBuilder sb, List<RequirementPackage.Approach> approaches,
                                         RequirementPackage.SelectedApproach selected) {
        if (approaches == null || approaches.isEmpty()) {
            return;
        }
        sb.append("- 候选方案：\n");
        for (RequirementPackage.Approach a : approaches) {
            sb.append("  - ").append(a.id()).append("｜").append(a.name());
            if (a.summary() != null && !a.summary().isBlank()) {
                sb.append("：").append(a.summary());
            }
            if (a.tradeoffs() != null && !a.tradeoffs().isEmpty()) {
                sb.append("（取舍：").append(String.join("；", a.tradeoffs())).append("）");
            }
            sb.append('\n');
        }
        if (selected != null && ((selected.id() != null && !selected.id().isBlank())
                || RequirementPackage.SOURCE_USER_CUSTOM.equals(selected.source()))) {
            String label = selected.id() == null || selected.id().isBlank() ? "自定义" : selected.id();
            sb.append("- 已选方案：").append(label).append("（")
                    .append(sourceLabel(selected.source())).append("）");
            if (selected.reason() != null && !selected.reason().isBlank()) {
                sb.append("；理由：").append(selected.reason());
            }
            sb.append('\n');
        }
    }

    /** 渲染已定决策（空不渲染）。 */
    private static void appendDecisions(StringBuilder sb, List<RequirementPackage.Decision> decisions) {
        if (decisions == null || decisions.isEmpty()) {
            return;
        }
        sb.append("- 已定决策：\n");
        for (RequirementPackage.Decision d : decisions) {
            sb.append("  - ").append(d.topic()).append(" → ").append(d.choice());
            if (d.reason() != null && !d.reason().isBlank()) {
                sb.append("（理由：").append(d.reason()).append("）");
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

    /** 候选方案解析：非对象元素丢弃；id 缺失/重复/非字符串按 A/B/C 回填（WARN）。 */
    private static List<RequirementPackage.Approach> parseApproaches(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<RequirementPackage.Approach> result = new ArrayList<>(list.size());
        Set<String> used = new HashSet<>();
        int index = 0;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw)) {
                continue;
            }
            String name = asNonBlank(raw.get("name"));
            if (name == null) {
                continue;
            }
            int seq = index++;
            String id = asNonBlank(raw.get("id"));
            if (id == null || used.contains(id)) {
                id = fallbackId(seq, used);
                log.warn("需求包 approaches[{}] id 缺失或重复，回填为 {}（name={}）", seq, id, name);
            }
            used.add(id);
            result.add(new RequirementPackage.Approach(
                    id, name, asNonBlank(raw.get("summary")), asStringList(raw.get("tradeoffs"))));
        }
        return result;
    }

    private static String fallbackId(int seq, Set<String> used) {
        for (int i = 0; i < 26; i++) {
            char c = (char) ('A' + i);
            if (!used.contains(String.valueOf(c))) {
                return String.valueOf(c);
            }
        }
        return "IDX-" + seq;
    }

    /** 已选方案解析：source fail-close 到 LLM_INFERRED；USER_* 必须命中候选 id。 */
    private static RequirementPackage.SelectedApproach parseSelectedApproach(
            Object value, List<RequirementPackage.Approach> approaches) {
        if (!(value instanceof Map<?, ?> raw)) {
            return null;
        }
        Set<String> ids = new HashSet<>();
        for (RequirementPackage.Approach a : approaches) {
            ids.add(a.id());
        }
        String source = normalizeSource(raw.get("source"));
        String id = asNonBlank(raw.get("id"));
        String reason = asNonBlank(raw.get("reason"));
        if (!RequirementPackage.SOURCE_USER_CUSTOM.equals(source)
                && (id == null || !ids.contains(id))) {
            if (id != null) {
                log.warn("需求包 selectedApproach.id={} 未命中候选方案，降级为 LLM_INFERRED 并清空 id", id);
            }
            source = RequirementPackage.SOURCE_LLM_INFERRED;
            id = null;
        }
        return new RequirementPackage.SelectedApproach(id, source, reason);
    }

    private static String normalizeSource(Object raw) {
        String s = asNonBlank(raw);
        if (RequirementPackage.SOURCE_USER_SELECTED.equals(s)
                || RequirementPackage.SOURCE_USER_CUSTOM.equals(s)
                || RequirementPackage.SOURCE_LLM_INFERRED.equals(s)) {
            return s;
        }
        return RequirementPackage.SOURCE_LLM_INFERRED;
    }

    /** 决策解析：缺 topic/choice 丢弃；reason 可空。 */
    private static List<RequirementPackage.Decision> parseDecisions(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<RequirementPackage.Decision> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw)) {
                continue;
            }
            String topic = asNonBlank(raw.get("topic"));
            String choice = asNonBlank(raw.get("choice"));
            if (topic == null || choice == null) {
                continue;
            }
            result.add(new RequirementPackage.Decision(topic, choice, asNonBlank(raw.get("reason"))));
        }
        return result;
    }

    /** 非空白字符串读取：非 String 或空白回落 null。 */
    private static String asNonBlank(Object value) {
        if (value instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return null;
    }

    /** 字符串读取：非 String 类型（数字/布尔/嵌套对象）回落 null。 */
    private static String asString(Object value) {
        return value instanceof String s ? s : null;
    }

    /** 字符串数组读取：非 List 回落空列表；元素仅保留字符串，其余类型丢弃。 */
    private static List<String> asStringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof String s && !s.isBlank()) {
                result.add(s);
            }
        }
        return result;
    }
}
