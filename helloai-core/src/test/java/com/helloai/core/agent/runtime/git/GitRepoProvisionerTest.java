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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GitRepoProvisioner} 单测（`GT-2`）。
 *
 * <p><b>为什么用真实仓库 + 真实文件系统</b>：本类的全部交付物是「磁盘上出现了一个可用的仓库」，
 * mock 掉的正是被测对象。临时源仓库用 JGit 自建（宿主不依赖 git 可执行文件——服务器上也没有）。
 *
 * <p><b>最要紧的三条断言，都是「失败时不许留下可被误认为成功的东西」</b>：
 * <ol>
 *   <li>clone 失败 / 基线不可解析 ⇒ 目录被清场。否则半个 {@code .git} 会被幂等判据当成
 *       「已就位」，症状是「任务能跑、diff 全是缺失对象」；</li>
 *   <li>拒绝（白名单 / 未声明）⇒ <b>目录都没建</b>。落盘副作用不得发生在判定之前；</li>
 *   <li>{@code baseSha} 不可解析 ⇒ 失败，不降级到分支 HEAD。降级会静默用错基线。</li>
 * </ol>
 */
@DisplayName("GitRepoProvisioner（GT-2 平台代 clone）")
class GitRepoProvisionerTest {

    private static final PersonIdent WHO = new PersonIdent("helloai-test", "test@helloai.local");

    private static final Long TASK_ID = 7L;

    @TempDir
    Path tempDir;

    // ---------------------------------------------------------------- 前置条件

    @Test
    @DisplayName("git 未启用 ⇒ SKIPPED，且不建任何目录")
    void shouldSkipWhenGitDisabled() {
        GitProperties git = new GitProperties();
        git.setEnabled(false);
        GitRepoProvisioner provisioner = provisioner(git, tempDir.resolve("ws").toString());
        Path repoDir = tempDir.resolve("ws").resolve("task-7").resolve("repo");

        GitRepoProvisioner.Result result = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration("file:///whatever", null, null, "fresh"));

