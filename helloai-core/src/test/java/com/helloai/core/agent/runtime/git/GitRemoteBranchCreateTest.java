package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 远端预建任务分支单测（`GT-7` 的远端侧）。
 *
 * <h2>为什么要真的建一个 bare 远端</h2>
 * <p>{@code createRemoteBranch} 的价值全在「远端到底有没有这条 ref、指向哪个 sha」——
 * 那是 transport 层的真实状态。mock 掉 push 之后，用例能验证的只剩「我调用了 push」，
 * 而它真正要防的错是「远端已前进我却覆盖了」与「远端没建成但我以为建成了」。</p>
 *
 * <h2>两条反例（判据 35：反例必须落在要禁的路径上）</h2>
 * <ol>
 *   <li><b>远端已前进 ⇒ {@code REJECTED_DIVERGED}</b>，且断言远端 sha <b>没变</b>
 *       ——只断言返回值不够：一个「覆盖面很广」的实现完全可能先推上去再返回失败。</li>
 *   <li><b>本地基线解析不到 ⇒ {@code FAILED}</b>，且断言<b>远端一条分支都没多</b>
 *       ——这是「不降级到 HEAD」那条纪律的落点。若实现里写了
 *       {@code resolve(baseSha) != null ? resolve(baseSha) : resolve("HEAD")}，
 *       它会「成功」建出一条起点错误的分支，而这个错事后无法从返回值里看出来。</li>
 * </ol>
 */
@DisplayName("远端预建任务分支（GT-7）")
class GitRemoteBranchCreateTest {

    @TempDir
    Path tempDir;

    /** 远端 bare 仓。 */
    private Path remoteBare;
    /** 平台工作区。 */
    private Path platformRepo;
    private GitRemoteGateway gateway;
    /** 平台工作区中初始提交的 sha（远端 master 的 tip）。 */
    private String baseSha;

    @BeforeEach
    void setUp() throws Exception {
        remoteBare = tempDir.resolve("remote.git");
        platformRepo = tempDir.resolve("platform");
        try (Git bare = Git.init().setBare(true).setDirectory(remoteBare.toFile()).call()) {
            assertThat(bare.getRepository().isBare()).isTrue();
        }
        Path seed = tempDir.resolve("seed");
        try (Git seedGit = Git.init().setDirectory(seed.toFile()).call()) {
            Files.writeString(seed.resolve("README.md"), "init\n");
            seedGit.add().addFilepattern(".").call();
            baseSha = seedGit.commit().setMessage("init").setAuthor("t", "t@local").call().getName();
            seedGit.push().setRemote(remoteBare.toUri().toString()).setPushAll().call();
        }
        try (Git cloned = Git.cloneRepository()
                .setURI(remoteBare.toUri().toString())
                .setDirectory(platformRepo.toFile())
                .call()) {
            assertThat(Files.isDirectory(platformRepo.resolve(".git"))).isTrue();
        }
        GitProperties properties = new GitProperties();
        properties.setEnabled(true);
        gateway = new GitRemoteGateway(properties, new GitCredentialsProvider(properties));
    }

    /** 远端某分支的 sha；不存在 ⇒ null。 */
    private String remoteSha(String branch) throws Exception {
        try (Git bare = Git.open(remoteBare.toFile())) {
            var ref = bare.getRepository().exactRef(Constants.R_HEADS + branch);
            return ref == null || ref.getObjectId() == null ? null : ref.getObjectId().getName();
        }
    }

    /** 在远端直接造一条分支（模拟「远端已前进」）。 */
    private void createOnRemote(String branch, String atSha) throws Exception {
        try (Git bare = Git.open(remoteBare.toFile())) {
            bare.branchCreate().setName(branch).setStartPoint(atSha).setForce(true).call();
        }
    }

    @Nested
    @DisplayName("正常路径")
    class HappyPath {

        @Test
        @DisplayName("远端没有该分支 ⇒ 建出来且指向基线")
        void createsWhenAbsent() throws Exception {
            assertThat(remoteSha("helloai/t7")).as("夹具前提：远端一开始不该有这条分支").isNull();

            GitRemoteGateway.CreateBranchResult result =
                    gateway.createRemoteBranch(platformRepo, "helloai/t7", baseSha);

            assertThat(result.ok()).as("失败原因: %s", result.message()).isTrue();
            assertThat(result.status()).isEqualTo(GitRemoteGateway.CreateBranchStatus.CREATED);
            assertThat(result.sha()).isEqualTo(baseSha);
            assertThat(remoteSha("helloai/t7")).as("远端确实建出来了").isEqualTo(baseSha);
        }

