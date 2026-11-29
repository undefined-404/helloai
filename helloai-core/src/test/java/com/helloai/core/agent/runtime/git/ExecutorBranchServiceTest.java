package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ExecutorBranchService} 单测（`GT-11`）。
 *
 * <p><b>用真实仓库而不是 mock</b>：本类唯一的失败形态是「算出来的号和真实 ref 集合不一致」，
 * mock 掉的正是被测对象。远端用假实现（{@link FixedRemote}）注入——序列推导是纯逻辑，
 * 没必要真连一台 git 服务器；但<b>「本地只有 a1、远端只有 a2 ⇒ 必须算 a3」</b>这条关键判据
 * 必须能在单测里钉住，所以远端必须可注入而不是写死。</p>
 */
@DisplayName("ExecutorBranchService（GT-11）")
class ExecutorBranchServiceTest {

    private static final PersonIdent WHO = new PersonIdent("helloai-test", "test@helloai.local");

    @TempDir
    Path tempDir;

    // ---------------------------------------------------------------- 序号

    @Test
    @DisplayName("空仓库第一条执行者分支是 a1，且 tip 落在起点上")
    void shouldStartAtOne() throws Exception {
        try (Git git = initRepo()) {
            String base = commit(git, "a.txt", "v1\n", "init");

            ExecutorBranchService.Created created = service(Set.of()).create(tempDir, 107, 5, base);

            assertThat(created.name()).isEqualTo("helloai/t107-s5-a1");
            assertThat(created.attempt()).isEqualTo(1);
            assertThat(created.startSha()).isEqualTo(base);
        }
    }

    @Test
    @DisplayName("同一子任务第二次执行是 a2，且 a1 仍在")
    void shouldIncrementWithinSubTask() throws Exception {
        try (Git git = initRepo()) {
            String base = commit(git, "a.txt", "v1\n", "init");
            ExecutorBranchService svc = service(Set.of());

            svc.create(tempDir, 107, 5, base);
            ExecutorBranchService.Created second = svc.create(tempDir, 107, 5, base);

            assertThat(second.name()).isEqualTo("helloai/t107-s5-a2");
            assertThat(branchExists(git, "helloai/t107-s5-a1")).isTrue();
        }
    }

    @Test
    @DisplayName("★本地只有 a1、远端只有 a2 ⇒ 新建必须是 a3（只看本地会重号覆盖）")
    void sequenceShouldTakeUnionOfLocalAndRemote() throws Exception {
        try (Git git = initRepo()) {
            String base = commit(git, "a.txt", "v1\n", "init");
            addOrigin(git);
            // 本地先建一条 a1（内部 LLM 的产出，尚未发布）
            service(Set.of()).create(tempDir, 107, 5, base);

            // 远端已有 a2（另一个外部 agent 直接建在远端，平台本地从未见过）
            ExecutorBranchService.Created third =
                    service(Set.of("helloai/t107-s5-a2")).create(tempDir, 107, 5, base);

            assertThat(third.name()).isEqualTo("helloai/t107-s5-a3");
            // 反证：a2 不是我们建的，不能出现本地 a2（否则就是重号覆盖）
            assertThat(branchExists(git, "helloai/t107-s5-a2")).isFalse();
        }
    }

    @Test
    @DisplayName("★ref 已存在时不覆盖：跳过该号，原分支 tip 不变")
    void shouldSkipExistingRefInsteadOfOverwriting() throws Exception {
        try (Git git = initRepo()) {
            String base = commit(git, "a.txt", "v1\n", "init");
            String second = commit(git, "a.txt", "v2\n", "second");

            // 手工占掉 a2（模拟并发者已建成）
            git.branchCreate().setName("helloai/t107-s5-a2").setStartPoint(second).call();
            ObjectId before = git.getRepository().resolve("helloai/t107-s5-a2");

            ExecutorBranchService.Created created = service(Set.of()).create(tempDir, 107, 5, base);

            assertThat(created.name()).isEqualTo("helloai/t107-s5-a3");
            assertThat(git.getRepository().resolve("helloai/t107-s5-a2")).isEqualTo(before);
        }
    }

    @Test
    @DisplayName("不同子任务互不干扰：各自从 a1 起")
    void shouldIsolateAcrossSubTasks() throws Exception {
        try (Git git = initRepo()) {
            String base = commit(git, "a.txt", "v1\n", "init");
            ExecutorBranchService svc = service(Set.of());

            svc.create(tempDir, 107, 5, base);
            ExecutorBranchService.Created other = svc.create(tempDir, 107, 6, base);

            assertThat(other.name()).isEqualTo("helloai/t107-s6-a1");
        }
    }

