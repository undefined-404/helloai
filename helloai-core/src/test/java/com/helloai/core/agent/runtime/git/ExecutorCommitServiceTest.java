package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ExecutorCommitService} 单测（`GT-4`）。
 *
 * <p><b>为什么用真实仓库</b>：本类的全部失败形态都是「跟真实 git 语义不一致」（HEAD 被挪了、
 * 索引被写了、{@code .gitignore} 没生效、树把文件删光了），mock 掉的正是被测对象。</p>
 *
 * <p><b>三条反证是重点，不是「能提交成功」</b>：①提交后 {@code HEAD} 与任务分支<b>都没动</b>；
 * ②{@code .git/index} 字节与 mtime <b>都没变</b>；③{@code commitsByTrailer} 能<b>跨分支</b>
 * 找到这条提交——第三条是 `GT-4` 实测暴露的缺陷（原来只从 HEAD 走，而本设计永不 checkout，
 * 故聚合恒为空）。</p>
 */
@DisplayName("ExecutorCommitService（GT-4）")
class ExecutorCommitServiceTest {

    private static final PersonIdent WHO = new PersonIdent("helloai-test", "test@helloai.local");

    private static final long TASK = 7L;
    private static final long SUB = 8L;
    private static final long AGENT = 3L;

    private static final String EXEC_BRANCH = BranchNaming.executor(TASK, SUB, 1);
    private static final String TASK_BRANCH = BranchNaming.task(TASK);

    @TempDir
    Path tempDir;

