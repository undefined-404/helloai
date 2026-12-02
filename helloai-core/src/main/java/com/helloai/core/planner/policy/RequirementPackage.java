package com.helloai.core.planner.policy;

import java.util.List;

/**
 * 需求包（G-011 澄清终稿结构化准入产物）。
 *
 * <p>字段形态与语义（G-011 D1 压缩版 + P1 修订补回任务级验收条目）：
 * <ul>
 *   <li>{@code goal}：可验收目标（一句话）；</li>
 *   <li>{@code scope}：需求范围条目；</li>
 *   <li>{@code outOfScope}：明确不做项——拆解侧边界硬约束（outOfScope 内条目不得出现在
 *       任何子任务的目标 / 内容 / 交付物中）；</li>
 *   <li>{@code acceptanceCriteria}：任务级验收条目（用户视角、封闭集合，P1 新增）——
 *       拆解侧据此做「封闭集合全覆盖」校验，子任务 acceptance 适用时须回溯锚定到其中一条；
 *       空数组 = 本任务不做回溯要求（存量任务 / 未走澄清链路），行为等于现状；</li>
 *   <li>{@code assumptions}：关键假设（推断项，须标注）——与子任务强相关的条目经拆解继承
 *       为 uncertainties(kind=ASSUMPTION)；</li>
 *   <li>{@code openQuestions}：待确认 / 阻断项——与子任务相关的条目必须继承为
 *       uncertainties(kind=UNCONFIRMED)。</li>
 * </ul>
 * 解析与渲染统一走 {@link RequirementPackageParser}（防御式：键缺失 / 类型异常回落空集合，
 * 与旧数据「无需求包」行为完全一致）。本对象仅为解析结果载体，不承担落库职责
 * （持久化为 requirement_conversation.final_package / task.context.requirementPackage 的 JSONB 形态）。</p>
 */
public record RequirementPackage(
        String goal,
        List<String> scope,
        List<String> outOfScope,
        List<String> antiGoals,
        List<String> acceptanceCriteria,
        List<String> assumptions,
        List<String> openQuestions,
        List<Approach> approaches,
        SelectedApproach selectedApproach,
        List<Decision> decisions) {

    /** 方案选择来源：用户在卡上选中现成方案。 */
    public static final String SOURCE_USER_SELECTED = "USER_SELECTED";
    /** 方案选择来源：用户自定义输入，未命中现成方案。 */
    public static final String SOURCE_USER_CUSTOM = "USER_CUSTOM";
    /** 方案选择来源：模型推断（含 {@code /task} 直出）；必须显式标注「（推断，可否决）」。 */
    public static final String SOURCE_LLM_INFERRED = "LLM_INFERRED";

    /** 候选方案。 */
    public record Approach(String id, String name, String summary, List<String> tradeoffs) {
    }

    /** 已选方案（id 为空仅允许 {@link #SOURCE_USER_CUSTOM}）。 */
    public record SelectedApproach(String id, String source, String reason) {
    }

    /** 已定做法（需求级）。 */
    public record Decision(String topic, String choice, String reason) {
    }

    /** 全空需求包（无任何字段内容时的等价形态；渲染输出占位文案）。 */
    public static final RequirementPackage EMPTY =
            new RequirementPackage(null, List.of(), List.of(), List.of(), List.of(), List.of(),
                    List.of(), List.of(), null, List.of());

    /**
     * 六字段兼容构造（旧调用方 / 存量测试）：新增四字段填空。
     *
     * @deprecated 新代码请用十字段主构造器；本构造器仅为存量调用点零改动保留。
     */
    @Deprecated
    public RequirementPackage(String goal, List<String> scope, List<String> outOfScope,
                              List<String> acceptanceCriteria, List<String> assumptions,
                              List<String> openQuestions) {
        this(goal, scope, outOfScope, List.of(), acceptanceCriteria, assumptions, openQuestions,
                List.of(), null, List.of());
    }

    /** 是否为空需求包：十字段全无内容。 */
    public boolean isEmpty() {
        return (goal == null || goal.isBlank())
                && scope.isEmpty()
                && outOfScope.isEmpty()
                && antiGoals.isEmpty()
                && acceptanceCriteria.isEmpty()
                && assumptions.isEmpty()
                && openQuestions.isEmpty()
                && approaches.isEmpty()
                && selectedApproach == null
                && decisions.isEmpty();
    }
}
