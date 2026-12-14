package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.RepositoryState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 合并协调器单测（`GT-8` 的合并动作）。
 *
 * <h2>三个必须钉住的事实</h2>
 * <ol>
 *   <li><b>冲突即中止</b>：合并冲突后仓库必须回到 {@code SAFE} 状态。留着冲突态会让下一次
 *       merge 无条件失败，且执行者打开工作区会看到一堆冲突标记——而日志里只会说「合并失败」，
 *       没人知道仓库还是脏的。</li>
 *   <li><b>禁 squash</b>：合并必须产生真实的 merge 提交（保留 merge-base），否则层级不可回溯。</li>
 *   <li><b>合并方向唯一</b>：执行者分支 → 任务分支允许；任务分支 → master <b>不允许</b>
 *       （只有 depth=0 的根任务分支才可直连，不在本类）。</li>
 * </ol>
 *
 * <p><b>并发那条用真线程测</b>：`GT-0` ⑤ 的失败形态是 Windows 文件句柄冲突，mock 掉锁
 * 就等于把要验的东西验没了。故用 {@code ExecutorService} 起两个线程同时合并，
 * 断言「都成功且仓库状态正常」——串行化的价值正在于让它们<b>不</b>撞在一起。</p>
 */
@DisplayName("合并协调器（GT-8 合并动作）")
class GitMergeCoordinatorTest {

    @TempDir
    Path tempDir;

    private Path repoDir;
    private GitMergeCoordinator coordinator;

