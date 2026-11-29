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
    @DisplayName("★★浅克隆源 clone 出的执行方仓必须继承 shallow 边界（否则代提交在 RefUpdate 判快进时 MissingObject）")
    void shouldInheritShallowBoundarySoCommitCanAdvanceRef() throws Exception {
        // 源仓两条提交：这样 depth=1 才真的会少一个父对象（单提交仓没有「父」可缺）
        Path origin = newRepoWithTwoCommits();
        Path root = tempDir.resolve("ws");

        GitProperties git = gitWithAllowlist(origin);
        // ★必须显式压到 1：默认值虽也是 1，但用例不能靠默认值——一旦有人调大默认，
        //   这个用例会静默变成「全量 clone 也能过」而不再检验边界继承（判据 32：
        //   断言要落在会因该条件而改变的那个分支上）
        git.setCloneDepth(1);
        GitRepoProvisioner provisioner = provisioner(git, root.toString());

        GitRepoProvisioner.Result platform = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(uri(origin), null, "master", "fresh"));
        assertThat(platform.status()).isEqualTo(GitRepoProvisioner.Status.CLONED);
        Path platformRepo = platform.repoDir();

        // 前提校验：平台仓确实是浅克隆，且它的边界提交**没有父对象**。
        // 没有这两条，下面的断言即使通过也说明不了任何事。
        assertThat(Files.isRegularFile(platformRepo.resolve(".git").resolve("shallow")))
                .as("平台仓必须是浅克隆（cloneDepth=1）")
                .isTrue();
        String boundary = Files.readAllLines(platformRepo.resolve(".git").resolve("shallow"))
                .get(0).strip();
        assertThat(hasObject(platformRepo, parentOf(platformRepo, boundary)))
                .as("浅克隆下边界提交的父对象本就不该在本地")
                .isFalse();

        String branch = "helloai/t7-s13-a1";
        try (Git g = Git.open(platformRepo.toFile())) {
            g.branchCreate().setName(branch).setStartPoint("HEAD").call();
        }

        GitRepoProvisioner.Result exec = provisioner.ensureExecutorClone(TASK_ID, 13L, branch);
        assertThat(exec.status()).isEqualTo(GitRepoProvisioner.Status.CLONED);
        Path execRepo = exec.repoDir();
        assertThat(execRepo).isNotNull();

        // ★本用例的核心断言：执行方仓必须也带着 shallow 边界。
        //   缺失时的症状不是「clone 失败」，而是**建提交到最后一刻才炸**：
        //   writeTree / insert / parseCommit 全成功，直到
        //   RefUpdate.update() 里 RevWalk.isMergedInto 沿 parent 链走，
        //   抛 MissingObjectException: Missing commit <边界提交的父>。
        assertThat(Files.isRegularFile(execRepo.resolve(".git").resolve("shallow")))
                .as("执行方 clone 必须继承浅克隆边界；缺失会让仓库「自称完整、实际残缺」")
                .isTrue();
        assertThat(Files.readAllLines(execRepo.resolve(".git").resolve("shallow")))
                .as("边界内容应与平台仓一致")
                .contains(boundary);

        // 端到端：真走一次「改文件 → 建提交 → 推进 ref」，复刻 ExecutorCommitService 的路径。
        // 这一步才是真正会因缺少边界而失败的地方（上面两个文件断言只是它的必要前提）。
        Files.writeString(execRepo.resolve("PROBE-CHANGE.txt"), "changed\n", StandardCharsets.UTF_8);
        String advanced = commitAndAdvance(execRepo, branch);

        assertThat(advanced)
                .as("代提交必须能推进分支（浅克隆边界缺失时这里是 MissingObjectException）")
                .isNotNull();
        assertThat(headOf(execRepo)).isEqualTo(advanced);
    }

    @Test
    @DisplayName("★★复用已有执行方工作区时也必须补上 shallow 边界（只修 clone 路径等于没修）")
    void shouldHealShallowBoundaryWhenExecutorWorkspaceReused() throws Exception {
        // 本用例锁定 2026-11-29 真机第二次踩到的缺陷形态：
        //   修复只加在 cloneExecutor 里 ⇒ 复用分支（isRepository 命中即 return ALREADY_PRESENT）
        //   永远走不到 ⇒ 修复上线后重跑仍报 Missing commit，且日志里一条 provisioner 记录都没有，
        //   看日志会误判成「修复没编译进去」。
        //
        // 为什么复用分支必然存在：沙箱按 subTask 复用（ADR-005），返工/重跑不重建 exec 目录。
        // 而首次创建它的 clone 若来自旧版本（无 inheritShallowBoundary），该目录就**永久**缺边界——
        // isRepository() 的判据是「.git 存在即已就位」，恰好把「残缺」当成「就位」。
        Path origin = newRepoWithTwoCommits();
        Path root = tempDir.resolve("ws");
        GitProperties git = gitWithAllowlist(origin);
        git.setCloneDepth(1);
        GitRepoProvisioner provisioner = provisioner(git, root.toString());

        GitRepoProvisioner.Result platform = provisioner.ensureRepo(TASK_ID,
                new RepoDeclaration(uri(origin), null, "master", "fresh"));
        assertThat(platform.status()).isEqualTo(GitRepoProvisioner.Status.CLONED);
        Path platformRepo = platform.repoDir();

        String branch = "helloai/t7-s14-a1";
        try (Git g = Git.open(platformRepo.toFile())) {
            g.branchCreate().setName(branch).setStartPoint("HEAD").call();
        }

        // 第一次：正常 clone，边界应当存在
        GitRepoProvisioner.Result first = provisioner.ensureExecutorClone(TASK_ID, 14L, branch);
        assertThat(first.status()).isEqualTo(GitRepoProvisioner.Status.CLONED);
        Path execRepo = first.repoDir();
        assertThat(Files.isRegularFile(execRepo.resolve(".git").resolve("shallow")))
                .as("首次 clone 应已带上边界")
                .isTrue();

        // ★复现「旧版本留下的残缺目录」：手工删掉边界，模拟修复前创建的 exec 仓。
        //   这样下一次 ensureExecutorClone 会命中 isRepository() 的复用分支，
        //   而目录状态与真机现场一致（.git 在、shallow 不在、父对象缺失）。
        Files.delete(execRepo.resolve(".git").resolve("shallow"));
        assertThat(Files.exists(execRepo.resolve(".git").resolve("shallow"))).isFalse();
        // 前提复核：缺边界时仓库「自称完整」，但边界的父对象确实不在
        String boundary = Files.readAllLines(platformRepo.resolve(".git").resolve("shallow"))
                .get(0).strip();
        assertThat(hasObject(execRepo, parentOf(platformRepo, boundary)))
                .as("复核现场：复用前 exec 仓缺父对象（否则本用例证明不了任何事）")
                .isFalse();

        // 第二次：走复用分支。必须补回边界，否则下面的 commitAndAdvance 会 MissingObject。
        GitRepoProvisioner.Result reused = provisioner.ensureExecutorClone(TASK_ID, 14L, branch);
        assertThat(reused.status())
                .as("工作区已在位 ⇒ 复用分支（本用例要验的就是这条路径）")
                .isEqualTo(GitRepoProvisioner.Status.ALREADY_PRESENT);
        assertThat(Files.isRegularFile(execRepo.resolve(".git").resolve("shallow")))
                .as("★复用路径必须补回浅克隆边界——这正是「只修 clone 路径等于没修」的缺口")
                .isTrue();
        assertThat(Files.readAllLines(execRepo.resolve(".git").resolve("shallow")))
                .as("边界内容应与平台仓一致")
                .contains(boundary);

        // 端到端收口：复用后依然要能真的推进 ref（文件断言只是必要前提）
        Files.writeString(execRepo.resolve("PROBE-REUSE.txt"), "changed\n", StandardCharsets.UTF_8);
        String advanced = commitAndAdvance(execRepo, branch);
        assertThat(advanced)
                .as("复用后补边界也必须足以让代提交推进分支")
                .isNotNull();
        assertThat(headOf(execRepo)).isEqualTo(advanced);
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

    // ------------------------------------------------- 浅克隆边界继承用例的夹具

    /** 两条提交的源仓：depth=1 时才会真的少一个父对象（单提交仓没有「父」可缺）。 */
    private Path newRepoWithTwoCommits() throws Exception {
        Path origin = tempDir.resolve("origin-two");
        Files.createDirectories(origin);
        try (Git git = Git.init().setDirectory(origin.toFile()).setInitialBranch("master").call()) {
            Files.writeString(origin.resolve("a.txt"), "first\n", StandardCharsets.UTF_8);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("first").setAuthor(WHO).setCommitter(WHO).call();

            Files.writeString(origin.resolve("b.txt"), "second\n", StandardCharsets.UTF_8);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("second").setAuthor(WHO).setCommitter(WHO).call();
        }
        return origin;
    }

    /** 读某提交的父提交 sha（无父 ⇒ null）。 */
    private static String parentOf(Path repo, String sha) throws Exception {
        try (Git git = Git.open(repo.toFile());
             org.eclipse.jgit.revwalk.RevWalk walk =
                     new org.eclipse.jgit.revwalk.RevWalk(git.getRepository())) {
            org.eclipse.jgit.revwalk.RevCommit c =
                    walk.parseCommit(git.getRepository().resolve(sha));
            return c.getParentCount() == 0 ? null : c.getParent(0).getName();
        }
    }

    /** 该仓库对象库里有没有这个对象（null ⇒ false）。 */
    private static boolean hasObject(Path repo, String sha) throws Exception {
        if (sha == null) {
            return false;
        }
        try (Git git = Git.open(repo.toFile())) {
            return git.getRepository().getObjectDatabase().has(
                    org.eclipse.jgit.lib.ObjectId.fromString(sha));
        }
    }

    /**
     * 复刻 {@code ExecutorCommitService.createCommit} 的关键路径并返回新 commit sha。
     *
     * <p><b>为什么不能只断言「shallow 文件在」就收工</b>：这个缺陷的症状是
     * 「所有前置步骤都成功、只在 {@code RefUpdate.update()} 最后一刻炸」。
     * 只断言文件存在，等于只验证了「补丁写进去了」，没验证「补丁确实让那条会炸的路径不炸了」。
     * 故这里必须真走一次建提交 + 推进 ref（判据 32）。</p>
     *
     * @return 新 commit sha；失败返回 null（不抛，由调用方断言非 null 以给出可读的失败信息）
     */
    private static String commitAndAdvance(Path repoDir, String branch) {
        java.io.File tempIndex;
        try {
            tempIndex = java.io.File.createTempFile("test-idx-", ".tmp");
            // 0 字节不是合法索引；删掉让 JGit 按「索引不存在 = 空索引」处理
            if (!tempIndex.delete()) {
                tempIndex = null;
            }
        } catch (Exception e) {
            return null;
        }
        try (org.eclipse.jgit.lib.Repository repo =
                     new org.eclipse.jgit.storage.file.FileRepositoryBuilder()
                             .setGitDir(repoDir.resolve(".git").toFile())
                             .setWorkTree(repoDir.toFile())
                             .setIndexFile(tempIndex)
                             .setMustExist(true)
                             .build()) {
            String refName = org.eclipse.jgit.lib.Constants.R_HEADS + branch;
            org.eclipse.jgit.lib.ObjectId tip = repo.resolve(refName);
            if (tip == null) {
                return null;
            }
            org.eclipse.jgit.dircache.DirCache cache =
                    new org.eclipse.jgit.api.AddCommand(repo).addFilepattern(".").call();
            org.eclipse.jgit.lib.ObjectId treeId;
            try (org.eclipse.jgit.lib.ObjectInserter ins = repo.newObjectInserter()) {
                treeId = cache.writeTree(ins);
                ins.flush();
            }
            org.eclipse.jgit.lib.CommitBuilder builder = new org.eclipse.jgit.lib.CommitBuilder();
            builder.setTreeId(treeId);
            builder.setParentId(tip);
            builder.setAuthor(WHO);
            builder.setCommitter(WHO);
            builder.setMessage("test commit");
            org.eclipse.jgit.lib.ObjectId commitId;
            try (org.eclipse.jgit.lib.ObjectInserter ins = repo.newObjectInserter()) {
                commitId = ins.insert(builder);
                ins.flush();
            }
            org.eclipse.jgit.lib.RefUpdate update = repo.updateRef(refName);
            update.setExpectedOldObjectId(tip);
            update.setNewObjectId(commitId);
            update.setForceUpdate(false);
            update.setRefLogMessage("test", false);
            update.update();
            return commitId.getName();
        } catch (Exception e) {
            return null;
        } finally {
            if (tempIndex != null) {
                tempIndex.delete();
            }
        }
    }
}
