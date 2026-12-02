package com.helloai.core.planner.policy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SP-2：用户通过方案卡的选择快照是权威输入。
 *
 * <p>LLM 终稿可能仍把已选方案标成 {@code LLM_INFERRED}；落库前按最新快照
 * 确定性归一化为 {@code USER_SELECTED}，避免来源语义依赖模型自觉。</p>
 *
 * <p>只处理能命中 {@code approaches.id} 的选项；自定义文本（未命中现成方案）
 * 不在此改写，保持原有来源。</p>
 */
public final class ApproachSelectionNormalizer {

    /** 推断选择在 description / reason 中的固定标注。 */
    public static final String INFERRED_MARKER = "（推断，可否决）";

    private ApproachSelectionNormalizer() {
    }

    /**
     * 按用户选择快照改写 {@code selectedApproach}。
     *
     * @return true = 已命中现成方案并改写；false = 无快照 / 未命中方案 / 包为空
     */
    public static boolean applyUserSelection(Map<String, Object> packageMap,
                                             List<String> selectionValues) {
        if (packageMap == null || selectionValues == null || selectionValues.isEmpty()) {
            return false;
        }
        RequirementPackage pkg = RequirementPackageParser.parse(packageMap);
        String selectedId = matchApproachId(pkg.approaches(), selectionValues);
        if (selectedId == null) {
            return false;
        }
        Map<String, Object> selected = new LinkedHashMap<>();
        Object raw = packageMap.get("selectedApproach");
        if (raw instanceof Map<?, ?> rawMap) {
            for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                if (entry.getKey() != null) {
                    selected.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
        }
        selected.put("id", selectedId);
        selected.put("source", RequirementPackage.SOURCE_USER_SELECTED);
        String reason = selected.get("reason") instanceof String text ? text : null;
        if (reason != null) {
            reason = reason.replace(INFERRED_MARKER, "").trim();
        }
        if (reason == null || reason.isBlank()) {
            reason = "用户通过方案卡选择方案 " + selectedId;
        }
        selected.put("reason", reason);
        packageMap.put("selectedApproach", selected);
        return true;
    }

    /** 按选择值顺序返回首个命中现成方案的 id；无命中返回 null。 */
    static String matchApproachId(List<RequirementPackage.Approach> approaches,
                                  List<String> selectionValues) {
        if (approaches == null || approaches.isEmpty() || selectionValues == null) {
            return null;
        }
        for (String value : selectionValues) {
            if (value == null || value.isBlank()) {
                continue;
            }
            for (RequirementPackage.Approach approach : approaches) {
                if (approach.id() != null && approach.id().equals(value)) {
                    return value;
                }
            }
        }
        return null;
    }
}
