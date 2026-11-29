package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link GitLsRemoteBranchLister} 单测（`GT-11` 剩余动作：证明远端集合真的被读到）。
 *
 * <h2>★为什么必须有这个类（`FixedRemote` 证明不了的事）</h2>
 * <p>{@code ExecutorBranchServiceTest} 里已有「本地 a1 + 远端 a2 ⇒ 算 a3」的用例，但它注入的是
 * {@code FixedRemote}——<b>假的列表器</b>。那条用例证明的是 {@code Math.max(local, remote) + 1}
 * 这道算术，而<b>不是</b>「远端集合真的会被读到」。两者差着一整条链路：</p>
 * <pre>
 *   repo.getConfig().getString("remote","origin","url")   ← 没配就返回空集，真实调用根本不会发生
 *     → Git.lsRemoteRepository().setRemote(url).setHeads(true).setTags(false).call()
 *     → 遍历 ref 名去 refs/heads/ 前缀
 * </pre>
 * <p>假实现把这一段整个跳过了。`GT-7` 真机那轮的远端集合恰好是空的（`a1` 在「本地空集 + 远端空集」
 * 下算出，任何实现都得 1），所以「远端参与推导」这件事<b>在真机上也从未被证明过</b>——这正是
 * `GT-11` 把剩余动作精确化为「造一个 a2」的原因。</p>
 *
 * <h2>为什么用 bare 仓 + {@code file://} 而不是连 Gitee</h2>
 * <p>要证的是「ls-remote 这段代码读得到远端 ref」，不是「网络通不通」。bare 仓 + JGit 的本地
 * 传输协议是<b>真的</b> {@code ls-remote}（走完整 Transport 栈，不是打桩），且不需要凭证、
 * 不依赖外网——单测因此可重复。生产路径的凭证挂载由
 * {@link GitCredentialsProvider} 的既有测试覆盖，本类走匿名（{@code credentials} 为空）。</p>
 *
 * <h2>★「tag 不参与序号推导」的真守卫是前缀过滤，不是 setTags(false)</h2>
 * <p>本类原本要为 {@code setTags(false)} 写一条反证，<b>A/B 实测把它推翻了</b>：把
 * {@code setTags(false)} 改成 {@code true} 之后，形似分支的 tag（{@code helloai/t107-s5-a1-rejected}）
 * <b>依然进不了返回集合</b>——因为 {@code listBranchNames} 遍历 ref 时只收
 * {@code refs/heads/} 前缀的名字，tag 落在 {@code refs/tags/}，被这层过滤独立挡住了。
 * 两重防护里真正起作用的是前缀过滤；{@code setTags(false)} 只是少传一批 ref 的带宽优化。</p>
 * <p>⇒ 那条「tag 不得混进分支集合」的用例是<b>恒真断言</b>（判据 32：它不会因为
 * {@code setTags} 的取值而改变结果）。保留它没有害处，但<b>不能拿它当「tag 已被防住」的证据</b>；
 * 真正需要反证的是前缀过滤本身，见 {@link #shouldIgnoreTags} 用例的注释。</p>
 */
@DisplayName("GitLsRemoteBranchLister（GT-11 真实 ls-remote）")
class GitLsRemoteBranchListerTest {

    private static final PersonIdent WHO = new PersonIdent("helloai-test", "test@helloai.local");

    @TempDir
    Path tempDir;

    private Path remoteBare;
    private Path seed;

    @BeforeEach
    void setUp() throws Exception {
        // 1) bare 远端
        remoteBare = tempDir.resolve("remote.git");
        try (Git bare = Git.init().setBare(true).setDirectory(remoteBare.toFile()).call()) {
            assertThat(bare.getRepository().isBare()).isTrue();
        }
        // 2) 种子工作区：一条初始提交推到远端（否则 bare 里没有任何 ref 可列）
        seed = tempDir.resolve("seed");
        try (Git seedGit = Git.init().setDirectory(seed.toFile()).call()) {
            Files.writeString(seed.resolve("README.md"), "init\n", StandardCharsets.UTF_8);
            seedGit.add().addFilepattern(".").call();
            seedGit.commit().setMessage("init").setAuthor(WHO).setCommitter(WHO).call();
            seedGit.push().setRemote(remoteUrl()).setPushAll().call();
        }
    }

    // ---------------------------------------------------------------- 正例

    @Test
    @DisplayName("★真列得出远端分支，且名字不带 refs/heads/ 前缀")
    void shouldListRealRemoteBranches() throws Exception {
        pushBranch("helloai/t107-s5-a1");
        pushBranch("helloai/t107-s5-a2");

        Set<String> names = lister().listBranchNames(remoteUrl());

        // ★这条是整条链路的判据：远端集合非空，序号推导才有意义
        assertThat(names)
                .as("远端分支必须被真读到（否则 nextAttempt 恒从 a1 起，会与远端重号）")
                .contains("helloai/t107-s5-a1", "helloai/t107-s5-a2");
        assertThat(names)
                .as("去掉 refs/heads/ 前缀：构造时 {@code BranchNaming.parse} 认的是短名")
                .noneMatch(n -> n.startsWith("refs/"));
    }

    @Test
    @DisplayName("形似分支的 tag 不得混进分支集合（守卫是 refs/heads/ 前缀过滤，不是 setTags）")
    void shouldIgnoreTags() throws Exception {
        pushBranch("helloai/t107-s5-a1");
        try (Git seedGit = Git.open(seed.toFile())) {
            // 轻量 tag（不建 annotated 对象）：本用例只关心「ls-remote 会不会把它列成分支」
            seedGit.tag().setName("helloai-t107-s5-a1-rejected").setAnnotated(false).call();
            seedGit.push().setRemote(remoteUrl())
                    .setRefSpecs(new RefSpec("refs/tags/helloai-t107-s5-a1-rejected"
                            + ":refs/tags/helloai-t107-s5-a1-rejected")).call();
        }

        Set<String> names = lister().listBranchNames(remoteUrl());

        assertThat(names).contains("helloai/t107-s5-a1");
        // ★如实标注判别力：A/B 实测 setTags(false)->true 时本断言仍成立，
        //   真正拦住 tag 的是 refs/heads/ 前缀过滤。故这条只能证明「当前实现不混 tag」，
        //   不能证明「setTags(false) 起了作用」——把 setTags 改错它也不会红。
        assertThat(names)
                .as("tag 落在 refs/tags/，前缀过滤后不应出现在分支集合里")
                .noneMatch(n -> n.contains("rejected"));
    }

    // ---------------------------------------------------------------- 边界 / 反例

    @Test
    @DisplayName("空地址直接拒绝：调用方应先判「有没有配远端」，不能把空串传进来")
    void shouldRejectBlankUrl() {
        assertThatThrownBy(() -> lister().listBranchNames("  "))
                .isInstanceOf(RemoteBranchLister.RemoteListException.class)
                .hasMessageContaining("远端地址为空");
    }

    @Test
    @DisplayName("★远端不可达必须 fail-close，不能当成空集返回")
    void shouldFailClosedWhenRemoteUnreachable() {
        String missing = tempDir.resolve("no-such-repo.git").toUri().toString();

        // 空集的后果是「用一个可能过期的最大值去建分支」⇒ 与别人重号，且不报错
        assertThatThrownBy(() -> lister().listBranchNames(missing))
                .isInstanceOf(RemoteBranchLister.RemoteListException.class)
                .hasMessageContaining("列远端分支失败");
    }

    // ---------------------------------------------------------------- ★GT-11 剩余动作：造 a2

    /**
     * `GT-11` 剩余动作的**正面反证**：让 {@code a1} 真落远端，再从<b>真 ls-remote</b> 算出 {@code a2}。
     *
     * <h3>为什么这条才是「造一个 a2」</h3>
     * <p>`GT-7` 真机那轮的远端集合是<b>空的</b>——{@code a1} 在「本地空集 + 远端空集」下算出，
     * <b>任何实现都会得 1</b>，因此不具备判别力（判据 32）。要证「本地 ∪ 远端 max+1 且不重号」，
     * 必须让<b>远端集合非空且比本地大</b>。</p>
     *
     * <h3>★为什么还要断言「a1 在本地也真实存在」</h3>
     * <p>若只推远端、本地为空，那么 {@code nextAttempt} 取 max 时<b>只看远端也能得 2</b>——
     * 这条用例就退化成「远端单侧」而不是「两侧并集」。真正的判据是：<b>两侧都有 a1，且远端多一个 a2</b>，
     * 此时结果必须是 {@code a3}（只看任一侧都会错）。这与
     * {@code ExecutorBranchServiceTest#sequenceShouldTakeUnionOfLocalAndRemote} 的区别在于：
     * 那条用 {@code FixedRemote} 假实现，本条的远端集合是<b>真 ls-remote 读回来的</b>。</p>
     */
    @Test
    @DisplayName("★GT-11 造 a2：a1 真落远端后，真 ls-remote 必须让下一个号变成 a2 再 a3")
    void shouldDeriveNextAttemptFromRealRemote() throws Exception {
        Path platformRepo = tempDir.resolve("platform-repo");
        String platformUrl = platformRepo.toUri().toString();
        // 平台仓：真 clone 远端（带 origin，nextAttempt 才会去问远端）
        try (Git ignored = Git.cloneRepository().setURI(remoteUrl())
                .setDirectory(platformRepo.toFile()).call()) {
            // 只为建立 origin + 工作树
        }
        GitProperties props = new GitProperties();
        props.setEnabled(true);
        // ★用真的 GitLsRemoteBranchLister（不是 FixedRemote）：本条要证的就是「远端真被读到」
        ExecutorBranchService service =
                new ExecutorBranchService(new GitLsRemoteBranchLister(new GitCredentialsProvider(props)));

        String base = headSha(platformRepo);

        // ① 远端此时只有种子仓的 master，没有该子任务的任何分支 ⇒ 首个号必须是 a1
        ExecutorBranchService.Created first = service.create(platformRepo, 107, 5, base);
        assertThat(first.name()).isEqualTo("helloai/t107-s5-a1");

        // ② 把 a1 真推到远端（模拟「内部 LLM 的产出已发布」这一步）
        pushFrom(platformRepo, first.name());

        // ③ 现在本地有 a1、远端也有 a1 ⇒ 下一个号必须是 a2（本地单侧也能得出 2，但下列断言 ④ 才是关键）
        ExecutorBranchService.Created second = service.create(platformRepo, 107, 5, base);
        assertThat(second.name()).isEqualTo("helloai/t107-s5-a2");

        // ④ ★判别力所在：把 a2 推到远端**后删掉本地 a2**，制造「远端有 a2、本地只有 a1」
        //    此时只看本地会算出 a2（与远端重号）、只看远端会算出 a3 但漏了本地也是 a1 的事实。
        //    正确实现是 max(local=1, remote=2)+1 = a3，且**不得**在本地重建成 a2。
        pushFrom(platformRepo, second.name());
        try (Git git = Git.open(platformRepo.toFile())) {
            git.branchDelete().setBranchNames(second.name()).setForce(true).call();
            assertThat(git.getRepository().exactRef("refs/heads/" + second.name()))
                    .as("夹具未生效：本地 a2 应已删除，只剩 a1").isNull();
        }
        // 远端自检：a2 确实在远端（否则下一条断言可能因为远端空而假通过）
        assertThat(lister().listBranchNames(remoteUrl()))
                .as("夹具未生效：远端应同时有 a1 与 a2")
                .contains("helloai/t107-s5-a1", "helloai/t107-s5-a2");

        ExecutorBranchService.Created third = service.create(platformRepo, 107, 5, base);
        assertThat(third.name())
                .as("本地只有 a1、远端有 a2 ⇒ 必须算 a3；算成 a2 会在远端重号覆盖他人提交")
                .isEqualTo("helloai/t107-s5-a3");

        // 反证：绝不能在我们本地凭空出现一个 a2（那正是「重号覆盖」的形态）
        try (Git git = Git.open(platformRepo.toFile())) {
            assertThat(git.getRepository().exactRef("refs/heads/" + second.name()))
                    .as("a2 不是我们建的（它在远端），本地不得出现同名 ref")
                    .isNull();
        }
    }

    // ---------------------------------------------------------------- 辅助

    private String remoteUrl() {
        return remoteBare.toUri().toString();
    }

    private static String headSha(Path repo) throws Exception {
        try (Git git = Git.open(repo.toFile())) {
            return git.getRepository().resolve("HEAD").getName();
        }
    }

    /** 把某仓库的一条本地分支推到远端同名分支。 */
    private void pushFrom(Path repo, String branch) throws Exception {
        try (Git git = Git.open(repo.toFile())) {
            git.push().setRemote(remoteUrl())
                    .setRefSpecs(new RefSpec("refs/heads/" + branch + ":refs/heads/" + branch))
                    .call();
        }
    }

    /** 匿名（credentials 为空）——生产侧的凭证挂载由 {@code GitCredentialsProvider} 自有测试覆盖。 */
    private GitLsRemoteBranchLister lister() {
        return new GitLsRemoteBranchLister(new GitCredentialsProvider(new GitProperties()));
    }

    /** 从种子仓推一条分支到远端，本地<b>不留</b>同名分支以外的东西（种子仓不是平台仓）。 */
    private void pushBranch(String branch) throws Exception {
        try (Git seedGit = Git.open(seed.toFile())) {
            if (seedGit.getRepository().exactRef("refs/heads/" + branch) == null) {
                seedGit.branchCreate().setName(branch).call();
            }
            seedGit.push().setRemote(remoteUrl())
                    .setRefSpecs(new RefSpec("refs/heads/" + branch + ":refs/heads/" + branch))
                    .call();
        }
        // 夹具自检：远端真的有了这条分支（否则下面的断言可能因为「远端本来就空」而"通过"）
        try (Git bare = Git.open(remoteBare.toFile())) {
            Ref ref = bare.getRepository().exactRef("refs/heads/" + branch);
            assertThat(ref).as("夹具未生效：远端缺少分支 " + branch).isNotNull();
        }
    }
}