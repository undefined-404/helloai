package com.helloai.core.planner.policy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * `RT-2` / `TD-13 S0`：需求规格稳定 ID、渲染、覆盖矩阵的纯函数测试。
 */
@DisplayName("RequirementSpec（RT-2 / S0）")
class RequirementSpecTest {

    private RequirementPackage fullPackage() {
        return new RequirementPackage(
                "完成订单模块改造",
                List.of("订单创建", "订单列表"),
                List.of("不做支付渠道接入"),
                List.of("禁止改对外接口"),
                List.of("创建接口返回 201", "列表分页参数生效"),
                List.of("用户环境为 JDK17"),
                List.of("存量调用方数量未确认"),
                List.of(new RequirementPackage.Approach("A", "方案 A", "复用旧接口", List.of("改动小"))),
                new RequirementPackage.SelectedApproach("A", RequirementPackage.SOURCE_USER_SELECTED, "风险低"),
                List.of(new RequirementPackage.Decision("接口风格", "REST", "与既有模块一致")));
    }

    @Test
    @DisplayName("终稿需求包 → 稳定 ID；只有 R / AC 是 covers 目标")
    void buildsStableIds() {
        RequirementSpec spec = RequirementSpec.fromPackage(fullPackage(), "t", "d");

        assertThat(spec.source()).isEqualTo(RequirementSpec.Source.FINAL);
        assertThat(spec.requirements()).extracting(RequirementSpec.RequirementItem::id)
                .containsExactly("R-001", "R-002");
        assertThat(spec.acceptanceCriteria()).extracting(RequirementSpec.RequirementItem::id)
                .containsExactly("AC-001", "AC-002");
        assertThat(spec.outOfScope()).extracting(RequirementSpec.RequirementItem::id)
                .containsExactly("OOS-001");
        assertThat(spec.antiGoals()).extracting(RequirementSpec.RequirementItem::id)
                .containsExactly("AG-001");
        assertThat(spec.assumptions()).extracting(RequirementSpec.RequirementItem::id)
                .containsExactly("ASM-001");
        assertThat(spec.openQuestions()).extracting(RequirementSpec.RequirementItem::id)
                .containsExactly("UNK-001");
        assertThat(spec.coverIds()).containsExactly("R-001", "R-002", "AC-001", "AC-002");
        assertThat(spec.isCoverId("R-001")).isTrue();
        assertThat(spec.isCoverId("OOS-001")).isFalse();
        assertThat(spec.isCoverId("R-999")).isFalse();
    }

    @Test
    @DisplayName("方案 / 决策也获得稳定 ID；已选方案的原始 id 映射到 APR ID")
    void mapsApproachesAndDecisions() {
        RequirementSpec spec = RequirementSpec.fromPackage(fullPackage(), "t", "d");

        assertThat(spec.approaches()).singleElement().satisfies(a -> {
            assertThat(a.id()).isEqualTo("APR-001");
            assertThat(a.name()).isEqualTo("方案 A");
        });
        assertThat(spec.selectedApproach().id()).isEqualTo("APR-001");
        assertThat(spec.decisions()).singleElement().satisfies(d -> {
            assertThat(d.id()).isEqualTo("DEC-001");
            assertThat(d.topic()).isEqualTo("接口风格");
        });
    }

    @Test
    @DisplayName("无需求包 → RAW 规格，从标题/描述生成 R-001；不改写既有占位文案")
    void rawFallback() {
        RequirementSpec spec = RequirementSpec.fromPackage(RequirementPackage.EMPTY, "做日报", "每日八点生成");

        assertThat(spec.source()).isEqualTo(RequirementSpec.Source.RAW);
        assertThat(spec.requirements()).singleElement().satisfies(r -> {
            assertThat(r.id()).isEqualTo("R-001");
            assertThat(r.text()).isEqualTo("做日报：每日八点生成");
        });
        assertThat(spec.coverIds()).containsExactly("R-001");
        assertThat(RequirementSpecRenderer.render(spec))
                .contains("（本任务未经过澄清链路，无结构化需求包——按任务描述拆解）");
    }

    @Test
    @DisplayName("渲染带稳定 ID 的条目；既有标签保持兼容")
    void rendersWithIds() {
        RequirementSpec spec = RequirementSpec.fromPackage(fullPackage(), "t", "d");
        String rendered = RequirementSpecRenderer.render(spec);

        assertThat(rendered)
                .contains("- 目标：完成订单模块改造")
                .contains("- 范围：")
                .contains("- [R-001] 订单创建")
                .contains("- 任务级验收标准（acceptanceCriteria）：")
                .contains("- [AC-001] 创建接口返回 201")
                .contains("- [OOS-001] 不做支付渠道接入")
                .contains("- [AG-001] 禁止改对外接口")
                .contains("- [ASM-001] 用户环境为 JDK17")
                .contains("- [UNK-001] 存量调用方数量未确认")
                .contains("- [APR-001] 方案 A")
                .contains("- 已选方案：[APR-001]")
                .contains("- [DEC-001] 接口风格 → REST");
    }

    @Test
    @DisplayName("覆盖矩阵：认领 / 未覆盖 / 无归属任务 / 非法 ID 分开报告")
    void coverageMatrix() {
        RequirementSpec spec = RequirementSpec.fromPackage(fullPackage(), "t", "d");
        var result = RequirementCoverage.evaluate(spec, List.of(
                new RequirementCoverage.TaskCoverage("T1", List.of("R-001", "AC-001"), null),
                new RequirementCoverage.TaskCoverage("T2", List.of(), "环境准备"),
                new RequirementCoverage.TaskCoverage("T3", List.of("R-999"), null)));

        assertThat(result.coveredByRequirement())
                .containsEntry("R-001", List.of("T1"))
                .containsEntry("AC-001", List.of("T1"))
                .containsEntry("R-002", List.of());
        assertThat(result.uncoveredRequirementIds()).containsExactly("R-002", "AC-002");
        assertThat(result.tasksWithoutCoverage()).containsExactly("T3");
        assertThat(result.invalidIds()).containsExactly("R-999");
    }

    @Test
    @DisplayName("已决策 / 显式假设接受的 UNK：acceptsUnknown 为真，渲染时不再作为待确认项注入")
    void acceptedUnknownIsFilteredFromPrompt() {
        RequirementPackage pkg = new RequirementPackage(
                "统一接口", List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of("是否统一接口风格"), List.of(), null,
                List.of(new RequirementPackage.Decision("是否统一接口风格", "统一 REST", "用户确认")));
        RequirementSpec spec = RequirementSpec.fromPackage(pkg, "t", "d");

        assertThat(spec.acceptsUnknown(spec.openQuestions().get(0))).isTrue();
        assertThat(spec.acceptsUnknown(new RequirementSpec.RequirementItem("UNK-002", "未覆盖问题"))).isFalse();
        assertThat(RequirementSpecRenderer.render(spec))
                .doesNotContain("[UNK-001]")
                .contains("- 已定决策：")
                .contains("[DEC-001] 是否统一接口风格 → 统一 REST");
    }
}
