package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.tool.ToolContext;
import com.helloai.core.agent.tool.ToolInvocationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GitAuditTools} 与 {@link GitAuditToolContributor} 单测（`GT-3`）。
 *
 * <p><b>两件事值得单独钉</b>：</p>
 * <ol>
 *   <li><b>可用性是两条 AND</b>：只判 {@code git.enabled} 会留下「开着但没配工作区根」的故障态——
 *       工具存在、恒定返回「未就位」，模型无从判断是没配还是坏了。</li>
 *   <li><b>无执行链上下文必须拒绝</b>：内部工具的身份来自带外绑定，未绑定即无法确定读谁的仓库；
 *       放行等于让模型自己指定 taskId 去读别人的工作区。</li>
 * </ol>
 */
@DisplayName("GitAuditTools / 可用性声明（GT-3）")
class GitAuditToolContributorTest {

    private static final String ROOT = "/data/helloai-ws";

    @AfterEach
    void tearDown() {
        ToolInvocationContext.unbind();
    }

    // ---------------------------------------------------------------- 可用性（两条 AND）

    @Test
    @DisplayName("git 未启用 ⇒ 两个工具都被摘除")
    void disabledGitHidesBothTools() {
        GitProperties git = new GitProperties();
        git.setEnabled(false);
        OpenSandboxProperties sandbox = sandboxWithRoot(ROOT);

        assertThat(availability(git, sandbox))
                .containsEntry(GitAuditTools.TOOL_GIT_STATUS, false)
                .containsEntry(GitAuditTools.TOOL_GIT_DIFF, false);
    }

    @Test
    @DisplayName("★git 已启用但没配工作区根 ⇒ 仍然摘除（否则是一个恒失败的工具）")
    void missingWorkspaceRootHidesToolsEvenWhenGitEnabled() {
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        OpenSandboxProperties sandbox = sandboxWithRoot("   ");

        assertThat(availability(git, sandbox))
                .containsEntry(GitAuditTools.TOOL_GIT_STATUS, false)
                .containsEntry(GitAuditTools.TOOL_GIT_DIFF, false);
    }

    @Test
    @DisplayName("两条都成立 ⇒ 可用")
    void enabledPlusRootMakesToolsVisible() {
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        OpenSandboxProperties sandbox = sandboxWithRoot(ROOT);

        assertThat(availability(git, sandbox))
                .containsEntry(GitAuditTools.TOOL_GIT_STATUS, true)
                .containsEntry(GitAuditTools.TOOL_GIT_DIFF, true);
    }

    @Test
    @DisplayName("声明类不承载 @Tool 方法（toolObject 为 null，避免重复注册）")
    void contributorCarriesNoToolObject() {
        GitAuditToolContributor contributor =
                new GitAuditToolContributor(new GitProperties(), sandboxWithRoot(ROOT));
        assertThat(contributor.toolObject()).isNull();
    }

    // ---------------------------------------------------------------- 路径解析

    @Test
    @DisplayName("仓库目录 = {root}/task-{taskId}/repo（与建容器挂的目录同源）")
    void repoDirFollowsWorkspaceLayout() {
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        GitAuditTools tools = newTools(git, sandboxWithRoot(ROOT));

        assertThat(tools.resolveRepoDir(7L)).isEqualTo(Path.of(ROOT).resolve("task-7").resolve("repo"));
    }

    @Test
    @DisplayName("无 taskId / git 未启用 / 无工作区根 ⇒ 解析为 null（调用方据此报「未就位」）")
    void repoDirIsNullWhenUnavailable() {
        GitProperties enabled = new GitProperties();
        enabled.setEnabled(true);

        assertThat(newTools(enabled, sandboxWithRoot(ROOT)).resolveRepoDir(null)).isNull();
        assertThat(newTools(new GitProperties(), sandboxWithRoot(ROOT)).resolveRepoDir(7L)).isNull();
        assertThat(newTools(enabled, sandboxWithRoot("")).resolveRepoDir(7L)).isNull();
    }

    // ---------------------------------------------------------------- 执行链门控

    @Test
    @DisplayName("未绑定执行链上下文 ⇒ 两个工具都拒绝执行")
    void toolsRefuseWithoutBoundContext() {
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        GitAuditTools tools = newTools(git, sandboxWithRoot(ROOT));

        assertThat(tools.internalGitStatus(null, 7L, null))
                .asString().contains("缺少执行链上下文");
        assertThat(tools.internalGitDiff(null, 7L, null, false, null))
                .asString().contains("缺少执行链上下文");
    }

