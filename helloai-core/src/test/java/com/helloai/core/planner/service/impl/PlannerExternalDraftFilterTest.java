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
    @DisplayName("GT-8 守卫：正向写入 /workspace/repo 改写；负向「不要写」保持原样")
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