        assertThat(result.status()).isEqualTo(GitRepoProvisioner.Status.SKIPPED);
        assertThat(result.ok()).isFalse();
        assertThat(result.message()).contains("helloai.git.enabled");
        assertThat(Files.exists(repoDir)).isFalse();
    }

    @Test
    @DisplayName("★git 已启用但没配工作区根 ⇒ SKIPPED（不是 FAILED：这是链路没启用，不是坏了）")
    void shouldSkipWhenWorkspaceRootMissing() {
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        GitRepoProvisioner provisioner = provisioner(git, "");

        GitRepoProvisioner.Result result = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration("file:///whatever", null, null, "fresh"));

        assertThat(result.status()).isEqualTo(GitRepoProvisioner.Status.SKIPPED);
        assertThat(result.repoDir()).isNull();
        assertThat(result.message()).contains("SANDBOX_VOLUME_WORKSPACE_ROOT");
    }

    // ---------------------------------------------------------------- 拒绝（无落盘副作用）

    @Test
    @DisplayName("未声明仓库地址 ⇒ REJECTED，且不建目录")
    void shouldRejectWhenRepoUrlAbsent() throws Exception {
        Path origin = newRepoWithOneCommit();
        GitProperties git = gitWithAllowlist(origin);
        Path root = tempDir.resolve("ws");
        GitRepoProvisioner provisioner = provisioner(git, root.toString());

        GitRepoProvisioner.Result result = provisioner.ensureRepo(TASK_ID, RepoDeclaration.empty());

        assertThat(result.status()).isEqualTo(GitRepoProvisioner.Status.REJECTED);
        assertThat(result.message()).contains("repoUrl");
        assertThat(Files.exists(root.resolve("task-7").resolve("repo"))).isFalse();
    }

    @Test
    @DisplayName("★仓库不在白名单 ⇒ REJECTED，且不建目录（拒绝动作不得留下可写副作用）")
    void shouldRejectWhenNotAllowed() throws Exception {
        Path origin = newRepoWithOneCommit();
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        git.setAllowedRepositories(List.of("https://gitee.com/acme/helloai"));   // 只放行别的仓库
        Path root = tempDir.resolve("ws");
        GitRepoProvisioner provisioner = provisioner(git, root.toString());

        GitRepoProvisioner.Result result = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(uri(origin), null, null, "fresh"));

        assertThat(result.status()).isEqualTo(GitRepoProvisioner.Status.REJECTED);
        assertThat(result.message()).contains("白名单");
        assertThat(Files.exists(root.resolve("task-7").resolve("repo"))).isFalse();
    }

    // ---------------------------------------------------------------- 正常 clone

    @Test
    @DisplayName("clone 到 {root}/task-{id}/repo：HEAD 与源一致")
    void shouldCloneIntoTaskRepoDir() throws Exception {
        Path origin = newRepoWithOneCommit();
        String originHead = headOf(origin);
        GitRepoProvisioner provisioner = provisioner(gitWithAllowlist(origin),
                tempDir.resolve("ws").toString());

        GitRepoProvisioner.Result result = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(uri(origin), null, null, "fresh"));

        assertThat(result.status()).isEqualTo(GitRepoProvisioner.Status.CLONED);
        assertThat(result.ok()).isTrue();
        assertThat(result.headSha()).isEqualTo(originHead);
        assertThat(result.repoDir()).isEqualTo(tempDir.resolve("ws").resolve("task-7").resolve("repo"));
        // 落点必须是 repo/ 子目录：铺在工作区根会让 README.md 被当成这次任务的交付物
        assertThat(Files.isDirectory(result.repoDir().resolve(".git"))).isTrue();
    }

    @Test
    @DisplayName("★clone 后确定性配置已落盘（core.autocrlf=false / core.fileMode=false 可核）")
    void shouldWriteDeterministicConfig() throws Exception {
        Path origin = newRepoWithOneCommit();
        GitRepoProvisioner provisioner = provisioner(gitWithAllowlist(origin),
                tempDir.resolve("ws").toString());

        GitRepoProvisioner.Result result = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(uri(origin), null, null, "fresh"));

        try (Git clone = Git.open(result.repoDir().toFile())) {
            assertThat(clone.getRepository().getConfig()
                    .getBoolean("core", null, "autocrlf", true)).isFalse();
            assertThat(clone.getRepository().getConfig()
                    .getBoolean("core", null, "fileMode", true)).isFalse();
        }
    }

    @Test
    @DisplayName("声明了执行者分支 ⇒ 克隆该分支（扁平名带 / 可用）")
    void shouldCloneDeclaredBranch() throws Exception {
        Path origin = newRepoWithOneCommit();
        String branch = "helloai/t7-s101-a1";
        try (Git git = Git.open(origin.toFile())) {
            git.branchCreate().setName(branch).setStartPoint("HEAD").call();
        }
        GitRepoProvisioner provisioner = provisioner(gitWithAllowlist(origin),
                tempDir.resolve("ws").toString());

        GitRepoProvisioner.Result result = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(uri(origin), null, branch, "fresh"));

        assertThat(result.status()).isEqualTo(GitRepoProvisioner.Status.CLONED);
        try (Git clone = Git.open(result.repoDir().toFile())) {
            assertThat(clone.getRepository().getBranch()).isEqualTo(branch);
        }
    }

    @Test
    @DisplayName("幂等：第二次调用 ⇒ ALREADY_PRESENT，HEAD 不变（不重复 clone）")
    void shouldBeIdempotent() throws Exception {
        Path origin = newRepoWithOneCommit();
        GitRepoProvisioner provisioner = provisioner(gitWithAllowlist(origin),
                tempDir.resolve("ws").toString());
        RepoDeclaration decl = new RepoDeclaration(uri(origin), null, null, "fresh");

        GitRepoProvisioner.Result first = provisioner.ensureRepo(TASK_ID, decl);
        GitRepoProvisioner.Result second = provisioner.ensureRepo(TASK_ID, decl);

        assertThat(first.status()).isEqualTo(GitRepoProvisioner.Status.CLONED);
        assertThat(second.status()).isEqualTo(GitRepoProvisioner.Status.ALREADY_PRESENT);
        assertThat(second.ok()).isTrue();
        assertThat(second.headSha()).isEqualTo(first.headSha());
    }

    // ---------------------------------------------------------------- 基线锁定

    @Test
    @DisplayName("声明 baseSha 与源 HEAD 一致 ⇒ HEAD 等于该 sha")
    void shouldLockHeadToDeclaredBaseSha() throws Exception {
        Path origin = newRepoWithOneCommit();
        String originHead = headOf(origin);
        GitRepoProvisioner provisioner = provisioner(gitWithAllowlist(origin),
                tempDir.resolve("ws").toString());

        GitRepoProvisioner.Result result = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(uri(origin), originHead, null, "fresh"));

        assertThat(result.status()).isEqualTo(GitRepoProvisioner.Status.CLONED);
        assertThat(result.headSha()).isEqualTo(originHead);
    }

    @Test
    @DisplayName("★baseSha 不可解析 ⇒ FAILED 并清场（不降级到分支 HEAD：静默用错基线比失败更危险）")
    void shouldFailAndCleanUpWhenBaseShaUnresolvable() throws Exception {
        Path origin = newRepoWithOneCommit();
        Path root = tempDir.resolve("ws");
        GitRepoProvisioner provisioner = provisioner(gitWithAllowlist(origin), root.toString());

        GitRepoProvisioner.Result result = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(uri(origin), "0000000000000000000000000000000000000000",
                        null, "fresh"));

        assertThat(result.status()).isEqualTo(GitRepoProvisioner.Status.FAILED);
        assertThat(result.message()).contains("baseSha");
        // 半个 .git 会被幂等判据当成「已就位」⇒ 必须清掉
        assertThat(Files.exists(root.resolve("task-7").resolve("repo"))).isFalse();
    }

    // ---------------------------------------------------------------- 执行方独立 clone（GT-8 丙形态）

    @Test
    @DisplayName("★执行方 clone 后工作区必须干净（G-058：只 apply 不 normalize ⇒ 整仓伪改动）")
    void shouldNormalizeExecutorWorktreeSoStatusIsClean() throws Exception {
        Path origin = newRepoWithLineEndingsSensitive();
        Path root = tempDir.resolve("ws");
        GitRepoProvisioner provisioner = provisioner(gitWithAllowlist(origin), root.toString());

        // 平台仓先就位（这一步本身已含 normalizeWorktree），据它建执行者分支
        GitRepoProvisioner.Result platform = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(uri(origin), null, "master", "fresh"));
        assertThat(platform.status()).isEqualTo(GitRepoProvisioner.Status.CLONED);
        Path platformRepo = platform.repoDir();
        String branch = "helloai/t7-s11-a1";
        try (Git git = Git.open(platformRepo.toFile())) {
            git.branchCreate().setName(branch).setStartPoint("HEAD").call();
        }

        GitRepoProvisioner.Result exec = provisioner.ensureExecutorClone(TASK_ID, 11L, branch);

        assertThat(exec.status()).isEqualTo(GitRepoProvisioner.Status.CLONED);
        Path execRepo = exec.repoDir();
        assertThat(execRepo).isNotNull();

        // ★判据：执行方 clone 里「一个文件都没改」必须表现为 status 为空。
        //   只调 apply() 而不调 normalizeWorktree() 时，宿主 autocrlf 在 clone 落盘那一步
        //   已把每个文本文件写成 CRLF，而索引是 LF ⇒ status 报整仓被改
        //   （2026-11-28 真机实测 2355 个文件 / 767456 增 767456 删，--ignore-all-space 为 0）。
        //   这条断言是本用例的唯一目的：它检验的是「工作区字节」而不是「配置写了没」。
        try (Git git = Git.open(execRepo.toFile())) {
            assertThat(git.status().call().getUncommittedChanges())
                    .as("执行方工作区应无任何改动（换行噪声必须已被归一化）")
                    .isEmpty();
            assertThat(git.getRepository().getBranch()).isEqualTo(branch);
        }
    }

    @Test
    @DisplayName("执行方 clone 的分支不存在 ⇒ FAILED 并清场（不降级到 master）")
    void shouldFailWhenExecutorBranchAbsentInPlatformRepo() throws Exception {
        Path origin = newRepoWithOneCommit();
        Path root = tempDir.resolve("ws");
        GitRepoProvisioner provisioner = provisioner(gitWithAllowlist(origin), root.toString());
        GitRepoProvisioner.Result platform = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(uri(origin), null, "master", "fresh"));
        assertThat(platform.ok()).isTrue();

        // 平台仓里根本没建这个 a{n}：执行方 clone 必须失败，而不是默默用 master
        GitRepoProvisioner.Result exec = provisioner.ensureExecutorClone(TASK_ID, 12L,
                "helloai/t7-s12-a1");

        assertThat(exec.status()).isEqualTo(GitRepoProvisioner.Status.FAILED);
        assertThat(exec.message()).contains("helloai/t7-s12-a1");
        assertThat(exec.repoDir() == null || !Files.exists(exec.repoDir())).isTrue();
    }

    // ---------------------------------------------------------------- 失败清理

    @Test
    @DisplayName("★clone 失败 ⇒ FAILED 并清场（否则残留 .git 会被下次当成已就位）")
    void shouldFailAndCleanUpWhenSourceUnreachable() {
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        String missing = tempDir.resolve("no-such-origin").toUri().toString();
        git.setAllowedRepositories(List.of(missing));   // 白名单放行，让失败发生在 clone 阶段
        Path root = tempDir.resolve("ws");
        GitRepoProvisioner provisioner = provisioner(git, root.toString());

        GitRepoProvisioner.Result result = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(missing, null, null, "fresh"));

        assertThat(result.status()).isEqualTo(GitRepoProvisioner.Status.FAILED);
        assertThat(result.ok()).isFalse();
        assertThat(result.message()).contains("clone 失败");
        assertThat(Files.exists(root.resolve("task-7").resolve("repo"))).isFalse();
    }

    // ---------------------------------------------------------------- 夹具

    private static GitRepoProvisioner provisioner(GitProperties git, String workspaceRoot) {
        OpenSandboxProperties sandbox = new OpenSandboxProperties();
        sandbox.getVolume().setWorkspaceRoot(workspaceRoot);
        // `GT-7`：凭证通道必传（三处共用同一个 provider）。本组用例的远端是本地路径，
        // 凭证表为空 ⇒ 匿名访问，不影响既有断言
        return new GitRepoProvisioner(git, new GitWorkspaceLocator(git, sandbox),
                new GitCredentialsProvider(git));
    }

    private static GitProperties gitWithAllowlist(Path origin) {
        GitProperties git = new GitProperties();
        git.setEnabled(true);
        git.setAllowedRepositories(List.of(uri(origin)));
        return git;
    }

    /** 源仓库 URI（`file://` 形态：JGit 的本地传输协议，不依赖宿主 git）。 */
    private static String uri(Path repo) {
        return repo.toUri().toString();
    }

    private Path newRepoWithOneCommit() throws Exception {
        Path origin = tempDir.resolve("origin");
        Files.createDirectories(origin);
        try (Git git = Git.init().setDirectory(origin.toFile()).setInitialBranch("master").call()) {
            Files.writeString(origin.resolve("README.md"), "# origin\n", StandardCharsets.UTF_8);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").setAuthor(WHO).setCommitter(WHO).call();
        }
        return origin;
    }

    /**
     * 建一个「行尾敏感」的源仓库：多个文本文件，<b>内容是 LF</b>（与真实仓库一致）。
     *
     * <h3>为什么必须多文件且都是 LF</h3>
     * <p>{@code G-058} 的形态是「索引里全是 LF、工作区落盘全是 CRLF」⇒ 每个文件都算改动。
     * 只有一个文件时，即使漏了归一化，脏文件数也可能是 1，看起来像「就改了一个」而不刺眼；
     * 多文件才复现「整仓都被改了」的真实观感。全部用 LF 提交是关键：源若自带 CRLF，
     * 归一化会按设计<b>刻意跳过</b>它，用例就测不到目标分支了。</p>
     */
    private Path newRepoWithLineEndingsSensitive() throws Exception {
        Path origin = tempDir.resolve("origin-crlf");
        Files.createDirectories(origin);
        try (Git git = Git.init().setDirectory(origin.toFile()).setInitialBranch("master").call()) {
            for (int i = 0; i < 8; i++) {
                // 多行内容：一行也要有 \n，否则「有没有换行」这个差异都不存在
                StringBuilder sb = new StringBuilder();
                for (int line = 0; line < 5; line++) {
                    sb.append("line-").append(i).append('-').append(line).append('\n');
                }
                Files.writeString(origin.resolve("file-" + i + ".txt"), sb.toString(),
                        StandardCharsets.UTF_8);
            }
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init-lf").setAuthor(WHO).setCommitter(WHO).call();
        }
        return origin;
    }

    private static String headOf(Path repo) throws Exception {
        try (Git git = Git.open(repo.toFile())) {
            return git.getRepository().resolve("HEAD").getName();
        }
    }
}
