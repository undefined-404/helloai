package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("UnpushedCommitGuard（GT-14 共享目录未推提交守卫）")
class UnpushedCommitGuardTest {

    @TempDir
    Path workspace;

    @Test
    @DisplayName("还没有任何克隆 ⇒ 没有可丢的提交，放行")
    void emptyWorkspaceIsSafe() {
        assertThat(UnpushedCommitGuard.blockers(workspace)).isEmpty();
    }

    @Test
    @DisplayName("★有本地提交但无任何远端引用 ⇒ 拒删（无法证明已推送）")
    void localCommitWithoutRemoteIsBlocked() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "README.md", "# local only");
        }
        assertThat(UnpushedCommitGuard.blockers(workspace)).isNotEmpty();
    }

    @Test
    @DisplayName("本地 tip 已被远端引用包含 ⇒ 放行")
    void pushedCommitIsSafe() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "README.md", "# pushed");
            trackRemote(git, "refs/remotes/origin/master", baseTip(git));
        }
        assertThat(UnpushedCommitGuard.blockers(workspace)).isEmpty();
    }

    @Test
    @DisplayName("★功能分支未合入基线 ⇒ 拒删（--no-merged 判据）")
    void unmergedBranchIsBlocked() throws Exception {
        try (Git git = initRepo()) {
            commitFile(git, "README.md", "# base");
            ObjectId base = baseTip(git);
            git.checkout().setCreateBranch(true).setName("feature").call();
            commitFile(git, "feature.txt", "x");
            trackRemote(git, "refs/remotes/origin/master", base);
            trackRemote(git, "refs/remotes/origin/feature", baseTip(git));
            git.checkout().setName("master").call();

            assertThat(UnpushedCommitGuard.blockers(workspace))
                    .as("两条都已推送，但 feature 未合入 master").isNotEmpty();
        }
    }

    @Test
    @DisplayName("执行方 clone（exec/{s}/repo）里的未推提交同样拒删")
    void execCloneUnpushedIsBlocked() throws Exception {
        Path execRepo = workspace.resolve("exec").resolve("s9").resolve("repo");
        Files.createDirectories(execRepo);
        try (Git git = Git.init().setDirectory(execRepo.toFile()).call()) {
            commitFile(git, "a.txt", "x");
        }
        assertThat(UnpushedCommitGuard.blockers(workspace)).isNotEmpty();
    }

    private Git initRepo() throws Exception {
        Path repo = workspace.resolve("repo");
        Files.createDirectories(repo);
        return Git.init().setDirectory(repo.toFile()).call();
    }

    private void commitFile(Git git, String name, String content) throws Exception {
        Path repo = git.getRepository().getWorkTree().toPath();
        Files.writeString(repo.resolve(name), content);
        git.add().addFilepattern(name).call();
        git.commit().setMessage("c " + name)
                .setAuthor("t", "t@example.com").setCommitter("t", "t@example.com").call();
    }

    private ObjectId baseTip(Git git) throws Exception {
        return git.getRepository().resolve("HEAD");
    }

    private void trackRemote(Git git, String refName, ObjectId tip) throws Exception {
        Repository repo = git.getRepository();
        var update = repo.updateRef(refName);
        update.setNewObjectId(tip);
        update.update();
    }
}
