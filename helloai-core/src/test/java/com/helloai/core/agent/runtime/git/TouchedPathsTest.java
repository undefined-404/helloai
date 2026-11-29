package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * touchedPaths 单测（`GT-8` 护栏③）。
 *
 * <h2>要钉的四件事</h2>
 * <ol>
 *   <li><b>确定性</b>：同一个 base..tip，两次算出的集合完全一致（它要被用来判碰撞，
 *       不确定就等于判断结果随机）；</li>
 *   <li><b>删除要算进去</b>：「A 删了 f、B 又在 f 上加内容」是最危险的碰撞形态，
 *       而它不出现在「新增 + 修改」的并集里；</li>
 *   <li><b>基准取分叉点</b>：拿任务分支 tip 当基准会把先合进来那一支的改动算成本支的，
 *       于是每次合并都报一批假碰撞；</li>
 *   <li><b>算不出来 ≠ 零碰撞</b>：浅克隆 / 分支不存在时必须 {@code known()==false}，
 *       否则下游把「没检查」当「检查通过」（判据 9）。</li>
 * </ol>
 */
@DisplayName("touchedPaths（GT-8 护栏③）")
class TouchedPathsTest {

    @TempDir
    Path tempDir;

    private Path repoDir;

    @BeforeEach
    void setUp() throws Exception {
        repoDir = tempDir.resolve("repo");
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            Files.writeString(repoDir.resolve("base.txt"), "base\n");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").setAuthor("t", "t@local").call();
        }
    }

    private String defaultBranch() throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            return git.getRepository().getBranch();
        }
    }

    /** 解析任意 ref 到 sha（断言「两个 sha 不同」比断言「字符串是 master」可靠）。 */
    private String resolve(String ref) throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            return git.getRepository().resolve(ref).getName();
        }
    }

    /** 从 startPoint 建分支、做一次改动、提交、再切回 startPoint。 */
    private String commitOnBranch(String branch, String startPoint, String file, String content)
            throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            git.checkout().setName(startPoint).call();
            if (git.getRepository().exactRef("refs/heads/" + branch) != null) {
                git.branchDelete().setBranchNames(branch).setForce(true).call();
            }
            git.checkout().setCreateBranch(true).setName(branch).setStartPoint(startPoint).call();
            Path target = repoDir.resolve(file);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content);
            git.add().addFilepattern(".").call();
            String sha = git.commit().setMessage("work " + file).setAuthor("t", "t@local")
                    .call().getName();
            git.checkout().setName(startPoint).call();
            return sha;
        }
    }

    /** 在分支上删除一个文件并提交。 */
    private void deleteOnBranch(String branch, String startPoint, String file) throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            git.checkout().setName(startPoint).call();
            if (git.getRepository().exactRef("refs/heads/" + branch) != null) {
                git.branchDelete().setBranchNames(branch).setForce(true).call();
            }
            git.checkout().setCreateBranch(true).setName(branch).setStartPoint(startPoint).call();
            Files.deleteIfExists(repoDir.resolve(file));
            git.add().addFilepattern(".").setUpdate(true).call();
            git.commit().setMessage("delete " + file).setAuthor("t", "t@local").call();
            git.checkout().setName(startPoint).call();
        }
    }

    @Nested
    @DisplayName("触碰清单")
    class Touched {

        @Test
        @DisplayName("只算 base..tip 之间的改动，不牵连分支外的提交")
        void onlyCountsSinceBase() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1", base, "shared.txt", "task\n");
            commitOnBranch("helloai/t1-s11-a1", base, "only-a1.txt", "a1\n");

            TouchedPaths.Touched touched =
                    TouchedPaths.of(repoDir, "helloai/t1-s11-a1", base);

            assertThat(touched.known()).isTrue();
            assertThat(touched.paths()).containsExactly("only-a1.txt");
            assertThat(touched.total()).isEqualTo(1);
            // 任务分支上那次的改动不该被算进来——拿错基准就是这条会红
            assertThat(touched.paths()).doesNotContain("shared.txt");
        }

        @Test
        @DisplayName("删除算进触碰清单（否则「A 删了 f、B 改 f」这种最危险碰撞漏报）")
        void countsDeletions() throws Exception {
            String base = defaultBranch();
            Files.writeString(repoDir.resolve("victim.txt"), "v\n");
            try (Git git = Git.open(repoDir.toFile())) {
                git.add().addFilepattern(".").call();
                git.commit().setMessage("add victim").setAuthor("t", "t@local").call();
            }
            String baseWithVictim = defaultBranch();
            deleteOnBranch("helloai/t1-s11-a1", baseWithVictim, "victim.txt");

            TouchedPaths.Touched touched =
                    TouchedPaths.of(repoDir, "helloai/t1-s11-a1", baseWithVictim);

            assertThat(touched.known()).isTrue();
            assertThat(touched.paths()).contains("victim.txt");
            // 删除必须用旧路径：getNewPath() 对删除返回 /dev/null
            assertThat(touched.paths()).doesNotContain("/dev/null");
        }

        @Test
        @DisplayName("tip 与 base 相同 ⇒ 确定的空集（known=true，不是「算不出来」）")
        void sameCommitIsKnownEmpty() throws Exception {
            String base = defaultBranch();

            TouchedPaths.Touched touched = TouchedPaths.of(repoDir, base, base);

            assertThat(touched.known()).isTrue();
            assertThat(touched.paths()).isEmpty();
            assertThat(touched.total()).isZero();
        }

        @Test
        @DisplayName("确定性：同一 base..tip 两次算出的集合完全一致")
        void deterministic() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1-s11-a1", base, "x.txt", "x\n");
            // 第二条改动直接在该分支上追加（不能再走 commitOnBranch——它的 startPoint 就是
            // 本分支时会被 checkout，随后 branchDelete 报 CannotDeleteCurrentBranch）
            try (Git git = Git.open(repoDir.toFile())) {
                git.checkout().setName("helloai/t1-s11-a1").call();
                Files.writeString(repoDir.resolve("y.txt"), "y\n");
                git.add().addFilepattern(".").call();
                git.commit().setMessage("work y").setAuthor("t", "t@local").call();
                git.checkout().setName(base).call();
            }

            TouchedPaths.Touched first = TouchedPaths.of(repoDir, "helloai/t1-s11-a1", base);
            TouchedPaths.Touched second = TouchedPaths.of(repoDir, "helloai/t1-s11-a1", base);

            assertThat(first.paths()).isEqualTo(second.paths());
            assertThat(first.total()).isEqualTo(second.total());
            assertThat(first.paths()).as("两条提交都应算进来，否则「确定性」只验了一个空集")
                    .containsExactly("x.txt", "y.txt");
        }
    }

    @Nested
    @DisplayName("算不出来 ≠ 零碰撞")
    class Unknown {

        @Test
        @DisplayName("分支不存在 ⇒ known=false（不得当成空集）")
        void missingBranchIsUnknown() throws Exception {
            TouchedPaths.Touched touched =
                    TouchedPaths.of(repoDir, "helloai/t9-s9-a9", defaultBranch());

            assertThat(touched.known()).isFalse();
            assertThat(touched.paths()).isEmpty();
        }

        @Test
        @DisplayName("base 为空 ⇒ known=false（不默认成 HEAD——那会把所有分支的提交都算进来）")
        void blankBaseIsUnknown() {
            TouchedPaths.Touched touched = TouchedPaths.of(repoDir, "helloai/t1", null);

            assertThat(touched.known()).isFalse();
        }

        @Test
        @DisplayName("任一侧 unknown ⇒ 交集为空，且不误报")
        void intersectWithUnknownIsEmpty() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1-s11-a1", base, "x.txt", "x\n");

            TouchedPaths.Touched known = TouchedPaths.of(repoDir, "helloai/t1-s11-a1", base);
            TouchedPaths.Touched unknown = TouchedPaths.of(repoDir, "nope", base);

            assertThat(TouchedPaths.intersect(known, unknown)).isEmpty();
            assertThat(TouchedPaths.intersect(unknown, known)).isEmpty();
        }
    }

    @Nested
    @DisplayName("碰撞候选")
    class Collision {

        @Test
        @DisplayName("两支改了同一文件 ⇒ 交集命中")
        void sameFileIsReported() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1-s11-a1", base, "same.txt", "a1\n");
            commitOnBranch("helloai/t1-s12-a1", base, "same.txt", "a2\n");

            TouchedPaths.Touched a1 = TouchedPaths.of(repoDir, "helloai/t1-s11-a1", base);
            TouchedPaths.Touched a2 = TouchedPaths.of(repoDir, "helloai/t1-s12-a1", base);

            assertThat(TouchedPaths.intersect(a1, a2)).containsExactly("same.txt");
        }

        @Test
        @DisplayName("两支改不同文件 ⇒ 交集为空（不误报）")
        void differentFilesNoCollision() throws Exception {
            String base = defaultBranch();
            commitOnBranch("helloai/t1-s11-a1", base, "a.txt", "a\n");
            commitOnBranch("helloai/t1-s12-a1", base, "b.txt", "b\n");

            TouchedPaths.Touched a1 = TouchedPaths.of(repoDir, "helloai/t1-s11-a1", base);
            TouchedPaths.Touched a2 = TouchedPaths.of(repoDir, "helloai/t1-s12-a1", base);

            assertThat(TouchedPaths.intersect(a1, a2)).isEmpty();
        }

        @Test
        @DisplayName("merge-base 取分叉点：先合进来那一支的改动不算成本支的")
        void mergeBaseIsForkPoint() throws Exception {
            String base = defaultBranch();
            String forkSha = resolve(base);
            // t1 在 base 上前进（模拟「上一个子任务已合入」）
            commitOnBranch("helloai/t1", base, "already.txt", "merged\n");
            // a1 仍从 base 分出，只改自己的文件
            commitOnBranch("helloai/t1-s11-a1", base, "mine.txt", "m\n");

            String fork = TouchedPaths.mergeBase(repoDir, "helloai/t1-s11-a1", "helloai/t1");
            assertThat(fork).as("分叉点必须是 base 那个提交，而不是 t1 的 tip").isEqualTo(forkSha);
            assertThat(fork).isNotEqualTo(resolve("helloai/t1"));

            TouchedPaths.Touched mine = TouchedPaths.of(repoDir, "helloai/t1-s11-a1", fork);
            TouchedPaths.Touched taskSide = TouchedPaths.of(repoDir, "helloai/t1", fork);

            // 若基准取了 t1 的 tip，mine 会是空集、碰撞判定就永远不触发
            assertThat(mine.paths()).containsExactly("mine.txt");
            assertThat(taskSide.paths()).containsExactly("already.txt");
            assertThat(TouchedPaths.intersect(mine, taskSide))
                    .as("已合入的 already.txt 不该被算成碰撞").isEmpty();
        }
    }
}