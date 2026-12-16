package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link GitDispatchPreparer} 单测（`GT-4` 的第一个小步：建分支调用点）。
 *
 * <p><b>为什么 provisioner 用真的、远端列表用假的</b>：本类要交付的判据全都落在磁盘上
 * （分支有没有建、tip 是哪个 commit、复用有没有新开号），mock 掉它们等于不测；
 * 而远端列表是网络 IO，用假实现才能把「远端没有分支」钉成确定条件。</p>
 *
 * <p><b>最要紧的四条</b>：</p>
 * <ol>
 *   <li>非 git 任务<b>零副作用</b>（连目录都不建）——否则一个没声明仓库的任务会平白多出工作区；</li>
 *   <li>派发重试<b>不许烧序号</b>：分支没被写过就复用，否则连点几次「重派」就把号烧到建不出来；</li>
 *   <li>已写过的分支<b>不许静默复用</b>，且没声明起点就 {@code START_POINT_UNDECIDED}——猜错不报错；</li>
 *   <li>{@code continue} 与 {@code fresh} 的基线<b>必须不同</b>，否则「返工」等于「在错误基线上叠加」。</li>
 * </ol>
 */
@DisplayName("GitDispatchPreparer（GT-4 派发前置）")
class GitDispatchPreparerTest {

    private static final PersonIdent WHO = new PersonIdent("helloai-test", "test@helloai.local");

    private static final Long TASK_ID = 7L;
    private static final Long SUB_TASK_ID = 11L;

    @TempDir
    Path tempDir;

    // ---------------------------------------------------------------- 非 git 任务

