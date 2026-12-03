package com.helloai.core.planner.service.impl;

import com.helloai.core.planner.service.PlannerAnalysisService.PlanDraftItem;
import com.helloai.core.task.port.TaskView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 外部执行者感知的规划过滤：去内部工具/勘察子任务，并重映射依赖。 */
@DisplayName("外部执行者规划过滤（GT-9）")
class PlannerExternalDraftFilterTest {

    @Test
    @DisplayName("★外部-only：前序已创建文件的「终检 / 幂等复核」续拆是冗余子任务，必须剔除（GT-9 探针 3 条回归）")
    void dropsRedundantFollowUpVerificationOfEarlierCreatedFile() {
        PlanDraftItem write = item("新增 gt9-preflight-probe.txt 并提交推送",
                "写文件后执行 git add、git commit、git push 到执行者分支", null);
        write.setFileScopeNode(scope(List.of("gt9-preflight-probe.txt"), List.of()));

        PlanDraftItem charCheck = item("探针文件编码与「恰好一行」终检，必要时以同一条提交修正",
                "若检查不通过则以 --amend 修正同一条提交，再 git push 到执行者分支", List.of(1));
        charCheck.setFileScopeNode(scope(List.of(), List.of("gt9-preflight-probe.txt")));

        PlanDraftItem remoteCheck = item("执行者分支远端同源确认与幂等复核（反目标防线）",
                "若远端不一致则重新推送同一条提交；执行者自行完成 git 操作与 push", List.of(1, 2));
        remoteCheck.setFileScopeNode(scope(List.of(), List.of("gt9-preflight-probe.txt")));

        List<PlanDraftItem> out = PlannerDecomposeAsyncServiceImpl.filterExternalExecutorDrafts(
                new ArrayList<>(List.of(write, charCheck, remoteCheck)), true);

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getTitle()).contains("新增");
    }

    @Test
    @DisplayName("★外部-only：无 fileScope 的「变更集纯净性核验」仍须剔除（GT-9 第 6 轮回归）")
    void dropsPurityReviewWithoutFileScope() {
        PlanDraftItem write = item("新增 gt9-preflight-probe.txt 并提交推送到执行者分支",
                "写文件后执行 git add、git commit、git push 到执行者分支", null);
        write.setFileScopeNode(scope(List.of("gt9-preflight-probe.txt"), List.of()));

        PlanDraftItem purity = item("变更集纯净性核验与多余 diff 的必要回退",
                "若发现多余 diff 则回退后重新 commit 并重新 git push origin HEAD 到执行者分支", List.of(1));

        List<PlanDraftItem> out = PlannerDecomposeAsyncServiceImpl.filterExternalExecutorDrafts(
                new ArrayList<>(List.of(write, purity)), true);

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getTitle()).contains("新增");
    }

    @Test
    @DisplayName("外部-only：修改前序文件但属于新增交付（非复核语义 / 带新 create）⇒ 保留")
    void keepsNonVerificationFollowUpTouchingEarlierFile() {
        PlanDraftItem write = item("新增 config.yml", "写文件并 push", null);
        write.setFileScopeNode(scope(List.of("config.yml"), List.of()));

        PlanDraftItem feature = item("在 config.yml 增加超时配置项",
                "修改配置后执行 git add、git commit、git push", List.of(1));
        feature.setFileScopeNode(scope(List.of(), List.of("config.yml")));

        PlanDraftItem newDeliverable = item("复核结果落盘并新增 report.md",
                "写报告后执行 git add、git commit、git push", List.of(1));
        newDeliverable.setFileScopeNode(scope(List.of("report.md"), List.of("config.yml")));

        List<PlanDraftItem> out = PlannerDecomposeAsyncServiceImpl.filterExternalExecutorDrafts(
                new ArrayList<>(List.of(write, feature, newDeliverable)), true);

        assertThat(out).hasSize(3);
    }

    private static com.fasterxml.jackson.databind.JsonNode scope(List<String> create, List<String> modify) {
        var factory = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        var node = factory.objectNode();
        if (!create.isEmpty()) {
            var array = factory.arrayNode();
            create.forEach(array::add);
            node.set("create", array);
        }
        if (!modify.isEmpty()) {
            var array = factory.arrayNode();
            modify.forEach(array::add);
            node.set("modify", array);
        }
        return node;
    }

    private static PlanDraftItem item(String title, String content, List<Integer> deps) {
        PlanDraftItem d = new PlanDraftItem();
        d.setTitle(title);
        d.setContent(content);
        d.setAcceptance("验收说明");
        d.setDependsOn(deps);
        return d;
    }

    @Test
    @DisplayName("外部-only：去掉勘察与 internal_* 子任务，保留下来的代码任务依赖重映射为空")
    void filtersInternalAndReconDrafts() {
        PlanDraftItem recon = item("勘察 secmis 仓库根落点与基线", "只读勘察", null);
        PlanDraftItem code = item("新增 gt9-probe.txt", "写文件并 push", List.of(1));
        PlanDraftItem summary = item("调用 internal_commit_stage 汇总", "内部工具不可用", List.of(2));

        List<PlanDraftItem> out = PlannerDecomposeAsyncServiceImpl.filterExternalExecutorDrafts(
                new ArrayList<>(List.of(recon, code, summary)), true);

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getTitle()).contains("新增");
        assertThat(out.get(0).getDependsOn()).isEmpty();
    }

    @Test
    @DisplayName("非外部执行者 / 过滤为空：保持原列表，不产出空计划")
    void keepsOriginalWhenNotExternalOrEmpty() {
        List<PlanDraftItem> items = new ArrayList<>(List.of(
                item("勘察基线", "只读", null),
                item("调用 internal_commit_stage", "内部工具", List.of(1))));
        assertThat(PlannerDecomposeAsyncServiceImpl.filterExternalExecutorDrafts(items, false))
                .hasSize(2);
        assertThat(PlannerDecomposeAsyncServiceImpl.filterExternalExecutorDrafts(items, true))
                .hasSize(2);
    }

    @Test
    @DisplayName("★外部-only：剔除只读复验 / 取证 / 汇总类草案（模型不遵守契约时的兜底）")
    void dropsReadOnlyVerifyAndSummaryDrafts() {
        PlanDraftItem write = item("新增 gt9-probe.txt 并推送", "写文件并 push", null);
        PlanDraftItem verify = item("gt9-probe.txt 字节级与幂等复验", "只读复验", List.of(1));
        PlanDraftItem recon = item("克隆 sport-test 并确认仓库根与执行者分支基线", "只读记录基线", null);
        PlanDraftItem cloneReady = item("克隆 sport-test 并切换到执行者分支，完成环境就绪", "只读准备", null);
        PlanDraftItem cloneReadyEn = item("完成 sport-test 仓库 clone 与执行者分支就位", "只读准备", null);
        PlanDraftItem evidence = item("交付取证说明：分支与 commit sha", "只读取证", List.of(1, 2));

        List<PlanDraftItem> out = PlannerDecomposeAsyncServiceImpl.filterExternalExecutorDrafts(
                new ArrayList<>(List.of(recon, cloneReady, cloneReadyEn, write, verify, evidence)), true);

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getTitle()).contains("新增");
    }

    @Test
    @DisplayName("交付动作判据：否定式与被动提及不算，肯定动作才算")
    void gitDeliveryPredicateSanity() {
        assertThat(item("勘察 x", "只读勘察", null).getTitle().startsWith("勘察")).isTrue();
        assertThat(PlannerDecomposeAsyncServiceImpl.hasAffirmativeGitDelivery("只读勘察")).isFalse();
        assertThat(PlannerDecomposeAsyncServiceImpl.hasAffirmativeGitDelivery("写文件并 push")).isTrue();
        assertThat(PlannerDecomposeAsyncServiceImpl.hasAffirmativeGitDelivery(
                "只读核验已推送分支；不执行 add / commit / push，不补提交")).isFalse();
    }

    @Test
    @DisplayName("★外部-only：只读核验草案里出现否定式 commit/push，不算自包含交付，必须剔除（GT-9 探针回归）")
    void dropsReadOnlyPurityReviewWithNegatedGitVerbs() {
        PlanDraftItem write = item("新增 gt9-preflight-probe.txt 并提交推送到执行者分支",
                "写文件后执行 git add、git commit、git push 到执行者分支", null);
        PlanDraftItem purity = item("变更集纯净性核验：仅一个新增文件",
                "只读核验已推送分支；不执行 add / commit / push，不补提交，不 checkout",
                List.of(1));

        List<PlanDraftItem> out = PlannerDecomposeAsyncServiceImpl.filterExternalExecutorDrafts(
                new ArrayList<>(List.of(write, purity)), true);

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getTitle()).contains("新增");
    }

    @Test
    @DisplayName("外部-only：否定分句之后仍有肯定提交动作 ⇒ 保留（否定与肯定混写）")
    void keepsDraftWithAffirmativeDeliveryAfterNegatedHints() {
        PlanDraftItem mixed = item("新增探针并提交",
                "不要创建任务分支；不得 merge；执行者自行 git add / commit，并 push 到执行者分支", null);

        assertThat(PlannerDecomposeAsyncServiceImpl.filterExternalExecutorDrafts(
                new ArrayList<>(List.of(mixed)), true)).hasSize(1);
    }

    @Test
    void rewritesPositivePlatformPathButKeepsNegativeHint() {
        String positive = "在 /workspace/repo 新增 gt8-probe.txt，并执行 test -f gt8-probe.txt。";
        String negative = "不要写 /workspace/repo；只在 workDir 内操作。";

        assertThat(PlannerDecomposeAsyncServiceImpl.rewritePlatformRepoPath(positive, "workDir"))
                .isEqualTo("在 workDir 新增 gt8-probe.txt，并执行 test -f gt8-probe.txt。");
        assertThat(PlannerDecomposeAsyncServiceImpl.rewritePlatformRepoPath(negative, "workDir"))
                .isEqualTo(negative);
    }

    @Test
    @DisplayName("GT-8 验收规格兜底：mvn 命令缺 spec ⇒ 自动补 java（默认 python 镜像没有 Maven）")
    void injectsJavaSpecForMavenCommand() {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("cmd", "mvn -q -o test -Dtest=EnvUtilsTest && echo ACCEPTANCE_OK");

        Map<String, Object> out = PlannerDecomposeAsyncServiceImpl.injectAcceptanceSpec(command);

        assertThat(out.get("spec")).isEqualTo("java");
        assertThat(command).doesNotContainKey("spec");
    }

    @Test
    @DisplayName("GT-8 验收规格兜底：显式规格（含非 java）一律尊重，不覆盖")
    void keepsExplicitSpec() {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("cmd", "mvn -q test");
        command.put("spec", "node");

        assertThat(PlannerDecomposeAsyncServiceImpl.injectAcceptanceSpec(command)).isSameAs(command);
    }

    @Test
    @DisplayName("GT-8 验收规格兜底：非 mvn 命令与 mvn 词片段都不加规格")
    void leavesNonMavenCommandsUntouched() {
        Map<String, Object> plain = new LinkedHashMap<>();
        plain.put("cmd", "test -f a.txt && echo ACCEPTANCE_OK");
        assertThat(PlannerDecomposeAsyncServiceImpl.injectAcceptanceSpec(plain)).isSameAs(plain);

        Map<String, Object> fragment = new LinkedHashMap<>();
        fragment.put("cmd", "cat amvn.txt");
        assertThat(PlannerDecomposeAsyncServiceImpl.injectAcceptanceSpec(fragment)).isSameAs(fragment);
    }

    @Test
    @DisplayName("GT-9 验收命令：git 任务的 /workspace/repo 绝对路径改为相对 cwd，平台 cwd 移除")
    void sanitizesAcceptanceCommandForGitTask() {
        TaskView gitTask = task(Map.of("repoUrl", "https://gitee.com/org/repo"));
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("cmd", "test -f /workspace/repo/gt9-probe.txt && grep -q ok /workspace/repo/gt9-probe.txt");
        command.put("cwd", "/workspace/repo");

        Map<String, Object> out = PlannerDecomposeAsyncServiceImpl.sanitizeAcceptanceCommand(gitTask, command);

        assertThat(out.get("cmd")).isEqualTo("test -f ./gt9-probe.txt && grep -q ok ./gt9-probe.txt");
        assertThat(out).doesNotContainKey("cwd");
    }

    @Test
    @DisplayName("GT-9 验收命令：非 git 任务保持原命令与 cwd")
    void keepsAcceptanceCommandForNonGitTask() {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("cmd", "test -f /workspace/repo/gt9-probe.txt");
        command.put("cwd", "/workspace/repo");

        Map<String, Object> out = PlannerDecomposeAsyncServiceImpl.sanitizeAcceptanceCommand(
                task(Map.of()), command);

        assertThat(out).isSameAs(command);
    }

    private static TaskView task(Map<String, Object> context) {
        return new TaskView(1L, "t", "d", null, null, null, null, Map.of(),
                null, null, null, context, null, null, null, null, null, null);
    }
}