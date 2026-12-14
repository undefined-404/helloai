package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link DeliverySnapshotReader} 单测（`GT-15` / `B4-3`）。
 *
 * <p>用真实临时仓库验证 head / resolve / diff / commits / isAncestor：这些都是 JGit 读取行为，
 * mock 掉的正是被测对象。</p>
 */
@DisplayName("DeliverySnapshotReader（GT-15 / B4-3）")
class DeliverySnapshotReaderTest {

    @TempDir
    Path repoDir;

    @Test
    @DisplayName("head：解析任务分支 HEAD 的 sha / 标题 / 时间；分支不存在返回 null")
    void headReadsBranchTip() throws Exception {
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            String base = commitFile(git, "a.txt", "v1\n", "init");
            git.checkout().setCreateBranch(true).setName("helloai/t7").call();
            String tip = commitFile(git, "a.txt", "v2\n", "feat: add b");

            DeliverySnapshotReader.HeadInfo head = DeliverySnapshotReader.head(repoDir, "helloai/t7");

            assertThat(head).isNotNull();
            assertThat(head.sha()).isEqualTo(tip);
            assertThat(head.subject()).isEqualTo("feat: add b");
            assertThat(head.at()).isNotBlank();
            assertThat(DeliverySnapshotReader.head(repoDir, "helloai/t404")).isNull();
            assertThat(DeliverySnapshotReader.head(repoDir, " ")).isNull();
            assertThat(base).isNotEqualTo(tip);
        }
    }

    @Test
    @DisplayName("resolve：分支名 / 短 sha 均可解析为完整 sha；未知引用返回 null")
    void resolveRefs() throws Exception {
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            String base = commitFile(git, "a.txt", "v1\n", "init");
            git.checkout().setCreateBranch(true).setName("helloai/t8").call();
            String tip = commitFile(git, "a.txt", "v2\n", "second");

            assertThat(DeliverySnapshotReader.resolve(repoDir, "helloai/t8")).isEqualTo(tip);
            assertThat(DeliverySnapshotReader.resolve(repoDir, base.substring(0, 8))).isEqualTo(base);
            assertThat(DeliverySnapshotReader.resolve(repoDir, "no-such-ref")).isNull();
            assertThat(DeliverySnapshotReader.resolve(repoDir, "")).isNull();
        }
    }

    @Test
    @DisplayName("diff：A/M/D 类型、增删行数与 unified diff 文本；删除文件路径取旧路径")
    void diffReportsAddModifyDelete() throws Exception {
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            String base = commitFile(git, "keep.txt", "one\ntwo\nthree\n", "init");
            Files.writeString(repoDir.resolve("old.txt"), "bye\n", StandardCharsets.UTF_8);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("add old").call();
            base = git.getRepository().resolve("HEAD").name();

            Files.writeString(repoDir.resolve("keep.txt"), "one\nTWO\nthree\nfour\n", StandardCharsets.UTF_8);
            Files.delete(repoDir.resolve("old.txt"));
            Files.writeString(repoDir.resolve("new.txt"), "fresh\n", StandardCharsets.UTF_8);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("change").call();
            String tip = git.getRepository().resolve("HEAD").name();

            List<DeliverySnapshotReader.FileDiff> diffs =
                    DeliverySnapshotReader.diff(repoDir, base, tip);

            assertThat(diffs).extracting(DeliverySnapshotReader.FileDiff::path)
                    .containsExactlyInAnyOrder("keep.txt", "old.txt", "new.txt");
            DeliverySnapshotReader.FileDiff keep = diffs.stream()
                    .filter(d -> d.path().equals("keep.txt")).findFirst().orElseThrow();
            assertThat(keep.changeType()).isEqualTo("M");
            assertThat(keep.additions()).isEqualTo(2);
            assertThat(keep.deletions()).isEqualTo(1);
            assertThat(keep.binary()).isFalse();
            assertThat(keep.diff()).contains("TWO").contains("+four");

            DeliverySnapshotReader.FileDiff removed = diffs.stream()
                    .filter(d -> d.path().equals("old.txt")).findFirst().orElseThrow();
            assertThat(removed.changeType()).isEqualTo("D");
            assertThat(removed.deletions()).isEqualTo(1);

            DeliverySnapshotReader.FileDiff added = diffs.stream()
                    .filter(d -> d.path().equals("new.txt")).findFirst().orElseThrow();
            assertThat(added.changeType()).isEqualTo("A");
            assertThat(added.additions()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("commits：区间内新→旧返回，SubTask-Id trailer 解析为 Long，缺失为 null")
    void commitsParsesTrailer() throws Exception {
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            String base = commitFile(git, "a.txt", "v1\n", "init");
            commitFile(git, "a.txt", "v2\n", "feat: first\n\nSubTask-Id: 42");
            String tip = commitFile(git, "a.txt", "v3\n", "feat: second");

            List<DeliverySnapshotReader.CommitInfo> commits =
                    DeliverySnapshotReader.commits(repoDir, base, tip);

            assertThat(commits).hasSize(2);
            assertThat(commits.get(0).sha()).isEqualTo(tip);
            assertThat(commits.get(0).subject()).isEqualTo("feat: second");
            assertThat(commits.get(0).subTaskId()).isNull();
            assertThat(commits.get(1).subTaskId()).isEqualTo(42L);
            assertThat(commits.get(1).author()).isNotBlank();
            assertThat(commits.get(0).at()).isNotBlank();
            assertThat(DeliverySnapshotReader.commits(repoDir, base, base)).isEmpty();
        }
    }

    @Test
    @DisplayName("isAncestor：祖先 / 相等为 true，非祖先为 false，未知 sha 抛 NotARepositoryException")
    void isAncestorChecksHistory() throws Exception {
        assertThat(repoDir).isNotNull();
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            String first = commitFile(git, "a.txt", "v1\n", "first");
            String second = commitFile(git, "a.txt", "v2\n", "second");
            git.checkout().setCreateBranch(true).setName("side").setStartPoint(first).call();
            String side = commitFile(git, "b.txt", "side\n", "side");

            assertThat(DeliverySnapshotReader.isAncestor(repoDir, first, second)).isTrue();
            assertThat(DeliverySnapshotReader.isAncestor(repoDir, second, second)).isTrue();
            assertThat(DeliverySnapshotReader.isAncestor(repoDir, side, second)).isFalse();
            assertThat(DeliverySnapshotReader.isAncestor(repoDir, null, second)).isFalse();
            assertThatThrownBy(() -> DeliverySnapshotReader.isAncestor(repoDir, "deadbeef", second))
                    .isInstanceOf(GitAuditReader.NotARepositoryException.class);
        }
    }

    @Test
    @DisplayName("非法仓库 / 缺失 sha：抛 NotARepositoryException")
    void invalidInputsThrow() throws Exception {
        assertThatThrownBy(() -> DeliverySnapshotReader.diff(repoDir.resolve("missing"), "a", "b"))
                .isInstanceOf(GitAuditReader.NotARepositoryException.class);
        try (Git git = Git.init().setDirectory(repoDir.toFile()).call()) {
            commitFile(git, "a.txt", "v1\n", "init");
            assertThatThrownBy(() -> DeliverySnapshotReader.diff(repoDir, null, "HEAD"))
                    .isInstanceOf(GitAuditReader.NotARepositoryException.class);
            assertThatThrownBy(() -> DeliverySnapshotReader.commits(repoDir, "deadbeef", "HEAD"))
                    .isInstanceOf(GitAuditReader.NotARepositoryException.class);
        }
    }

    private static String commitFile(Git git, String name, String content, String message) throws Exception {
        Files.writeString(git.getRepository().getWorkTree().toPath().resolve(name),
                content, StandardCharsets.UTF_8);
        git.add().addFilepattern(".").call();
        git.commit().setMessage(message).setAuthor("helloai-test", "test@helloai.local").call();
        return git.getRepository().resolve("HEAD").name();
    }
}