    @Test
    @DisplayName("已绑定但仓库未 clone ⇒ 返回「未就位」而不是抛异常")
    void missingRepoYieldsReadableMessage() {
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        GitAuditTools tools = newTools(git, sandboxWithRoot(ROOT));
        ToolInvocationContext.bind(11L, 7L, 101L, 0);

        assertThat(tools.internalGitStatus(null, null, null))
                .asString().contains("仓库未就位");
    }

    // ---------------------------------------------------------------- 夹具

    private static OpenSandboxProperties sandboxWithRoot(String root) {
        OpenSandboxProperties properties = new OpenSandboxProperties();
        properties.getVolume().setWorkspaceRoot(root);
        return properties;
    }

    /**
     * 工具实例（路径解析已抽到 {@link GitWorkspaceLocator}，两个消费方共用同一份）。
     *
     * <p><b>{@code GT-6} 起多了一个 {@link GitTaskContextPort} 依赖</b>：审计基线要读
     * {@code task.context.gitAuditBase}。本类的用例都不涉及基线取值（那是
     * {@code GitAuditToolsResolveBaseTest} 的职责），故这里给一个恒返回 {@code null} 的桩——
     * <b>但不能传 {@code null} 冒充</b>：那会让「依赖存在」这件事从构造期就消失，
     * 将来真有人把 null 传进生产代码时，这个夹具会掩盖它。</p>
     */
    private static GitAuditTools newTools(GitProperties git, OpenSandboxProperties sandbox) {
        GitTaskContextPort noBaseline = new GitTaskContextPort() {
            @Override
            public String findContextText(Long taskId, String key) {
                return null;
            }

            @Override
            public java.util.Map<String, Object> findContext(Long taskId) {
                return java.util.Map.of();
            }

            @Override
            public void patchContext(Long taskId, java.util.Map<String, Object> patch) {
                // 本类不写上下文
            }

            @Override
            public void patchContextInNewTx(Long taskId, java.util.Map<String, Object> patch) {
                // 本类不写上下文
            }

            @Override
            public java.util.List<Long> listTasksPendingRemoteBranch(int limit) {
                return java.util.List.of();
            }

            @Override
            public java.util.List<Long> listTasksPendingExecutorBranchCleanup(int limit) {
                return java.util.List.of();
            }
        };
        // `GT-6`③：状态读取通道给桩——本套件测的是「工具是否可用」，不测终态提示；
        // 传 NULL 会让「审计要知道子任务状态」这条依赖在测试里彻底消失（判据 39 的测试侧镜像）
        SubTaskQueryPort noStatus = new SubTaskQueryPort() {
            @Override
            public com.helloai.core.agent.port.SubTaskSnapshot findById(Long subTaskId) {
                return null;
            }

            @Override
            public com.helloai.core.agent.port.SubTaskSnapshot findByIdForUpdate(Long subTaskId) {
                return null;
            }

            @Override
            public java.util.List<com.helloai.core.agent.port.SubTaskSnapshot> listRecentlyChanged(
                    java.time.OffsetDateTime since, int limit) {
                return java.util.List.of();
            }

            @Override
            public java.util.List<com.helloai.core.agent.port.SubTaskSnapshot> listByIds(
                    java.util.Collection<Long> subTaskIds) {
                return java.util.List.of();
            }

            @Override
            public boolean isReady(Long subTaskId) {
                return false;
            }

            @Override
            public java.util.List<String> mergeSkills(Long subTaskId) {
                return java.util.List.of();
            }

            @Override
            public boolean isExecutionDense(Long subTaskId) {
                return false;
            }

            @Override
            public boolean requiresOriginalAttachment(Long subTaskId) {
                return false;
            }

            @Override
            public com.helloai.core.agent.port.SubTaskClaimConstraint claimConstraint(Long subTaskId) {
                return null;
            }
        };
        return new GitAuditTools(new GitWorkspaceLocator(git, sandbox), noBaseline, noStatus);
    }

    private static Map<String, Boolean> availability(GitProperties git, OpenSandboxProperties sandbox) {
        Map<String, Predicate<ToolContext>> declared =
                new GitAuditToolContributor(git, sandbox).toolAvailability();
        ToolContext context = ToolContext.empty();
        return Map.of(
                GitAuditTools.TOOL_GIT_STATUS, declared.get(GitAuditTools.TOOL_GIT_STATUS).test(context),
                GitAuditTools.TOOL_GIT_DIFF, declared.get(GitAuditTools.TOOL_GIT_DIFF).test(context));
    }
}
