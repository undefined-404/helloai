package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Ref;
import org.junit.jupiter.api.AfterEach;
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
 * 平台侧远端读写单测（`GT-12A` / `GT-12B`）。
 *
 * <h2>为什么用<b>两个真本地仓库</b>而不是 mock JGit</h2>
 * <p>本类要钉住的核心事实是「<b>非快进 push 不抛异常</b>」（`GT-0` ⑥ 实测）——那是 JGit 与
 * git 协议的<b>真实行为</b>。mock 掉 {@code PushCommand} 就等于把「不抛异常」这件事也 mock 了，
 * 结论变成「我的 mock 不抛异常」，与 JGit 到底抛不抛毫无关系。故用「本地 bare 仓当远端 +
 * 两个工作区」构造真分叉，让 JGit 走真的 transport 层。</p>
 *
 * <h2>反例的形状（判据 35）</h2>
 * <p>最关键的用例是 {@link Publish#nonFastForwardIsRejectedNotThrown}：它<b>先让远端前进</b>
 * 再造一次非快进的推送，断言「返回 {@code ok=false}」。若把实现改回
 * {@code try { push() } catch (Exception e) { 记一条日志 }}，该用例会失败——
 * 因为它断言的是「被判定为失败」，而那个写法会让它「看起来成功」。这正是它存在的意义：
 * <b>反例必须落在你要禁的那条路径上</b>，不能只测「正常快进能推上去」。</p>
 */
@DisplayName("平台侧远端读写（GT-12A / GT-12B）")
class GitRemoteGatewayTest {

    @TempDir
    Path tempDir;

    /** 远端 bare 仓（模拟 origin）。 */
    private Path remoteBare;
    /** 平台工作区（clone 自 bare）。 */
    private Path platformRepo;
    private GitRemoteGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        remoteBare = tempDir.resolve("remote.git");
        platformRepo = tempDir.resolve("platform");

        // 1) 建 bare 远端
        try (Git bare = Git.init().setBare(true).setDirectory(remoteBare.toFile()).call()) {
            // 仅供创建，随后关闭
            assertThat(bare.getRepository().isBare()).isTrue();
        }
        // 2) 用一个种子工作区往 bare 推一个初始提交（bare 仓初始无分支，clone 会空）
        Path seed = tempDir.resolve("seed");
        try (Git seedGit = Git.init().setDirectory(seed.toFile()).call()) {
            writeFile(seed.resolve("README.md"), "init\n");
            seedGit.add().addFilepattern(".").call();
            seedGit.commit().setMessage("init").setAuthor("t", "t@local").call();
            seedGit.push()
                    .setRemote(remoteBare.toUri().toString())
                    .setPushAll()
                    .call();
        }
        // 3) 平台工作区 clone 自 bare
        try (Git cloned = Git.cloneRepository()
                .setURI(remoteBare.toUri().toString())
                .setDirectory(platformRepo.toFile())
                .call()) {
            assertThat(Files.isDirectory(platformRepo.resolve(".git"))).isTrue();
        }
        // 4) 网关：空凭证表（本地 bare 无需认证）
        GitProperties properties = new GitProperties();
        properties.setCredentials(List.of());
        gateway = new GitRemoteGateway(properties, new GitCredentialsProvider(properties));
        this.properties = properties;
    }

    /** {@code setUp} 里那份配置（供嵌套类构造其它协作者，保证「git.enabled + 空凭证」同源）。 */
    private GitProperties properties;

    private GitProperties gitPropertiesOf() {
        GitProperties copy = new GitProperties();
        // ★必须显式开：GitMergeCoordinator 第一道闸就是 `enabled=false ⇒ 直接返回 FAILED`，
        //   漏了这一行，下面的「不取回时 SOURCE_MISSING」会变成「git 未启用」，用例照样红，
        //   但红的原因跟它要证明的事毫无关系（归因方向错，比不写更坏）
        copy.setEnabled(true);
        copy.setCredentials(List.of());
        return copy;
    }

    @AfterEach
    void tearDown() {
        // TempDir 自动清理；此处不额外动作（避免与 JUnit 的生命周期打架）
    }

    private static void writeFile(Path path, String content) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    /** 在给定工作区里提交一个改动到指定分支（本地引用即可，不推）。 */
    private static void commitOn(Path repoDir, String branch, String file, String content,
                                 String message) throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            git.checkout().setCreateBranch(true).setName(branch).setForced(true).call();
            writeFile(repoDir.resolve(file), content);
            git.add().addFilepattern(".").call();
            git.commit().setMessage(message).setAuthor("t", "t@local").call();
        }
    }

    /** 建一条 {@code helloai/t1} 本地分支并提交一个改动（不推）。 */
    private void seedTaskBranch(String file, String content) throws Exception {
        commitOn(platformRepo, "helloai/t1", file, content, "task work");
    }

    // ------------------------------------------------------------------ A 前进

    @Nested
    @DisplayName("GT-12A 前进")
    class FetchAndForward {

        @Test
        @DisplayName("fetch 拿到远端分支清单（含远端新建的分支）")
        void fetchListsRemoteBranches() throws Exception {
            // 远端出现一条平台从未见过的新分支（模拟外部 agent 直推）
            Path other = tempDir.resolve("other");
            try (Git cloned = Git.cloneRepository()
                    .setURI(remoteBare.toUri().toString())
                    .setDirectory(other.toFile()).call()) {
                assertThat(cloned.getRepository()).isNotNull();
            }
            commitOn(other, "helloai/t9", "a.txt", "x\n", "extern");
            try (Git git = Git.open(other.toFile())) {
                git.push().setRemote(remoteBare.toUri().toString())
                        .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                                "refs/heads/helloai/t9:refs/heads/helloai/t9"))
                        .call();
            }

            GitRemoteGateway.FetchResult result = gateway.fetchInto(platformRepo);

            assertThat(result.ok()).as("fetch 失败原因: %s", result.message()).isTrue();
            // 关键：这条分支在本地是「从未 fetch 之前根本不存在」的，靠 ls-remote 缓存拿不到
            assertThat(result.remoteRefs()).containsKey("helloai/t9");
        }

        @Test
        @DisplayName("脏工作区判为 true（不能自动 stash）")
        void dirtyWorktreeIsDetected() throws Exception {
            writeFile(platformRepo.resolve("dirty.txt"), "uncommitted\n");

            assertThat(gateway.hasUncommittedChanges(platformRepo)).isTrue();
        }

        @Test
        @DisplayName("干净工作区判为 false")
        void cleanWorktreeIsDetected() throws Exception {
            assertThat(gateway.hasUncommittedChanges(platformRepo)).isFalse();
        }

        @Test
        @DisplayName("打不开仓库时保守判为脏（宁可阻塞也不要误前进）")
        void unreadableRepoIsTreatedAsDirty() {
            assertThat(gateway.hasUncommittedChanges(tempDir.resolve("does-not-exist"))).isTrue();
        }

        @Test
        @DisplayName("快进成功：工作区 HEAD 前进到远端提交")
        void fastForwardMovesHead() throws Exception {
            Path other = tempDir.resolve("other2");
            try (Git cloned = Git.cloneRepository()
                    .setURI(remoteBare.toUri().toString())
                    .setDirectory(other.toFile()).call()) {
                assertThat(cloned.getRepository()).isNotNull();
            }
            // 远端把 helloai/t1 从 init 前进一格
            commitOn(other, "helloai/t1", "f.txt", "remote-change\n", "remote work");
            try (Git git = Git.open(other.toFile())) {
                git.push().setRemote(remoteBare.toUri().toString())
                        .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                                "refs/heads/helloai/t1:refs/heads/helloai/t1"))
                        .call();
            }
            // ★平台工作区<b>不做任何本地提交</b>，HEAD 仍在 init 上；
            // 远端 helloai/t1 = init + 1 ⇒ 从 init 出发就是纯快进。
            // （此处若再在本地 helloai/t1 上提交，两边会从 init 分叉，那就<b>不该</b>快进——
            //   见 mergeCommitIsRejected 的对照构造）
            gateway.fetchInto(platformRepo);

            GitRemoteGateway.PublishResult result = gateway.fastForwardTo(platformRepo, "helloai/t1");

            assertThat(result.ok()).as("前进失败原因: %s", result.message()).isTrue();
            assertThat(result.status()).isEqualTo(GitRemoteGateway.PublishStatus.PUBLISHED);
            // 前进后 HEAD 必须真的落在远端那个提交上（不只看返回值）
            try (Git git = Git.open(platformRepo.toFile())) {
                assertThat(git.getRepository().resolve("HEAD"))
                        .isEqualTo(git.getRepository().resolve("refs/remotes/origin/helloai/t1"));
            }
        }

        @Test
        @DisplayName("★前进不得移动 master（写者切分：master 归人，平台永不写）")
        void forwardNeverMovesMaster() throws Exception {
            Path other = tempDir.resolve("other-master");
            try (Git cloned = Git.cloneRepository()
                    .setURI(remoteBare.toUri().toString())
                    .setDirectory(other.toFile()).call()) {
                assertThat(cloned.getRepository()).isNotNull();
            }
            commitOn(other, "helloai/t1", "f.txt", "remote-change\n", "remote work");
            try (Git git = Git.open(other.toFile())) {
                git.push().setRemote(remoteBare.toUri().toString())
                        .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                                "refs/heads/helloai/t1:refs/heads/helloai/t1"))
                        .call();
            }
            gateway.fetchInto(platformRepo);

            String masterBefore;
            try (Git git = Git.open(platformRepo.toFile())) {
                masterBefore = git.getRepository().resolve("refs/heads/master").getName();
                // 夹具前提：平台工作区此刻确实停在 master 上
                assertThat(git.getRepository().getBranch()).isEqualTo("master");
            }

            GitRemoteGateway.PublishResult result = gateway.fastForwardTo(platformRepo, "helloai/t1");
            assertThat(result.ok()).as("前进失败原因: %s", result.message()).isTrue();

            try (Git git = Git.open(platformRepo.toFile())) {
                var repo = git.getRepository();
                // ★①master 一位都不能动：它归人，平台推进它等于「顺手改了人家的主干」
                assertThat(repo.resolve("refs/heads/master").getName())
                        .as("平台把 master 推进了 —— 违反「master 归人，平台永不写」")
                        .isEqualTo(masterBefore);
                // ★②真正该动的是任务分支 ref（原先它纹丝不动，于是 reviewer 仍看旧代码）
                assertThat(repo.resolve("refs/heads/helloai/t1"))
                        .as("任务分支 ref 没有前进：调用方回读拿到旧值，reviewer 会判「这条没做」")
                        .isEqualTo(repo.resolve("refs/remotes/origin/helloai/t1"));
                // ③工作区已切到任务分支（这是 GT-12A 的目的：让沙箱/审计看到新代码）
                assertThat(repo.getBranch()).isEqualTo("helloai/t1");
            }
        }

        @Test
        @DisplayName("远端不存在该分支 ⇒ 明确报 REJECTED_REMOTE_REF_MISSING，不静默")
        void missingRemoteBranchIsReported() throws Exception {
            gateway.fetchInto(platformRepo);

            GitRemoteGateway.PublishResult result = gateway.fastForwardTo(platformRepo, "helloai/t404");

            assertThat(result.ok()).isFalse();
            assertThat(result.status()).isEqualTo(GitRemoteGateway.PublishStatus.REJECTED_REMOTE_REF_MISSING);
        }

        @Test
        @DisplayName("会产生合并提交的形态被拒（平台工作区不是合并点）")
        void mergeCommitIsRejected() throws Exception {
            // 远端分支有了提交
            Path other = tempDir.resolve("other3");
            try (Git cloned = Git.cloneRepository()
                    .setURI(remoteBare.toUri().toString())
                    .setDirectory(other.toFile()).call()) {
                assertThat(cloned.getRepository()).isNotNull();
            }
            commitOn(other, "helloai/t1", "remote.txt", "r\n", "remote side");
            try (Git git = Git.open(other.toFile())) {
                git.push().setRemote(remoteBare.toUri().toString())
                        .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                                "refs/heads/helloai/t1:refs/heads/helloai/t1"))
                        .call();
            }
            // 本地 helloai/t1 从 master 分出并有独立提交 ⇒ 与远端真分叉
            commitOn(platformRepo, "helloai/t1", "local.txt", "l\n", "local side");
            gateway.fetchInto(platformRepo);

            GitRemoteGateway.PublishResult result = gateway.fastForwardTo(platformRepo, "helloai/t1");

            // 真分叉下 FF_ONLY 不可能成功 ⇒ 必须被判失败，而不是产生一个 merge commit
            assertThat(result.ok()).as("真分叉竟被当成成功: %s", result.message()).isFalse();
            assertThat(result.status()).isIn(
                    GitRemoteGateway.PublishStatus.REJECTED_NON_FAST_FORWARD,
                    GitRemoteGateway.PublishStatus.REJECTED_OTHER);
        }
    }

    // ------------------------------------------------------------------ 生产 clone 形态

    /**
     * 用<b>生产 clone 形态</b>（{@code setCloneAllBranches(false)} + {@code setBranch} + depth）
     * 复现远端 → 平台的取回链路（`GT-9`）。
     *
     * <h2>★为什么必须单独一组，而不是复用上面的夹具</h2>
     * <p>上面的 {@code setUp} 用的是<b>全量 clone</b>（没给 {@code setCloneAllBranches(false)}），
     * 生成的 fetch refspec 是 {@code +refs/heads/*:refs/remotes/origin/*}，于是
     * {@code fetchInto} 什么都不配也能把任意远端分支取进来——<b>缺陷被夹具掩掉了</b>。</p>
     * <p>而生产是 {@code --single-branch}：refspec 只有
     * {@code +refs/heads/master:refs/remotes/origin/master} 一条。此时 {@code fetchInto}
     * 若不显式给 refspec，平台自己的任务分支与 agent 的执行者分支<b>一个都进不来</b>。
     * 这条差异在旧夹具下表现为「一切正常」，在真机上表现为
     * 「{@code fastForwardTo} 恒报远端不存在该分支」+「合并恒报执行方未提交」——
     * 两个结论都与事实相反，且不抛异常。</p>
     * <p><b>这正是「夹具与生产形态不一致 ⇒ 全绿」这一类假绿</b>（判据 32 的邻近形态：
     * 断言没错，但被测的那条路径压根没被走成生产那样）。</p>
     */
    @Nested
    @DisplayName("生产 clone 形态（single-branch + depth）")
    class SingleBranchCloneShape {

        /** 按 {@code GitRepoProvisioner#clone} 的口径 clone 一个平台工作区。 */
        private Path cloneLikeProduction(Path dest, String branch) throws Exception {
            try (Git ignored = Git.cloneRepository()
                    .setURI(remoteBare.toUri().toString())
                    .setDirectory(dest.toFile())
                    .setCloneAllBranches(false)
                    .setCloneSubmodules(false)
                    .setBranch(branch)
                    .setDepth(1)
                    .call()) {
                // 只为建立仓库
            }
            return dest;
        }

        /** 让远端出现一条新分支（模拟外部 agent 自己 push 上去）。 */
        private void pushNewBranchToRemote(String branch, String file, String content) throws Exception {
            Path other = Files.createTempDirectory(tempDir, "ext");
            try (Git cloned = Git.cloneRepository()
                    .setURI(remoteBare.toUri().toString())
                    .setDirectory(other.toFile()).call()) {
                assertThat(cloned.getRepository()).isNotNull();
            }
            commitOn(other, branch, file, content, "external work");
            try (Git git = Git.open(other.toFile())) {
                git.push().setRemote(remoteBare.toUri().toString())
                        .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                                "refs/heads/" + branch + ":refs/heads/" + branch))
                        .call();
            }
        }

        @Test
        @DisplayName("★单分支 clone 下：fetchInto 仍能拿到远端新建的分支")
        void fetchIntoSeesNewRemoteBranchUnderSingleBranchClone() throws Exception {
            Path prodRepo = cloneLikeProduction(tempDir.resolve("prod1"), "master");
            // 前提确认：这份 clone 确实只取了 master 那一条（浅 + 单分支）
            try (Git git = Git.open(prodRepo.toFile())) {
                // ★实测订正：JGit 的 `setCloneAllBranches(false)` **不会**把 refspec 收窄成
                //   `+refs/heads/master:...`（git CLI 的 `--single-branch` 才会），它仍写
                //   `+refs/heads/*:refs/remotes/origin/*`。故「refspec 只有一条」这个前提本身
                //   不成立——真正决定「取哪一条」的是 clone 时的 branch + depth，而不是 refspec。
                //   这条差异值得记：照 git CLI 的直觉去推断 JGit 行为会得出错误结论。
                assertThat(git.getRepository().getConfig()
                        .getStringList("remote", "origin", "fetch"))
                        .as("JGit 单分支 clone 仍写通配 refspec")
                        .hasSize(1);
                assertThat(git.getRepository().getBranch()).isEqualTo("master");
            }
            pushNewBranchToRemote("helloai/t7-s7-a1", "agent.txt", "agent\n");

            GitRemoteGateway.FetchResult result = gateway.fetchInto(prodRepo);

            assertThat(result.ok()).as("fetch 失败原因: %s", result.message()).isTrue();
            // 显式 refspec 的意义就在这里体现：即便将来某条 clone 路径真的收窄了 refspec
            // （或调用方换用 CLI 形态克隆），这里的取回结果也不依赖配置默认值
            assertThat(result.remoteRefs())
                    .as("远端新分支必须进得来，否则 fastForwardTo 恒报「远端不存在该分支」")
                    .containsKey("helloai/t7-s7-a1");
        }

        @Test
        @DisplayName("★fetchBranch：把远端执行者分支落到本地 refs/heads（合并读的就是它）")
        void fetchBranchCreatesLocalRef() throws Exception {
            Path prodRepo = cloneLikeProduction(tempDir.resolve("prod2"), "master");
            pushNewBranchToRemote("helloai/t8-s1-a1", "agent.txt", "agent\n");

            GitRemoteGateway.BranchFetchResult result =
                    gateway.fetchBranch(prodRepo, "helloai/t8-s1-a1");

            assertThat(result.ok()).as("取回失败原因: %s", result.message()).isTrue();
            assertThat(result.status()).isEqualTo(GitRemoteGateway.BranchFetchStatus.FETCHED);
            // ★断言落在「本地 refs/heads 真的有了」这件事上，而不是只看返回值：
            //   doMerge 读的就是 refs/heads，只建 refs/remotes 的话它仍然 SOURCE_MISSING
            try (Git git = Git.open(prodRepo.toFile())) {
                assertThat(git.getRepository().exactRef("refs/heads/helloai/t8-s1-a1"))
                        .as("合并读 refs/heads，缺它 doMerge 必然报「执行方未提交」")
                        .isNotNull();
                assertThat(git.getRepository().exactRef("refs/heads/helloai/t8-s1-a1").getObjectId().getName())
                        .isEqualTo(result.sha());
            }
        }

        @Test
        @DisplayName("★fetchBranch 不覆盖本地已有分支（平台自己写的提交不能被远端盖掉）")
        void fetchBranchNeverOverwritesLocal() throws Exception {
            Path prodRepo = cloneLikeProduction(tempDir.resolve("prod3"), "master");
            // 平台自己在本仓提交（内部 LLM 路径：ExecutorCommitService 直接写本仓）
            commitOn(prodRepo, "helloai/t9-s1-a1", "platform.txt", "p\n", "platform commit");
            String platformSha;
            try (Git git = Git.open(prodRepo.toFile())) {
                platformSha = git.getRepository().exactRef("refs/heads/helloai/t9-s1-a1")
                        .getObjectId().getName();
            }
            // 远端也有一条同名分支（不同内容）
            pushNewBranchToRemote("helloai/t9-s1-a1", "remote.txt", "r\n");

            GitRemoteGateway.BranchFetchResult result =
                    gateway.fetchBranch(prodRepo, "helloai/t9-s1-a1");

            assertThat(result.ok()).isTrue();
            assertThat(result.status()).as("本地已有 ⇒ 不许覆盖")
                    .isEqualTo(GitRemoteGateway.BranchFetchStatus.ALREADY_LOCAL);
            assertThat(result.sha()).isEqualTo(platformSha);
            try (Git git = Git.open(prodRepo.toFile())) {
                assertThat(git.getRepository().exactRef("refs/heads/helloai/t9-s1-a1")
                        .getObjectId().getName())
                        .as("★平台刚写的提交被远端覆盖 = 静默丢产物")
                        .isEqualTo(platformSha);
            }
        }

        @Test
        @DisplayName("★fetchBranchForReviewFromRemote 从载荷 repoUrl 取，不依赖 exec 本地镜像 origin")
        void fetchBranchForReviewFromExplicitRemote() throws Exception {
            // 本地镜像（模拟 exec clone 的 origin：只有 base）
            Path mirror = tempDir.resolve("mirror.git");
            try (Git ignored = Git.init().setBare(true).setDirectory(mirror.toFile()).call()) {
                // init
            }
            try (Git git = Git.open(platformRepo.toFile())) {
                git.push().setRemote(mirror.toUri().toString())
                        .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                                "refs/heads/master:refs/heads/master")).call();
            }
            Path execLike = tempDir.resolve("execLike");
            try (Git ignored = Git.cloneRepository()
                    .setURI(mirror.toUri().toString())
                    .setDirectory(execLike.toFile()).call()) {
                // clone from mirror
            }
            pushNewBranchToRemote("helloai/t12-s1-a1", "agent.txt", "agent\n");

            GitRemoteGateway.BranchFetchResult result = gateway.fetchBranchForReviewFromRemote(
                    execLike, remoteBare.toUri().toString(), "helloai/t12-s1-a1");

            assertThat(result.ok()).as("取回失败原因: %s", result.message()).isTrue();
            assertThat(result.status()).isEqualTo(GitRemoteGateway.BranchFetchStatus.FETCHED);
            try (Git git = Git.open(execLike.toFile())) {
                assertThat(git.getRepository().exactRef("refs/heads/helloai/t12-s1-a1")
                        .getObjectId().getName())
                        .as("必须从显式远端取，不能停在本地镜像的 base")
                        .isEqualTo(result.sha());
            }
        }

        @Test
        @DisplayName("★fetchBranchForReview 覆盖本地占位分支（外部 agent review 副本）")
        void fetchBranchForReviewOverwritesLocalPlaceholder() throws Exception {
            Path prodRepo = cloneLikeProduction(tempDir.resolve("prod9"), "master");
            // 派发时平台在 exec clone 里落的占位分支（base），不是执行方提交
            commitOn(prodRepo, "helloai/t11-s1-a1", "placeholder.txt", "p\n", "placeholder");
            // 远端才是外部 agent push 的真实提交
            pushNewBranchToRemote("helloai/t11-s1-a1", "agent.txt", "agent\n");

            GitRemoteGateway.BranchFetchResult result =
                    gateway.fetchBranchForReview(prodRepo, "helloai/t11-s1-a1");

            assertThat(result.ok()).as("取回失败原因: %s", result.message()).isTrue();
            assertThat(result.status()).isEqualTo(GitRemoteGateway.BranchFetchStatus.FETCHED);
            try (Git git = Git.open(prodRepo.toFile())) {
                assertThat(git.getRepository().exactRef("refs/heads/helloai/t11-s1-a1")
                        .getObjectId().getName())
                        .as("review 副本必须指向远端提交，不能停在占位 base")
                        .isEqualTo(result.sha());
            }
        }

        @Test
        @DisplayName("fetchBranch：远端确实没有该分支 ⇒ REMOTE_ABSENT（不猜别的分支、不误记为合并出错）")
        void fetchBranchReportsAbsentBranch() throws Exception {
            Path prodRepo = cloneLikeProduction(tempDir.resolve("prod4"), "master");

            GitRemoteGateway.BranchFetchResult result =
                    gateway.fetchBranch(prodRepo, "helloai/t999-s1-a1");

            assertThat(result.ok()).isFalse();
            // ★档位必须是 REMOTE_ABSENT 而不是笼统的 FAILED：调用方据此把
            //   「执行方没提交」记成 NOTHING_TO_SYNC（正常空转、不挂人工介入），
            //   而「取回失败」才记 MERGE_FAILED + 人工介入。两者处置完全相反。
            //   上一版靠 message.contains(...) 判定，而远端缺 ref 时 JGit 抛的是
            //   TransportException（文案不同）⇒ 判定永不命中 ⇒ 空转被记成合并出错。
            assertThat(result.status())
                    .as("远端缺 ref 必须单独成档，实际 message=%s", result.message())
                    .isEqualTo(GitRemoteGateway.BranchFetchStatus.REMOTE_ABSENT);
            assertThat(result.remoteAbsent()).isTrue();
        }

        @Test
        @DisplayName("★取回后 doMerge 能找到分支（端到端：这正是外部 agent 路径缺的那一环）")
        void mergeSeesBranchAfterFetch() throws Exception {
            Path prodRepo = cloneLikeProduction(tempDir.resolve("prod5"), "master");
            pushNewBranchToRemote("helloai/t10-s1-a1", "agent.txt", "agent\n");

            // 不取回时：合并必然报「执行方没提交」（与事实相反）
            GitMergeCoordinator coordinator = new GitMergeCoordinator(gitPropertiesOf());
            GitMergeCoordinator.Result before = coordinator.mergeExecutorIntoTask(
                    prodRepo, "helloai/t10-s1-a1", "helloai/t10", 10L);
            assertThat(before.status())
                    .as("★这就是缺口的现场：报告说「执行方没提交」，而它其实提交了")
                    .isEqualTo(GitMergeCoordinator.Status.SOURCE_MISSING);

            // 取回之后：同一调用能真的合上
            assertThat(gateway.fetchBranch(prodRepo, "helloai/t10-s1-a1").ok()).isTrue();
            GitMergeCoordinator.Result after = coordinator.mergeExecutorIntoTask(
                    prodRepo, "helloai/t10-s1-a1", "helloai/t10", 10L);
            assertThat(after.ok()).as("取回后应能合并，实际: status=%s msg=%s",
                    after.status(), after.message()).isTrue();
        }
    }

    // ------------------------------------------------------------------ B 发布

    @Nested
    @DisplayName("GT-12B 发布")
    class Publish {

        /** 让远端出现一条新分支（模拟外部 agent 自己 push 上去）。 */
        private void pushNewBranchToRemote(String branch, String file, String content) throws Exception {
            Path other = Files.createTempDirectory(tempDir, "ext-cleanup");
            try (Git cloned = Git.cloneRepository()
                    .setURI(remoteBare.toUri().toString())
                    .setDirectory(other.toFile()).call()) {
                assertThat(cloned.getRepository()).isNotNull();
            }
            commitOn(other, branch, file, content, "executor work");
            try (Git git = Git.open(other.toFile())) {
                git.push().setRemote(remoteBare.toUri().toString())
                        .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                                "refs/heads/" + branch + ":refs/heads/" + branch))
                        .call();
            }
        }

        @Test
        @DisplayName("首次发布成功（远端原无该 ref）")
        void firstPublishSucceeds() throws Exception {
            seedTaskBranch("work.txt", "done\n");

            GitRemoteGateway.PublishResult result = gateway.publish(platformRepo, "helloai/t1");

            assertThat(result.ok()).as("发布失败原因: %s", result.message()).isTrue();
            assertThat(result.status()).isEqualTo(GitRemoteGateway.PublishStatus.PUBLISHED);
        }

        @Test
        @DisplayName("幂等重投：远端已是最新 ⇒ 算成功（UP_TO_DATE 不是失败）")
        void republishIsUpToDateNotFailure() throws Exception {
            seedTaskBranch("work.txt", "done\n");
            assertThat(gateway.publish(platformRepo, "helloai/t1").ok()).isTrue();

            // 再发一次：远端已指向同一提交。若把 UP_TO_DATE 当失败，重试会永远失败
            GitRemoteGateway.PublishResult again = gateway.publish(platformRepo, "helloai/t1");

            assertThat(again.ok()).as("幂等重投被判失败: %s", again.message()).isTrue();
            assertThat(again.status()).isEqualTo(GitRemoteGateway.PublishStatus.UP_TO_DATE);
        }

        /**
         * ★本类最重要的一条（`GT-0` ⑥ 的回归护栏）。
         *
         * <p>构造「远端已前进、本地未跟上」的真分叉，然后发布。JGit 在
         * {@code setForceUpdate(false)} 下<b>不抛异常</b>，只有逐条判
         * {@link org.eclipse.jgit.transport.RemoteRefUpdate#getStatus()} 才能看到
         * {@code REJECTED_NONFASTFORWARD}。若实现写成 {@code try/catch} 判失败，本用例会红。</p>
         */
        @Test
        @DisplayName("★非快进被拒（不抛异常，必须逐条判 status 才看得见）")
        void nonFastForwardIsRejectedNotThrown() throws Exception {
            // 1) 平台先推上去一版
            seedTaskBranch("base.txt", "v1\n");
            assertThat(gateway.publish(platformRepo, "helloai/t1").ok()).isTrue();

            // 2) 别人在远端把同一分支推进一格
            Path other = tempDir.resolve("publisher2");
            // ★clone 默认只取默认分支 ⇒ 必须显式 clone 到 helloai/t1，
            // 否则 findRef("helloai/t1") 为 null（第一版就踩了这个，报「Expecting actual not to be null」）
            try (Git cloned = Git.cloneRepository()
                    .setURI(remoteBare.toUri().toString())
                    .setDirectory(other.toFile())
                    .setBranch("helloai/t1")
                    .call()) {
                assertThat(cloned.getRepository().findRef("refs/heads/helloai/t1")).isNotNull();
            }
            try (Git git = Git.open(other.toFile())) {
                git.checkout().setName("helloai/t1").call();
                writeFile(other.resolve("other.txt"), "other\n");
                git.add().addFilepattern(".").call();
                git.commit().setMessage("other side").setAuthor("o", "o@local").call();
                git.push().setRemote(remoteBare.toUri().toString())
                        .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                                "refs/heads/helloai/t1:refs/heads/helloai/t1"))
                        .call();
            }

            // 3) 平台在<b>旧基线</b>上再提交一次（此时与远端真分叉）
            try (Git git = Git.open(platformRepo.toFile())) {
                git.checkout().setName("helloai/t1").call();
                writeFile(platformRepo.resolve("mine.txt"), "mine\n");
                git.add().addFilepattern(".").call();
                git.commit().setMessage("my side").setAuthor("m", "m@local").call();
            }

            // 4) 发布：必须被判失败
            GitRemoteGateway.PublishResult result = gateway.publish(platformRepo, "helloai/t1");

            assertThat(result.ok())
                    .as("★非快进竟被判成功——这正是 GT-0 ⑥ 那个静默失败陷阱（远端一点没动）: %s",
                            result.message())
                    .isFalse();
            assertThat(result.status())
                    .isEqualTo(GitRemoteGateway.PublishStatus.REJECTED_NON_FAST_FORWARD);
            // 失败原因必须可读，不能是空串（JGit 非快进时 msg 为空，故文案由我们拼）
            assertThat(result.message()).isNotBlank().contains("非快进");
        }

        @Test
        @DisplayName("越权 ref（master）在发出任何 IO 之前就被拒")
        void masterIsRejectedBeforeIo() throws Exception {
            try (Git git = Git.open(platformRepo.toFile())) {
                writeFile(platformRepo.resolve("m.txt"), "m\n");
                git.add().addFilepattern(".").call();
                git.commit().setMessage("on master").setAuthor("m", "m@local").call();
            }

            GitRemoteGateway.PublishResult result = gateway.publish(platformRepo, "master");

            assertThat(result.ok()).isFalse();
            assertThat(result.status()).isEqualTo(GitRemoteGateway.PublishStatus.REJECTED_NOT_ALLOWED_NAMESPACE);
        }

        @Test
        @DisplayName("本地无该分支 ⇒ 明确失败，不静默成功")
        void missingLocalBranchFails() throws Exception {
            GitRemoteGateway.PublishResult result = gateway.publish(platformRepo, "helloai/t777");

            assertThat(result.ok()).isFalse();
            assertThat(result.message()).contains("本地不存在分支");
        }

        @Test
        @DisplayName("清理：只允许删除执行者分支，任务分支与主干在任何 IO 前拒绝")
        void deleteRefusesNonExecutorRefs() throws Exception {
            GitRemoteGateway.DeleteBranchResult task =
                    gateway.deleteRemoteBranch(platformRepo, "helloai/t1");
            GitRemoteGateway.DeleteBranchResult master =
                    gateway.deleteRemoteBranch(platformRepo, "master");

            assertThat(task.ok()).isFalse();
            assertThat(task.status()).isEqualTo(GitRemoteGateway.DeleteBranchStatus.REJECTED_NOT_ALLOWED);
            assertThat(master.ok()).isFalse();
            assertThat(master.status()).isEqualTo(GitRemoteGateway.DeleteBranchStatus.REJECTED_NOT_ALLOWED);
        }

        @Test
        @DisplayName("清理：已合入的执行者分支可删，重复删按幂等成功，任务分支仍保留历史")
        void deleteMergedExecutorBranchIsIdempotentAndKeepsTaskHistory() throws Exception {
            pushNewBranchToRemote("helloai/t9-s1-a1", "executor.txt", "executor work\n");
            GitRemoteGateway.FetchResult before = gateway.fetchInto(platformRepo);
            assertThat(before.remoteRefs()).containsKey("helloai/t9-s1-a1");
            String executorSha = before.remoteRefs().get("helloai/t9-s1-a1");

            GitRemoteGateway.DeleteBranchResult first =
                    gateway.deleteRemoteBranch(platformRepo, "helloai/t9-s1-a1");
            GitRemoteGateway.DeleteBranchResult second =
                    gateway.deleteRemoteBranch(platformRepo, "helloai/t9-s1-a1");

            assertThat(first.ok()).as(first.message()).isTrue();
            assertThat(first.status()).isEqualTo(GitRemoteGateway.DeleteBranchStatus.DELETED);
            assertThat(first.sha()).isEqualTo(executorSha);
            assertThat(second.ok()).isTrue();
            assertThat(second.status()).isEqualTo(GitRemoteGateway.DeleteBranchStatus.REMOTE_ABSENT);
            GitRemoteGateway.FetchResult after = gateway.fetchInto(platformRepo);
            assertThat(after.remoteRefs()).doesNotContainKey("helloai/t9-s1-a1");
            // 删除分支 ref 不会删除提交对象：仍可按 SHA 取出执行者提交，审计证据可追溯
            try (Git git = Git.open(platformRepo.toFile())) {
                assertThat(git.getRepository().getObjectDatabase().has(org.eclipse.jgit.lib.ObjectId.fromString(executorSha)))
                        .isTrue();
            }
        }

        @Test
        @DisplayName("归档：先推归档 tag 再删分支，tag 与原执行者提交指向同一 SHA")
        void archiveTagThenDeleteKeepsRejectedEvidence() throws Exception {
            pushNewBranchToRemote("helloai/t9-s2-a1", "rejected.txt", "rejected work\n");
            GitRemoteGateway.FetchResult before = gateway.fetchInto(platformRepo);
            String executorSha = before.remoteRefs().get("helloai/t9-s2-a1");
            String tag = BranchNaming.archiveTag("helloai/t9-s2-a1");

            GitRemoteGateway.ArchiveTagResult archived =
                    gateway.pushArchiveTag(platformRepo, tag, executorSha, null);
            assertThat(archived.ok()).as(archived.message()).isTrue();
            GitRemoteGateway.ArchiveTagResult again =
                    gateway.pushArchiveTag(platformRepo, tag, executorSha, null);
            assertThat(again.ok()).as(again.message()).isTrue();
            GitRemoteGateway.DeleteBranchResult deleted =
                    gateway.deleteRemoteBranch(platformRepo, "helloai/t9-s2-a1");
            assertThat(deleted.ok()).as(deleted.message()).isTrue();

            try (Git bare = Git.open(remoteBare.toFile())) {
                Ref tagRef = bare.getRepository().findRef("refs/tags/" + tag);
                assertThat(tagRef).isNotNull();
                assertThat(tagRef.getObjectId().getName()).isEqualTo(executorSha);
                assertThat(bare.getRepository().findRef("refs/heads/helloai/t9-s2-a1")).isNull();
            }
        }

        @Test
        @DisplayName("永不使用强推（静态判据：源码不出现 setForceUpdate(true)）")
        void neverForcesUpdate() throws Exception {
            // 读源码断言，而不是读运行时——这是「以后有人为了让它别再失败而顺手打开强推」的护栏。
            // ★路径不能写相对路径：surefire 的 workdir 是模块目录，而 IDE / console launcher
            // 是仓库根，两边不同 ⇒ 相对路径会「文件不存在」。故向上找到含 helloai-core 的祖先。
            Path source = locateSource("helloai-core/src/main/java/com/helloai/core/agent/runtime/git/GitRemoteGateway.java");
            assertThat(source).exists();
            String text = Files.readString(source);
            // ★只看「非注释行」：源码注释里刻意写了 setForceUpdate(true) 作为反例说明
            //   （「强推会先破坏再检查」那段），若直接全文字串匹配会命中注释 ⇒ 假红。
            //   这是判据「严格子串判据容得下格式噪声，但要留放大链视野」的同型坑：
            //   要禁的是「被执行的强推」，不是「被提及的强推」。
            String code = stripComments(text);
            assertThat(code)
                    .as("源码里出现了真正会被执行的 setForceUpdate(true)（强推会先破坏再检查）")
                    .doesNotContain("setForceUpdate(true)");
            // 正例：显式写了 false（而不是依赖默认值），这样评审时一眼能看见
            assertThat(code).contains("setForceUpdate(false)");
        }

        /**
         * 去掉 {@code //} 行注释与 {@code /* *}{@code /} 块注释，只留代码。
         *
         * <p>刻意用简易实现而非引入 parser：本判据只需区分「这行是不是注释」，
         * 而本文件不含字符串里藏 {@code //} 的写法（已人工确认）。若将来出现，
         * 这条简易实现会偏保守（多剥），不会偏宽松（漏判）。</p>
         */
        private static String stripComments(String text) {
            String withoutBlock = text.replaceAll("(?s)/\\*.*?\\*/", "");
            return withoutBlock.lines()
                    .map(line -> {
                        int idx = line.indexOf("//");
                        return idx < 0 ? line : line.substring(0, idx);
                    })
                    .reduce(new StringBuilder(), (acc, line) -> acc.append(line).append('\n'),
                            StringBuilder::append)
                    .toString();
        }

        /** 从当前工作目录向上找仓库根（含 {@code .git} 的那一层），再拼相对路径。 */
        private static Path locateSource(String relative) {
            Path dir = Path.of("").toAbsolutePath();
            for (int i = 0; i < 6 && dir != null; i++) {
                Path candidate = dir.resolve(relative);
                if (Files.exists(candidate)) {
                    return candidate;
                }
                dir = dir.getParent();
            }
            // 找不到就返回「按仓库根拼的那条」，让断言以「文件不存在」失败并显示期望路径
            return Path.of("").toAbsolutePath().resolve(relative);
        }
    }
}
