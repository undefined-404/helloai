package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.core.agent.port.SubTaskCommandPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.port.TaskTimelinePort;
import com.helloai.core.agent.runtime.sandbox.ExecuteResponse;
import com.helloai.core.agent.runtime.sandbox.SandboxExecutionService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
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
 * 子任务边界收口单测（`GT-8` 合并 + `GT-12B` 发布 + `GT-12A` 前进的编排层）。
 *
 * <h2>本类要钉的不是「git 会不会合并」（{@link GitMergeCoordinatorTest} 已钉）</h2>
 * <p>而是三条<b>只存在于编排层</b>的事实——它们错了不会有任何异常：</p>
 * <ol>
 *   <li><b>没有 git 载荷就不许猜分支</b>：猜一个分支名去合并，仓库里很可能是「不存在」，
 *       返回 {@code SOURCE_MISSING}，看起来像「执行方没提交」。归因方向完全错。</li>
 *   <li><b>合并失败不得继续发布</b>：任务分支还没包含这次产出，把旧的任务分支推上去，
 *       外部 agent 拿到更旧的代码，而摘要说「已发布」。</li>
 *   <li><b>失败必须挂人工标记且不改状态</b>：{@code DONE} 在状态机里没有出边，
 *       任何「回退到 BLOCKED」的写法都会抛「非法状态转换」，把一次搬运失败升级成一次崩溃。</li>
 * </ol>
 *
 * <p><b>为什么用两个真本地仓库而不是 mock JGit</b>：第 2 条要断言「发布有没有真的发生」，
 * 那只能看远端 bare 仓里 ref 到没到。mock 掉 push 之后，用例验的是「我调过 push」——
 * 而真正的错是「我调用了另一个 ref / 我在旧 sha 上调的」。</p>
 */
@DisplayName("子任务边界收口（GT-8 + GT-12B + GT-12A 编排）")
class GitBoundarySyncServiceTest {

    private static final long TASK_ID = 42L;
    private static final long SUB_TASK_ID = 7L;

    @TempDir
    Path tempDir;

    private Path remoteBare;
    private Path repoDir;
    private GitProperties gitProperties;
    private GitBoundarySyncService service;
    private SubTaskQueryPort subTaskQueryPort;
    private SubTaskCommandPort subTaskCommandPort;
    private TaskTimelinePort taskTimelinePort;
    private AcceptanceVerifier acceptanceVerifier;
    private OpenSandboxProperties sandboxProperties;
    private SandboxExecutionService sandboxStub;

    /** 当前用例的子任务快照（可变——载荷由 {@link #withPayload} 逐例设置）。 */
    private Map<String, Object> subTaskContext;

    @BeforeEach
    void setUp() throws Exception {
        remoteBare = tempDir.resolve("remote.git");
        repoDir = tempDir.resolve("ws").resolve("task-" + TASK_ID).resolve("repo");

        // 1) bare 远端
        try (Git bare = Git.init().setBare(true).setDirectory(remoteBare.toFile()).call()) {
            assertThat(bare.getRepository().isBare()).isTrue();
        }
        // 2) 种子工作区推初始提交到远端
        Path seed = tempDir.resolve("seed");
        try (Git seedGit = Git.init().setDirectory(seed.toFile()).call()) {
            Files.writeString(seed.resolve("README.md"), "init\n");
            seedGit.add().addFilepattern(".").call();
            seedGit.commit().setMessage("init").setAuthor("t", "t@local").call();
            seedGit.push().setRemote(remoteBare.toUri().toString()).setPushAll().call();
        }
        // 3) 平台工作区 clone 到 {root}/task-{id}/repo（与 GitWorkspaceLocator 的落点一致）
        Files.createDirectories(repoDir.getParent());
        try (Git cloned = Git.cloneRepository()
                .setURI(remoteBare.toUri().toString())
                .setDirectory(repoDir.toFile())
                .call()) {
            assertThat(Files.isDirectory(repoDir.resolve(".git"))).isTrue();
        }

        gitProperties = new GitProperties();
        gitProperties.setEnabled(true);
        GitCredentialsProvider credentials = new GitCredentialsProvider(gitProperties);

        OpenSandboxProperties sandbox = new OpenSandboxProperties();
        sandbox.getVolume().setWorkspaceRoot(tempDir.resolve("ws").toString());
        GitWorkspaceLocator locator = new GitWorkspaceLocator(gitProperties, sandbox);

        subTaskQueryPort = mock(SubTaskQueryPort.class);
        subTaskCommandPort = mock(SubTaskCommandPort.class);
        taskTimelinePort = mock(TaskTimelinePort.class);
        // ★验收机桩默认「沙箱未启用」⇒ 一律 NOT_APPLICABLE，既有用例（无验收命令）行为零变化。
        //   AcceptanceGate 组会把 enabled 打开，从而真正走到通道上（判据：可选分支必须有一条
        //   带该字段的用例，否则默认路径会把新分支整条遮住 —— 上一批丙形态踩过三次）。
        sandboxProperties = sandbox;
        sandboxStub = mock(SandboxExecutionService.class);
        acceptanceVerifier = new AcceptanceVerifier(sandboxStub, sandboxProperties);

        service = new GitBoundarySyncService(
                gitProperties, locator,
                new GitRemoteGateway(gitProperties, credentials),
                new GitMergeCoordinator(gitProperties),
                new ExecutorBranchService(url -> java.util.Set.of()),
                subTaskQueryPort, subTaskCommandPort, taskTimelinePort,
                acceptanceVerifier);

        subTaskContext = new HashMap<>();
        // ★GT-13：本类多数用例验的是「搬运 / 发布」语义，与验收性质无关。默认按**文档档**声明，
        //   让「没声明验收命令 ⇒ 放行」保持 GT-13 之前的既有行为；代码档（拦发布）由
        //   AcceptanceGate 组用 withCodeKind() 显式覆盖——否则默认值会把新分支遮住。
        subTaskContext.put(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "STRUCTURAL");
        when(subTaskQueryPort.findById(anyLong())).thenAnswer(inv -> SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                // ★必须按调用时的当前值构造：快照在真实链路里是「读库那一刻的值」，
                //   夹具若在 setUp 时定死一次，后面 withPayload 就改不动它（会静默测成「无载荷」）
                .context(new HashMap<>(subTaskContext))
                .build());
    }

