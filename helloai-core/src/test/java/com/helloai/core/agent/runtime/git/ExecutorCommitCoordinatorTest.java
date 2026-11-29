package com.helloai.core.agent.runtime.git;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ExecutorCommitCoordinator} 单测（`GT-4` 代提交调用入口）。
 *
 * <p><b>为什么这里全用 mock</b>：真提交路径已由 {@link ExecutorCommitServiceTest} 用真实仓库覆盖；
 * 本类要交付的是<b>判定</b>——「这次到底该不该提交、缺什么就说什么」——把真实 IO 混进来只会让
 * 失败原因难以归因。</p>
 *
 * <p><b>最要紧的四条</b>：</p>
 * <ol>
 *   <li>非 git 任务<b>零动作</b>（不调提交），否则每个写作任务都会多一次「找不到仓库」的失败留痕；</li>
 *   <li>载荷残缺<b>指名缺项</b>，不猜着补——缺 {@code baseSha} 就是不知道父提交；</li>
 *   <li>失败结论<b>带原因</b>，不能只说「失败了」（这是调用方唯一的留痕内容）；</li>
 *   <li>提交说明的截断<b>必须标注</b>，不做静默截断。</li>
 * </ol>
 */
@DisplayName("ExecutorCommitCoordinator（GT-4 代提交入口）")
class ExecutorCommitCoordinatorTest {

    private static final Long TASK_ID = 33L;
    private static final Long SUB_TASK_ID = 22L;
    private static final Long AGENT_ID = 11L;

    private static final String BRANCH = "helloai/t33-s22-a1";

    @TempDir
    Path tempDir;

    private ExecutorCommitService commitService;
    private GitWorkspaceLocator workspaceLocator;
    private ExecutorCommitCoordinator coordinator;

    @BeforeEach
    void setUp() {
        commitService = mock(ExecutorCommitService.class);
        workspaceLocator = mock(GitWorkspaceLocator.class);
        coordinator = new ExecutorCommitCoordinator(commitService, workspaceLocator);
    }

    // ---------------------------------------------------------------- 非 git 任务

