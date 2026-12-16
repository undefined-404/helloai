package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.core.system.port.TaskWorkspacePort;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("WorkspaceRepoGateway（RT-3）")
class WorkspaceRepoGatewayTest {

    @TempDir
    Path tempDir;

    private final Long taskId = 7L;
    private final Long workspaceId = 70L;
    private Path remoteBare;
    private Path workspaceRoot;
    private Path seedDir;
    private WorkspaceRepoGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        remoteBare = tempDir.resolve("remote.git");
        workspaceRoot = tempDir.resolve("ws");
        seedDir = tempDir.resolve("seed");
        Files.createDirectories(seedDir);
        try (Git bare = Git.init().setBare(true).setDirectory(remoteBare.toFile()).setInitialBranch("master").call()) {
            assertThat(bare.getRepository().isBare()).isTrue();
        }
        try (Git seed = Git.init().setDirectory(seedDir.toFile()).setInitialBranch("master").call()) {
            write(seedDir.resolve("README.md"), "init\n");
            seed.add().addFilepattern(".").call();
            seed.commit().setMessage("init").setAuthor("t", "t@local").call();
            seed.push().setRemote(remoteBare.toUri().toString()).setPushAll().call();
        }

        GitProperties git = new GitProperties();
        git.setEnabled(true);
        git.setAllowedRepositories(List.of(remoteBare.toUri().toString()));
        OpenSandboxProperties sandbox = new OpenSandboxProperties();
        sandbox.getVolume().setWorkspaceRoot(workspaceRoot.toString());
        TaskWorkspacePort port = mock(TaskWorkspacePort.class);
        when(port.findWorkspaceIdByTaskId(taskId)).thenReturn(workspaceId);
        GitWorkspaceLocator locator = new GitWorkspaceLocator(git, sandbox, port);
        GitCredentialsProvider credentials = new GitCredentialsProvider(git);
        GitRepoProvisioner provisioner = new GitRepoProvisioner(git, locator, credentials,
                null, null, null, null, port);
        gateway = new WorkspaceRepoGateway(provisioner,
                new GitRemoteGateway(git, credentials));
    }

    @Test
    @DisplayName("首次同步 clone 到 workspace-{W}/repo；远端前进后 fetch + base FF")
    void clonesThenFastForwardsBase() throws Exception {
        RepoDeclaration decl = new RepoDeclaration(remoteBare.toUri().toString(), null, "master", "fresh");

        WorkspaceRepoGateway.Result first = gateway.sync(taskId, decl, "master");

        assertThat(first.ok()).isTrue();
        Path repo = workspaceRoot.resolve("workspace-" + workspaceId).resolve("repo");
        assertThat(Files.isDirectory(repo.resolve(".git"))).isTrue();
        String firstHead = headOf(repo);
        assertThat(first.headSha()).isEqualTo(firstHead);

        advanceRemote("NEXT.md", "remote advance\n");
        WorkspaceRepoGateway.Result second = gateway.sync(taskId, decl, "master");

        assertThat(second.ok()).isTrue();
        String secondHead = headOf(repo);
        assertThat(secondHead).isNotEqualTo(firstHead);
        assertThat(second.headSha()).isEqualTo(secondHead);
        assertThat(secondHead).isEqualTo(headOf(seedDir));
    }

    @Test
    @DisplayName("本地 base 与远端分叉 → DIVERGED，拒绝 force 覆盖")
    void refusesDivergence() throws Exception {
        RepoDeclaration decl = new RepoDeclaration(remoteBare.toUri().toString(), null, "master", "fresh");
        assertThat(gateway.sync(taskId, decl, "master").ok()).isTrue();
        Path repo = workspaceRoot.resolve("workspace-" + workspaceId).resolve("repo");
        try (Git local = Git.open(repo.toFile())) {
            write(repo.resolve("LOCAL.md"), "local\n");
            local.add().addFilepattern(".").call();
            local.commit().setMessage("local").setAuthor("t", "t@local").call();
        }
        advanceRemote("REMOTE.md", "remote\n");

        WorkspaceRepoGateway.Result result = gateway.sync(taskId, decl, "master");

        assertThat(result.status()).isEqualTo(WorkspaceRepoGateway.Status.FAILED);
        assertThat(result.errorCode()).isEqualTo("DIVERGED");
        assertThat(headOf(repo)).isNotEqualTo(headOf(seedDir));
    }

    @Test
    @DisplayName("远端不存在 base 分支 → BRANCH_NOT_FOUND，不创建猜测分支")
    void failsWhenBaseBranchMissing() {
        RepoDeclaration decl = new RepoDeclaration(remoteBare.toUri().toString(), null, "master", "fresh");

        WorkspaceRepoGateway.Result result = gateway.sync(taskId, decl, "release/2.x");

        assertThat(result.status()).isEqualTo(WorkspaceRepoGateway.Status.FAILED);
        assertThat(result.errorCode()).isEqualTo("BRANCH_NOT_FOUND");
    }

    private void advanceRemote(String file, String content) throws Exception {
        try (Git seed = Git.open(seedDir.toFile())) {
            write(seedDir.resolve(file), content);
            seed.add().addFilepattern(".").call();
            seed.commit().setMessage("advance " + file).setAuthor("t", "t@local").call();
            seed.push().setRemote(remoteBare.toUri().toString()).setPushAll().call();
        }
    }

    private static String headOf(Path repoDir) throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            return repository.resolve("refs/heads/master").name();
        }
    }

    private static void write(Path path, String content) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }
}