    /**
     * 带 {@code workDir} 的载荷（`GT-8` 丙形态）——**唯一能进到跨仓搬运分支的入口**。
     *
     * <p>上面所有 {@code withPayload} 走的都是四参构造，{@code workDir} 恒 {@code null}，
     * 于是 {@code if (payload.workDir() != null)} 整段从未被执行（见 {@link ExecutorClone} 类注释）。</p>
     *
     * <p>载荷里存的是<b>容器内路径</b>；平台侧真正落地用哪个宿主目录由 {@code GitWorkspaceLocator}
     * 现算，<b>不从载荷读</b>——两处各存一份必然分叉。</p>
     */
    private void withWorkDirPayload(String branchName) {
        subTaskContext.put(GitDispatchPayload.KEY,
                new GitDispatchPayload("file://" + remoteBare, "base", branchName, "fresh",
                        "/workspace/exec/s" + SUB_TASK_ID + "/repo").toMap());
    }

    /** 造执行者分支 + 一个改动提交（不切 HEAD，模拟平台代提交的形态）。 */
    private String executorCommit(String branch, String file, String content) throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            var repo = git.getRepository();
            var head = repo.resolve(Constants.HEAD);
            // 直接改 ref：不 checkout（平台代 commit 的形态）
            var update = repo.updateRef(Constants.R_HEADS + branch);
            update.setNewObjectId(head);
            update.setForceUpdate(false);
            update.update();
            // 用一个独立工作区造提交再取回：先 checkout 到新分支、提交、再切回原分支
            String original = repo.getBranch();
            git.checkout().setName(branch).call();
            Path target = repoDir.resolve(file);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content);
            git.add().addFilepattern(".").call();
            String sha = git.commit().setMessage(file + " by exec").setAuthor("e", "e@local").call().getName();
            git.checkout().setName(original).call();
            // 提交后工作区干净，便于后续 fetch/前进
            return sha;
        }
    }

    /**
     * 模拟**外部 agent**：另起一份 clone → 建执行者分支 → 提交 → push 到远端。
     *
     * <p>★与 {@link #executorCommit} 的关键差别：那个是平台仓内部造 ref，<b>平台仓里本来就有</b>
     * 这条分支；这个造出来的提交<b>只在远端</b>，平台仓里连 ref 都没有——这正是外部 agent 的
     * 现场，也是 `GT-9` 缺口的成因。</p>
     *
     * <p>用真 clone + 真 push 而不是直接往 bare 仓写 ref：`fetchBranch` 要验的是
     * 「远端有这个对象且能被 fetch 下来」，直接写 ref 不产生对象可达性语义，
     * 会把「远端缺对象」这类失败遮住。</p>
     */
    private String externalAgentPush(String branch, String file, String content) throws Exception {
        Path ext = tempDir.resolve("ext-" + branch.replace('/', '-'));
        try (Git cloned = Git.cloneRepository()
                .setURI(remoteBare.toUri().toString())
                .setDirectory(ext.toFile()).call()) {
            assertThat(cloned.getRepository()).isNotNull();
        }
        String sha;
        try (Git git = Git.open(ext.toFile())) {
            git.checkout().setCreateBranch(true).setName(branch)
                    .setStartPoint("refs/remotes/origin/master").call();
            Path target = ext.resolve(file);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content);
            git.add().addFilepattern(".").call();
            sha = git.commit().setMessage(file + " by external agent")
                    .setAuthor("ext", "ext@local").call().getName();
            git.push().setRemote(remoteBare.toUri().toString())
                    .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                            "refs/heads/" + branch + ":refs/heads/" + branch)).call();
        }
        return sha;
    }

    /** 远端某分支的 sha；不存在 ⇒ null。 */
    private String remoteSha(String branch) throws Exception {
        try (Git bare = Git.open(remoteBare.toFile())) {
            var ref = bare.getRepository().exactRef(Constants.R_HEADS + branch);
            return ref == null || ref.getObjectId() == null ? null : ref.getObjectId().getName();
        }
    }

    /** 本地任务仓库某分支的 tip（`GT-13④` 回退断言用）。 */
    private String localSha(String branch) throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            var ref = git.getRepository().exactRef(Constants.R_HEADS + branch);
            return ref == null || ref.getObjectId() == null ? null : ref.getObjectId().getName();
        }
    }

    private void withPayload(String branchName) {
        subTaskContext.put(GitDispatchPayload.KEY,
                new GitDispatchPayload("file://" + remoteBare, "base", branchName, "fresh").toMap());
    }

    /** 直接改载荷里的源分支（用例需要构造「载荷源分支 == 任务分支」这类边界形态）。 */
    private void withRawSourceBranch(String branchName) {
        subTaskContext.put(GitDispatchPayload.KEY,
                new GitDispatchPayload("file://" + remoteBare, "base", branchName, "fresh").toMap());
    }

    /**
     * 声明结构化验收命令并打开沙箱开关（`GT-8`）。
     *
     * <p>打开开关是必须的：默认「沙箱未启用」走的是 NOT_APPLICABLE 短路，那条路径
     * <b>一次都不会碰到通道</b>。只声明命令不打开开关，测出来的仍是「没跑验收」。</p>
     */
    private void withAcceptanceCommand(String cmd) {
        withAcceptanceCommand(cmd, null);
    }

    private void withAcceptanceCommand(String cmd, String spec) {
        sandboxProperties.setEnabled(true);
        Map<String, Object> command = new HashMap<>();
        command.put("cmd", cmd);
        if (spec != null) {
            command.put("spec", spec);
        }
        subTaskContext.put(AcceptanceCommand.CONTEXT_KEY, command);
    }

    /** 设定验收命令的通道返回（退出码 + 输出）。 */
    private void withAcceptanceResult(int exitCode, String output) {
        when(sandboxStub.executeForTask(anyLong(), anyLong(), any(), anyString(), any()))
                .thenReturn(new ExecuteResponse(output, exitCode, false));
    }

    /** 声明为代码档（AUTOMATED）：没声明验收命令即拦发布（`GT-13①`，D4）。 */
    private void withCodeKind() {
        subTaskContext.put(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED");
    }

    /** 声明为文档档（{@code kind} 取 STRUCTURAL / REVIEWED / ATTESTED）：无命令 ⇒ 不适用，放行。 */
    private void withDocKind(String kind) {
        subTaskContext.put(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, kind);
    }

    /**
     * ★`GT-9`：**外部 agent** 的提交只在远端 —— 平台必须先取回再合并。
     *
     * <h2>为什么这一组必须单独存在（判据 39 第二形态）</h2>
     * <p>{@code onSubTaskApproved} 里有两条互斥的取回路径：载荷带 {@code workDir} ⇒ 跨仓搬运
     * （内部 LLM，{@link ExecutorClone} 已覆盖）；不带 ⇒ 从<b>远端</b>取回。后者在 `GT-9`
     * 之前<b>整段不存在</b>，之后也必须有用例真正跑进来——否则「加了代码但没人调用」
     * 与「没有代码」后果完全相同，而前者更隐蔽。</p>
     *
     * <p><b>三条用例各钉一个方向</b>：</p>
     * <ul>
     *   <li>{@link #mergesCommitThatOnlyExistsOnRemote}：取回后真能合上并发布 —— 正向；</li>
     *   <li>{@link #remoteAbsentIsNothingToSyncNotMergeFailure}：远端没这条分支 ⇒
     *       {@code NOTHING_TO_SYNC} 且<b>不挂人工标记</b>（执行方没提交不是错）；</li>
     *   <li>{@link #mergeSuccessProvesFetchActuallyHappened}：去掉取回就必然
     *       {@code SOURCE_MISSING} —— 这条把「取回是必需的一步」钉成断言，而不是靠注释声明。</li>
     * </ul>
     */
    @Nested
    @DisplayName("GT-9 外部 agent：提交只在远端（无 workDir）")
    class RemoteExecutor {

        @Test
        @DisplayName("★提交只在远端 ⇒ 先取回再合并，任务分支真含那次提交且已发布")
        void mergesCommitThatOnlyExistsOnRemote() throws Exception {
            String execSha = externalAgentPush("helloai/t42-s7-a1", "remote-work.txt", "from remote agent\n");
            withPayload("helloai/t42-s7-a1");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.ok()).as("外部 agent 路径失败: outcome=%s msg=%s",
                    result.outcome(), result.message()).isTrue();
            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            // ★任务分支必须真含那次提交（合的是取回来的那份，不是平台仓的旧 HEAD）
            try (Git git = Git.open(repoDir.toFile())) {
                assertThat(git.getRepository().resolve(Constants.R_HEADS + "helloai/t42").getName())
                        .as("任务分支没有包含外部 agent 的提交").isNotEqualTo(
                                git.getRepository().resolve(Constants.HEAD).getName());
            }
            assertThat(remoteSha("helloai/t42")).as("合并成功后应已发布任务分支").isNotNull();
            // 取回的提交必须真的在任务分支祖先链上——这是「取回生效」唯一不可绕的实证
            try (Git git = Git.open(repoDir.toFile())) {
                assertThat(git.log().add(git.getRepository().resolve(Constants.R_HEADS + "helloai/t42"))
                        .call()).anySatisfy(c -> assertThat(c.getName()).isEqualTo(execSha));
            }
        }

        @Test
        @DisplayName("远端也没有这条分支 ⇒ NOTHING_TO_SYNC，且不挂人工标记（不是失败）")
        void remoteAbsentIsNothingToSyncNotMergeFailure() throws Exception {
            // 只声明载荷，什么都不推 —— 执行方确实没提交
            withPayload("helloai/t42-s7-a1");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.NOTHING_TO_SYNC);
            assertThat(result.ok()).as("「执行方没提交」不该算失败").isTrue();
            // ★这一条是区分档位的全部意义：没交代码不需要人去处理，记成合并失败会
            //   让每条空子任务都挂一次人工介入，把真问题淹掉。
            verify(subTaskCommandPort, never()).markManualIntervention(anyLong(), anyString(), any());
            assertThat(remoteSha("helloai/t42")).as("没东西可合时不该发布").isNull();
        }

        @Test
        @DisplayName("★反向自证：先前的 SOURCE_MISSING 正是「没取回」造成的（同一夹具，仅差一次取回）")
        void mergeSuccessProvesFetchActuallyHappened() throws Exception {
            externalAgentPush("helloai/t42-s7-a1", "remote-work.txt", "from remote agent\n");

            // 不取回直接合并：报「执行方没提交」—— 这就是 `GT-9` 之前的现场
            GitMergeCoordinator.Result direct = new GitMergeCoordinator(gitProperties)
                    .mergeExecutorIntoTask(repoDir, "helloai/t42-s7-a1", "helloai/t42", TASK_ID);
            assertThat(direct.status())
                    .as("夹具前提：不取回时应报源分支缺失").isEqualTo(GitMergeCoordinator.Status.SOURCE_MISSING);

            // 走服务（内含取回）后同一份仓库能合上 ⇒ 差别只可能来自取回
            withPayload("helloai/t42-s7-a1");
            GitBoundarySyncService.Result viaService = service.onSubTaskApproved(SUB_TASK_ID);
            // ★断言必须是 MERGED_AND_PUBLISHED，不能只判 ok()——`ok()` 对 NOTHING_TO_SYNC
            //   同样返回 true，而取回整段短路时得到的恰恰就是 NOTHING_TO_SYNC（合并报源分支缺失）。
            //   用 ok() 判这条会在「取回没做」时依然全绿，等于没测（判据 32）。
            assertThat(viaService.outcome())
                    .as("取回若真的发生，走服务必然合成并发布；得到 %s 说明取回没起到作用（msg=%s）",
                            viaService.outcome(), viaService.message())
                    .isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
        }
    }

    @Nested
    @DisplayName("闸门：零副作用与顺序")
    class Gate {

        @Test
        @DisplayName("没有 git 载荷 ⇒ NOT_GIT_TASK，不碰仓库也不挂标记")
        void skipsWithoutPayload() throws Exception {
            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.NOT_GIT_TASK);
            assertThat(result.ok()).isTrue();
            // ★不许猜分支去合并：没载荷就是非 git 任务
            verify(subTaskCommandPort, never()).markManualIntervention(anyLong(), anyString(), any());
        }

        @Test
        @DisplayName("git 未启用 ⇒ NOT_GIT_TASK（fail-close，零副作用）")
        void skipsWhenDisabled() {
            gitProperties.setEnabled(false);
            withPayload("helloai/t42-s7-a1");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.NOT_GIT_TASK);
        }

        @Test
        @DisplayName("执行者分支不存在 ⇒ NOTHING_TO_SYNC，不是失败")
        void nothingToSyncWhenBranchMissing() {
            withPayload("helloai/t42-s7-a1");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.NOTHING_TO_SYNC);
            assertThat(result.ok()).isTrue();
            // 「没交代码」不该被记成一次合并出错
            verify(subTaskCommandPort, never()).markManualIntervention(anyLong(),
                    eq(GitBoundarySyncService.REASON_MERGE_FAILED), any());
        }
    }

    @Nested
    @DisplayName("正常路径")
    class HappyPath {

        @Test
        @DisplayName("合并 + 发布都成功：任务分支前进且远端拿到该提交")
        void mergesAndPublishes() throws Exception {
            String execSha = executorCommit("helloai/t42-s7-a1", "work.txt", "done\n");
            withPayload("helloai/t42-s7-a1");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.ok()).as("失败原因: %s", result.message()).isTrue();
            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            assertThat(result.published()).isTrue();
            // 远端确实拿到了这条任务分支，且包含执行者的提交
            assertThat(remoteSha("helloai/t42")).isNotNull();
            try (Git bare = Git.open(remoteBare.toFile())) {
                var walk = new org.eclipse.jgit.revwalk.RevWalk(bare.getRepository());
                var tip = walk.parseCommit(bare.getRepository().resolve(Constants.R_HEADS + "helloai/t42"));
                var exec = walk.parseCommit(org.eclipse.jgit.lib.ObjectId.fromString(execSha));
                assertThat(walk.isMergedInto(exec, tip))
                        .as("远端任务分支不含执行者提交")
                        .isTrue();
                walk.close();
            }
        }

        @Test
        @DisplayName("重复调用 ⇒ 幂等（ALREADY_SYNCED），远端 sha 不变")
        void idempotentOnRepeat() throws Exception {
            executorCommit("helloai/t42-s7-a1", "work.txt", "done\n");
            withPayload("helloai/t42-s7-a1");
            service.onSubTaskApproved(SUB_TASK_ID);
            String first = remoteSha("helloai/t42");

            GitBoundarySyncService.Result again = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(again.ok()).as("幂等重投不该失败: %s", again.message()).isTrue();
            assertThat(remoteSha("helloai/t42")).isEqualTo(first);
        }
    }

    @Nested
    @DisplayName("失败：不发布、挂标记、不改状态")
    class Failures {

        @Test
        @DisplayName("执行者分支名非法 ⇒ 合并失败，远端任务分支不被创建（不发布旧内容）")
        void doesNotPublishWhenMergeFails() throws Exception {
            withPayload("helloai/t42-s7-a1");
            // 场景：载荷里的源分支写成<b>任务分支形态</b>（`helloai/t42`），即「合法 ref 名但不是执行者分支」。
            // 这是 `GT-11` 定下的禁区：任务分支恒由平台独占写，不允许当源分支合进自己。
            // 造一条「合法但不存在」的执行者分支不合适——那测的是 SOURCE_MISSING，是另一条路径。
            withRawSourceBranch("helloai/t42");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.ok()).isFalse();
            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGE_FAILED);
            assertThat(result.published()).isFalse();
            // ★合并失败绝不发布：远端不该出现任务分支
            assertThat(remoteSha("helloai/t42")).as("合并失败了却发布了任务分支").isNull();
            // ★上面这条 ok()==false 就是「形态判据必须早于取回」的落点（`GT-9`）：
            //   判据若晚于取回，载荷里的非法名会先被送去远端查询，远端没有 ⇒ 走 REMOTE_ABSENT
            //   ⇒ 返回 NOTHING_TO_SYNC（ok()==true）——「载荷分支名坏了」被报成
            //   「执行方没提交代码」，归因完全相反且下游不会挂人工标记。
            //   故此处不额外断言「本地有没有被造出 ref」：远端本就没这条分支，
            //   取回在 REMOTE_ABSENT 处短路，那条断言恒真（判据 32 的假绿形态）。
            // 失败必须挂人工标记（不改状态——DONE 无出边）
            verify(subTaskCommandPort).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_MERGE_FAILED), any());
        }

        @Test
        @DisplayName("合并成功但远端已前进 ⇒ 发布失败被判定，且远端 sha 不变")
        void reportsPublishRejection() throws Exception {
            // 任务分支先建好并发布一次（模拟上一个子任务已完成）
            executorCommit("helloai/t42-s6-a1", "first.txt", "a\n");
            withPayload("helloai/t42-s6-a1");
            assertThat(service.onSubTaskApproved(SUB_TASK_ID).ok()).isTrue();
            String publishedSha = remoteSha("helloai/t42");
            assertThat(publishedSha).isNotNull();

            // 远端被别人推进（另一个工作区推一个新提交到同名分支）
            Path other = tempDir.resolve("other");
            try (Git g = Git.cloneRepository().setURI(remoteBare.toUri().toString())
                    .setDirectory(other.toFile()).call()) {
                g.checkout().setCreateBranch(true).setName("helloai/t42")
                        .setStartPoint("origin/helloai/t42").call();
                Files.writeString(other.resolve("remote-side.txt"), "r\n");
                g.add().addFilepattern(".").call();
                g.commit().setMessage("remote side advance").setAuthor("o", "o@local").call();
                g.push().setRemote("origin").setRefSpecs(
                        new org.eclipse.jgit.transport.RefSpec(
                                "refs/heads/helloai/t42:refs/heads/helloai/t42")).call();
            }
            String remoteAdvanced = remoteSha("helloai/t42");
            assertThat(remoteAdvanced).as("夹具前提：远端应已被推进").isNotEqualTo(publishedSha);

            // 再来一个子任务的产出 ⇒ 合并成功，但发布必然被拒（非快进）
            executorCommit("helloai/t42-s7-a1", "second.txt", "b\n");
            withPayload("helloai/t42-s7-a1");
            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.PUBLISH_FAILED);
            assertThat(result.published()).isFalse();
            // ★非快进不抛异常，必须靠逐条判 status 才能得出这个结论
            assertThat(remoteSha("helloai/t42"))
                    .as("发布被拒却改动了远端 —— 说明发生了覆盖")
                    .isEqualTo(remoteAdvanced);
            verify(subTaskCommandPort).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_PUBLISH_FAILED), any());
        }
    }

    @Nested
    @DisplayName("GT-12A 前进")
    class Advance {

        @Test
        @DisplayName("任务分支不存在 ⇒ NOTHING_TO_SYNC（没有可前进的东西）")
        void nothingWhenTaskBranchMissing() {
            GitBoundarySyncService.Result result = service.fastForwardWorkspace(TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.NOTHING_TO_SYNC);
        }

        @Test
        @DisplayName("工作区脏 ⇒ 拒绝快进并给出原因（不自动 stash）")
        void refusesDirtyWorktree() throws Exception {
            executorCommit("helloai/t42-s10-a1", "x.txt", "x\n");
            withPayload("helloai/t42-s10-a1");
            assertThat(service.onSubTaskApproved(SUB_TASK_ID).ok()).isTrue();

            // 把工作区弄脏（模拟执行器还在写 / 上次留下半成品）
            Files.writeString(repoDir.resolve("dirty.txt"), "uncommitted\n");

            GitBoundarySyncService.Result result = service.fastForwardWorkspace(TASK_ID);

            assertThat(result.ok()).isFalse();
            assertThat(result.message()).contains("未提交改动");
        }

        /**
         * ★正向主路径（此前缺失）：{@code fetch + 仅快进} 成功，工作区 HEAD 真的前进到远端任务分支。
         *
         * <p><b>为什么必须单独钉这一条</b>：上面两条都是「拒绝」分支——把它们跑绿只能证明
         * 「该拒绝时拒绝了」，证明不了「该前进时前进了」。一个恒返回失败的实现同样能让那两条全绿，
         * 而它的后果正是 `GT-12A` 要防的那个：reviewer 永远看到旧代码、判「这条没做」且不报错。
         * 这正是判据 39 的第二形态（有实现、无正向用例 ≈ 无消费方）。</p>
         *
         * <p><b>为什么断言「HEAD 指向远端那个 sha」而不是「ok() 为真」</b>：
         * {@code ok()} 只反映本类返回的枚举，真正的交付物是<b>工作区内容变了</b>。
         * 远端另有提交人推进、平台侧只做 fetch 没做 merge 时，所有返回值都可能看着正常。</p>
         */
        @Test
        @DisplayName("正常前进：工作区 HEAD 前进到远端任务分支的最新提交")
        void advancesWorkspaceToRemoteTip() throws Exception {
            // 1) 本子任务合入并发布，任务分支第一次出现在远端
            executorCommit("helloai/t42-s10-a1", "x.txt", "x\n");
            withPayload("helloai/t42-s10-a1");
            assertThat(service.onSubTaskApproved(SUB_TASK_ID).ok()).isTrue();
            String publishedSha = remoteSha("helloai/t42");
            assertThat(publishedSha).as("夹具前提：远端应有任务分支").isNotNull();

            // 2) 远端被别人推进（外部 agent 直接在远端任务分支上提交）
            Path other = tempDir.resolve("other-advance");
            try (Git g = Git.cloneRepository().setURI(remoteBare.toUri().toString())
                    .setDirectory(other.toFile()).call()) {
                g.checkout().setCreateBranch(true).setName("helloai/t42")
                        .setStartPoint("origin/helloai/t42").call();
                Files.writeString(other.resolve("from-external-agent.txt"), "outside\n");
                g.add().addFilepattern(".").call();
                g.commit().setMessage("external agent work").setAuthor("x", "x@local").call();
                g.push().setRemote("origin").setRefSpecs(
                        new org.eclipse.jgit.transport.RefSpec(
                                "refs/heads/helloai/t42:refs/heads/helloai/t42")).call();
            }
            String remoteTip = remoteSha("helloai/t42");
            assertThat(remoteTip).as("夹具前提：远端应已前进").isNotEqualTo(publishedSha);

            // 3) 平台侧工作区此刻仍是旧提交 ⇒ 前进
            String beforeHead = localHead();

            GitBoundarySyncService.Result result = service.fastForwardWorkspace(TASK_ID);

            assertThat(result.ok()).as("前进失败: %s", result.message()).isTrue();
            assertThat(result.headSha()).as("前进后应回传新基线供调用方重算审计基线").isEqualTo(remoteTip);
            assertThat(localHead()).as("工作区 HEAD 没有真的前进到远端任务分支").isEqualTo(remoteTip);
            assertThat(localHead()).as("夹具前提：前进前应与远端不同").isNotEqualTo(beforeHead);
            // ★前进后必须看得见外部 agent 的文件——这才是 reviewer 能审到新代码的实证
            assertThat(Files.exists(repoDir.resolve("from-external-agent.txt")))
                    .as("工作区里看不到外部 agent 的文件：reviewer 会判「这条没做」且不报错")
                    .isTrue();
        }

        /**
         * ★幂等形态：远端没动时再前进一次，仍是成功且 HEAD 不变。
         *
         * <p>「已经最新」不是失败。把它判成失败会让 review 期的补偿扫描每次都给一个已完成的
         * 子任务挂「前进失败」的人工标记，而真正该处理的是别的地方。</p>
         */
        @Test
        @DisplayName("远端未动时重复前进 ⇒ 仍成功（幂等），HEAD 不变")
        void advanceIsIdempotent() throws Exception {
            executorCommit("helloai/t42-s10-a1", "x.txt", "x\n");
            withPayload("helloai/t42-s10-a1");
            assertThat(service.onSubTaskApproved(SUB_TASK_ID).ok()).isTrue();

            GitBoundarySyncService.Result first = service.fastForwardWorkspace(TASK_ID);
            assertThat(first.ok()).as("首次前进失败: %s", first.message()).isTrue();
            String headAfterFirst = localHead();

            GitBoundarySyncService.Result again = service.fastForwardWorkspace(TASK_ID);

            assertThat(again.ok()).as("幂等重入不该失败: %s", again.message()).isTrue();
            assertThat(localHead()).isEqualTo(headAfterFirst);
        }

        /** 平台工作区当前 HEAD 的 sha（判「前进是否真的发生」只能看它）。 */
        private String localHead() throws Exception {
            try (Git git = Git.open(repoDir.toFile())) {
                var id = git.getRepository().resolve(Constants.HEAD);
                return id == null ? null : id.getName();
            }
        }
    }

    /**
     * `GT-8` 丙形态：执行方的提交在**另一个仓库**里，必须先搬过来才谈得上合并。
     *
     * <h2>★为什么这一组此前一条都不存在（判据 39 第二形态）</h2>
     * <p>上面所有用例的载荷都是四参构造 ⇒ {@code workDir == null} ⇒
     * {@code GitBoundarySyncService} 里那段跨仓搬运<b>一次都没被执行过</b>，
     * 而全套仍然 54 例全绿。把整段删掉（反证注入）结果同样是全绿——
     * 这与「没有实现」后果相同，只是更难发现：代码在、方法在、日志也在，
     * 只有把它删了才知道没有任何断言依赖它。</p>
     *
     * <p><b>两个用例各自钉住一个方向</b>：</p>
     * <ul>
     *   <li>{@link #mergesCommitThatOnlyExistsInExecutorClone}：搬了 ⇒ 远端任务分支真含那次提交；</li>
     *   <li>{@link #missingExecutorCloneIsMergeFailureNotNothingToSync}：搬不了 ⇒ 必须是
     *       {@code MERGE_FAILED}，<b>不能</b>是 {@code NOTHING_TO_SYNC}——后者语义是
     *       「执行方没交代码」，而它交了，只是交在另一个仓库里。</li>
     * </ul>
     */
    @Nested
    @DisplayName("GT-8 丙形态：执行方独立 clone")
    class ExecutorClone {

        /** 执行方 clone 的宿主落点（与 {@code WorkspaceLayout.execRepoDir} 同构）。 */
        private Path execRepoPath() {
            return tempDir.resolve("ws").resolve("task-" + TASK_ID)
                    .resolve("exec").resolve("s" + SUB_TASK_ID).resolve("repo");
        }

        /**
         * 只把执行者分支建到平台仓（= 派发前置 `GitDispatchPreparer` 的动作，尚无提交）。
         *
         * <p>必须step 1 先建：执行方是<b>从平台仓 clone</b> 的，平台仓里没有这条分支时
         * clone 出来就没有 {@code origin/<branch>}，执行方连 checkout 都做不到。</p>
         */
        private void createExecutorBranchInPlatform(String branch) throws Exception {
            try (Git git = Git.open(repoDir.toFile())) {
                git.branchCreate().setName(branch).setStartPoint(Constants.HEAD).call();
            }
        }

        /**
         * 造执行方 clone：从平台仓 clone → 本地建分支 → 提交。**平台仓始终看不见这个提交**。
         *
         * <p>★{@code setCreateBranch(true).setStartPoint("refs/remotes/origin/" + branch)}
         * 不是啰嗦：JGit 的 clone 只建远端跟踪引用，本地 {@code refs/heads} 里没有该分支，
         * 直接 {@code checkout().setName(branch)} 必抛 {@code RefNotFoundException}。</p>
         */
        private String cloneThenCommit(String branch, String file, String content) throws Exception {
            Path exec = execRepoPath();
            Files.createDirectories(exec.getParent());
            try (Git g = Git.cloneRepository()
                    .setURI(repoDir.toUri().toString())
                    .setCloneAllBranches(true)
                    .setDirectory(exec.toFile()).call()) {
                g.checkout().setCreateBranch(true).setName(branch)
                        .setStartPoint(Constants.R_REMOTES + "origin/" + branch).call();
                Path target = exec.resolve(file);
                Files.createDirectories(target.getParent());
                Files.writeString(target, content);
                g.add().addFilepattern(".").call();
                return g.commit().setMessage(file + " by executor clone")
                        .setAuthor("e", "e@local").call().getName();
            }
        }

        @Test
        @DisplayName("提交只存在于执行方 clone ⇒ 合并前先搬回，远端任务分支含该提交")
        void mergesCommitThatOnlyExistsInExecutorClone() throws Exception {
            String branch = "helloai/t42-s7-a1";
            createExecutorBranchInPlatform(branch);
            String execSha = cloneThenCommit(branch, "exec-only.txt", "from clone\n");

            // 夹具前提：平台仓此刻**看不到**这次提交（否则下面的用例根本没在验搬运）
            try (Git platform = Git.open(repoDir.toFile())) {
                var platformTip = platform.getRepository().resolve(Constants.R_HEADS + branch);
                assertThat(platformTip.getName())
                        .as("夹具前提：平台仓不该已有执行方那次提交，否则本用例验不到跨仓搬运")
                        .isNotEqualTo(execSha);
            }

            withWorkDirPayload(branch);

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.ok()).as("失败原因: %s", result.message()).isTrue();
            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            assertThat(result.published()).isTrue();
            // ★真正的交付物：远端任务分支里能找到执行方那次提交
            try (Git bare = Git.open(remoteBare.toFile())) {
                var walk = new org.eclipse.jgit.revwalk.RevWalk(bare.getRepository());
                var tip = walk.parseCommit(bare.getRepository()
                        .resolve(Constants.R_HEADS + "helloai/t42"));
                var exec = walk.parseCommit(org.eclipse.jgit.lib.ObjectId.fromString(execSha));
                assertThat(walk.isMergedInto(exec, tip))
                        .as("远端任务分支不含执行方 clone 里的提交 —— 跨仓搬运没生效")
                        .isTrue();
                walk.close();
            }
        }

        @Test
        @DisplayName("执行方 clone 不存在 ⇒ MERGE_FAILED（不是 NOTHING_TO_SYNC）")
        void missingExecutorCloneIsMergeFailureNotNothingToSync() throws Exception {
            String branch = "helloai/t42-s7-a1";
            // 载荷声明了 workDir，但克隆目录从未创建（执行方没产码 / 克隆失败）
            withWorkDirPayload(branch);

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            // ★这一条就是「搬不了」与「没交代码」的分界：二者都不是成功，
            //   但归因不同——NOTHING_TO_SYNC 会把一次搬运缺陷记成「执行方没干活」
            assertThat(result.outcome())
                    .as("归因错了：搬运失败被记成「执行方没交代码」")
                    .isEqualTo(GitBoundarySyncService.Outcome.MERGE_FAILED);
            assertThat(result.message()).contains("执行方工作区不存在");
            // 失败必须挂人工标记，且写明任务分支当前不含这次产出
            verify(subTaskCommandPort).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_MERGE_FAILED), any());
        }
    }

    /**
     * `GT-8` 验收机接线：插在「合并成功 → 发布」之间。
     *
     * <p><b>本组要钉的是「不发布」这个事实，不是「验收机怎么判」</b>（后者见
     * {@code AcceptanceVerifierTest}）。判据只有一条：验收不过时远端 ref 一动不动——
     * 因为已推送的 ref 收不回来，而「推上去再撤回」是做不到的操作。</p>
     */
    @Nested
    @DisplayName("GT-8 合并后验收")
    class AcceptanceGate {

        @Test
        @DisplayName("★验收未通过 ⇒ 不发布，任务分支只在本地前进")
        void failedAcceptanceBlocksPublish() throws Exception {
            executorCommit("helloai/t42-s7-a1", "second.txt", "b\n");
            withPayload("helloai/t42-s7-a1");
            withCodeKind();
            withAcceptanceCommand("mvn test");
            withAcceptanceResult(1, "2 tests failed");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome())
                    .isEqualTo(GitBoundarySyncService.Outcome.ACCEPTANCE_FAILED);
            assertThat(result.published()).isFalse();
            assertThat(result.ok()).as("验收失败必须挂人工介入，不能算 ok").isFalse();
            // ★决定性判据：远端一点没动
            assertThat(remoteSha("helloai/t42"))
                    .as("验收未通过却发布了 —— 已推送的 ref 收不回来")
                    .isNull();
            verify(subTaskCommandPort).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_ACCEPTANCE_FAILED), any());
        }

        @Test
        @DisplayName("★环境不可用与代码不合格用不同原因码（处置成本差一个数量级）")
        void environmentFailureUsesItsOwnReason() throws Exception {
            executorCommit("helloai/t42-s7-a1", "second.txt", "b\n");
            withPayload("helloai/t42-s7-a1");
            withCodeKind();
            withAcceptanceCommand("mvn test", "no-such-spec");
            // 规格名不存在由通道侧回 -3，验收机必须判成环境不可用而非代码不合格
            when(sandboxStub.executeForTask(anyLong(), anyLong(), any(), anyString(), any()))
                    .thenReturn(new ExecuteResponse("声明的沙箱规格不存在: no-such-spec",
                            SandboxExecutionService.EXIT_CODE_SPEC_NOT_FOUND, false));

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome())
                    .isEqualTo(GitBoundarySyncService.Outcome.ACCEPTANCE_ENV_UNAVAILABLE);
            assertThat(result.published()).isFalse();
            verify(subTaskCommandPort).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_ACCEPTANCE_ENV_UNAVAILABLE), any());
            verify(subTaskCommandPort, never()).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_ACCEPTANCE_FAILED), any());
        }

        @Test
        @DisplayName("★验收通过 ⇒ 照常发布（证明插入点没有把发布整条掐掉）")
        void passedAcceptanceStillPublishes() throws Exception {
            executorCommit("helloai/t42-s7-a1", "second.txt", "b\n");
            withPayload("helloai/t42-s7-a1");
            withCodeKind();
            withAcceptanceCommand("mvn test");
            withAcceptanceResult(0, "BUILD SUCCESS");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome())
                    .isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            assertThat(result.published()).isTrue();
            assertThat(remoteSha("helloai/t42")).isNotNull();
        }

        @Test
        @DisplayName("★文档档未声明验收命令 ⇒ NOT_APPLICABLE，照常发布（文档类不需要验收机）")
        void undeclaredDocKindStillPublishes() throws Exception {
            executorCommit("helloai/t42-s7-a1", "second.txt", "b\n");
            withPayload("helloai/t42-s7-a1");
            withDocKind("STRUCTURAL");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome())
                    .isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            assertThat(result.published()).isTrue();
            assertThat(remoteSha("helloai/t42")).isNotNull();
            // 验收事件仍落库（status=NOT_APPLICABLE），否则「这次为什么没跑验收」查不到
            verify(taskTimelinePort).recordEvent(eq(TASK_ID), eq(SUB_TASK_ID),
                    eq("git_acceptance_verified"), any(), any(), any());
        }

        @Test
        @DisplayName("★代码档未声明验收命令 ⇒ 拦发布并挂专用原因码（GT-13① D4：没写测试不许发）")
        void undeclaredCodeKindBlocksPublish() throws Exception {
            executorCommit("helloai/t42-s7-a1", "second.txt", "b\n");
            withPayload("helloai/t42-s7-a1");
            withCodeKind();

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome())
                    .isEqualTo(GitBoundarySyncService.Outcome.ACCEPTANCE_NOT_DECLARED);
            assertThat(result.published()).isFalse();
            assertThat(result.ok()).as("拒绝发布必须挂人工介入").isFalse();
            // 决定性判据：远端一点没动
            assertThat(remoteSha("helloai/t42")).isNull();
            verify(subTaskCommandPort).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_ACCEPTANCE_NOT_DECLARED), any());
            // 与 FAILED / ENV 两档分开统计：处置动作是「补声明」，不是改代码或修环境
            verify(subTaskCommandPort, never()).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_ACCEPTANCE_FAILED), any());
            verify(subTaskCommandPort, never()).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_ACCEPTANCE_ENV_UNAVAILABLE), any());
            // 声明缺失仍要留痕（status=NOT_DECLARED），否则「为什么没发」只能猜
            verify(taskTimelinePort).recordEvent(eq(TASK_ID), eq(SUB_TASK_ID),
                    eq("git_acceptance_verified"), any(), any(),
                    org.mockito.ArgumentMatchers.argThat(
                            (Map<String, Object> payload) -> "NOT_DECLARED".equals(payload.get("status"))));
        }
    }

    @Nested
    @DisplayName("GT-13② 三 sha 断言")
    class DeliveryShaGateService {

        /**
         * ★出口判据 2 的自动化形态：验收通过后任务分支被推进 ⇒ {@code verifiedSha != tip}。
         *
         * <p>用验收桩在返回退出码之前**真的**在任务分支上提交一版，模拟「验收期间 / 之后
         * 人为再推进一版」。锁已覆盖全程，真实并发平台合并不进来；但断言本身仍须独立成立
         * （`GT-15` 换锁形态后它是唯一防线）。</p>
         */
        @Test
        @DisplayName("★验收后任务分支被推进 ⇒ DELIVERY_MISMATCH 拦发布，远端不动")
        void advancedTipBlocksPublish() throws Exception {
            executorCommit("helloai/t42-s7-a1", "second.txt", "b\n");
            withPayload("helloai/t42-s7-a1");
            withCodeKind();
            withAcceptanceCommand("mvn test");
            java.util.concurrent.atomic.AtomicReference<String> advanced =
                    new java.util.concurrent.atomic.AtomicReference<>();
            when(sandboxStub.executeForTask(anyLong(), anyLong(), any(), anyString(), any()))
                    .thenAnswer(invocation -> {
                        advanced.set(advanceTaskBranch("advance.txt"));
                        return new ExecuteResponse("BUILD SUCCESS", 0, false);
                    });

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome())
                    .isEqualTo(GitBoundarySyncService.Outcome.DELIVERY_MISMATCH);
            assertThat(result.published()).isFalse();
            assertThat(remoteSha("helloai/t42"))
                    .as("三 sha 不一致却发布了 —— 远端拿到的是没验过的那一版").isNull();
            verify(subTaskCommandPort).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_DELIVERY_MISMATCH), any());
            // 与「验了没过」分开：本档处置是查谁推进了分支，不是改代码
            verify(subTaskCommandPort, never()).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_ACCEPTANCE_FAILED), any());
            // 本档**不回退**：tip 前移可能来自别人的提交，HARD reset 会把它们一起丢掉
            assertThat(localSha("helloai/t42"))
                    .as("DELIVERY_MISMATCH 不该回退任务分支").isEqualTo(advanced.get());
        }
    }

    @Nested
    @DisplayName("GT-13④ 验收 / 发布失败回退")
    class RollbackAfterFailure {

        @Test
        @DisplayName("★验收失败 ⇒ 分支回到 preMergeSha、工作树干净、rolledBackFrom 可查")
        void acceptanceFailureRollsBack() throws Exception {
            // 先让一个文档档子任务通过，造出「任务分支已有通过的提交」的基线
            executorCommit("helloai/t42-s6-a1", "first.txt", "a\n");
            withPayload("helloai/t42-s6-a1");
            assertThat(service.onSubTaskApproved(SUB_TASK_ID).ok()).isTrue();
            String preMerge = localSha("helloai/t42");
            assertThat(preMerge).isNotNull();
            // 平台工作区停在任务分支上（真机常态）⇒ 回退必须走 HARD reset
            try (Git git = Git.open(repoDir.toFile())) {
                git.checkout().setName("helloai/t42").call();
            }

            executorCommit("helloai/t42-s7-a1", "second.txt", "b\n");
            withPayload("helloai/t42-s7-a1");
            withCodeKind();
            withAcceptanceCommand("mvn test");
            withAcceptanceResult(1, "2 tests failed");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome())
                    .isEqualTo(GitBoundarySyncService.Outcome.ACCEPTANCE_FAILED);
            assertThat(localSha("helloai/t42"))
                    .as("验收失败后任务分支必须回到本次合并前 tip（不是 baseSha）").isEqualTo(preMerge);
            try (Git git = Git.open(repoDir.toFile())) {
                assertThat(git.status().call().isClean())
                        .as("只回退 ref 会留下脏工作树，HARD reset 必须生效").isTrue();
            }
            assertThat(Files.exists(repoDir.resolve("second.txt")))
                    .as("回退后工作区不该残留合并进来的文件").isFalse();
            verify(subTaskCommandPort).markManualIntervention(eq(SUB_TASK_ID),
                    eq(GitBoundarySyncService.REASON_ACCEPTANCE_FAILED),
                    org.mockito.ArgumentMatchers.argThat((Map<String, Object> detail) ->
                            String.valueOf(detail.get("rolledBackFrom")).length() == 40
                                    && preMerge.equals(detail.get("rollbackTo"))
                                    && Boolean.TRUE.equals(detail.get("rollbackOk"))));
        }

    }

    /** 在任务分支上提交一版（模拟外部动作把 tip 推前），返回新 tip。 */
    private String advanceTaskBranch(String file) {
        try (Git git = Git.open(repoDir.toFile())) {
            git.checkout().setName("helloai/t42").call();
            Files.writeString(repoDir.resolve(file), "advanced\n");
            git.add().addFilepattern(".").call();
            return git.commit().setMessage("manual advance").setAuthor("h", "h@local").call().getName();
        } catch (Exception e) {
            throw new IllegalStateException("构造「任务分支被推进」失败", e);
        }
    }
}