    @Test
    @DisplayName("未声明 repoUrl ⇒ NOT_GIT_TASK，且不建任何目录（零副作用）")
    void shouldSkipWithoutSideEffectsWhenNoRepoUrl() {
        Fixture f = new Fixture();

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                Map.of("someOtherKey", "v"), null, null, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.NOT_GIT_TASK);
        assertThat(result.ok()).isFalse();
        assertThat(result.payload()).isNull();
        assertThat(Files.exists(f.repoDir())).isFalse();
    }

    @Test
    @DisplayName("taskContext 为 null ⇒ NOT_GIT_TASK（不因缺参抛异常）")
    void shouldSkipWhenTaskContextNull() {
        Fixture f = new Fixture();

        assertThat(f.preparer.prepare(TASK_ID, SUB_TASK_ID, null, null, null, null).status())
                .isEqualTo(GitDispatchPreparer.Status.NOT_GIT_TASK);
    }

    @Test
    @DisplayName("★已声明 repoUrl 但 git 能力关闭 ⇒ FAILED，不是 NOT_GIT_TASK（两者下一步动作不同）")
    void shouldFailWhenDeclaredButGitDisabled() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(origin, false);

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.FAILED);
        assertThat(result.message()).contains("helloai.git.enabled");
    }

    // ---------------------------------------------------------------- 环境组合禁忌

    @Test
    @DisplayName("★ 复用关闭 + git 任务 ⇒ ENV_UNSUPPORTED，且不 clone（一次性句柄不挂卷）")
    void shouldRejectGitTaskWhenReuseDisabled() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(gitProperties(true, origin), sandbox -> sandbox.setReuseEnabled(false));

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.ENV_UNSUPPORTED);
        assertThat(result.message())
                .contains("reuse-enabled")
                .contains("oneshot-");
        // 校验在 clone 之前：拒绝一个注定不可用的派发，不该顺带拉一份 100MB 的仓库
        assertThat(Files.exists(f.repoDir())).isFalse();
    }

    @Test
    @DisplayName("★ scope=subtask + git 任务 ⇒ ENV_UNSUPPORTED（仓库按任务克隆、工作区按子任务）")
    void shouldRejectGitTaskWhenSubtaskScope() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(gitProperties(true, origin), sandbox -> sandbox.setScope("subtask"));

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.ENV_UNSUPPORTED);
        assertThat(result.message())
                .contains("scope=subtask")
                .contains("无改动");
        assertThat(Files.exists(f.repoDir())).isFalse();
    }

    @Test
    @DisplayName("★ 卷关闭 + git 任务 ⇒ ENV_UNSUPPORTED（仓库克隆成功但沙箱内看不到）")
    void shouldRejectGitTaskWhenVolumeDisabled() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(gitProperties(true, origin), sandbox -> sandbox.setVolumeEnabled(false));

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.ENV_UNSUPPORTED);
        assertThat(result.message())
                .contains("volume-enabled")
                .contains("无改动");
        // 与另两条同一条理由：拒绝一个注定不可用的派发，不该顺带 clone
        assertThat(Files.exists(f.repoDir())).isFalse();
    }

    @Test
    @DisplayName("★ 卷已开但四种卷源全空 ⇒ ENV_UNSUPPORTED，且文案指向卷配置而非开关")
    void shouldRejectGitTaskWhenNoVolumeSource() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(gitProperties(true, origin), sandbox -> {
            // 开关开着，但四种卷源全清空：resolveVolumeSource 依然返回 null（不挂卷）。
            // 这条与上一条的处置动作不同，故必须能区分出「去翻卷配置」而不是「去翻开关」。
            sandbox.getVolume().setWorkspaceRoot("");
            sandbox.getVolume().setHostPath("");
        });

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.ENV_UNSUPPORTED);
        assertThat(result.message())
                .contains("未配置任何卷源")
                .contains("workspace-root")
                // 文案不得把「开关没开」再说一遍——那会让排障去翻一个本来是对的配置
                .doesNotContain("volume-enabled=false");
        assertThat(Files.exists(f.repoDir())).isFalse();
    }

    @Test
    @DisplayName("卷判定排在 reuse / scope 之前（先答「挂没挂」，再答「挂哪份」）")
    void volumeCheckShouldPrecedeReuseAndScopeChecks() throws Exception {
        Path origin = newRepoWithOneCommit();
        // 三条禁忌同时成立：必须先报卷。否则一个没挂卷的部署会先被告知「请把 scope 设回 task」，
        // 改完再跑第二次才被告知「请开启卷」——把一次配置错误拆成两轮排障。
        Fixture f = new Fixture(gitProperties(true, origin), sandbox -> {
            sandbox.setVolumeEnabled(false);
            sandbox.setReuseEnabled(false);
            sandbox.setScope("subtask");
        });

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.ENV_UNSUPPORTED);
        assertThat(result.message())
                .contains("volume-enabled")
                .doesNotContain("reuse-enabled")
                .doesNotContain("scope=subtask");
    }

    @Test
    @DisplayName("同样配置下非 git 任务不受影响（禁忌只对「要挂仓库的任务」成立）")
    void nonGitTaskShouldNotBeAffectedBySandboxTweaks() {
        Fixture f = new Fixture(gitProperties(true, tempDir.resolve("nowhere")), sandbox -> {
            sandbox.setReuseEnabled(false);
            sandbox.setScope("subtask");
        });

        assertThat(f.preparer.prepare(TASK_ID, SUB_TASK_ID, Map.of("k", "v"), null, null, null).status())
                .isEqualTo(GitDispatchPreparer.Status.NOT_GIT_TASK);
    }

    // ---------------------------------------------------------------- 首次执行

    @Test
    @DisplayName("首次执行 ⇒ 建 helloai/t7-s11-a1，基线=仓库 HEAD，载荷四项齐全")
    void shouldCreateFirstExecutorBranchFromRepoHead() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(origin);

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        assertThat(result.attempt()).isEqualTo(1);
        assertThat(result.reusedBranch()).isFalse();
        GitDispatchPayload payload = result.payload();
        assertThat(payload.branchName()).isEqualTo("helloai/t7-s11-a1");
        assertThat(payload.repoUrl()).isEqualTo(uri(origin));
        assertThat(payload.startFrom()).isEqualTo("fresh");
        assertThat(payload.baseSha()).isEqualTo(headOf(f.repoDir()));
        assertThat(payload.complete()).isTrue();
        // 分支真的建出来了，且没有触碰任务汇总分支
        assertThat(branchSha(f.repoDir(), "helloai/t7-s11-a1")).isEqualTo(headOf(f.repoDir()));
        assertThat(branchSha(f.repoDir(), "helloai/t7")).isNull();
    }

    @Test
    @DisplayName("首次执行却声明 continue ⇒ 按 fresh 处理（没有上一版可继承）")
    void shouldTreatContinueOnFirstAttemptAsFresh() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(origin);

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, StartFrom.CONTINUE);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        assertThat(result.payload().startFrom()).isEqualTo("fresh");
        assertThat(result.attempt()).isEqualTo(1);
    }

    @Test
    @DisplayName("白名单拒绝 ⇒ REJECTED（不是 FAILED：换个地址就能过，排查起点不同）")
    void shouldRejectRepoOutsideAllowlist() throws Exception {
        Path origin = newRepoWithOneCommit();
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        git.setAllowedRepositories(List.of("file:///some/other/repo"));
        Fixture f = new Fixture(git);

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.REJECTED);
        assertThat(result.message()).contains("白名单");
    }

    // ---------------------------------------------------------------- 派发重试

    @Test
    @DisplayName("★派发重试：分支一个 commit 都没进 ⇒ 复用同一条，不烧序号（否则连点几次就把号烧光）")
    void shouldReuseBranchThatWasNeverWritten() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(origin);

        GitDispatchPreparer.Result first = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);
        GitDispatchPreparer.Result retry = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, first.payload(), null);

        assertThat(retry.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        assertThat(retry.reusedBranch()).isTrue();
        assertThat(retry.attempt()).isEqualTo(1);
        assertThat(retry.payload().branchName()).isEqualTo(first.payload().branchName());
        // 复用意味着 a2 不该存在
        assertThat(branchSha(f.repoDir(), "helloai/t7-s11-a2")).isNull();
    }

    @Test
    @DisplayName("★分支已被写过 ⇒ 不复用；没声明起点 ⇒ START_POINT_UNDECIDED，且不建新分支")
    void shouldRefuseToGuessStartPointAfterBranchWritten() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(origin);
        GitDispatchPreparer.Result first = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);
        String a1AfterCommit = commitOnBranch(f.repoDir(), first.payload().branchName());

        GitDispatchPreparer.Result retry = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, first.payload(), null);

        assertThat(retry.status()).isEqualTo(GitDispatchPreparer.Status.START_POINT_UNDECIDED);
        assertThat(retry.message()).contains("continue").contains("fresh");
        // fail-close：既然起点未定，就不该悄悄建出 a2
        assertThat(branchSha(f.repoDir(), "helloai/t7-s11-a2")).isNull();
        assertThat(branchSha(f.repoDir(), first.payload().branchName())).isEqualTo(a1AfterCommit);
    }

    @Test
    @DisplayName("★返工写入的起点能被派发读出（GT-4③ 端到端：写入方 ↔ 读取方贯通）")
    void shouldReadStartFromWrittenByRework() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(origin);
        GitDispatchPreparer.Result first = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);
        String a1Tip = commitOnBranch(f.repoDir(), first.payload().branchName());

        // 走**生产路径**：返工入口写 sub_task.context.startFrom（这里用同一个 recorder），
        // 然后派发侧**不传 explicit**，只靠 context 读出来。
        // ★三参 prepare 之前的用例全都直接传 explicit 参数，等于绕过了真正的生产路径——
        //   于是「StartPointPolicy 零调用方」「startFrom 无人写入」这两个缺陷都测不出来：
        //   explicit 在手，读 context 的那一段根本不会执行（判据 39 第二形态）。
        Map<String, Object> subTaskContext = StartFromRecorder.record(
                new HashMap<>(), StartTrigger.REVIEW_REJECTED, null);
        assertThat(subTaskContext).isNotNull();

        GitDispatchPreparer.Result second = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), subTaskContext, first.payload(), null);

        // 审核驳回 ⇒ fresh；若 context 没读出来就会是 START_POINT_UNDECIDED（= 生产上的死锁）
        assertThat(second.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        assertThat(second.payload().startFrom()).isEqualTo(RepoDeclaration.START_FROM_FRESH);
        assertThat(second.attempt()).isEqualTo(2);
        assertThat(second.payload().branchName()).isEqualTo("helloai/t7-s11-a2");
        // 旧分支 a1 必须还在原位（审计证据永不删），这也顺带用掉 a1Tip
        assertThat(branchSha(f.repoDir(), "helloai/t7-s11-a1")).isEqualTo(a1Tip);
        // ★基线不在这里断言「必须 != a1Tip」：本夹具**没有**建 helloai/t7 任务分支，
        //   而 fresh 要拉的正是它；拉不到时回落到 clone 时的任务基线（与 a1 同源），
        //   此时 baseSha 恰好等于 a1Tip 是**正确行为**。写「不等于」会得到一个与环境耦合的
        //   约定（是否建了任务分支），红绿与要证的事无关。基线取值的正确性由
        //   shouldStartFreshFromTaskBranch 专门覆盖（那里显式建了任务分支）。
        assertThat(second.payload().baseSha()).isNotNull();
    }

    @Test
    @DisplayName("★对照：同一场景不写 context ⇒ START_POINT_UNDECIDED（证明上一条真靠那次写入）")
    void shouldFailWithoutStartFromInContext() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(origin);
        GitDispatchPreparer.Result first = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);
        commitOnBranch(f.repoDir(), first.payload().branchName());

        // 与上一条**只差**「有没有那次 StartFromRecorder.record」，其余完全相同。
        // 两条放在一起才能说明「上一条绿是因为写入了起点」，而不是别的原因碰巧让它绿（判据 32）。
        GitDispatchPreparer.Result second = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), new HashMap<>(), first.payload(), null);

        assertThat(second.status()).isEqualTo(GitDispatchPreparer.Status.START_POINT_UNDECIDED);
    }

    @Test
    @DisplayName("★continue ⇒ a2 从 a1 的 HEAD 拉出（干活没干完，上次进展有效）")
    void shouldContinueFromPreviousAttempt() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(origin);
        GitDispatchPreparer.Result first = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);
        String a1Tip = commitOnBranch(f.repoDir(), first.payload().branchName());

        GitDispatchPreparer.Result second = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, first.payload(), StartFrom.CONTINUE);

        assertThat(second.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        assertThat(second.attempt()).isEqualTo(2);
        assertThat(second.payload().branchName()).isEqualTo("helloai/t7-s11-a2");
        assertThat(second.payload().startFrom()).isEqualTo("continue");
        assertThat(second.payload().baseSha()).isEqualTo(a1Tip);
        // 旧分支永不删除（审计证据）
        assertThat(branchSha(f.repoDir(), "helloai/t7-s11-a1")).isEqualTo(a1Tip);
    }

    @Test
    @DisplayName("★fresh ⇒ a2 从任务分支拉出，基线必须与 continue 不同（否则返工＝在错误基线上叠加）")
    void shouldStartFreshFromTaskBranch() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(origin);
        GitDispatchPreparer.Result first = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);
        String base = first.payload().baseSha();                 // = clone 时的任务基线
        createBranch(f.repoDir(), "helloai/t7", base);           // 平台合并出来的任务分支
        String a1Tip = commitOnBranch(f.repoDir(), first.payload().branchName());

        GitDispatchPreparer.Result second = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, first.payload(), StartFrom.FRESH);

        assertThat(second.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        assertThat(second.payload().startFrom()).isEqualTo("fresh");
        assertThat(second.payload().baseSha()).isEqualTo(base);
        assertThat(second.payload().baseSha()).isNotEqualTo(a1Tip);
    }

    @Test
    @DisplayName("★仓库地址变更 ⇒ 不复用旧分支（旧分支属于旧仓库，也绝不能当基线）")
    void shouldNotReuseWhenRepoUrlChanged() throws Exception {
        Path origin = newRepoWithOneCommit();
        Path other = newRepoWithOneCommit("other-origin");
        Fixture f = new Fixture(origin, other);
        GitDispatchPreparer.Result first = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, null, null);

        GitDispatchPreparer.Result second = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(other), null, first.payload(), StartFrom.FRESH);

        assertThat(second.reusedBranch()).isFalse();
        assertThat(second.payload().branchName()).isNotEqualTo(first.payload().branchName());
    }

    @Test
    @DisplayName("载荷里的分支名不是合法的执行者分支名 ⇒ 不复用（不拿别人的 ref 当自己的）")
    void shouldNotReuseWhenBranchNameNotExecutorShape() throws Exception {
        Path origin = newRepoWithOneCommit();
        Fixture f = new Fixture(origin);
        GitDispatchPayload bogus = new GitDispatchPayload(uri(origin), headOf(origin),
                "master", "fresh");

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                repoContext(origin), null, bogus, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        assertThat(result.reusedBranch()).isFalse();
        assertThat(result.payload().branchName()).isEqualTo("helloai/t7-s11-a1");
    }

    // ---------------------------------------------------------------- 夹具

    /** 一套真实依赖（provisioner + 真实 branch service），按需换白名单 / 开关。 */
    private final class Fixture {

        final GitDispatchPreparer preparer;

        Fixture() {
            this((Path) null);
        }

        Fixture(Path allowed) {
            this(allowed, true);
        }

        Fixture(Path allowed, boolean enabled) {
            this(gitProperties(enabled, allowed));
        }

        /** 多地址白名单（用于「换仓库地址」用例）。 */
        Fixture(Path first, Path second) {
            this(gitProperties(true, first, second));
        }

        Fixture(GitProperties git) {
            this(git, sandbox -> {
            });
        }

        /** 允许用例改写沙箱配置（`GT-4` 环境组合禁忌：reuse / scope / 卷 一旦不兼容即 fail-close）。 */
        Fixture(GitProperties git, java.util.function.Consumer<OpenSandboxProperties> sandboxTweak) {
            OpenSandboxProperties sandbox = new OpenSandboxProperties();
            // 默认给一个「能跑 git 任务」的基线：开卷 + 配工作区根。否则每条用例都会先撞
            // volume-enabled=false / 无卷源 这两条新判定，测不到各自要钉的东西。
            // 要测这两条的用例自己关掉（见卷相关用例）。
            sandbox.setVolumeEnabled(true);
            sandbox.getVolume().setWorkspaceRoot(tempDir.resolve("ws").toString());
            sandboxTweak.accept(sandbox);
            GitWorkspaceLocator locator = new GitWorkspaceLocator(git, sandbox);
            GitCredentialsProvider credentials = new GitCredentialsProvider(git);
            GitRepoProvisioner provisioner = new GitRepoProvisioner(git, locator, credentials);
            // 远端列表用假实现：本组用例要钉的是本地侧判据，远端固定「没有分支」
            ExecutorBranchService branchService = new ExecutorBranchService(url -> Set.of());
            // `GT-7`：远端通道切成 <b>spy</b>，这是本组用例唯一能真正观测「同步路径有没有发网络
            // 请求」的手段（见 shouldNotTouchRemoteDuringSyncDispatch 的注释：换过两版都测不出来）。
            GitRemoteGateway remoteGateway = spy(new GitRemoteGateway(git, credentials));
            this.remoteGateway = remoteGateway;
            this.preparer = new GitDispatchPreparer(provisioner, branchService, sandbox, remoteGateway);
        }

        final GitRemoteGateway remoteGateway;

        Path repoDir() {
            return tempDir.resolve("ws").resolve("task-" + TASK_ID).resolve("repo");
        }
    }

    private static GitProperties gitProperties(boolean enabled, Path... allowed) {
        GitProperties git = new GitProperties();
        git.setEnabled(enabled);
        if (allowed != null && allowed.length > 0) {
            git.setAllowedRepositories(Arrays.stream(allowed)
                    .filter(Objects::nonNull)
                    .map(GitDispatchPreparerTest::uri)
                    .toList());
        }
        return git;
    }

    private static Map<String, Object> repoContext(Path origin) {
        return Map.of(RepoDeclaration.KEY_REPO_URL, uri(origin));
    }

    private static String uri(Path repo) {
        return repo.toUri().toString();
    }

    private Path newRepoWithOneCommit() throws Exception {
        return newRepoWithOneCommit("origin");
    }

    private Path newRepoWithOneCommit(String name) throws Exception {
        Path origin = tempDir.resolve(name);
        Files.createDirectories(origin);
        try (Git git = Git.init().setDirectory(origin.toFile()).setInitialBranch("master").call()) {
            Files.writeString(origin.resolve("README.md"), "# " + name + "\n", StandardCharsets.UTF_8);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").setAuthor(WHO).setCommitter(WHO).call();
        }
        return origin;
    }

    private static String headOf(Path repo) throws Exception {
        try (Git git = Git.open(repo.toFile())) {
            return git.getRepository().resolve("HEAD").getName();
        }
    }

    private static String branchSha(Path repo, String branch) throws Exception {
        try (Git git = Git.open(repo.toFile())) {
            org.eclipse.jgit.lib.ObjectId sha = git.getRepository().resolve(branch);
            return sha == null ? null : sha.getName();
        }
    }

    private static void createBranch(Path repo, String branch, String atSha) throws Exception {
        try (Git git = Git.open(repo.toFile())) {
            git.branchCreate().setName(branch).setStartPoint(atSha).setForce(false).call();
        }
    }

    /**
     * 在指定分支上提交一个文件，返回提交后的 tip。 */
    private static String commitOnBranch(Path repo, String branch) throws Exception {
        try (Git git = Git.open(repo.toFile())) {
            git.checkout().setName(branch).call();
            Path file = repo.resolve("change-" + System.nanoTime() + ".txt");
            Files.writeString(file, "x\n", StandardCharsets.UTF_8);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("work").setAuthor(WHO).setCommitter(WHO).call();
            return git.getRepository().resolve("HEAD").getName();
        }
    }

    // ---------------------------------------------------------------- GT-7 远端分支就绪判据

    @Test
    @DisplayName("★GT-7：有真实远端时，派发前置**不发起任何网络动作**")
    void shouldNotTouchRemoteDuringSyncDispatch() throws Exception {
        Path remote = tempDir.resolve("remote.git");
        Path seed = tempDir.resolve("seed");
        Git.init().setBare(true).setDirectory(remote.toFile()).call().close();
        String base = seedRepo(seed, remote);
        // 允许多地址白名单（本用例只用到 seed，remote 一并放进去是为了让「误建远端」不因白名单挡掉）
        Fixture f = new Fixture(gitProperties(true, seed, remote));
        String snapshotBefore = remoteRefSnapshot(remote);

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                Map.of("repoUrl", uri(seed), "baseSha", base), null, null, null);

        // 派发前置本身成功（建执行者分支是本地动作）
        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        // 内部 LLM 走 exec clone，载荷必须保留 workDir
        assertThat(result.payload().workDir()).isNotBlank();

        // ★核心断言：**一次远端调用都没有发生**。
        //   这条判据换过两版，都是「反证不红」逼出来的结论，记在这里免得下次再退回窄窗口：
        //   第一版只看「远端有没有 helloai 分支」——内联的 createRemoteBranch 因基线在本地不可达
        //   而静默失败时，远端同样不会有分支，注入缺陷后测试仍全绿；
        //   第二版改成观测远端 bare 仓的 ref 快照 + FETCH_HEAD 存在性——但 FETCH_HEAD 写在
        //   **发起 fetch 的那一侧**（本地工作区 .git/），bare 远端被 fetch 时 ref 根本不变，
        //   于是注入 fetchInto 后依然全绿。
        //   两版共同的问题：都在观测**远端的副作用**，而「发过请求但没留下痕迹」是合法的。
        //   改为直接观测**网关有没有被调用**，这是「网络动作」本身，不留解释空间。
        verify(f.remoteGateway, never()).fetchInto(any());
        verify(f.remoteGateway, never()).createRemoteBranch(any(), any(), any());
        verify(f.remoteGateway, never()).publish(any(), any());
        verify(f.remoteGateway, never()).fastForwardTo(any(), any());
        // 兜底：任何新增的网关方法也必须为 0 次调用（否则加一个远端方法就能绕过上面四条）
        verifyNoInteractions(f.remoteGateway);

        // 远端侧的状态断言保留：成本几乎为零，且万一将来网关被换了实现，它还能兜一层
        assertThat(remoteBranches(remote)).noneMatch(name -> name.startsWith("helloai/"));
        assertThat(remoteRefSnapshot(remote)).as("远端 ref 集合不该被同步路径改变")
                .isEqualTo(snapshotBefore);
        // 记账上未就绪 ⇒ 调用方据此拦住外部执行者
        assertThat(result.remoteBranchReady()).isFalse();
    }

    @Test
    @DisplayName("★GT-7：记账上有就绪值 ⇒ remoteBranchReady=true，放行外部执行者")
    void readyFlagComesFromBookkeeping() throws Exception {
        Path remote = tempDir.resolve("remote2.git");
        Path seed = tempDir.resolve("seed2");
        Git.init().setBare(true).setDirectory(remote.toFile()).call().close();
        String base = seedRepo(seed, remote);
        Fixture f = new Fixture(gitProperties(true, seed, remote));

        Map<String, Object> taskContext = new java.util.HashMap<>();
        taskContext.put("repoUrl", uri(seed));
        taskContext.put("baseSha", base);
        // 直接给记账值：模拟「异步 job 已经建成并回写」
        taskContext.put(GitRemoteBranchIntent.KEY_READY, base);

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                taskContext, null, null, null);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        assertThat(result.remoteBranchReady()).isTrue();
        // 即便记账说就绪，同步路径也**不该**去建 —— 断言远端仍然干净
        assertThat(remoteBranches(remote)).noneMatch(name -> name.startsWith("helloai/"));
    }

    @Test
    @DisplayName("GT-7：失败耗尽但远端分支非必需 ⇒ 仍 PREPARED（内部 LLM 不被远端拖住）")
    void exhaustedFailuresKeepNotReadyWhenNotRequired() throws Exception {
        Path remote = tempDir.resolve("remote3.git");
        Path seed = tempDir.resolve("seed3");
        Git.init().setBare(true).setDirectory(remote.toFile()).call().close();
        String base = seedRepo(seed, remote);
        Fixture f = new Fixture(gitProperties(true, seed, remote));

        Map<String, Object> taskContext = new java.util.HashMap<>();
        taskContext.put("repoUrl", uri(seed));
        taskContext.put("baseSha", base);
        taskContext.put(GitRemoteBranchIntent.KEY_FAILURES,
                GitRemoteBranchIntent.CONFIG_FAILURE_THRESHOLD);

        // 默认重载 = 非必需（内部 LLM 路径）
        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                taskContext, null, null, null);

        // 前置本身仍成功：分支建不出来是「远端分支」这件事的状态，不是派发前置的失败。
        // 内部 LLM 在沙箱里不跑 git，完全不需要远端分支 —— 不能把两件事绑在一起。
        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        assertThat(result.remoteBranchReady()).isFalse();
    }

    @Test
    @DisplayName("★GT-7：失败耗尽 + 远端分支必需 ⇒ REMOTE_BRANCH_UNAVAILABLE（落 BLOCKED/precheck）")
    void exhaustedAndRequiredIsUnavailable() throws Exception {
        Path remote = tempDir.resolve("remote4.git");
        Path seed = tempDir.resolve("seed4");
        Git.init().setBare(true).setDirectory(remote.toFile()).call().close();
        String base = seedRepo(seed, remote);
        Fixture f = new Fixture(gitProperties(true, seed, remote));

        Map<String, Object> taskContext = new java.util.HashMap<>();
        taskContext.put("repoUrl", uri(seed));
        taskContext.put("baseSha", base);
        taskContext.put(GitRemoteBranchIntent.KEY_FAILURES,
                GitRemoteBranchIntent.CONFIG_FAILURE_THRESHOLD);

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                taskContext, null, null, null, true);

        // 真机缺口（2026-11-30）：耗尽后仍返回 PREPARED 会让调用方按「缓一轮」处理，
        // 外部 agent 每轮被派一次却永远建不出远端分支 —— 必须升级为专有状态。
        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.REMOTE_BRANCH_UNAVAILABLE);
        assertThat(result.ok()).isFalse();
        assertThat(result.message()).contains("3 次");
        // 专有状态必须可辨认出是哪条时间线线索，否则处置人只能猜
        assertThat(result.message()).contains("git_remote_branch_prepare_failed");
    }

    @Test
    @DisplayName("外部执行者（远端分支必需）载荷不带 workDir，避免候选误读内部 exec clone")
    void externalPayloadOmitsInternalWorkDir() throws Exception {
        Path remote = tempDir.resolve("remote-workdir.git");
        Path seed = tempDir.resolve("seed-workdir");
        Git.init().setBare(true).setDirectory(remote.toFile()).call().close();
        String base = seedRepo(seed, remote);
        Fixture f = new Fixture(gitProperties(true, seed, remote));

        Map<String, Object> taskContext = new HashMap<>();
        taskContext.put("repoUrl", uri(seed));
        taskContext.put("baseSha", base);
        taskContext.put(GitRemoteBranchIntent.KEY_READY, base);

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                taskContext, null, null, null, true);

        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.PREPARED);
        assertThat(result.payload().workDir())
                .as("外部执行者提交只在远端；载荷若带 workDir，候选集成会误读内部 exec clone")
                .isNull();
    }

    @Test
    @DisplayName("GT-9：未耗尽 + 远端分支必需 ⇒ REMOTE_BRANCH_NOT_READY，且不先建执行者分支")
    void notExhaustedAndRequiredWaitsWithoutCreatingBranch() throws Exception {
        Path remote = tempDir.resolve("remote5.git");
        Path seed = tempDir.resolve("seed5");
        Git.init().setBare(true).setDirectory(remote.toFile()).call().close();
        String base = seedRepo(seed, remote);
        Fixture f = new Fixture(gitProperties(true, seed, remote));

        Map<String, Object> taskContext = new java.util.HashMap<>();
        taskContext.put("repoUrl", uri(seed));
        taskContext.put("baseSha", base);
        taskContext.put(GitRemoteBranchIntent.KEY_FAILURES,
                GitRemoteBranchIntent.CONFIG_FAILURE_THRESHOLD - 1);

        GitDispatchPreparer.Result result = f.preparer.prepare(TASK_ID, SUB_TASK_ID,
                taskContext, null, null, null, true);

        // 未达阈值 ⇒ 仍可能是瞬时抖动，不判死；但也不能先建分支，否则下一轮序号变 a2 卡起点。
        assertThat(result.status()).isEqualTo(GitDispatchPreparer.Status.REMOTE_BRANCH_NOT_READY);
        assertThat(result.ok()).isFalse();
        assertThat(result.remoteBranchReady()).isFalse();
    }

    /** 造一个带 origin 的本仓库，返回初始 commit sha。 */
    private String seedRepo(Path seed, Path remote) throws Exception {
        try (Git git = Git.init().setDirectory(seed.toFile()).call()) {
            git.getRepository().getConfig().setString("remote", "origin", "url", remote.toString());
            git.getRepository().getConfig().save();
            Files.writeString(seed.resolve("README.md"), "seed\n", StandardCharsets.UTF_8);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("seed").setAuthor(WHO).setCommitter(WHO).call();
            String sha = git.getRepository().resolve("HEAD").getName();
            git.push().setRemote("origin").add("HEAD:refs/heads/master").call();
            return sha;
        }
    }

    /** 远端（bare）分支短名列表。 */
    private static List<String> remoteBranches(Path remote) throws Exception {
        try (Git git = Git.open(remote.toFile())) {
            return git.branchList().call().stream()
                    .map(ref -> ref.getName().replace("refs/heads/", ""))
                    .toList();
        }
    }

    /**
     * 远端仓库的完整 ref 快照（排序后的 {@code 全名=sha} 列表）。
     *
     * <p><b>为什么用 ref 快照而不是「有没有某条分支」当判据</b>：后者测不出两类真实回归——
     * ① 内联的建分支若因基线不可达而静默失败，远端同样不会有那条分支，缺陷照样藏住；
     * ② 只发 fetch 不发 push 的动作完全不产生分支。而<b>任何</b> fetch/push 都会改动远端
     * 的 ref 集合（推进 ref）或留下 {@code FETCH_HEAD}（被 fetch 方），故快照是更宽的观测面。
     * 这是反向验证逼出来的结论：第一版判据只查分支名，注入缺陷后测试仍全绿。</p>
     */
    private static String remoteRefSnapshot(Path remote) throws Exception {
        try (Git git = Git.open(remote.toFile())) {
            List<String> refs = git.getRepository().getRefDatabase().getRefs().stream()
                    .map(ref -> ref.getName() + "=" + ref.getObjectId().getName())
                    .sorted()
                    .toList();
            boolean fetchHead = remote.resolve("FETCH_HEAD").toFile().exists();
            return "refs=" + refs + ",fetched=" + fetchHead;
        }
    }
}