    @Test
    @DisplayName("★不同任务互不干扰（反子串：t7 与 t70 不共用序号空间）")
    void shouldIsolateAcrossTasks() throws Exception {
        try (Git git = initRepo()) {
            String base = commit(git, "a.txt", "v1\n", "init");
            ExecutorBranchService svc = service(Set.of());

            svc.create(tempDir, 7, 5, base);
            svc.create(tempDir, 7, 5, base);
            ExecutorBranchService.Created other = svc.create(tempDir, 70, 5, base);

            assertThat(other.name()).isEqualTo("helloai/t70-s5-a1");
            assertThat(svc.nextAttempt(tempDir, 7, 5)).isEqualTo(3);
            assertThat(svc.nextAttempt(tempDir, 70, 5)).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("未配远端时只看本地，且不调用远端通道")
    void shouldUseLocalOnlyWhenNoRemoteConfigured() throws Exception {
        try (Git git = initRepo()) {
            String base = commit(git, "a.txt", "v1\n", "init");
            FixedRemote remote = new FixedRemote(Set.of("helloai/t107-s5-a9"));

            ExecutorBranchService.Created created = new ExecutorBranchService(remote)
                    .create(tempDir, 107, 5, base);

            assertThat(created.name()).isEqualTo("helloai/t107-s5-a1");
            assertThat(remote.calls.get()).isZero();
        }
    }

    // ---------------------------------------------------------------- fail-close

    @Test
    @DisplayName("★远端不可达时拒绝建分支（不把不可达当空集，否则可能重号）")
    void shouldFailClosedWhenRemoteUnavailable() throws Exception {
        try (Git git = initRepo()) {
            String base = commit(git, "a.txt", "v1\n", "init");
            addOrigin(git);

            assertThatThrownBy(() -> service(Set.of(), true).create(tempDir, 107, 5, base))
                    .isInstanceOf(ExecutorBranchService.BranchSequenceUnavailableException.class)
                    .hasMessageContaining("远端分支列表拉不到");

            assertThat(branchExists(git, "helloai/t107-s5-a1")).isFalse();
        }
    }

    @Test
    @DisplayName("仓库目录打不开时给出可读原因")
    void shouldReportUnopenableRepo() {
        Path missing = tempDir.resolve("nope");

        assertThatThrownBy(() -> service(Set.of()).nextAttempt(missing, 1, 1))
                .isInstanceOf(ExecutorBranchService.BranchSequenceUnavailableException.class)
                .hasMessageContaining("读取 ref 列表失败");
    }

    // ---------------------------------------------------------------- 打回标记

    @Test
    @DisplayName("打回只加 tag，分支与提交都还在")
    void markRejectedShouldKeepBranch() throws Exception {
        try (Git git = initRepo()) {
            String base = commit(git, "a.txt", "v1\n", "init");
            ExecutorBranchService.Created created = service(Set.of()).create(tempDir, 107, 5, base);

            String tag = service(Set.of()).markRejected(tempDir, created.name());

            assertThat(tag).isEqualTo("rejected/helloai/t107-s5-a1");
            assertThat(branchExists(git, created.name())).isTrue();
            assertThat(git.getRepository().resolve(tag).getName()).isEqualTo(created.startSha());
        }
    }

    @Test
    @DisplayName("打回标记幂等：重复打不覆盖首次证据")
    void markRejectedShouldBeIdempotent() throws Exception {
        try (Git git = initRepo()) {
            String base = commit(git, "a.txt", "v1\n", "init");
            ExecutorBranchService svc = service(Set.of());
            ExecutorBranchService.Created created = svc.create(tempDir, 107, 5, base);
            svc.markRejected(tempDir, created.name());

            // 之后再打一次（模拟同一分支二次被打回）：tag 仍指向第一次的 commit，不覆盖
            String tag = svc.markRejected(tempDir, created.name());

            assertThat(git.getRepository().resolve(tag).getName()).isEqualTo(created.startSha());
        }
    }

    @Test
    @DisplayName("分支不存在时打回给出可读原因")
    void markRejectedShouldFailOnMissingBranch() throws Exception {
        try (Git git = initRepo()) {
            commit(git, "a.txt", "v1\n", "init");

            assertThatThrownBy(() -> service(Set.of()).markRejected(tempDir, "helloai/t107-s5-a1"))
                    .isInstanceOf(ExecutorBranchService.BranchCreateException.class)
                    .hasMessageContaining("分支不存在");
        }
    }

    @Test
    @DisplayName("非法分支名不给打 tag")
    void markRejectedShouldValidateName() throws Exception {
        try (Git git = initRepo()) {
            commit(git, "a.txt", "v1\n", "init");

            assertThatThrownBy(() -> service(Set.of()).markRejected(tempDir, "helloai/t1/sub"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    // ---------------------------------------------------------------- 辅助

    private ExecutorBranchService service(Set<String> remoteBranches) {
        return service(remoteBranches, false);
    }

    private ExecutorBranchService service(Set<String> remoteBranches, boolean failing) {
        return new ExecutorBranchService(new FixedRemote(remoteBranches, failing));
    }

    private Git initRepo() throws Exception {
        return Git.init().setDirectory(tempDir.toFile()).call();
    }

    /** 配一个假远端（只写 config，不联网——列表由 {@link FixedRemote} 注入）。 */
    private void addOrigin(Git git) throws Exception {
        git.remoteAdd().setName("origin")
                .setUri(new URIish("https://example.invalid/helloai.git")).call();
    }

    private String commit(Git git, String fileName, String content, String message) throws Exception {
        Files.writeString(tempDir.resolve(fileName), content, StandardCharsets.UTF_8);
        git.add().addFilepattern(fileName).call();
        return git.commit().setMessage(message).setAuthor(WHO).setCommitter(WHO).call().getName();
    }

    private static boolean branchExists(Git git, String name) throws Exception {
        Ref ref = git.getRepository().exactRef("refs/heads/" + name);
        return ref != null;
    }

    /** 假远端：固定集合 + 可选失败 + 调用计数（验证「未配远端就不该调它」）。 */
    private static final class FixedRemote implements RemoteBranchLister {

        private final Set<String> names;
        private final boolean failing;
        private final AtomicInteger calls = new AtomicInteger();

        FixedRemote(Set<String> names) {
            this(names, false);
        }

        FixedRemote(Set<String> names, boolean failing) {
            this.names = names;
            this.failing = failing;
        }

        @Override
        public Set<String> listBranchNames(String remoteUrl) throws RemoteListException {
            calls.incrementAndGet();
            if (failing) {
                throw new RemoteListException("connection refused");
            }
            return names;
        }
    }
}
