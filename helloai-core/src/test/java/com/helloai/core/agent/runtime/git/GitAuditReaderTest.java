package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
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
 * {@link GitAuditReader} 单测（`GT-3`）。
 *
 * <p><b>为什么用真实仓库而不是 mock</b>：本类唯一的失败形态是「读出来的改动跟真实 git 不一致」，
 * 而这只能由真实对象库 + 真实文件系统暴露。mock 掉的正是被测对象。临时仓库用 JGit 自己建，
 * 不依赖宿主 git（服务器上也没有）。</p>
 *
 * <p><b>最要紧的一条是「不碰 index」</b>：执行器在沙箱里持续写文件，若审计工具刷新并回写
 * {@code .git/index}，两侧会抢 {@code index.lock}，失败出现在<b>执行器那一侧</b>——
 * 那时没人会想到是审计工具干的。故这里用「index 字节前后一致」做反证，
 * 而不是只断言「能读出改动」。</p>
 */
@DisplayName("GitAuditReader（GT-3）")
class GitAuditReaderTest {

    private static final PersonIdent WHO = new PersonIdent("helloai-test", "test@helloai.local");

    @TempDir
    Path tempDir;

    // ---------------------------------------------------------------- status / diff

    @Test
    @DisplayName("未提交的新文件与已修改文件都能读出来（不依赖 index）")
    void auditShouldReportModifiedAndUntrackedFiles() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "tracked.txt", "v1\n", "init");

            // 改一个已跟踪文件 + 造一个从未 git add 过的新文件
            Files.writeString(tempDir.resolve("tracked.txt"), "v2\n", StandardCharsets.UTF_8);
            Files.writeString(tempDir.resolve("brand-new.md"), "# 新交付物\n", StandardCharsets.UTF_8);

            GitAuditReader.AuditReport report = GitAuditReader.audit(tempDir, "HEAD", false);

            assertThat(report.changes()).extracting(GitAuditReader.FileChange::path)
                    .contains("tracked.txt", "brand-new.md");
            assertThat(report.baseSha()).isNotNull();
            assertThat(report.headSha()).isEqualTo(report.baseSha());
        }
    }

    @Test
    @DisplayName("★审计不读写 .git/index（字节与 mtime 前后一致）")
    void auditShouldNotTouchIndex() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "a.txt", "hello\n", "init");
            Files.writeString(tempDir.resolve("a.txt"), "hello world\n", StandardCharsets.UTF_8);

            Path index = tempDir.resolve(".git").resolve("index");
            byte[] before = Files.readAllBytes(index);
            long beforeTime = Files.getLastModifiedTime(index).toMillis();

            GitAuditReader.audit(tempDir, "HEAD", true);

            assertThat(Files.readAllBytes(index)).isEqualTo(before);
            assertThat(Files.getLastModifiedTime(index).toMillis()).isEqualTo(beforeTime);
        }
    }

    @Test
    @DisplayName("diff 带 patch 正文；pathOnly 不带")
    void diffShouldCarryPatchOnlyWhenRequested() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "doc.md", "old line\n", "init");
            Files.writeString(tempDir.resolve("doc.md"), "new line\n", StandardCharsets.UTF_8);

            GitAuditReader.AuditReport withPatch = GitAuditReader.audit(tempDir, "HEAD", true);
            GitAuditReader.AuditReport listOnly = GitAuditReader.audit(tempDir, "HEAD", false);

            assertThat(withPatch.changes()).hasSize(1);
            assertThat(withPatch.changes().get(0).patch())
                    .contains("-old line")
                    .contains("+new line");
            assertThat(listOnly.changes()).hasSize(1);
            assertThat(listOnly.changes().get(0).patch()).isNull();
        }
    }

    @Test
    @DisplayName("base 留空 ⇒ 按 HEAD 比；工作区无改动 ⇒ 空清单而非失败")
    void blankBaseFallsBackToHeadAndEmptyDiffIsNotFailure() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "a.txt", "same\n", "init");

            GitAuditReader.AuditReport report = GitAuditReader.audit(tempDir, "  ", false);

            assertThat(report.baseRef()).isEqualTo("HEAD");
            assertThat(report.changes()).isEmpty();
            assertThat(report.totalChanges()).isZero();
        }
    }

    // ---------------------------------------------------------------- 忽略口径 / 路径

    @Test
    @DisplayName("★ .gitignore 内的产物不进审计清单（与代提交同一棵树）")
    void auditShouldRespectGitignore() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, ".gitignore", "node_modules/\n*.log\n", "init: ignore rules");
            Files.createDirectories(tempDir.resolve("src"));
            commitFile(git, "src/App.java", "class App {}\n", "init: source");

            // 产物目录 + 日志文件：真实存在于工作区，但被 .gitignore 排除
            Files.createDirectories(tempDir.resolve("node_modules").resolve("pkg"));
            Files.writeString(tempDir.resolve("node_modules").resolve("pkg").resolve("index.js"),
                    "module.exports = 1;\n", StandardCharsets.UTF_8);
            Files.writeString(tempDir.resolve("debug.log"), "noise\n", StandardCharsets.UTF_8);
            // 唯一真实改动
            Files.writeString(tempDir.resolve("src").resolve("App.java"),
                    "class App { int x; }\n", StandardCharsets.UTF_8);

            GitAuditReader.AuditReport report = GitAuditReader.audit(tempDir, "HEAD", false);

            // 修复前（FileTreeIterator）这里会多出 node_modules/pkg/index.js 与 debug.log；
            // 产物一多，MAX_ENTRIES 截断就会把唯一的真实改动挤出报告
            assertThat(report.changes()).extracting(GitAuditReader.FileChange::path)
                    .containsExactly("src/App.java");
            assertThat(report.totalChanges()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("★ 删除条目报旧路径（不是 /dev/null）")
    void deletedFileShouldReportOldPath() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "obsolete.md", "gone\n", "init");
            Files.delete(tempDir.resolve("obsolete.md"));

            GitAuditReader.AuditReport report = GitAuditReader.audit(tempDir, "HEAD", false);

            assertThat(report.changes()).hasSize(1);
            assertThat(report.changes().get(0).changeType()).isEqualTo("DELETE");
            // getNewPath() 对删除返回 /dev/null ⇒ 清单里会是同名的一堆条目，真实文件名无处可查
            assertThat(report.changes().get(0).path()).isEqualTo("obsolete.md");
        }
    }

    // ---------------------------------------------------------------- 失败分类

    @Test
    @DisplayName("目录不存在 与 目录存在但不是仓库，给出可分辨的失败原因")
    void failureMessagesShouldBeDistinguishable() {
        Path missing = tempDir.resolve("not-cloned-yet");
        assertThatThrownBy(() -> GitAuditReader.audit(missing, "HEAD", false))
                .isInstanceOf(GitAuditReader.NotARepositoryException.class)
                .hasMessageContaining("仓库目录不存在");

        assertThatThrownBy(() -> GitAuditReader.audit(tempDir, "HEAD", false))
                .isInstanceOf(GitAuditReader.NotARepositoryException.class)
                .hasMessageContaining("不是 git 仓库");
    }

    @Test
    @DisplayName("base 无法解析 ⇒ 明确失败（不静默当成空 diff）")
    void unknownBaseShouldFailLoudly() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "a.txt", "x\n", "init");

            assertThatThrownBy(() -> GitAuditReader.audit(tempDir, "no-such-branch", false))
                    .isInstanceOf(GitAuditReader.NotARepositoryException.class)
                    .hasMessageContaining("no-such-branch");
        }
    }

    // ---------------------------------------------------------------- trailer 聚合

    @Test
    @DisplayName("按 SubTask-Id trailer 聚合：只命中同值，不按子串误命中")
    void trailerAggregationMatchesExactValue() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "a.txt", "1\n", "第一次\n\nSubTask-Id: 7\nAgent-Id: trae-executor");
            commitFile(git, "b.txt", "2\n", "第二次\n\nSubTask-Id: 70\nAgent-Id: codex");
            commitFile(git, "c.txt", "3\n", "第三次\n\nSubTask-Id: 7\nAgent-Id: codex");

            List<GitAuditReader.CommitInfo> seven =
                    GitAuditReader.commitsByTrailer(tempDir, GitTrailers.SUB_TASK, "7", 0);

            // 若按 substring 匹配，SubTask-Id: 70 会被误命中 ⇒ 这里必须是 2 条
            assertThat(seven).hasSize(2);
            assertThat(seven).extracting(GitAuditReader.CommitInfo::agentId)
                    .containsExactly("codex", "trae-executor");
            assertThat(seven).allSatisfy(c -> assertThat(c.subTaskId()).isEqualTo("7"));
        }
    }

    @Test
    @DisplayName("trailer 只认行首形态：正文里出现同名字样不算归属")
    void trailerShouldOnlyMatchLineStart() {
        String forged = """
                修复了点东西

                说明如下：SubTask-Id: 9 是上一轮的，不要用
                """;
        assertThat(GitAuditReader.trailerValue(forged, GitTrailers.SUB_TASK)).isNull();

        String legit = """
                修复了点东西

                SubTask-Id: 9
                """;
        assertThat(GitAuditReader.trailerValue(legit, GitTrailers.SUB_TASK)).isEqualTo("9");
    }

    @Test
    @DisplayName("空仓库（有 .git 但无提交）⇒ trailer 聚合返回空清单")
    void emptyRepositoryYieldsNoCommits() throws Exception {
        try (Git ignored = initRepo()) {
            assertThat(GitAuditReader.commitsByTrailer(
                    tempDir, GitTrailers.SUB_TASK, "1", 0)).isEmpty();
        }
    }

    // ---------------------------------------------------------------- 夹具

    private Git initRepo() throws Exception {
        return Git.init().setDirectory(tempDir.toFile()).call();
    }

    /** 写文件并提交（固定 author/committer，避免依赖宿主 git 配置）。 */
    private void commitFile(Git git, String fileName, String content, String message) throws Exception {
        Files.writeString(tempDir.resolve(fileName), content, StandardCharsets.UTF_8);
        git.add().addFilepattern(fileName).call();
        git.commit()
                .setMessage(message)
                .setAuthor(WHO)
                .setCommitter(WHO)
                .call();
    }
}