    private Git git;
    private ExecutorCommitService service;
    private String baseSha;

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(tempDir.toFile()).call();
        write("README.md", "base\n");
        git.add().addFilepattern("README.md").call();
        git.commit().setMessage("init").setAuthor(WHO).setCommitter(WHO).call();
        // 任务分支（平台合并产物）与执行者分支都指向基线，模拟派发前置做完的状态
        git.branchCreate().setName(TASK_BRANCH).call();
        git.branchCreate().setName(EXEC_BRANCH).call();
        baseSha = refSha(Constants.HEAD);
        service = new ExecutorCommitService(gitProperties(true));
    }

    @AfterEach
    void tearDown() {
        if (git != null) {
            git.close();
        }
    }

    // ---------------------------------------------------------------- 主路径

    @Test
    @DisplayName("提交落在执行者分支上，且 HEAD 与任务分支都不动（不 checkout 的核心保证）")
    void commitAdvancesExecutorBranchWithoutMovingHead() throws Exception {
        String headBefore = refSha(Constants.HEAD);
        String currentBranchBefore = currentBranch();
        write("a.java", "class A {}\n");

        ExecutorCommitService.CommitResult result = service.commit(
                tempDir, EXEC_BRANCH, SUB, AGENT, "add a.java", null);

        assertThat(result.created()).isTrue();
        assertThat(result.parentSha()).isEqualTo(baseSha);
        assertThat(result.sha()).isNotEqualTo(baseSha);
        assertThat(refSha(EXEC_BRANCH)).isEqualTo(result.sha());
        // 任务分支恒由平台在合并时写，执行者绝不落上去
        assertThat(refSha(TASK_BRANCH)).isEqualTo(baseSha);
        // 不 checkout 的可见证据
        assertThat(refSha(Constants.HEAD)).isEqualTo(headBefore);
        assertThat(currentBranch()).isEqualTo(currentBranchBefore);
    }

    @Test
    @DisplayName("★提交不碰 .git/index：字节与 mtime 前后一致（与审计器同一条纪律）")
    void commitDoesNotTouchRepositoryIndex() throws Exception {
        Path index = tempDir.resolve(".git/index");
        byte[] bytesBefore = Files.readAllBytes(index);
        FileTime mtimeBefore = Files.getLastModifiedTime(index);
        write("b.java", "class B {}\n");

        service.commit(tempDir, EXEC_BRANCH, SUB, AGENT, "add b.java", null);

        assertThat(Files.readAllBytes(index)).isEqualTo(bytesBefore);
        assertThat(Files.getLastModifiedTime(index)).isEqualTo(mtimeBefore);
    }

    @Test
    @DisplayName("两个 trailer 齐全，且能被 commitsByTrailer 跨分支聚合到（写侧↔读侧闭环）")
    void commitWritesBothTrailersAndIsAggregatableAcrossBranches() throws Exception {
        write("c.java", "class C {}\n");

        ExecutorCommitService.CommitResult result = service.commit(
                tempDir, EXEC_BRANCH, SUB, AGENT, "fix: 补 c.java 校验", "补了空指针判断");

        String message = messageOf(result.sha());
        assertThat(message).startsWith("fix: 补 c.java 校验");
        assertThat(message).contains("补了空指针判断");
        assertThat(GitAuditReader.trailerValue(message, GitTrailers.SUB_TASK))
                .isEqualTo(String.valueOf(SUB));
        assertThat(GitAuditReader.trailerValue(message, GitTrailers.AGENT))
                .isEqualTo(String.valueOf(AGENT));

        // HEAD 不在执行者分支上，这条提交只能从 refs/heads/helloai/... 到达
        List<GitAuditReader.CommitInfo> found = GitAuditReader.commitsByTrailer(
                tempDir, GitTrailers.SUB_TASK, String.valueOf(SUB), 10);
        assertThat(found).anyMatch(c -> c.sha().equals(result.sha())
                && String.valueOf(AGENT).equals(c.agentId()));
    }

    @Test
    @DisplayName("二次提交的父是上一次，且树是工作区全量快照（先前文件不会丢）")
    void secondCommitChainsParentAndKeepsEarlierFiles() throws Exception {
        write("d.java", "class D {}\n");
        ExecutorCommitService.CommitResult first = service.commit(
                tempDir, EXEC_BRANCH, SUB, AGENT, "add d.java", null);

        write("e.java", "class E {}\n");
        ExecutorCommitService.CommitResult second = service.commit(
                tempDir, EXEC_BRANCH, SUB, AGENT, "add e.java", null);

        assertThat(second.parentSha()).isEqualTo(first.sha());
        assertThat(pathsOf(second.sha())).contains("README.md", "d.java", "e.java");
    }

    @Test
    @DisplayName("提交后审计以父提交为基线，看到的正好是这次提交带来的文件")
    void auditAgainstParentSeesCommittedFile() throws Exception {
        write("f.java", "class F {}\n");

        ExecutorCommitService.CommitResult result = service.commit(
                tempDir, EXEC_BRANCH, SUB, AGENT, "add f.java", null);

        GitAuditReader.AuditReport report = GitAuditReader.audit(tempDir, result.parentSha(), false);
        assertThat(report.changes()).extracting(GitAuditReader.FileChange::path).contains("f.java");
    }

    // ---------------------------------------------------------------- 边界与拒绝

    @Test
    @DisplayName("★拒绝写任务分支：执行者直推 t{taskId} 会让「未过审不发布」失效")
    void commitRefusesTaskBranch() throws Exception {
        write("g.java", "class G {}\n");

        assertThatThrownBy(() -> service.commit(tempDir, TASK_BRANCH, SUB, AGENT, "x", null))
                .isInstanceOf(ExecutorCommitService.CommitException.class)
                .hasMessageContaining("任务分支");

        assertThat(refSha(TASK_BRANCH)).isEqualTo(baseSha);
    }

    @Test
    @DisplayName("拒绝子任务与分支名不一致（否则把 A 的产出记到 B 名下）")
    void commitRefusesSubTaskMismatch() throws Exception {
        write("h.java", "class H {}\n");

        assertThatThrownBy(() -> service.commit(tempDir, EXEC_BRANCH, SUB + 1, AGENT, "x", null))
                .isInstanceOf(ExecutorCommitService.CommitException.class)
                .hasMessageContaining("不一致");
    }

    @Test
    @DisplayName("拒绝不存在的分支，且不顺手创建一条（那会掩盖派发漏建分支）")
    void commitRefusesMissingBranch() throws Exception {
        String absent = BranchNaming.executor(TASK, SUB, 2);
        write("i.java", "class I {}\n");

        assertThatThrownBy(() -> service.commit(tempDir, absent, SUB, AGENT, "x", null))
                .isInstanceOf(ExecutorCommitService.CommitException.class)
                .hasMessageContaining("不存在");

        assertThat(refSha(absent)).isNull();
    }

    @Test
    @DisplayName("拒绝空提交说明")
    void commitRefusesBlankSubject() throws Exception {
        write("j.java", "class J {}\n");

        assertThatThrownBy(() -> service.commit(tempDir, EXEC_BRANCH, SUB, AGENT, "   ", null))
                .isInstanceOf(ExecutorCommitService.CommitException.class)
                .hasMessageContaining("说明为空");
    }

    @Test
    @DisplayName("功能关闭时拒绝代提交（开关关掉还写 git 是唯一不该有的行为）")
    void commitRejectsWhenGitDisabled() throws Exception {
        ExecutorCommitService disabled = new ExecutorCommitService(gitProperties(false));
        write("k.java", "class K {}\n");

        assertThatThrownBy(() -> disabled.commit(tempDir, EXEC_BRANCH, SUB, AGENT, "x", null))
                .isInstanceOf(ExecutorCommitService.CommitException.class)
                .hasMessageContaining("未启用");
    }

    @Test
    @DisplayName("工作区无改动时不产生提交（否则复用判据会以为分支已被用过）")
    void commitSkipsWhenNothingChanged() throws Exception {
        ExecutorCommitService.CommitResult result = service.commit(
                tempDir, EXEC_BRANCH, SUB, AGENT, "no change", null);

        assertThat(result.created()).isFalse();
        assertThat(result.sha()).isEqualTo(baseSha);
        assertThat(result.parentSha()).isNull();
        assertThat(refSha(EXEC_BRANCH)).isEqualTo(baseSha);
    }

    // ---------------------------------------------------------------- G-058 伪变更回归

    @Test
    @DisplayName("★agent 零改动 + 工作区被 CRLF 化 ⇒ 必须 unchanged（G-058 原始症状：产出全仓伪 commit）")
    void crlfNoiseMustNotProduceCommit() throws Exception {
        write("a.txt", "line1\nline2\n");
        write("b.txt", "x\ny\n");
        git.add().addFilepattern(".").call();
        git.commit().setMessage("tracked").setAuthor(WHO).setCommitter(WHO).call();
        baseSha = refSha(Constants.HEAD);
        git.branchCreate().setName(EXEC_BRANCH).setStartPoint("HEAD").setForce(true).call();

        // clone 在 autocrlf=true 宿主上的落盘形态：内容没变，字节变了
        write("a.txt", "line1\r\nline2\r\n");
        write("b.txt", "x\r\ny\r\n");
        // 生产链路：clone 之后立刻归一行尾，然后才轮到代提交
        try (Repository repo = newRepo()) {
            GitDeterministicConfig.normalizeWorktree(repo);
        }

        ExecutorCommitService.CommitResult result = service.commit(
                tempDir, EXEC_BRANCH, SUB, AGENT, "no real change", null);

        // 修复前：这里会产出「全仓删了又加」的提交，且 created=true
        assertThat(result.created()).isFalse();
        assertThat(result.sha()).isEqualTo(baseSha);
    }

    @Test
    @DisplayName("★执行位噪声（基准 755 / 工作区 644）⇒ 不得单独造出提交")
    void execBitNoiseMustNotProduceCommit() throws Exception {
        write("run.sh", "echo hi\n");
        git.add().addFilepattern("run.sh").call();
        // 显式把索引里的 mode 改成 755 再提交（Windows 上 add 只会给 644）
        var cache = git.getRepository().lockDirCache();
        var editor = cache.editor();
        editor.add(new org.eclipse.jgit.dircache.DirCacheEditor.PathEdit("run.sh") {
            @Override
            public void apply(org.eclipse.jgit.dircache.DirCacheEntry ent) {
                ent.setFileMode(org.eclipse.jgit.lib.FileMode.EXECUTABLE_FILE);
            }
        });
        editor.finish();
        cache.write();
        cache.commit();
        git.commit().setMessage("tracked 755").setAuthor(WHO).setCommitter(WHO).call();
        baseSha = refSha(Constants.HEAD);
        git.branchCreate().setName(EXEC_BRANCH).setStartPoint("HEAD").setForce(true).call();

        ExecutorCommitService.CommitResult result = service.commit(
                tempDir, EXEC_BRANCH, SUB, AGENT, "no real change", null);

        assertThat(result.created()).isFalse();
        assertThat(result.sha()).isEqualTo(baseSha);
    }

    @Test
    @DisplayName("★已跟踪但被 ignore 的文件⇒ 不得被代提交删掉（修复前会产出 DELETE）")
    void trackedButIgnoredFileMustSurviveCommit() throws Exception {
        write("config/live.json", "{}\n");
        git.add().addFilepattern("config/live.json").call();
        git.commit().setMessage("tracked before ignore").setAuthor(WHO).setCommitter(WHO).call();
        write(".gitignore", "config/\n");
        git.add().addFilepattern(".gitignore").call();
        git.commit().setMessage("ignore config/").setAuthor(WHO).setCommitter(WHO).call();
        baseSha = refSha(Constants.HEAD);
        git.branchCreate().setName(EXEC_BRANCH).setStartPoint("HEAD").setForce(true).call();

        ExecutorCommitService.CommitResult result = service.commit(
                tempDir, EXEC_BRANCH, SUB, AGENT, "no real change", null);

        // 修复前：add . 跳过 config/live.json ⇒ 树里没有它 ⇒ 相对父提交是「删除」
        assertThat(result.created()).isFalse();
        assertThat(pathsOf(refSha(EXEC_BRANCH))).contains("config/live.json");
    }

    // ---------------------------------------------------------------- 忽略规则

    @Test
    @DisplayName("★.gitignore 生效：build/ 与 *.log 不进提交（否则 node_modules 会进仓库）")
    void commitHonorsGitignore() throws Exception {
        write(".gitignore", "build/\n*.log\n");
        write("build/out.js", "compiled\n");
        write("debug.log", "noise\n");
        write("src/a.txt", "source\n");

        ExecutorCommitService.CommitResult result = service.commit(
                tempDir, EXEC_BRANCH, SUB, AGENT, "add src", null);

        List<String> paths = pathsOf(result.sha());
        assertThat(paths).contains(".gitignore", "src/a.txt", "README.md");
        assertThat(paths).noneMatch(p -> p.startsWith("build/") || p.endsWith(".log"));
    }

    // ---------------------------------------------------------------- 夹具

    private static GitProperties gitProperties(boolean enabled) {
        GitProperties properties = new GitProperties();
        properties.setEnabled(enabled);
        return properties;
    }

    private void write(String name, String content) throws Exception {
        Path file = tempDir.resolve(name);
        Path parent = file.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    /** 每次都用<b>新</b>仓库实例读 ref，避免同进程内的 ref 缓存让断言读到旧值。 */
    private String refSha(String ref) throws Exception {
        try (Repository repo = newRepo()) {
            ObjectId id = repo.resolve(ref);
            return id == null ? null : id.getName();
        }
    }

    private String currentBranch() throws Exception {
        try (Repository repo = newRepo()) {
            return repo.getBranch();
        }
    }

    private Repository newRepo() throws Exception {
        return new FileRepositoryBuilder()
                .setGitDir(tempDir.resolve(".git").toFile())
                .setWorkTree(tempDir.toFile())
                .setMustExist(true)
                .build();
    }

    private String messageOf(String sha) throws Exception {
        try (Repository repo = newRepo(); RevWalk walk = new RevWalk(repo)) {
            RevCommit commit = walk.parseCommit(ObjectId.fromString(sha));
            return commit.getFullMessage();
        }
    }

    private List<String> pathsOf(String sha) throws Exception {
        List<String> paths = new ArrayList<>();
        try (Repository repo = newRepo(); RevWalk walk = new RevWalk(repo)) {
            RevCommit commit = walk.parseCommit(ObjectId.fromString(sha));
            try (TreeWalk treeWalk = new TreeWalk(repo)) {
                treeWalk.addTree(commit.getTree());
                treeWalk.setRecursive(true);
                while (treeWalk.next()) {
                    paths.add(treeWalk.getPathString());
                }
            }
        }
        return paths;
    }
}
