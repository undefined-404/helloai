package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link WorktreeSnapshot} 三类伪变更的回归测试（`G-058`）。
 *
 * <h2>为什么这三条必须各有一个用例</h2>
 * <p>它们在真机上<b>叠在一起</b>出现（`2383 files changed` 里 2355 个是行尾、28 个是执行位、
 * 2 个是「已跟踪但被 ignore」被误报删除），但成因完全不同、修法也落在不同层。只测「总数归零」
 * 会在其中两类碰巧互相掩盖时假绿；分开断言才能定位「哪一类又回来了」。</p>
 *
 * <p><b>★零改动 ⇒ 零差异</b>是这里最要紧的一条判据。`G-058` 的原始症状不是报错，而是
 * agent 一行没改却产出 `2383 files changed` 的提交，且返回 {@code COMMITTED}。
 * 一次提交的全部价值就是「它包含哪些改动」，这个数字错了，后面所有评审都在读噪声。</p>
 *
 * <p><b>不依赖宿主 git</b>：夹具全部用 JGit 自建（服务器上没有 git 可执行文件）。
 * 但<b>行尾类噪声依赖宿主 {@code core.autocrlf}</b>，故这里不靠「让 JGit 真的落 CRLF」来复现，
 * 而是<b>直接把工作区写成 CRLF</b>——复现的是同一状态，且不随环境漂移。</p>
 */
@DisplayName("WorktreeSnapshot（G-058 三类伪变更）")
class WorktreeSnapshotTest {

    private static final PersonIdent WHO = new PersonIdent("helloai-test", "test@helloai.local");

    @TempDir
    Path tempDir;

    // ---------------------------------------------------------------- ① 行尾

