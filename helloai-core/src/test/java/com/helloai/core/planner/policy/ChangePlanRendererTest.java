package com.helloai.core.planner.policy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ChangePlanRenderer（RT-5）")
class ChangePlanRendererTest {

    @Test
    @DisplayName("渲染目标 / 非目标 / 影响面 / 契约 / 风险 / 验证 / 未决项，并标出无证据断言")
    void rendersAllSectionsAndMarksUnknownEvidence() {
        ChangePlan plan = new ChangePlan(
                "商品导入发布",
                List.of("不做 UI 改造"),
                "复用现有导入入口",
                List.of(new ChangePlan.ImpactedModule("trade-mall", "新增导入接口", "abc:pom.xml:1"),
                        new ChangePlan.ImpactedModule("trade-ui", "管理端入口", null)),
                List.of(new ChangePlan.ContractChange("API", "POST /api/import", null)),
                List.of(new ChangePlan.Risk("导入失败回滚", "事务包裹", "abc:V1.sql:1")),
                "运行导入测试",
                List.of(new ChangePlan.OpenDecision("是否需要缓存", "HIGH", "UNK-001")));

        String text = ChangePlanRenderer.render(plan);

        assertThat(text)
                .contains("- 目标：商品导入发布")
                .contains("不做 UI 改造")
                .contains("trade-mall：新增导入接口（证据：abc:pom.xml:1）")
                .contains("trade-ui：管理端入口（未知 / 待查）")
                .contains("[API] POST /api/import（未知 / 待查）")
                .contains("导入失败回滚（缓解：事务包裹）（证据：abc:V1.sql:1）")
                .contains("验证策略：运行导入测试")
                .contains("是否需要缓存（影响：HIGH） [UNK-001]");
    }

    @Test
    @DisplayName("空方案 → 显式占位")
    void rendersEmptyMarker() {
        assertThat(ChangePlanRenderer.render(null)).isEqualTo("（无方案层）");
    }
}
