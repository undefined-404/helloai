package com.helloai.core.planner.policy;

import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.agent.runtime.recon.EvidencePack;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.port.UncertaintyView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PlanCheckEvaluator（RT-7）")
class PlanCheckEvaluatorTest {

    private static final long TASK_ID = 100L;

    @Test
    @DisplayName("覆盖：缺失 R/AC、无归属任务、无效 covers ID 均有可读 finding")
    void reportsCoverageAndInvalidIds() {
        RequirementSpec spec = spec(Map.of(
                "goal", "商品导入",
                "scope", List.of("导入商品", "发布商品"),
                "acceptanceCriteria", List.of("导入成功后可见")));
        SubTaskView covered = draft("c1", "导入", "实现导入", "代码", "验收通过",
                Map.of(SubTaskContextKeys.COVERS, List.of("R-001", "R-999")), List.of());
        SubTaskView support = draft("c2", "支撑", "准备环境", "环境清单", "环境可用",
                Map.of(SubTaskContextKeys.ENABLING_REASON, "为导入提供依赖"), List.of());

        List<DraftGateChecker.Finding> findings =
                PlanCheckEvaluator.evaluate(List.of(covered, support), context(spec, null, null, false));

        assertThat(findings).extracting(DraftGateChecker.Finding::ruleId)
                .contains(DraftGateChecker.G3A_COVERAGE_GAP,
                        DraftGateChecker.G3A_COVER_ID_UNKNOWN)
                .doesNotContain(DraftGateChecker.G3A_TASK_UNATTRIBUTED);
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G3A_COVERAGE_GAP))
                .hasSize(2);
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G3A_COVER_ID_UNKNOWN))
                .singleElement()
                .satisfies(f -> {
                    assertThat(f.draftRef()).isEqualTo("c1");
                    assertThat(f.evidence()).contains("R-999");
                });
    }

    @Test
    @DisplayName("边界：OOS 进入任务内容 / DEC 未继承 / AG 否定验收缺失可读告警")
    void reportsBoundaryAndDecisionFindings() {
        RequirementSpec spec = spec(Map.of(
                "goal", "报表",
                "scope", List.of("新增报表"),
                "outOfScope", List.of("不改既有对外接口语义"),
                "antiGoals", List.of("新增报表不得使查询变慢"),
                "decisions", List.of(Map.of("topic", "保留旧接口", "choice", "必须兼容", "reason", "兼容"))));
        SubTaskView draft = draft("c1", "报表实现", "不改既有对外接口语义 并新增报表", "报表代码",
                "新增报表不得使查询变慢", Map.of(), List.of());

        List<DraftGateChecker.Finding> findings =
                PlanCheckEvaluator.evaluate(List.of(draft), context(spec, null, null, false));

        assertThat(findings).extracting(DraftGateChecker.Finding::ruleId)
                .contains(DraftGateChecker.G6_OOS_LEAK,
                        DraftGateChecker.G6_DECISION_NOT_INHERITED)
                .doesNotContain(DraftGateChecker.G6_ANTI_GOAL_UNCOVERED);
    }

    @Test
    @DisplayName("证据：合法 evidenceRef 通过；未知引用与 GIT 技术断言缺证分别告警")
    void reportsEvidenceFindings() {
        RequirementSpec spec = spec(Map.of("goal", "接口改造"));
        EvidencePack pack = new EvidencePack("abc", "READY", List.of(),
                List.of(new EvidencePack.ModuleFact("trade-mall", "trade-mall", "pom.xml", "Java",
                        List.of(), List.of(), "abc:pom.xml:1")),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        SubTaskView withValid = draft("c1", "接口实现", "新增接口", "代码", "验收通过",
                Map.of(SubTaskContextKeys.EVIDENCE_REFS, List.of("abc:pom.xml:1")), List.of());
        SubTaskView withUnknown = draft("c2", "表结构变更", "修改表结构", "DDL", "验收通过",
                Map.of(SubTaskContextKeys.EVIDENCE_REFS, List.of("abc:missing:9")), List.of());
        SubTaskView missing = draft("c3", "Mapper改造", "修改表字段映射", "代码", "验收通过",
                Map.of(), List.of());

        PlanCheckContext context = context(spec, null, pack, true);
        List<DraftGateChecker.Finding> findings =
                PlanCheckEvaluator.evaluate(List.of(withValid, withUnknown, missing), context);

        assertThat(findings).extracting(DraftGateChecker.Finding::ruleId)
                .contains(DraftGateChecker.G6_EVIDENCE_REF_UNKNOWN,
                        DraftGateChecker.G6_EVIDENCE_MISSING);
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G6_EVIDENCE_REF_UNKNOWN))
                .filteredOn(f -> "c2".equals(f.draftRef()))
                .singleElement()
                .satisfies(f -> assertThat(f.evidence()).contains("abc:missing:9"));
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G6_EVIDENCE_MISSING))
                .filteredOn(f -> "c3".equals(f.draftRef()))
                .hasSize(1);
    }

    @Test
    @DisplayName("未决项：无归属 block；高影响未接受 block；低/中影响未闭环 warn")
    void reportsUnknownOwnershipAndHighImpactBlock() {
        RequirementSpec spec = spec(Map.of(
                "goal", "订单导出",
                "openQuestions", List.of("导出字段范围", "是否需要审计日志")));
        ChangePlan plan = new ChangePlan(null, List.of(), "导出接口", List.of(), List.of(), List.of(),
                "运行导出测试", List.of(
                new ChangePlan.OpenDecision("导出字段范围", "HIGH", "UNK-001"),
                new ChangePlan.OpenDecision("是否需要审计日志", "MEDIUM", "UNK-002")));

        List<DraftGateChecker.Finding> findings =
                PlanCheckEvaluator.evaluate(List.of(), context(spec, plan, null, false));

        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G6_UNK_HIGH_IMPACT))
                .singleElement()
                .satisfies(f -> {
                    assertThat(f.severity()).isEqualTo(DraftGateChecker.SEVERITY_BLOCK);
                    assertThat(f.evidence()).contains("UNK-001");
                });
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G6_UNK_UNRESOLVED))
                .singleElement()
                .satisfies(f -> {
                    assertThat(f.severity()).isEqualTo(DraftGateChecker.SEVERITY_WARN);
                    assertThat(f.evidence()).contains("UNK-002");
                });

        List<DraftGateChecker.Finding> unowned =
                PlanCheckEvaluator.evaluate(List.of(), context(spec, null, null, false));
        assertThat(unowned).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G6_UNK_UNOWNED))
                .hasSize(2)
                .allSatisfy(f -> assertThat(f.severity()).isEqualTo(DraftGateChecker.SEVERITY_BLOCK));
    }

    @Test
    @DisplayName("非 FINAL（RAW / 存量）不产出 PlanCheck findings")
    void skipsRawSpec() {
        RequirementSpec raw = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(Map.of()), "普通任务", "普通描述");
        List<DraftGateChecker.Finding> findings =
                PlanCheckEvaluator.evaluate(List.of(draft("c1", "任务", "内容", "交付", "验收",
                        Map.of(), List.of())), context(raw, null, null, false));

        assertThat(findings).isEmpty();
    }

    private static PlanCheckContext context(RequirementSpec spec, ChangePlan plan,
                                            EvidencePack pack, boolean git) {
        Map<String, Object> taskContext = git
                ? Map.of(RepoDeclaration.KEY_REPO_URL, "https://example.test/repo")
                : Map.of();
        TaskView task = new TaskView(TASK_ID, "任务", "描述", null, null, null, null, null,
                TaskStatus.PLANNING, null, null, taskContext, List.of(), null, null, TaskArchetype.DOCUMENT);
        return new PlanCheckContext(task, spec, plan, pack);
    }

    private static RequirementSpec spec(Map<String, Object> packageFields) {
        return RequirementSpec.fromPackage(RequirementPackageParser.parse(packageFields), "任务", "描述");
    }

    private static SubTaskView draft(String code, String title, String content, String deliverable,
                                     String acceptance, Map<String, Object> context,
                                     List<UncertaintyView> uncertainties) {
        return new SubTaskView(1L, TASK_ID, SubTaskStatus.PENDING, null, 0, title, content,
                deliverable, acceptance, null, null, context, uncertainties, List.of(), null,
                "MEDIUM", null, List.of(), null, null, null, null, null, null, null, code, null);
    }
}
