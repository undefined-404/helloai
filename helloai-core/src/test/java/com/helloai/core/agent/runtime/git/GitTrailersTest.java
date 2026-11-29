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

/**
 * {@link GitTrailers} 单测（`GT-11` 写侧）。
 *
 * <p><b>最要紧的一条是「写出来的东西读侧认得」</b>：写侧拼 {@code SubTask-Id}、读侧解析
 * {@code Sub Task Id} 这种分叉不会有编译错误，只会表现为「聚合结果恒为空」——而空结果看着像
 * 「还没提交过」，不像缺陷。故这里直接让写侧产物过一遍真实仓库 + 真实
 * {@link GitAuditReader#commitsByTrailer}，而不是只断言字符串形态。</p>
 */
@DisplayName("GitTrailers（GT-11）")
class GitTrailersTest {

    private static final PersonIdent WHO = new PersonIdent("helloai-test", "test@helloai.local");

    @TempDir
    Path tempDir;

    // ---------------------------------------------------------------- 形态

    @Test
    @DisplayName("正文与 trailer 之间必须空行（git 只认最后一段为 trailer 块）")
    void shouldInsertBlankLineBeforeBlock() {
        String msg = GitTrailers.append("feat(task): 改点东西", 7L, 9L);

        assertThat(msg).isEqualTo("""
                feat(task): 改点东西

                SubTask-Id: 7
                Agent-Id: 9""");
    }

    @Test
    @DisplayName("缺省的分量整行省略，不留空值行")
    void shouldOmitMissingParts() {
        assertThat(GitTrailers.append("body", 7L, null)).isEqualTo("body\n\nSubTask-Id: 7");
        assertThat(GitTrailers.append("body", null, 9L)).isEqualTo("body\n\nAgent-Id: 9");
    }

    @Test
    @DisplayName("两个都缺省时原样返回，不造空块")
    void shouldReturnBodyUnchanged() {
        assertThat(GitTrailers.append("body", null, null)).isEqualTo("body");
        assertThat(GitTrailers.append(null, null, null)).isEmpty();
    }

    @Test
    @DisplayName("正文为空时不补前导空行（否则提交标题变空行）")
    void shouldNotLeadWithBlankLine() {
        assertThat(GitTrailers.append(null, 7L, null)).isEqualTo("SubTask-Id: 7");
        assertThat(GitTrailers.append("", 7L, null)).isEqualTo("SubTask-Id: 7");
    }

    @Test
    @DisplayName("正文尾部的多余空行被收掉，只留一个分隔空行")
    void shouldNormalizeTrailingWhitespace() {
        assertThat(GitTrailers.append("body\n\n\n", 7L, null)).isEqualTo("body\n\nSubTask-Id: 7");
    }

    // ---------------------------------------------------------------- 读写一致

    @Test
    @DisplayName("★写侧产物能被读侧聚合到（写读键名不分叉）")
    void writtenTrailersShouldBeAggregatable() throws Exception {
        try (Git git = Git.init().setDirectory(tempDir.toFile()).call()) {
            commit(git, "a.txt", "v1\n", GitTrailers.append("feat: 第一次执行", 7L, 9L));

            List<GitAuditReader.CommitInfo> found =
                    GitAuditReader.commitsByTrailer(tempDir, GitTrailers.SUB_TASK, "7", 10);

            assertThat(found).hasSize(1);
            assertThat(found.get(0).agentId()).isEqualTo("9");
            assertThat(found.get(0).subTaskId()).isEqualTo("7");
        }
    }

    @Test
    @DisplayName("★反子串：聚合 7 不能命中 SubTask-Id: 70")
    void aggregationShouldNotMatchSubstringValue() throws Exception {
        try (Git git = Git.init().setDirectory(tempDir.toFile()).call()) {
            commit(git, "a.txt", "v1\n", GitTrailers.append("feat: 70 的活", 70L, 9L));

            assertThat(GitAuditReader.commitsByTrailer(tempDir, GitTrailers.SUB_TASK, "7", 10)).isEmpty();
            assertThat(GitAuditReader.commitsByTrailer(tempDir, GitTrailers.SUB_TASK, "70", 10)).hasSize(1);
        }
    }

    @Test
    @DisplayName("键名常量只有一处：读侧不在别处再写一遍字面量")
    void trailerKeysShouldBeSingleSourced() {
        assertThat(GitTrailers.SUB_TASK).isEqualTo("SubTask-Id");
        assertThat(GitTrailers.AGENT).isEqualTo("Agent-Id");
    }

    private void commit(Git git, String fileName, String content, String message) throws Exception {
        Files.writeString(tempDir.resolve(fileName), content, StandardCharsets.UTF_8);
        git.add().addFilepattern(fileName).call();
        git.commit().setMessage(message).setAuthor(WHO).setCommitter(WHO).call();
    }
}
