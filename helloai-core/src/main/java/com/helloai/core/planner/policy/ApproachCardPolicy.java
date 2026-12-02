package com.helloai.core.planner.policy;

/**
 * SP-2 / F-10 方案门禁判定（纯函数）。
 *
 * <p>普通澄清终稿轮：终稿带多个候选方案、但选择来自模型推断且用户从未通过方案卡选择时，
 * 转出方案卡而不是落终稿。判定只依赖四个事实，不读库、不做推断，便于单测与回归。</p>
 *
 * <p>边界：{@code /task} 直出不经过 {@code persistClarifyOutcome}，工作台直建无 package，
 * 均天然豁免；{@code USER_CUSTOM} 与已有用户选择快照直接放行；同一会话已有方案卡时放行
 * （用户未答卡也不无限拦截）。</p>
 */
public final class ApproachCardPolicy {

    private ApproachCardPolicy() {
    }

    /** 门禁结论。 */
    public enum Decision {
        /** 落终稿。 */
        PASS,
        /** 转方案卡，不落终稿。 */
        FORCE_CARD
    }

    /**
     * @param approachCount 候选方案条数
     * @param selectedSource 已选方案来源（可空；空等价于未选）
     * @param hasUserSelection 会话中是否存在用户方案选择快照
     * @param hasPriorCard 会话中是否已经出现过方案卡
     */
    public static Decision decide(int approachCount, String selectedSource,
                                  boolean hasUserSelection, boolean hasPriorCard) {
        if (approachCount < 2) {
            return Decision.PASS;
        }
        if (RequirementPackage.SOURCE_USER_CUSTOM.equals(selectedSource)) {
            return Decision.PASS;
        }
        if (hasUserSelection || hasPriorCard) {
            return Decision.PASS;
        }
        if (selectedSource == null || RequirementPackage.SOURCE_LLM_INFERRED.equals(selectedSource)) {
            return Decision.FORCE_CARD;
        }
        // USER_SELECTED 但无选择快照：只走既有告警，不在此拦截（防误伤自由文本选择）。
        return Decision.PASS;
    }
}