        @Test
        @DisplayName("重复调用 ⇒ ALREADY_EXISTS（幂等，不是失败）")
        void idempotentWhenSameSha() throws Exception {
            gateway.createRemoteBranch(platformRepo, "helloai/t7", baseSha);

            GitRemoteGateway.CreateBranchResult again =
                    gateway.createRemoteBranch(platformRepo, "helloai/t7", baseSha);

            assertThat(again.ok()).as("幂等重投不该失败: %s", again.message()).isTrue();
            assertThat(again.status()).isEqualTo(GitRemoteGateway.CreateBranchStatus.ALREADY_EXISTS);
        }
    }

    @Nested
    @DisplayName("不覆盖")
    class NeverOverwrite {

        @Test
        @DisplayName("远端已前进 ⇒ REJECTED_DIVERGED，且远端 sha 不变")
        void rejectsDivergedRemote() throws Exception {
            // 远端先自己前进一个提交
            Path other = tempDir.resolve("other");
            try (Git g = Git.cloneRepository().setURI(remoteBare.toUri().toString())
                    .setDirectory(other.toFile()).call()) {
                Files.writeString(other.resolve("remote-only.txt"), "x\n");
                g.add().addFilepattern(".").call();
                String advanced = g.commit().setMessage("remote advance").setAuthor("t", "t@local")
                        .call().getName();
                g.push().setRemote("origin").call();
                createOnRemote("helloai/t7", advanced);
            }
            String before = remoteSha("helloai/t7");
            assertThat(before).isNotNull();

            GitRemoteGateway.CreateBranchResult result =
                    gateway.createRemoteBranch(platformRepo, "helloai/t7", baseSha);

            assertThat(result.ok()).as("远端已前进却判成功 —— 会被静默覆盖").isFalse();
            assertThat(result.status()).isEqualTo(GitRemoteGateway.CreateBranchStatus.REJECTED_DIVERGED);
            // ★只断言返回值不够：宽实现可能先推再返回失败
            assertThat(remoteSha("helloai/t7")).as("远端 ref 被改动了").isEqualTo(before);
        }

        @Test
        @DisplayName("基线 sha 解析不到 ⇒ FAILED，且远端不新增任何分支")
        void failsOnUnresolvableBase() throws Exception {
            GitRemoteGateway.CreateBranchResult result = gateway.createRemoteBranch(
                    platformRepo, "helloai/t7", "0123456789012345678901234567890123456789");

            assertThat(result.ok()).isFalse();
            assertThat(result.status()).isEqualTo(GitRemoteGateway.CreateBranchStatus.FAILED);
            // ★这条断言钉住「不降级到 HEAD」：降级实现会在这里建出一条起点错误的分支
            assertThat(remoteSha("helloai/t7"))
                    .as("基线不可解析却建出了分支 —— 说明实现降级到了 HEAD，起点是错的且不报错")
                    .isNull();
            // ★报错必须点名「基线」而不是 ref 操作失败：曾经因为只判 resolve()==null，
            //   一个形似 sha 的串被解析成合法 ObjectId，一路走到 updateRef 才报
            //   REJECTED_MISSING_OBJECT —— 那句话把人引向 ref 权限，与真实原因无关
            assertThat(result.message())
                    .as("失败原因必须指向「基线不可解析」，否则排障方向会错")
                    .contains("基线");
        }

        @Test
        @DisplayName("基线指向不存在的对象（形似 sha）同样判基线不可解析")
        void failsOnPhantomObjectEvenIfResolvable() throws Exception {
            // 40 位十六进制：JGit 的 resolve() 会给出一个 ObjectId，但库里没有这个对象。
            // 这正是「resolve 非 null 就认为基线可用」会漏掉的那一类
            GitRemoteGateway.CreateBranchResult result = gateway.createRemoteBranch(
                    platformRepo, "helloai/t7", "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef");

            assertThat(result.ok()).isFalse();
            assertThat(result.message()).contains("基线");
            assertThat(remoteSha("helloai/t7")).isNull();
        }
    }

    @Nested
    @DisplayName("入参守卫")
    class Guards {

        @Test
        @DisplayName("执行者分支不在此预建")
        void rejectsExecutorBranch() {
            GitRemoteGateway.CreateBranchResult result = gateway.createRemoteBranch(
                    platformRepo, "helloai/t7-s1-a1", baseSha);

            assertThat(result.ok()).isFalse();
            assertThat(result.message()).contains("只允许预建任务分支");
        }

        @Test
        @DisplayName("空 baseSha ⇒ 拒绝（不猜起点）")
        void rejectsBlankBase() {
            GitRemoteGateway.CreateBranchResult result = gateway.createRemoteBranch(
                    platformRepo, "helloai/t7", "  ");

            assertThat(result.ok()).isFalse();
            assertThat(result.message()).contains("起点不明");
        }

        @Test
        @DisplayName("master 不在白名单 ⇒ 拒绝")
        void rejectsMaster() {
            GitRemoteGateway.CreateBranchResult result =
                    gateway.createRemoteBranch(platformRepo, "master", baseSha);

            assertThat(result.ok()).isFalse();
        }
    }
}