    @BeforeEach
    void setUp() throws Exception {
        repoDir = tempDir.resolve("repo");
        GitProperties properties = new GitProperties();
        properties.setEnabled(true);
        coordinator = new GitMergeCoordinator(properties);

        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            // 初始提交，让 master 存在
            Files.writeString(repoDir.resolve("README.md"), "init\n");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").setAuthor("t", "t@local").call();
            // 默认分支名可能是 master 或 main，显式记下真实值
            String branch = git.getRepository().getBranch();
            assertThat(branch).isNotBlank();
        }
    }

    private String defaultBranch() throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            return git.getRepository().getBranch();
        }
    }

    /**
     * 从 {@code startPoint} 建分支并提交一个改动，提交完<b>切回 startPoint</b>。
     *
     * <p><b>为什么必须显式给 startPoint 并切回</b>：第一版是从「当前 HEAD」建分支且不切回，
     * 于是第二次调用会从上一条分支的 tip 起，两条分支变成<b>链</b>而不是<b>分叉</b>——
     * 后者才能触发冲突 / 真正的 merge 提交，前者只会 fast-forward 过去。
     * 症状是「冲突用例却报合并成功」，很容易被误读成实现有 bug。</p>
     */
    private String commitOnBranch(String branch, String startPoint, String file, String content,
                                  String msg) throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            git.checkout().setName(startPoint).call();
            // 先删已存在的同名分支（用例内可能重复建），避免 branchCreate 报 already exists
            if (git.getRepository().exactRef(Constants.R_HEADS + branch) != null) {
                git.branchDelete().setBranchNames(branch).setForce(true).call();
            }
            git.checkout().setCreateBranch(true).setName(branch)
                    .setStartPoint(startPoint).call();
            Path target = repoDir.resolve(file);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content);
            git.add().addFilepattern(".").call();
            String sha = git.commit().setMessage(msg).setAuthor("t", "t@local").call().getName();
            // 切回起点：不切回的话下一次调用的 startPoint 语义就漂了
            git.checkout().setName(startPoint).call();
            return sha;
        }
    }

    @Nested
    @DisplayName("正常路径")
    class HappyPath {

        @Test
        @DisplayName("任务分支不存在 ⇒ 自执行者分支建立（等价快进）")
        void createsTaskBranchFromExecutor() throws Exception {
            String sha = commitOnBranch("helloai/t1-s11-a1", defaultBranch(), "a.txt", "a\n", "s11 work");

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);

            assertThat(result.ok()).as("失败原因: %s", result.message()).isTrue();
            assertThat(result.status()).isEqualTo(GitMergeCoordinator.Status.MERGED);
            assertThat(result.mergedSha()).isEqualTo(sha);
        }

        @Test
        @DisplayName("任务分支已存在 ⇒ 真合并，产生 merge 提交（禁 squash）")
        void mergesIntoExistingTaskBranch() throws Exception {
            // ★两条分支都从同一基点（默认分支）分出，改<b>不同文件</b> ⇒ 无冲突但必须真合并
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "task.txt", "t\n", "task base");
            commitOnBranch("helloai/t1-s11-a1", base, "exec.txt", "e\n", "exec work");

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);

            assertThat(result.ok()).as("失败原因: %s", result.message()).isTrue();
            try (Git git = Git.open(repoDir.toFile())) {
                var commit = git.getRepository().parseCommit(
                        git.getRepository().resolve(Constants.R_HEADS + "helloai/t1"));
                // ★merge 提交必须有两个父：squash 会只有一个（压掉 merge-base，层级不可回溯）
                assertThat(commit.getParentCount())
                        .as("合并产生了 squash 提交（只有 %d 个父）⇒ 层级不可回溯", commit.getParentCount())
                        .isEqualTo(2);
            }
        }

        @Test
        @DisplayName("tip 已相同 ⇒ ALREADY_MERGED，不算失败")
        void alreadyMergedIsNotFailure() throws Exception {
            commitOnBranch("helloai/t1", defaultBranch(), "task.txt", "t\n", "task base");
            // 执行者分支与任务分支指向同一提交
            try (Git git = Git.open(repoDir.toFile())) {
                git.branchCreate().setName("helloai/t1-s11-a1")
                        .setStartPoint(Constants.R_HEADS + "helloai/t1").call();
            }

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);

            assertThat(result.ok()).isTrue();
            assertThat(result.status()).isEqualTo(GitMergeCoordinator.Status.ALREADY_MERGED);
        }

        @Test
        @DisplayName("源分支不存在 ⇒ SOURCE_MISSING，不静默")
        void missingSourceIsReported() throws Exception {
            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s99-a1", "helloai/t1", 1L);

            assertThat(result.ok()).isFalse();
            assertThat(result.status()).isEqualTo(GitMergeCoordinator.Status.SOURCE_MISSING);
        }
    }

    @Nested
    @DisplayName("触碰清单挂到合并结论上（GT-8 护栏③）")
    class TouchedAnnotation {

        /**
         * 判据 39 第二形态的防线：`annotateTouched` 写了但没人调用 ⇒ 加了 reader 却没人消费，
         * 形态不同后果相同。这条从<b>公开入口</b>断言，不看内部方法。
         */
        @Test
        @DisplayName("合并成功后结论里带上本支触碰的文件")
        void mergeResultCarriesTouchedPaths() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "task.txt", "t\n", "task base");
            commitOnBranch("helloai/t1-s11-a1", base, "exec.txt", "e\n", "exec work");

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);

            assertThat(result.ok()).as("失败原因: %s", result.message()).isTrue();
            assertThat(result.touchedKnown()).as("触碰清单必须真的算出来（不是「算不出来」）").isTrue();
            assertThat(result.touchedPaths()).containsExactly("exec.txt");
        }

        @Test
        @DisplayName("两支改了同一文件 ⇒ 碰撞候选命中（冲突时最需要这份信息）")
        void collisionIsReportedEvenOnConflict() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "same.txt", "task\n", "task edit");
            commitOnBranch("helloai/t1-s11-a1", base, "same.txt", "exec\n", "exec edit");

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);

            // 两支改同一行 ⇒ 必然 CONFLICT。断言重点：**即使合并失败也要报出碰撞文件**，
            // 因为「撞的是哪些文件」正是失败时最需要的那条信息。只挂成功路径等于把它丢了。
            assertThat(result.status()).isEqualTo(GitMergeCoordinator.Status.CONFLICT);
            assertThat(result.touchedKnown())
                    .as("冲突路径也必须算出触碰清单（只挂成功路径 = 最需要时没有）").isTrue();
            assertThat(result.touchedPaths()).containsExactly("same.txt");
            assertThat(result.collisionPaths()).containsExactly("same.txt");
        }
    }

    @Nested
    @DisplayName("冲突即中止")
    class ConflictAborts {

        @Test
        @DisplayName("同文件冲突 ⇒ CONFLICT 且仓库回到 SAFE（不留冲突态）")
        void conflictAbortsAndRestoresRepo() throws Exception {
            // ★两侧从<b>同一基点</b>改<b>同一文件</b> ⇒ 必冲突（这是真分叉的定义）
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "same.txt", "task-side\n", "task edit");
            commitOnBranch("helloai/t1-s11-a1", base, "same.txt", "exec-side\n", "exec edit");

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);

            assertThat(result.ok()).isFalse();
            assertThat(result.status()).isEqualTo(GitMergeCoordinator.Status.CONFLICT);
            // ★关键：仓库必须回到 SAFE。留着 MERGING 会让下一次合并不管内容如何都失败
            try (Git git = Git.open(repoDir.toFile())) {
                assertThat(git.getRepository().getRepositoryState())
                        .as("冲突后仓库仍在 MERGING 状态 ⇒ 下一次合并会无条件失败")
                        .isEqualTo(RepositoryState.SAFE);
            }
            // 且提示里必须点名冲突路径（否则人不知道去解哪个文件）
            assertThat(result.message()).contains("冲突");
        }
    }

    @Nested
    @DisplayName("合并方向唯一")
    class DirectionIsEnforced {

        @Test
        @DisplayName("源不是执行者分支 ⇒ 拒绝（任务分支之间不合并）")
        void rejectsNonExecutorSource() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "t.txt", "t\n", "task");
            commitOnBranch("helloai/t2", base, "u.txt", "u\n", "task2");

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t2", "helloai/t1", 1L);

            assertThat(result.ok()).isFalse();
            assertThat(result.message()).contains("执行者分支");
        }

        @Test
        @DisplayName("目标不是任务分支（master）⇒ 拒绝")
        void rejectsMasterTarget() throws Exception {
            commitOnBranch("helloai/t1-s11-a1", defaultBranch(), "a.txt", "a\n", "exec");

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "master", 1L);

            assertThat(result.ok()).isFalse();
            assertThat(result.message()).contains("任务分支");
        }
    }

    @Nested
    @DisplayName("并发串行化（GT-0 ⑤）")
    class Serialization {

        /**
         * 两条执行者分支并行合入同一任务分支。
         *
         * <p>若不串行化，`GT-0` ⑤ 的形态是两个线程都去写 {@code .git/MERGE_MSG}，
         * 一个抛 {@code FileNotFoundException}（Windows 文件句柄独占）。串行化后两者都该成功。</p>
         */
        @Test
        @DisplayName("两个线程同时合并到同一任务分支 ⇒ 都成功，仓库状态正常")
        void concurrentMergesIntoSameTaskBothSucceed() throws Exception {
            // 三条分支都从默认分支分出（任务分支 + 两条执行者分支），互不重叠文件
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "base.txt", "b\n", "task base");
            commitOnBranch("helloai/t1-s11-a1", base, "x.txt", "x\n", "exec x");
            commitOnBranch("helloai/t1-s12-a1", base, "y.txt", "y\n", "exec y");

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Callable<GitMergeCoordinator.Result>> tasks = new ArrayList<>();
                tasks.add(() -> coordinator.mergeExecutorIntoTask(
                        repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L));
                tasks.add(() -> coordinator.mergeExecutorIntoTask(
                        repoDir, "helloai/t1-s12-a1", "helloai/t1", 1L));
                List<Future<GitMergeCoordinator.Result>> futures = pool.invokeAll(tasks);

                List<GitMergeCoordinator.Result> results = new ArrayList<>();
                for (Future<GitMergeCoordinator.Result> f : futures) {
                    results.add(f.get());
                }
                assertThat(results).allSatisfy(r -> assertThat(r.ok())
                        .as("并发合并失败（串行化未生效？）: %s", r.message()).isTrue());
            } finally {
                pool.shutdownNow();
            }
            try (Git git = Git.open(repoDir.toFile())) {
                assertThat(git.getRepository().getRepositoryState()).isEqualTo(RepositoryState.SAFE);
                // 两个文件都应在任务分支上（合并真的都生效了，不是「都报成功但只合了一个」）
                var commit = git.getRepository().parseCommit(
                        git.getRepository().resolve(Constants.R_HEADS + "helloai/t1"));
                try (var reader = git.getRepository().newObjectReader()) {
                    var tree = reader.open(commit.getTree(), org.eclipse.jgit.lib.ObjectReader.OBJ_ANY);
                    assertThat(tree).isNotNull();
                }
                var treeWalk = new org.eclipse.jgit.treewalk.TreeWalk(git.getRepository());
                treeWalk.addTree(commit.getTree());
                treeWalk.setRecursive(true);
                List<String> paths = new ArrayList<>();
                while (treeWalk.next()) {
                    paths.add(treeWalk.getPathString());
                }
                treeWalk.close();
                assertThat(paths).as("两次合并的产物都应在任务分支上").contains("x.txt", "y.txt");
            }
        }
    }

    @Nested
    @DisplayName("开关与参数")
    class Guards {

        @Test
        @DisplayName("git 未启用 ⇒ FAILED 带原因，不做任何 git 操作")
        void disabledGitFailsFast() throws Exception {
            GitProperties disabled = new GitProperties();
            disabled.setEnabled(false);
            GitMergeCoordinator off = new GitMergeCoordinator(disabled);

            GitMergeCoordinator.Result result =
                    off.mergeExecutorIntoTask(repoDir, "helloai/t1-s1-a1", "helloai/t1", 1L);

            assertThat(result.ok()).isFalse();
            assertThat(result.message()).contains("未启用");
        }

        @Test
        @DisplayName("仓库目录为空 ⇒ FAILED，不 NPE")
        void nullRepoFails() {
            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(null, "helloai/t1-s1-a1", "helloai/t1", 1L);

            assertThat(result.ok()).isFalse();
        }
    }

    @Nested
    @DisplayName("跨仓搬运（GT-8 丙形态 ≤ 执行方 clone → 平台仓）")
    class CrossRepoFetch {

        /**
         * 从平台仓 clone 一份「执行方工作区」，切到指定分支后提交一个文件。
         *
         * <p><b>为什么要显式 {@code setCreateBranch(true).setStartPoint(remoteRef)}</b>：
         * JGit 的 {@code clone} 只建 {@code refs/remotes/origin/*}、<b>不建本地分支</b>
         * （探针实测：本地 heads 只有默认分支，{@code resolve("helloai/t1-s11-a1")} 为 null）。
         * 直接 {@code checkout().setName(branch)} 会抛 {@code RefNotFoundException}——
         * 这正是实现里踩过并被这条夹具复现的那个坑，两者必须按同一语义写。</p>
         */
        private Path cloneAndCommit(Path platformRepo, String branch, String file, String content,
                                    String msg) throws Exception {
            Path execDir = tempDir.resolve("exec-" + branch.replace('/', '_'));
            try (Git git = Git.cloneRepository().setURI(platformRepo.toUri().toString())
                    .setDirectory(execDir.toFile()).call()) {
                git.checkout().setCreateBranch(true).setName(branch)
                        .setStartPoint(Constants.R_REMOTES + "origin/" + branch).call();
                Files.writeString(execDir.resolve(file), content);
                git.add().addFilepattern(".").call();
                git.commit().setMessage(msg).setAuthor("t", "t@local").call();
            }
            return execDir;
        }

        /**
         * 丙形态的核心事实：提交在<b>执行方 clone</b> 里，合并发生在<b>平台仓</b>。
         * 不搬过去的话 {@code merge} 返回 {@code SOURCE_MISSING}，而归因完全错。
         *
         * <p><b>这条必须用真仓库测</b>：mock 掉 fetch 就等于把要验的那一步换成同义反复。</p>
         */
        @Test
        @DisplayName("执行方 clone 里的 a{n} 搬进平台仓后真能合进任务分支")
        void fetchFromExecutorCloneMakesMergePossible() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "task.txt", "t\n", "task base");
            // 平台仓里先建好 a1（派发前置在 clone 之前就建了它）
            try (Git git = Git.open(repoDir.toFile())) {
                git.branchCreate().setName("helloai/t1-s11-a1")
                        .setStartPoint(Constants.R_HEADS + "helloai/t1").call();
            }
            Path execDir = cloneAndCommit(repoDir, "helloai/t1-s11-a1", "exec.txt", "e\n", "exec work");

            GitMergeCoordinator.FetchResult fetched =
                    coordinator.fetchFrom(repoDir, execDir, "helloai/t1-s11-a1");

            assertThat(fetched.ok()).as("搬运失败原因: %s", fetched.message()).isTrue();
            assertThat(fetched.sha()).isNotBlank();
            // 搬完平台仓才看得见这次提交（sha 与执行方 clone 的 tip 一致）
            assertThat(fetched.sha()).isEqualTo(headOf(execDir, "helloai/t1-s11-a1"));
            GitMergeCoordinator.Result merged =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);
            assertThat(merged.ok()).as("合并失败原因: %s", merged.message()).isTrue();
            assertThat(merged.touchedPaths()).containsExactly("exec.txt");
        }

        @Test
        @DisplayName("不搬直接合 ⇒ 平台仓看不到该提交（这正是「看着像执行方没提交」的形态）")
        void withoutFetchMergeIsUnaware() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "task.txt", "t\n", "task base");
            try (Git git = Git.open(repoDir.toFile())) {
                git.branchCreate().setName("helloai/t1-s11-a1")
                        .setStartPoint(Constants.R_HEADS + "helloai/t1").call();
            }
            Path execDir = cloneAndCommit(repoDir, "helloai/t1-s11-a1", "exec.txt", "e\n", "exec work");

            GitMergeCoordinator.Result merged =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);

            // ★这条是「为什么必须有 fetch」的反证：平台仓里 a1 还停在 base，
            //   合出来是 ALREADY_MERGED 且**触碰清单为空** —— 而执行方明明提交了 exec.txt。
            //   注意判据不是 touchedKnown：两个分支都在、且有共同基点，merge-base 当然算得出来
            //   （known=true）；真正暴露「提交没搬过来」的是**清单为空**。
            assertThat(merged.ok()).isTrue();
            assertThat(merged.touchedKnown()).isTrue();
            assertThat(merged.touchedPaths())
                    .as("平台仓看不见执行方 clone 里的提交 ⇒ 清单为空（这才是「像没提交」的形态）")
                    .isEmpty();
            assertThat(headOf(repoDir, "helloai/t1-s11-a1"))
                    .as("平台仓的 a1 不该被执行方 clone 里的提交推动")
                    .isNotEqualTo(headOf(execDir, "helloai/t1-s11-a1"));
        }

        @Test
        @DisplayName("源仓不存在 / 不是执行者分支 / git 关闭 ⇒ 明确失败，不静默")
        void invalidFetchInputsAreRejected() throws Exception {
            GitMergeCoordinator.FetchResult missing =
                    coordinator.fetchFrom(repoDir, tempDir.resolve("nope"), "helloai/t1-s11-a1");
            assertThat(missing.ok()).isFalse();
            assertThat(missing.message()).contains("执行方工作区不存在");

            GitMergeCoordinator.FetchResult notExecutor =
                    coordinator.fetchFrom(repoDir, repoDir, "helloai/t1");
            assertThat(notExecutor.ok()).isFalse();
            assertThat(notExecutor.message()).contains("执行者分支");

            GitProperties disabled = new GitProperties();
            disabled.setEnabled(false);
            GitMergeCoordinator.FetchResult off = new GitMergeCoordinator(disabled)
                    .fetchFrom(repoDir, repoDir, "helloai/t1-s11-a1");
            assertThat(off.ok()).isFalse();
            assertThat(off.message()).contains("未启用");
        }
    }

    @Nested
    @DisplayName("GT-13②④：sha 记录、祖先判断与回退")
    class DeliverySha {

        @Test
        @DisplayName("合并结论带出 sourceSha（审核对象）与 preMergeSha（回退目标）")
        void resultCarriesBothShas() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "task.txt", "t\n", "task base");
            String preMerge = headOf(repoDir, "helloai/t1");
            String execSha = commitOnBranch("helloai/t1-s11-a1", base, "exec.txt", "e\n", "exec work");

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);

            assertThat(result.ok()).as("失败原因: %s", result.message()).isTrue();
            assertThat(result.sourceSha()).isEqualTo(execSha);
            assertThat(result.preMergeSha()).isEqualTo(preMerge);
            assertThat(result.mergedSha()).isNotEqualTo(preMerge);
        }

        @Test
        @DisplayName("★首次建任务分支时 preMergeSha 为空（没有可回退的基线，不许伪造成 baseSha）")
        void firstMergeHasNoPreMergeSha() throws Exception {
            commitOnBranch("helloai/t1-s11-a1", defaultBranch(), "a.txt", "a\n", "s11 work");

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);

            assertThat(result.ok()).isTrue();
            assertThat(result.preMergeSha()).isNull();
            assertThat(result.sourceSha()).isNotNull();
        }

        @Test
        @DisplayName("合并后 reviewedSha 是 tip 的祖先；无关分支的提交不是")
        void ancestryIsCheckedAgainstTip() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "task.txt", "t\n", "task base");
            String execSha = commitOnBranch("helloai/t1-s11-a1", base, "exec.txt", "e\n", "exec work");
            String unrelated = commitOnBranch("helloai/t1-s99-a1", base, "other.txt", "o\n", "other");

            GitMergeCoordinator.Result result =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);
            String tip = headOf(repoDir, "helloai/t1");

            assertThat(coordinator.isAncestor(repoDir, execSha, tip)).isTrue();
            assertThat(coordinator.isAncestor(repoDir, unrelated, tip)).isFalse();
            assertThat(coordinator.isAncestor(repoDir, execSha, null))
                    .as("缺 sha 一律非祖先（fail-close）").isFalse();
        }

        @Test
        @DisplayName("★验收失败回退：ref 与工作区一起回到 preMergeSha，执行者分支保留")
        void rollbackResetsRefAndWorktree() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "task.txt", "t\n", "task base");
            commitOnBranch("helloai/t1-s11-a1", base, "exec.txt", "e\n", "exec work");
            // 平台工作区停在任务分支上（真机常态）⇒ 回退必须走 HARD reset
            try (Git git = Git.open(repoDir.toFile())) {
                git.checkout().setName("helloai/t1").call();
            }
            String preMerge = headOf(repoDir, "helloai/t1");
            String execSha = headOf(repoDir, "helloai/t1-s11-a1");

            GitMergeCoordinator.Result merged =
                    coordinator.mergeExecutorIntoTask(repoDir, "helloai/t1-s11-a1", "helloai/t1", 1L);
            assertThat(merged.ok()).isTrue();
            assertThat(Files.exists(repoDir.resolve("exec.txt"))).isTrue();

            GitMergeCoordinator.RollbackResult rollback =
                    coordinator.rollbackTaskBranch(repoDir, "helloai/t1", merged.preMergeSha());

            assertThat(rollback.ok()).as(rollback.message()).isTrue();
            assertThat(headOf(repoDir, "helloai/t1")).isEqualTo(preMerge);
            try (Git git = Git.open(repoDir.toFile())) {
                assertThat(git.status().call().isClean())
                        .as("只回退 ref 会留下脏工作树，HARD reset 必须生效").isTrue();
            }
            assertThat(Files.exists(repoDir.resolve("exec.txt")))
                    .as("回退后工作区不该残留合并进来的文件").isFalse();
            assertThat(headOf(repoDir, "helloai/t1-s11-a1"))
                    .as("执行者分支是失败证据，不许删 / 不许 reset").isEqualTo(execSha);
        }

        @Test
        @DisplayName("无基线 / 非任务分支 ⇒ 回退明确失败，不静默")
        void rollbackWithoutBaselineIsReported() throws Exception {
            commitOnBranch("helloai/t1-s11-a1", defaultBranch(), "a.txt", "a\n", "s11 work");

            GitMergeCoordinator.RollbackResult noBaseline =
                    coordinator.rollbackTaskBranch(repoDir, "helloai/t1", null);
            GitMergeCoordinator.RollbackResult wrongBranch =
                    coordinator.rollbackTaskBranch(repoDir, "master", "HEAD");

            assertThat(noBaseline.ok()).isFalse();
            assertThat(noBaseline.message()).contains("无回退基线");
            assertThat(wrongBranch.ok()).isFalse();
            assertThat(wrongBranch.message()).contains("不是任务分支");
        }
    }

    /** 某分支在给定仓库里的 tip（用于断言搬运前后 sha 一致）。 */
    private static String headOf(Path dir, String ref) throws Exception {
        try (Git git = Git.open(dir.toFile())) {
            return git.getRepository().resolve(ref).getName();
        }
    }
}