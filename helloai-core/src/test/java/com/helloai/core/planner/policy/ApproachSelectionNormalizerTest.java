package com.helloai.core.planner.policy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ApproachSelectionNormalizer")
class ApproachSelectionNormalizerTest {

    @Test
    @DisplayName("用户快照命中方案 → 改写 USER_SELECTED 并去掉推断标注")
    void shouldOverrideInferredWithUserSelected() {
        Map<String, Object> pkg = packageWithSelected("A", RequirementPackage.SOURCE_LLM_INFERRED,
                "（推断，可否决）实现简单");

        boolean applied = ApproachSelectionNormalizer.applyUserSelection(pkg, List.of("B"));

        assertThat(applied).isTrue();
        Map<?, ?> selected = (Map<?, ?>) pkg.get("selectedApproach");
        assertThat(selected.get("id")).isEqualTo("B");
        assertThat(selected.get("source")).isEqualTo(RequirementPackage.SOURCE_USER_SELECTED);
        assertThat((String) selected.get("reason")).doesNotContain(ApproachSelectionNormalizer.INFERRED_MARKER);
        assertThat((String) selected.get("reason")).isEqualTo("实现简单");
    }

    @Test
    @DisplayName("无 selectedApproach → 新建并标记 USER_SELECTED")
    void shouldCreateSelectedApproachWhenMissing() {
        Map<String, Object> pkg = packageWithoutSelected();

        boolean applied = ApproachSelectionNormalizer.applyUserSelection(pkg, List.of("A"));

        assertThat(applied).isTrue();
        Map<?, ?> selected = (Map<?, ?>) pkg.get("selectedApproach");
        assertThat(selected.get("id")).isEqualTo("A");
        assertThat(selected.get("source")).isEqualTo(RequirementPackage.SOURCE_USER_SELECTED);
        assertThat((String) selected.get("reason")).isEqualTo("用户通过方案卡选择方案 A");
    }

    @Test
    @DisplayName("快照未命中现成方案 → 保持原样，不改写自定义选择")
    void shouldKeepInferredWhenSelectionDoesNotMatch() {
        Map<String, Object> pkg = packageWithSelected("A", RequirementPackage.SOURCE_LLM_INFERRED,
                "实现简单");
        Map<?, ?> before = (Map<?, ?>) pkg.get("selectedApproach");

        boolean applied = ApproachSelectionNormalizer.applyUserSelection(pkg, List.of("自定义方案"));

        assertThat(applied).isFalse();
        assertThat(pkg.get("selectedApproach")).isSameAs(before);
        assertThat(before.get("source")).isEqualTo(RequirementPackage.SOURCE_LLM_INFERRED);
    }

    @Test
    @DisplayName("空快照 / 空包 → 不改写")
    void shouldIgnoreEmptySelectionOrPackage() {
        Map<String, Object> pkg = packageWithSelected("A", RequirementPackage.SOURCE_LLM_INFERRED,
                "实现简单");

        assertThat(ApproachSelectionNormalizer.applyUserSelection(pkg, List.of())).isFalse();
        assertThat(ApproachSelectionNormalizer.applyUserSelection(null, List.of("A"))).isFalse();
    }

    private static Map<String, Object> packageWithSelected(String id, String source, String reason) {
        Map<String, Object> pkg = packageWithoutSelected();
        Map<String, Object> selected = new LinkedHashMap<>();
        selected.put("id", id);
        selected.put("source", source);
        selected.put("reason", reason);
        pkg.put("selectedApproach", selected);
        return pkg;
    }

    private static Map<String, Object> packageWithoutSelected() {
        Map<String, Object> pkg = new LinkedHashMap<>();
        pkg.put("approaches", List.of(
                Map.of("id", "A", "name", "单体", "summary", "单应用", "tradeoffs", List.of("拆分难")),
                Map.of("id", "B", "name", "微服务", "summary", "多服务", "tradeoffs", List.of("成本高"))));
        return pkg;
    }
}
