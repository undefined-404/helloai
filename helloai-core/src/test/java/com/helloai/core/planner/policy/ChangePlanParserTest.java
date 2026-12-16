package com.helloai.core.planner.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ChangePlanParser（RT-5）")
class ChangePlanParserTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("解析方案 JSON：字段 / 证据引用 / 未决项 / Markdown 围栏")
    void parsesPlanWithFence() throws Exception {
        String raw = """
                ```json
                {
                  "goal": "商品导入发布",
                  "nonGoals": ["不做 UI 改造"],
                  "approach": "复用现有导入入口",
                  "impactedModules": [
                    {"name": "trade-mall", "impact": "新增导入接口", "evidenceRef": "abc:pom.xml:1"}
                  ],
                  "contractChanges": [
                    {"kind": "API", "description": "POST /api/import", "evidenceRef": "abc:OrderController.java:1"}
                  ],
                  "risks": [
                    {"description": "导入失败回滚", "mitigation": "事务包裹", "evidenceRef": ""}
                  ],
                  "verificationStrategy": "运行导入测试并检查商城查询",
                  "openDecisions": [
                    {"question": "是否需要缓存", "impact": "HIGH", "requirementRef": "UNK-001"}
                  ]
                }
                ```
                """;

        ChangePlan plan = ChangePlanParser.parse(mapper, raw);

        assertThat(plan.goal()).isEqualTo("商品导入发布");
        assertThat(plan.nonGoals()).containsExactly("不做 UI 改造");
        assertThat(plan.impactedModules()).singleElement().satisfies(m -> {
            assertThat(m.name()).isEqualTo("trade-mall");
            assertThat(m.evidenceRef()).isEqualTo("abc:pom.xml:1");
        });
        assertThat(plan.contractChanges()).singleElement().satisfies(c -> {
            assertThat(c.kind()).isEqualTo("API");
            assertThat(c.description()).isEqualTo("POST /api/import");
        });
        assertThat(plan.risks()).singleElement().satisfies(r -> {
            assertThat(r.description()).isEqualTo("导入失败回滚");
            assertThat(r.evidenceRef()).isNull();
        });
        assertThat(plan.openDecisions()).singleElement().satisfies(d -> {
            assertThat(d.question()).isEqualTo("是否需要缓存");
            assertThat(d.impact()).isEqualTo("HIGH");
            assertThat(d.requirementRef()).isEqualTo("UNK-001");
        });
    }

    @Test
    @DisplayName("容忍 {\"plan\":{...}} 包装；数组缺省为空")
    void toleratesPlanWrapperAndMissingArrays() throws Exception {
        ChangePlan plan = ChangePlanParser.parse(mapper, """
                {"plan":{"goal":"简短任务","approach":"直接修改一个文件","verificationStrategy":"运行单测"}}
                """);

        assertThat(plan.goal()).isEqualTo("简短任务");
        assertThat(plan.approach()).isEqualTo("直接修改一个文件");
        assertThat(plan.nonGoals()).isEmpty();
        assertThat(plan.impactedModules()).isEmpty();
        assertThat(plan.openDecisions()).isEmpty();
    }

    @Test
    @DisplayName("缺 approach / 非 JSON 对象 / 空输出 → 解析失败（上层走既有失败路径）")
    void rejectsInvalidOutput() {
        assertThatThrownBy(() -> ChangePlanParser.parse(mapper, "{\"goal\":\"x\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("approach");
        assertThatThrownBy(() -> ChangePlanParser.parse(mapper, "[{\"goal\":\"x\"}]"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JSON 对象");
        assertThatThrownBy(() -> ChangePlanParser.parse(mapper, "  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("为空");
    }
}