    @Test
    @DisplayName("★行尾：工作区被 CRLF 化后归一化 ⇒ 零改动（否则整仓都算「删了又加」）")
    void crlfWorktreeShouldNormalizeToZeroDiff() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "a.txt", "line1\nline2\n", "init");
            // 复现 clone 在 autocrlf=true 宿主上的落盘形态
            Files.writeString(tempDir.resolve("a.txt"), "line1\r\nline2\r\n", StandardCharsets.UTF_8);
            assertThat(diffCount()).as("前提：CRLF 化本身就会被算成变动").isEqualTo(1);

            try (Repository repo = openForSnapshot()) {
                GitDeterministicConfig.NormalizeResult result =
                        GitDeterministicConfig.normalizeWorktree(repo);

                assertThat(result.rewritten()).isEqualTo(1);
                assertThat(result.skipped()).isZero();
            }
            assertThat(Files.readString(tempDir.resolve("a.txt"), StandardCharsets.UTF_8))
                    .isEqualTo("line1\nline2\n");
            assertThat(diffCount()).isZero();
        }
    }

    @Test
    @DisplayName("★行尾：LF 化后内容与基准不同 ⇒ 不覆盖（真实改动不得被当噪声抹掉）")
    void crlfNormalizeMustNotOverwriteRealChanges() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "a.txt", "original\n", "init");
            // 真实改动（内容变了）且带 CRLF：这类「我改了，而且我的编辑器用了 CRLF」不能被吃掉
            Files.writeString(tempDir.resolve("a.txt"), "edited\r\nsecond\r\n", StandardCharsets.UTF_8);

            try (Repository repo = openForSnapshot()) {
                GitDeterministicConfig.NormalizeResult result =
                        GitDeterministicConfig.normalizeWorktree(repo);

                assertThat(result.rewritten()).isZero();
                assertThat(result.skipped()).isEqualTo(1);
            }
            assertThat(Files.readString(tempDir.resolve("a.txt"), StandardCharsets.UTF_8))
                    .isEqualTo("edited\r\nsecond\r\n");
            assertThat(diffCount()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("基准自身就是 CRLF（刻意提交）⇒ 一律不碰")
    void crlfTrackedFilesAreLeftAlone() throws Exception {
        try (Git git = initRepo()) {
            // 仓库里存的就是 CRLF：工作区一致即无差异，归一化不该把它改成 LF
            commitFile(git, "win.txt", "a\r\nb\r\n", "init: 刻意 CRLF");

            try (Repository repo = openForSnapshot()) {
                GitDeterministicConfig.NormalizeResult result =
                        GitDeterministicConfig.normalizeWorktree(repo);

                assertThat(result.rewritten()).isZero();
                assertThat(result.skipped()).isZero();
            }
            assertThat(Files.readString(tempDir.resolve("win.txt"), StandardCharsets.UTF_8))
                    .isEqualTo("a\r\nb\r\n");
            assertThat(diffCount()).isZero();
        }
    }

    // ---------------------------------------------------------------- ② 执行位

    @Test
    @DisplayName("★执行位：基准 100755 而工作区是 644 ⇒ 对齐基准，不算 mode 变更")
    void execBitShouldAlignToBase() throws Exception {
        try (Git git = initRepo()) {
            Files.writeString(tempDir.resolve("run.sh"), "echo hi\n", StandardCharsets.UTF_8);
            stageWithMode(git, "run.sh", FileMode.EXECUTABLE_FILE);
            commitStaged(git, "init: 755 脚本");

            // Windows 宿主 / 容器里都没有执行位；JGit add 落成 644
            try (Repository repo = openForSnapshot()) {
                WorktreeSnapshot.Staged staged = WorktreeSnapshot.stage(repo, headOf(repo));
                assertThat(staged.remodePaths()).containsExactly("run.sh");
                assertThat(staged.treeId()).isEqualTo(headTreeOf(repo));
            }
            assertThat(diffCount()).isZero();
        }
    }

    @Test
    @DisplayName("执行位：新增文件没有基准 ⇒ 保持 add 得到的 mode（不臆造 755）")
    void newFileKeepsAddMode() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "a.txt", "x\n", "init");
            Files.writeString(tempDir.resolve("fresh.sh"), "echo new\n", StandardCharsets.UTF_8);

            try (Repository repo = openForSnapshot()) {
                WorktreeSnapshot.Staged staged = WorktreeSnapshot.stage(repo, headOf(repo));
                assertThat(staged.remodePaths()).isEmpty();
            }
            assertThat(diffPaths()).containsExactly("fresh.sh");
        }
    }

    // ---------------------------------------------------------------- ③ 已跟踪但被 ignore

    @Test
    @DisplayName("★已跟踪但被 ignore：文件还在 ⇒ 补回，不许报成删除（否则代提交会删掉真实文件）")
    void trackedButIgnoredFileMustNotBeReportedAsDeleted() throws Exception {
        try (Git git = initRepo()) {
            // 先跟踪一个文件，再让它落入 ignore 规则——git 的既有行为：已跟踪的仍会继续跟踪
            commitFile(git, "config/live.json", "{}\n", "init: 先跟踪");
            commitFile(git, ".gitignore", "config/\n", "init: 之后忽略整个目录");

            // 前提校验：add . 确实会跳过它（否则这条用例测的不是那个缺陷）
            try (Repository repo = openForSnapshot()) {
                WorktreeSnapshot.Staged staged = WorktreeSnapshot.stage(repo, null);
                assertThat(staged.treeId()).as("不加补丁时 add . 会把它漏掉").isNotEqualTo(headTreeOf(repo));
            }

            try (Repository repo = openForSnapshot()) {
                WorktreeSnapshot.Staged staged = WorktreeSnapshot.stage(repo, headOf(repo));
                assertThat(staged.restoredPaths()).containsExactly("config/live.json");
                assertThat(staged.treeId()).isEqualTo(headTreeOf(repo));
            }
            assertThat(diffCount()).isZero();
        }
    }

    @Test
    @DisplayName("★已跟踪但被 ignore、工作区真删了 ⇒ 仍报删除（真实改动不能被「补回」抹掉）")
    void reallyDeletedIgnoredFileStillReportsDeletion() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "config/live.json", "{}\n", "init: 先跟踪");
            commitFile(git, ".gitignore", "config/\n", "init: 之后忽略整个目录");
            Files.delete(tempDir.resolve("config/live.json"));

            try (Repository repo = openForSnapshot()) {
                WorktreeSnapshot.Staged staged = WorktreeSnapshot.stage(repo, headOf(repo));
                assertThat(staged.restoredPaths()).isEmpty();
            }
            assertThat(diffPaths()).containsExactly("config/live.json");
            assertThat(diffTypes()).containsExactly("DELETE");
        }
    }

    @Test
    @DisplayName("已跟踪但被 ignore 的文件被 agent 改了 ⇒ 改动必须进提交")
    void editedIgnoredFileIsStillCommitted() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "config/live.json", "{}\n", "init: 先跟踪");
            commitFile(git, ".gitignore", "config/\n", "init: 之后忽略整个目录");
            Files.writeString(tempDir.resolve("config/live.json"), "{\"changed\":true}\n",
                    StandardCharsets.UTF_8);

            try (Repository repo = openForSnapshot()) {
                WorktreeSnapshot.Staged staged = WorktreeSnapshot.stage(repo, headOf(repo));
                assertThat(staged.restoredPaths()).containsExactly("config/live.json");
            }
            assertThat(diffPaths()).containsExactly("config/live.json");
            assertThat(diffTypes()).containsExactly("MODIFY");
        }
    }

    // ---------------------------------------------------------------- 组合

    @Test
    @DisplayName("★三类噪声同时存在 ⇒ 只剩真实改动那一条")
    void allThreeNoiseClassesCollapseToRealChange() throws Exception {
        try (Git git = initRepo()) {
            Files.writeString(tempDir.resolve("run.sh"), "echo hi\n", StandardCharsets.UTF_8);
            stageWithMode(git, "run.sh", FileMode.EXECUTABLE_FILE);
            commitStaged(git, "init: 755 脚本");
            commitFile(git, "note.txt", "a\nb\n", "init: LF 文本");
            commitFile(git, "config/live.json", "{}\n", "init: 先跟踪");
            commitFile(git, ".gitignore", "config/\n", "init: 之后忽略");

            // 噪声①②③ 齐活 + 一处真实改动
            Files.writeString(tempDir.resolve("note.txt"), "a\r\nb\r\n", StandardCharsets.UTF_8);
            Files.writeString(tempDir.resolve("real.md"), "# 真正的产出\n", StandardCharsets.UTF_8);

            try (Repository repo = openForSnapshot()) {
                GitDeterministicConfig.normalizeWorktree(repo);
                WorktreeSnapshot.Staged staged = WorktreeSnapshot.stage(repo, headOf(repo));
                assertThat(staged.remodePaths()).containsExactly("run.sh");
                assertThat(staged.restoredPaths()).containsExactly("config/live.json");
            }
            assertThat(diffPaths()).containsExactly("real.md");
        }
    }

    // ---------------------------------------------------------------- 夹具

    private Git initRepo() throws Exception {
        Git git = Git.init().setDirectory(tempDir.toFile()).setInitialBranch("master").call();
        // 生产路径是「clone 成功 ⇒ 立刻 apply 确定性配置 ⇒ 之后才有 add / diff」。
        // 这里从建仓就 apply，是为了让夹具与真机同构：autocrlf=false 时才谈得上复现
        // 「工作区 CRLF vs 索引 LF」这个噪声（G-058 的成因链第一环）
        GitDeterministicConfig.apply(git.getRepository());
        return git;
    }

    private Repository openForSnapshot() throws Exception {
        File index = WorktreeSnapshot.createIndexFile();
        return new FileRepositoryBuilderHolder(tempDir, index).build();
    }

    /** 小包装：避免在测试里散落 builder 细节（Repository 由调用方 try-with-resources 关闭）。 */
    private record FileRepositoryBuilderHolder(Path dir, File index) {
        Repository build() throws Exception {
            return WorktreeSnapshot.open(dir, index);
        }
    }

    private void commitFile(Git git, String fileName, String content, String message) throws Exception {
        Path file = tempDir.resolve(fileName);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        git.add().addFilepattern(fileName).call();
        git.commit().setMessage(message).setAuthor(WHO).setCommitter(WHO).call();
    }

    /**
     * 按指定 FileMode 入索引（JGit 的 add 只会给 644，755 必须显式设）。
     *
     * <p>先 {@code add} 再改 mode：直接 PathEdit 会造出一个 <b>blob 为全零</b> 的条目，
     * 之后写树 / 提交都会读到「缺失对象」——夹具自身的缺陷不要伪装成被测代码的失败。</p>
     */
    private void stageWithMode(Git git, String path, FileMode mode) throws Exception {
        git.add().addFilepattern(path).call();
        DirCache cache = git.getRepository().lockDirCache();
        DirCacheEditor editor = cache.editor();
        editor.add(new DirCacheEditor.PathEdit(path) {
            @Override
            public void apply(DirCacheEntry ent) {
                ent.setFileMode(mode);
            }
        });
        editor.finish();
        cache.write();
        cache.commit();
    }

    private void commitStaged(Git git, String message) throws Exception {
        git.commit().setMessage(message).setAuthor(WHO).setCommitter(WHO).call();
    }

    private ObjectId headOf(Repository repo) throws Exception {
        return repo.resolve("HEAD");
    }

    private ObjectId headTreeOf(Repository repo) throws Exception {
        try (RevWalk walk = new RevWalk(repo)) {
            return walk.parseCommit(repo.resolve("HEAD")).getTree();
        }
    }

    // ---- 差异统计（与生产线同一算法：基准 tree vs 工作区快照 tree）

    private List<DiffEntry> diffEntries() throws Exception {
        try (Repository repo = openForSnapshot()) {
            ObjectId base = repo.resolve("HEAD");
            WorktreeSnapshot.Staged staged = WorktreeSnapshot.stage(repo, base);
            try (ObjectReader reader = repo.newObjectReader();
                 DiffFormatter formatter = new DiffFormatter(new java.io.ByteArrayOutputStream())) {
                formatter.setRepository(repo);
                AbstractTreeIterator oldTree;
                try (RevWalk walk = new RevWalk(reader)) {
                    RevCommit commit = walk.parseCommit(base);
                    CanonicalTreeParser parser = new CanonicalTreeParser();
                    parser.reset(reader, commit.getTree());
                    oldTree = parser;
                }
                CanonicalTreeParser newTree = new CanonicalTreeParser();
                newTree.reset(reader, staged.treeId());
                return formatter.scan(oldTree, newTree);
            }
        }
    }

    private int diffCount() throws Exception {
        return diffEntries().size();
    }

    private List<String> diffPaths() throws Exception {
        List<String> out = new ArrayList<>();
        for (DiffEntry e : diffEntries()) {
            out.add(e.getChangeType() == DiffEntry.ChangeType.DELETE
                    ? e.getOldPath() : e.getNewPath());
        }
        return out;
    }

    private List<String> diffTypes() throws Exception {
        List<String> out = new ArrayList<>();
        for (DiffEntry e : diffEntries()) {
            out.add(e.getChangeType().name());
        }
        return out;
    }
}