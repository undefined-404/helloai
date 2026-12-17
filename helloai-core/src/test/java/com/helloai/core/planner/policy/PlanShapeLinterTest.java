package com.helloai.core.planner.policy;

import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.constant.UncertaintyKind;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.agent.runtime.recon.EvidencePack;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.port.UncertaintyView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PlanShapeLinter（RT-7 / G5_*）")
class PlanShapeLinterTest {

    private static final long TASK_ID = 100L;

    @Test
    @DisplayName("G5_PURE_DOC_DRAFT：BUILD 无文件改动且交付物为文档 / 契约任务除外")
    void detectsPureDocDraft() {
        SubTaskView doc = draft("c1", "交付文档", "交付物说明文档", "文档必须含三章",
                AcceptanceKind.STRUCTURAL, Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "STRUCTURAL"),
                null, null, List.of());
        SubTaskView code = draft("c2", "实现导入", "导入代码", "运行测试通过",
                AcceptanceKind.AUTOMATED, Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED",
                        SubTaskContextKeys.FILE_SCOPE, Map.of("create", List.of("trade-mall/src/Import.java"))),
                null, null, List.of());
        SubTaskView contract = draft("c3", "契约", "接口契约文档", "契约完整",
                AcceptanceKind.REVIEWED, Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "REVIEWED"),
                null, 1, List.of());

        List<DraftGateChecker.Finding> findings =
                PlanShapeLinter.lint(List.of(doc, code, contract), context("单模块导入", null, true, null));

        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_PURE_DOC_DRAFT))
                .singleElement()
                .satisfies(f -> assertThat(f.draftRef()).isEqualTo("c1"));
    }

    @Test
    @DisplayName("G5_OVER_SPLIT：超过形态建议上限 / 同域父目录重叠；钉死数量优先")
    void detectsOverSplitAndSameDomain() {
        List<SubTaskView> five = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            five.add(codeDraft("c" + i, "实现 " + i));
        }
        List<DraftGateChecker.Finding> countFindings =
                PlanShapeLinter.lint(five, context("单模块导入", null, true, null));
        assertThat(countFindings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_OVER_SPLIT))
                .anySatisfy(f -> assertThat(f.evidence()).contains("5").contains("4"));

        List<DraftGateChecker.Finding> pinnedFindings =
                PlanShapeLinter.lint(five, context("单模块导入", null, true, 5));
        assertThat(pinnedFindings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_OVER_SPLIT))
                .isEmpty();

        SubTaskView a = draft("d1", "后端 A", "代码", "运行测试",
                AcceptanceKind.AUTOMATED, Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED",
                        SubTaskContextKeys.FILE_SCOPE, Map.of("modify", List.of("trade-mall/src/A.java"))),
                null, null, List.of());
        SubTaskView b = draft("d2", "后端 B", "代码", "运行测试",
                AcceptanceKind.AUTOMATED, Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED",
                        SubTaskContextKeys.FILE_SCOPE, Map.of("modify", List.of("trade-mall/src/B.java"))),
                null, null, List.of());
        List<DraftGateChecker.Finding> sameDomain =
                PlanShapeLinter.lint(List.of(a, b), context("单模块导入", null, true, null));
        assertThat(sameDomain).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_OVER_SPLIT))
                .isNotEmpty();
    }

    @Test
    @DisplayName("G5_CONTRACT_UNNECESSARY：单模块 / 无并行信号时契约子任务告警；多服务并行边界不告警")
    void detectsUnnecessaryContractOnlyWhenNotParallelBoundary() {
        SubTaskView contract = draft("c1", "契约定义", "接口契约文档", "契约完整",
                AcceptanceKind.REVIEWED, Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "REVIEWED"),
                null, 1, List.of());

        List<DraftGateChecker.Finding> single =
                PlanShapeLinter.lint(List.of(contract), context("单模块导入", pack(1), true, null));
        assertThat(single).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_CONTRACT_UNNECESSARY))
                .isNotEmpty();

        List<DraftGateChecker.Finding> parallel =
                PlanShapeLinter.lint(List.of(contract), context("跨服务并行交付", pack(2), true, null));
        assertThat(parallel).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_CONTRACT_UNNECESSARY))
                .isEmpty();
    }

    @Test
    @DisplayName("G5_STATIC_ACCEPTANCE：静态断言缺行为命令告警；声明 verifiesCode=true 的命令不告警")
    void detectsStaticAcceptance() {
        SubTaskView noCommand = draft("c1", "实现", "代码", "grep 存在 X 文件",
                AcceptanceKind.AUTOMATED, Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED"),
                null, null, List.of());
        List<DraftGateChecker.Finding> flagged =
                PlanShapeLinter.lint(List.of(noCommand), context("单模块导入", null, true, null));
        assertThat(flagged).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_STATIC_ACCEPTANCE))
                .singleElement();

        Map<String, Object> command = Map.of("cmd", "mvn test", "verifiesCode", true);
        SubTaskView withCommand = draft("c2", "实现", "代码", "grep 存在 X 文件",
                AcceptanceKind.AUTOMATED, Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED",
                        AcceptanceCommand.CONTEXT_KEY, command),
                null, null, List.of());
        List<DraftGateChecker.Finding> notFlagged =
                PlanShapeLinter.lint(List.of(withCommand), context("单模块导入", null, true, null));
        assertThat(notFlagged).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_STATIC_ACCEPTANCE))
                .isEmpty();
    }

    @Test
    @DisplayName("G5_DUPLICATE_UNCERTAINTY / G5_INLINE_CONSTRAINT_COPY：重复缺口与平台约束复制")
    void detectsDuplicateUncertaintyAndInlineConstraintCopy() {
        List<UncertaintyView> duplicated = List.of(
                new UncertaintyView(UncertaintyKind.UNCONFIRMED.name(), "接口是否有存量调用方未确认", "U1", List.of(), "MEDIUM"));
        SubTaskView first = draft("c1", "导入", "代码", "运行测试", AcceptanceKind.AUTOMATED,
                Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED"),
                null, null, duplicated);
        SubTaskView second = draft("c2", "发布", "代码", "运行测试", AcceptanceKind.AUTOMATED,
                Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED"), null, null, duplicated);
        List<DraftGateChecker.Finding> duplicatedFindings =
                PlanShapeLinter.lint(List.of(first, second), context("单模块导入", null, true, null));
        assertThat(duplicatedFindings)
                .filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_DUPLICATE_UNCERTAINTY))
                .singleElement();

        String copied = "验收命令不得包含 git（验收层按 no-git 契约禁止 git），只断言文件与内容。";
        SubTaskView copy = draft("c3", "实现", "代码", "运行测试", AcceptanceKind.AUTOMATED,
                Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED"), copied, null, List.of());
        List<DraftGateChecker.Finding> copyFindings =
                PlanShapeLinter.lint(List.of(copy), context("单模块导入", null, true, null));
        assertThat(copyFindings)
                .filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_INLINE_CONSTRAINT_COPY))
                .singleElement();
    }

    @Test
    @DisplayName("生效范围：非 GIT / 非 BUILD / 非 FINAL 不产出 G5")
    void scopeIsGitBuildFinalOnly() {
        SubTaskView doc = draft("c1", "文档", "说明文档", "三章", AcceptanceKind.STRUCTURAL,
                Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "STRUCTURAL"), null, null, List.of());
        List<SubTaskView> drafts = List.of(doc);

        assertThat(PlanShapeLinter.lint(drafts, context("单模块", null, false, null))).isEmpty();
        assertThat(PlanShapeLinter.lint(drafts, context("单模块", null, true, null, TaskArchetype.DOCUMENT)))
                .isEmpty();
        PlanCheckContext rawSpec = new PlanCheckContext(
                new TaskView(TASK_ID, "任务", "描述", null, null, null, null, null, TaskStatus.PLANNING,
                        null, null, Map.of(RepoDeclaration.KEY_REPO_URL, "https://example.test/repo"),
                        List.of(), null, null, TaskArchetype.BUILD),
                RequirementSpec.fromPackage(RequirementPackageParser.parse(Map.of()), "任务", "描述"),
                null, null);
        assertThat(PlanShapeLinter.lint(drafts, rawSpec)).isEmpty();
    }

    private static SubTaskView codeDraft(String code, String title) {
        return draft(code, title, "实现代码", "运行测试", AcceptanceKind.AUTOMATED,
                Map.of(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED"), null, null, List.of());
    }

    private static SubTaskView draft(String code, String title, String deliverable, String acceptance,
                                     AcceptanceKind kind, Map<String, Object> context, String constraints,
                                     Integer contract, List<UncertaintyView> uncertainties) {
        Map<String, Object> safeContext = context == null ? new HashMap<>() : new HashMap<>(context);
        return new SubTaskView(1L, TASK_ID, SubTaskStatus.PENDING, null, 0, title, "执行内容",
                deliverable, acceptance, kind, constraints, safeContext, uncertainties, List.of(), null,
                "MEDIUM", contract, List.of(), null, null, null, null, null, null, null, code, null);
    }

    private static PlanCheckContext context(String description, EvidencePack pack, boolean git, Integer pinned) {
        return context(description, pack, git, pinned, TaskArchetype.BUILD);
    }

    private static PlanCheckContext context(String description, EvidencePack pack, boolean git,
                                            Integer pinned, TaskArchetype archetype) {
        Map<String, Object> taskContext = new HashMap<>();
        if (git) {
            taskContext.put(RepoDeclaration.KEY_REPO_URL, "https://example.test/repo");
        }
        if (pinned != null) {
            taskContext.put(TaskContextKeys.SUBTASK_COUNT, pinned);
        }
        TaskView task = new TaskView(TASK_ID, "任务", description, null, null, null, null, null,
                TaskStatus.PLANNING, null, null, taskContext, List.of(), null, null, archetype);
        RequirementSpec spec = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(Map.of("goal", "目标")), "任务", description);
        ChangePlan plan = new ChangePlan("目标", List.of(), "做法", List.of(), List.of(), List.of(),
                "验证", List.of());
        return new PlanCheckContext(task, spec, plan, pack);
    }

    private static EvidencePack pack(int modules) {
        List<EvidencePack.ModuleFact> facts = new ArrayList<>();
        for (int i = 0; i < modules; i++) {
            facts.add(new EvidencePack.ModuleFact("m" + i, "m" + i, "pom.xml", "Java",
                    List.of(), List.of(), "abc:m" + i + "/pom.xml:1"));
        }
        return new EvidencePack("abc", "READY", List.of(), List.copyOf(facts), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of());
    }
}