    @Test
    @DisplayName("context 为 null ⇒ NOT_APPLICABLE，且不调提交")
    void shouldSkipWhenContextNull() throws Exception {
        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, null, "标题", "产出");

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.NOT_APPLICABLE);
        assertThat(outcome.noteworthy()).isFalse();
        verify(commitService, never()).commit(any(), anyString(), anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("context 无 gitDispatch 键 ⇒ NOT_APPLICABLE（非 git 任务零副作用）")
    void shouldSkipWhenNoDispatchPayload() throws Exception {
        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, Map.of("gateFindings", "x"), "标题", "产出");

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.NOT_APPLICABLE);
        verify(commitService, never()).commit(any(), anyString(), anyLong(), anyLong(), any(), any());
    }

    // ---------------------------------------------------------------- 阶段提交（GT-4②）

    @Test
    @DisplayName("GT-4② 阶段提交：非 git 任务 ⇒ NOT_APPLICABLE，不调提交")
    void stagedSkipsNonGitTask() throws Exception {
        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitStaged(
                TASK_ID, SUB_TASK_ID, AGENT_ID, Map.of("gateFindings", "x"), "阶段一", null);

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.NOT_APPLICABLE);
        verify(commitService, never()).commit(any(), anyString(), anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("GT-4② 阶段提交：模型给的 subject 原样传给代提交")
    void stagedUsesProvidedSubject() throws Exception {
        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(tempDir);
        when(commitService.commit(eq(tempDir), eq(BRANCH), eq(SUB_TASK_ID), eq(AGENT_ID),
                eq("阶段一：补 EnvUtils"), any()))
                .thenReturn(new ExecutorCommitService.CommitResult("sha-1", "parent", true));

        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitStaged(
                TASK_ID, SUB_TASK_ID, AGENT_ID, fullContext(), "阶段一：补 EnvUtils", null);

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.COMMITTED);
        assertThat(outcome.sha()).isEqualTo("sha-1");
        verify(commitService).commit(eq(tempDir), eq(BRANCH), eq(SUB_TASK_ID), eq(AGENT_ID),
                eq("阶段一：补 EnvUtils"), any());
    }

    // ---------------------------------------------------------------- 载荷 / 坐标不完整

    @Test
    @DisplayName("★ 载荷残缺 ⇒ FAILED 且指名缺项（不猜着补）")
    void shouldFailLoudlyWhenPayloadIncomplete() throws Exception {
        Map<String, Object> context = Map.of(GitDispatchPayload.KEY, Map.of(
                RepoDeclaration.KEY_REPO_URL, "https://example.com/a.git",
                RepoDeclaration.KEY_BRANCH_NAME, BRANCH,
                RepoDeclaration.KEY_START_FROM, GitDispatchPayload.START_FROM_FRESH));

        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, context, "标题", "产出");

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.FAILED);
        assertThat(outcome.message()).contains("baseSha");
        verify(commitService, never()).commit(any(), anyString(), anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("agentId 缺失 ⇒ FAILED（没有 Agent-Id trailer 的提交无法归属）")
    void shouldFailWhenAgentIdMissing() throws Exception {
        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, null, fullContext(), "标题", "产出");

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.FAILED);
        assertThat(outcome.message()).contains("agentId");
    }

    // ---------------------------------------------------------------- 仓库定位

    @Test
    @DisplayName("仓库目录定位不到 ⇒ FAILED，且两个可能原因都写进原因里")
    void shouldFailWhenRepoDirUnresolvable() throws Exception {
        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(null);

        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, fullContext(), "标题", "产出");

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.FAILED);
        // 这一层无法区分「git 没启用」与「没配工作区根」⇒ 两个都点名，排障少绕一圈
        assertThat(outcome.message()).contains("helloai.git.enabled").contains("workspace-root");
    }

    // ---------------------------------------------------------------- 提交结论

    @Test
    @DisplayName("有改动 ⇒ COMMITTED，带回分支与 sha")
    void shouldReportCommitted() throws Exception {
        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(tempDir);
        when(commitService.commit(eq(tempDir), eq(BRANCH), eq(SUB_TASK_ID), eq(AGENT_ID), anyString(), any()))
                .thenReturn(new ExecutorCommitService.CommitResult("abcdef1", "parent0", true));

        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, fullContext(), "改了点东西", "产出正文");

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.COMMITTED);
        assertThat(outcome.committed()).isTrue();
        assertThat(outcome.branch()).isEqualTo(BRANCH);
        assertThat(outcome.sha()).isEqualTo("abcdef1");
    }

    @Test
    @DisplayName("无改动 ⇒ UNCHANGED（不建空提交，否则复用判据会白烧一个序号）")
    void shouldReportUnchanged() throws Exception {
        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(tempDir);
        when(commitService.commit(any(), anyString(), anyLong(), anyLong(), any(), any()))
                .thenReturn(new ExecutorCommitService.CommitResult("tip0", null, false));

        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, fullContext(), "标题", null);

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.UNCHANGED);
        assertThat(outcome.committed()).isFalse();
        assertThat(outcome.noteworthy()).isTrue();
    }

    @Test
    @DisplayName("提交抛 CommitException ⇒ 收成 FAILED + 原因（不向上抛）")
    void shouldConvertCommitExceptionToFailedOutcome() throws Exception {
        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(tempDir);
        when(commitService.commit(any(), anyString(), anyLong(), anyLong(), any(), any()))
                .thenThrow(new ExecutorCommitService.CommitException("执行者分支不存在"));

        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, fullContext(), "标题", "产出");

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.FAILED);
        assertThat(outcome.message()).contains("执行者分支不存在");
    }

    // ---------------------------------------------------------------- 提交说明

    @Test
    @DisplayName("★ 标题过长截断并标注；产出超长截断并标注（不静默截断）")
    void shouldAnnotateTruncation() throws Exception {
        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(tempDir);
        when(commitService.commit(any(), anyString(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(new ExecutorCommitService.CommitResult("abcdef1", "p", true));

        String longTitle = "标".repeat(100);
        String longOutput = "字".repeat(1000);
        coordinator.commitIfDeclared(TASK_ID, SUB_TASK_ID, AGENT_ID, fullContext(), longTitle, longOutput);

        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(commitService).commit(any(), anyString(), anyLong(), anyLong(),
                subject.capture(), body.capture());

        assertThat(subject.getValue()).hasSize(73).endsWith("…");
        assertThat(body.getValue()).contains("…").contains("1000");
    }

    @Test
    @DisplayName("标题空白 ⇒ 兜底成「子任务 s{id} 执行产出」（只影响一句说明，不改变基线）")
    void shouldFallbackSubjectWhenTitleBlank() throws Exception {
        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(tempDir);
        when(commitService.commit(any(), anyString(), anyLong(), anyLong(), anyString(), any()))
                .thenReturn(new ExecutorCommitService.CommitResult("abcdef1", "p", true));

        coordinator.commitIfDeclared(TASK_ID, SUB_TASK_ID, AGENT_ID, fullContext(), "   ", "产出");

        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(commitService).commit(any(), anyString(), anyLong(), anyLong(), subject.capture(), any());
        assertThat(subject.getValue()).isEqualTo("子任务 s22 执行产出");
    }

    // ---------------------------------------------------------------- GT-8 丙形态：执行方 clone

    /**
     * `GT-8` 丙形态：载荷带 {@code workDir} ⇒ 必须在**执行方 clone** 里提交，不能在平台仓。
     *
     * <h2>★ 这两条此前一条都没有（判据 39 第二形态）</h2>
     * <p>{@link #fullContext()} 走四参构造，{@code workDir} 恒 {@code null} ⇒
     * {@code if (payload.workDir() != null)} 整段从未被执行。把它删掉，上面 9 例仍然全绿——
     * 这跟「没写这段」的后果完全一样，只是更难发现。</p>
     *
     * <p><b>为什么错了不会报错</b>：留在平台仓里算快照会得到「工作区与父提交相同」的
     * {@code UNCHANGED}，被读成「这次没改动」。而它确实改了，只是改在另一个仓库里。
     * 于是子任务报「无改动」、合并拿不到提交、审计也查不到——三处都是「正常」，
     * 只有交付物不见了。</p>
     */
    @Test
    @DisplayName("★ 载荷带 workDir ⇒ 提交发生在执行方 clone 目录，不是平台仓")
    void shouldCommitInExecutorCloneWhenWorkDirDeclared() throws Exception {
        Path platformRepo = tempDir.resolve("platform");
        Path execRepo = tempDir.resolve("exec-s22");
        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(platformRepo);
        when(workspaceLocator.execRepoDir(TASK_ID, SUB_TASK_ID)).thenReturn(execRepo);
        when(commitService.commit(eq(execRepo), eq(BRANCH), eq(SUB_TASK_ID), eq(AGENT_ID), anyString(), any()))
                .thenReturn(new ExecutorCommitService.CommitResult("execSha1", "p", true));

        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, contextWithWorkDir("/workspace/exec/s22/repo"),
                "标题", "产出");

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.COMMITTED);
        assertThat(outcome.sha()).isEqualTo("execSha1");
        // ★真正的判据：提交落在哪个目录。落在平台仓会得到 UNCHANGED 且不报错
        verify(commitService).commit(eq(execRepo), eq(BRANCH), eq(SUB_TASK_ID), eq(AGENT_ID),
                anyString(), any());
        verify(commitService, never()).commit(eq(platformRepo), anyString(), anyLong(), anyLong(),
                any(), any());
    }

    @Test
    @DisplayName("载荷带 workDir 但定位不到执行方目录 ⇒ FAILED（不回落平台仓）")
    void shouldFailWhenWorkDirDeclaredButExecDirUnresolvable() throws Exception {
        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(tempDir.resolve("platform"));
        when(workspaceLocator.execRepoDir(TASK_ID, SUB_TASK_ID)).thenReturn(null);

        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, contextWithWorkDir("/workspace/exec/s22/repo"),
                "标题", "产出");

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.FAILED);
        assertThat(outcome.message()).contains("exec/s" + SUB_TASK_ID);
        // ★不许回落平台仓：回落会让「变更互覆」变成偶发缺陷——大部分时候正常、
        //   偶尔两个 agent 抢同一份工作区，且两次都报成功
        verify(commitService, never()).commit(any(), anyString(), anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("★ exec 仓干净但平台仓有改动 ⇒ FAILED（写错目录，不静默 UNCHANGED）")
    void shouldFailWhenExecutorWroteIntoPlatformRepo() throws Exception {
        Path platformRepo = tempDir.resolve("platform-dirty");
        Path execRepo = tempDir.resolve("exec-clean");
        org.eclipse.jgit.api.Git.init().setDirectory(platformRepo.toFile()).call().close();
        // 平台仓留一个未跟踪文件 = 执行方把产出写到了 /workspace/repo
        java.nio.file.Files.writeString(platformRepo.resolve("EnvUtils.java"), "class EnvUtils {}");
        org.eclipse.jgit.api.Git.init().setDirectory(execRepo.toFile()).call().close();

        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(platformRepo);
        when(workspaceLocator.execRepoDir(TASK_ID, SUB_TASK_ID)).thenReturn(execRepo);
        when(commitService.commit(any(), anyString(), anyLong(), anyLong(), any(), any()))
                .thenReturn(new ExecutorCommitService.CommitResult("tip0", null, false));

        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, contextWithWorkDir("/workspace/exec/s22/repo"),
                "标题", "产出");

        // ★关键：不能是 UNCHANGED。UNCHANGED 的语义是「这次执行没改动」，与事实正相反
        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.FAILED);
        assertThat(outcome.message()).contains("执行方未在声明的工作目录里产生改动");
        assertThat(outcome.message()).contains("/workspace/exec/s22/repo");
    }

    @Test
    @DisplayName("★ exec 仓干净且平台仓也干净 ⇒ 仍是 UNCHANGED（只读子任务的正常结论）")
    void shouldStayUnchangedWhenBothReposClean() throws Exception {
        Path platformRepo = tempDir.resolve("platform-clean");
        Path execRepo = tempDir.resolve("exec-clean2");
        org.eclipse.jgit.api.Git.init().setDirectory(platformRepo.toFile()).call().close();
        org.eclipse.jgit.api.Git.init().setDirectory(execRepo.toFile()).call().close();

        when(workspaceLocator.repoDir(TASK_ID)).thenReturn(platformRepo);
        when(workspaceLocator.execRepoDir(TASK_ID, SUB_TASK_ID)).thenReturn(execRepo);
        when(commitService.commit(any(), anyString(), anyLong(), anyLong(), any(), any()))
                .thenReturn(new ExecutorCommitService.CommitResult("tip0", null, false));

        ExecutorCommitCoordinator.Outcome outcome = coordinator.commitIfDeclared(
                TASK_ID, SUB_TASK_ID, AGENT_ID, contextWithWorkDir("/workspace/exec/s22/repo"),
                "标题", "产出");

        assertThat(outcome.status()).isEqualTo(ExecutorCommitCoordinator.Status.UNCHANGED);
    }

    // ---------------------------------------------------------------- 夹具

    /** 四项齐全的载荷（放在 {@code sub_task.context.gitDispatch} 下）。 */
    private static Map<String, Object> fullContext() {
        Map<String, Object> payload = new HashMap<>();
        payload.put(RepoDeclaration.KEY_REPO_URL, "https://example.com/a.git");
        payload.put(RepoDeclaration.KEY_BASE_SHA, "base0");
        payload.put(RepoDeclaration.KEY_BRANCH_NAME, BRANCH);
        payload.put(RepoDeclaration.KEY_START_FROM, GitDispatchPayload.START_FROM_FRESH);
        return Map.of(GitDispatchPayload.KEY, payload);
    }

    /** 五项载荷（多一个 {@code workDir}，`GT-8` 丙形态）。 */
    private static Map<String, Object> contextWithWorkDir(String workDir) {
        Map<String, Object> payload = new HashMap<>();
        payload.put(RepoDeclaration.KEY_REPO_URL, "https://example.com/a.git");
        payload.put(RepoDeclaration.KEY_BASE_SHA, "base0");
        payload.put(RepoDeclaration.KEY_BRANCH_NAME, BRANCH);
        payload.put(RepoDeclaration.KEY_START_FROM, GitDispatchPayload.START_FROM_FRESH);
        payload.put(GitDispatchPayload.KEY_WORK_DIR, workDir);
        return Map.of(GitDispatchPayload.KEY, payload);
    }
}
