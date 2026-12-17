package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.TaskTimelinePort;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 执行者分支收口测试：真实 bare 远端 + 平台工作区，覆盖清理/归档/任务终态兜底/失败保留。
 */
@DisplayName("Git 执行者分支清理（一个任务只留任务分支）")
class GitExecutorBranchCleanupServiceTest {

    private static final long TASK_ID = 7L;
    private static final String TASK_BRANCH = "helloai/t7";
    private static final String MERGED_BRANCH = "helloai/t7-s1-a1";
    private static final String REJECTED_BRANCH = "helloai/t7-s2-a1";

    @TempDir
    Path tempDir;

    private GitProperties gitProperties;
    private GitRemoteGateway gateway;
    private Path remoteBare;
    private Path platformRepo;
    private Map<String, Object> taskContext;
    private List<RecordedEvent> events;
    private GitExecutorBranchCleanupService service;
    private GitTaskContextPort contextPort;

    private record RecordedEvent(Long subTaskId, String type, Map<String, Object> payload) {
    }

    @BeforeEach
    void setUp() throws Exception {
        Path workspaceRoot = tempDir.resolve("workspace-root");
        Files.createDirectories(workspaceRoot);

        gitProperties = new GitProperties();
        gitProperties.setEnabled(true);
        gitProperties.setCredentials(List.of());
        OpenSandboxProperties sandbox = new OpenSandboxProperties();
        sandbox.getVolume().setWorkspaceRoot(workspaceRoot.toString());
        GitWorkspaceLocator locator = new GitWorkspaceLocator(gitProperties, sandbox);

        remoteBare = tempDir.resolve("remote.git");
        try (Git ignored = Git.init().setBare(true).setDirectory(remoteBare.toFile()).call()) {
            // bare remote
        }
        Path seed = tempDir.resolve("seed");
        try (Git git = Git.init().setDirectory(seed.toFile()).call()) {
            writeFile(seed.resolve("README.md"), "init\n");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").setAuthor("t", "t@local").call();
            git.push().setRemote(remoteBare.toUri().toString()).setPushAll().call();
        }
        platformRepo = locator.repoDir(TASK_ID);
        Files.createDirectories(platformRepo.getParent());
        try (Git ignored = Git.cloneRepository()
                .setURI(remoteBare.toUri().toString())
                .setDirectory(platformRepo.toFile()).call()) {
            // platform workspace clone
        }
        gateway = new GitRemoteGateway(gitProperties, new GitCredentialsProvider(gitProperties));

        taskContext = new HashMap<>();
        taskContext.put("repoUrl", remoteBare.toUri().toString());
        contextPort = mock(GitTaskContextPort.class);
        when(contextPort.findContext(TASK_ID)).thenAnswer(inv -> new HashMap<>(taskContext));
        when(contextPort.findContext(anyLong())).thenAnswer(inv -> new HashMap<>(taskContext));
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> patch = inv.getArgument(1);
            taskContext.putAll(patch);
            return null;
        }).when(contextPort).patchContext(eq(TASK_ID), any());

        events = new ArrayList<>();
        TaskTimelinePort timeline = (taskId, subTaskId, eventType, role, agentId, payload) ->
                events.add(new RecordedEvent(subTaskId, eventType,
                        payload == null ? Map.of() : new HashMap<>(payload)));
        service = new GitExecutorBranchCleanupService(gitProperties, locator, gateway, null,
                timeline, contextPort);
    }

    @Test
    @DisplayName("发布成功后的即时清理：已合入执行者分支删除，任务分支与审计证据保留")
    void cleanupMergedAttemptDeletesRemoteBranchButKeepsTaskBranch() throws Exception {
        String taskTip = createMergedTaskBranch();
        String executorSha = remoteSha(MERGED_BRANCH);

        service.cleanupMergedAttempt(TASK_ID, 1L, MERGED_BRANCH, taskTip, null);

        GitRemoteGateway.FetchResult after = gateway.fetchInto(platformRepo);
        assertThat(after.ok()).isTrue();
        assertThat(after.remoteRefs()).containsKey(TASK_BRANCH);
        assertThat(after.remoteRefs()).doesNotContainKey(MERGED_BRANCH);
        assertThat(after.remoteRefs().get(TASK_BRANCH)).isEqualTo(taskTip);
        try (Git git = Git.open(platformRepo.toFile())) {
            Repository repository = git.getRepository();
            // 远端执行者分支删除后，任务分支的 merge commit 仍包含 executor.txt
            assertThat(after.remoteRefs().get(TASK_BRANCH)).isNotEqualTo(executorSha);
            assertThat(org.eclipse.jgit.treewalk.TreeWalk.forPath(
                    repository, "executor.txt", repository.parseCommit(
                            org.eclipse.jgit.lib.ObjectId.fromString(taskTip)).getTree())).isNotNull();
        }
        assertThat(events).anyMatch(e -> e.type().equals("git_executor_branch_cleaned")
                && e.subTaskId() == 1L
                && MERGED_BRANCH.equals(e.payload().get("sourceBranch"))
                && taskTip.equals(e.payload().get("publishedSha")));
    }

    @Test
    @DisplayName("安全闸：执行者分支 tip 不是已发布任务分支祖先时绝不删除")
    void cleanupMergedAttemptRefusesUnmergedSource() throws Exception {
        String taskTip = createMergedTaskBranch();
        createUnmergedAttempt();

        service.cleanupMergedAttempt(TASK_ID, 2L, REJECTED_BRANCH, taskTip, null);

        GitRemoteGateway.FetchResult after = gateway.fetchInto(platformRepo);
        assertThat(after.remoteRefs()).containsKey(REJECTED_BRANCH);
        assertThat(events).anyMatch(e -> e.type().equals("git_executor_branch_cleanup_failed")
                && "merge_guard".equals(e.payload().get("stage")));
    }

    @Test
    @DisplayName("驳回尝试：先推归档 tag 再删远端分支；tag 指向被删执行者提交")
    void archiveRejectedAttemptKeepsTagEvidence() throws Exception {
        String taskTip = createMergedTaskBranch();
        String rejectedSha = createUnmergedAttempt();

        service.archiveRejectedAttempt(TASK_ID, 2L, REJECTED_BRANCH, null);

        GitRemoteGateway.FetchResult after = gateway.fetchInto(platformRepo);
        assertThat(after.remoteRefs()).containsKey(TASK_BRANCH);
        assertThat(after.remoteRefs()).containsKey(MERGED_BRANCH); // 别的执行者分支不被误删
        assertThat(after.remoteRefs()).doesNotContainKey(REJECTED_BRANCH);
        String tag = BranchNaming.archiveTag(REJECTED_BRANCH);
        try (Git bare = Git.open(remoteBare.toFile())) {
            Ref tagRef = bare.getRepository().findRef("refs/tags/" + tag);
            assertThat(tagRef).isNotNull();
            assertThat(tagRef.getObjectId().getName()).isEqualTo(rejectedSha);
        }
        assertThat(events).anyMatch(e -> e.type().equals("git_executor_branch_archived")
                && tag.equals(e.payload().get("archiveTag"))
                && rejectedSha.equals(e.payload().get("sourceSha")));
    }

    @Test
    @DisplayName("任务终态兜底：远端/本地执行者分支全部收掉，只留任务分支并标 DONE")
    void cleanupTaskSweepsMergedUnmergedAndLocalBranches() throws Exception {
        createMergedTaskBranch();
        createUnmergedAttempt();
        try (Git git = Git.open(platformRepo.toFile())) {
            Repository repository = git.getRepository();
            String taskTip = repository.resolve(TASK_BRANCH).getName();
            git.branchCreate().setName("helloai/t7-s3-a1").setStartPoint(taskTip).call();
            // 另一条只有平台本地、未推远端的内部 LLM 风格尝试分支
            git.branchCreate().setName("helloai/t7-s4-a1").setStartPoint(taskTip).call();
        }

        GitExecutorBranchCleanupService.TaskCleanupResult result = service.cleanupTask(TASK_ID);

        assertThat(result.ok()).as(result.message()).isTrue();
        GitRemoteGateway.FetchResult after = gateway.fetchInto(platformRepo);
        assertThat(after.remoteRefs()).containsOnlyKeys(TASK_BRANCH, "master");
        try (Git git = Git.open(platformRepo.toFile())) {
            Repository repository = git.getRepository();
            assertThat(repository.exactRef("refs/heads/" + TASK_BRANCH)).isNotNull();
            assertThat(repository.exactRef("refs/heads/" + MERGED_BRANCH)).isNull();
            assertThat(repository.exactRef("refs/heads/" + REJECTED_BRANCH)).isNull();
            assertThat(repository.exactRef("refs/heads/helloai/t7-s3-a1")).isNull();
            assertThat(repository.exactRef("refs/heads/helloai/t7-s4-a1")).isNull();
        }
        assertThat(taskContext.get(GitExecutorBranchCleanupService.STATUS_KEY)).isEqualTo("DONE");
        assertThat(taskContext.get(GitExecutorBranchCleanupService.ERROR_KEY)).isEqualTo("");
        assertThat(events).anyMatch(e -> e.type().equals("git_executor_branch_archived")
                && REJECTED_BRANCH.equals(e.payload().get("sourceBranch")));
    }

    @Test
    @DisplayName("清理失败不能误报：归档 tag 冲突时保留未合入分支并写 FAILED")
    void cleanupTaskRecordsFailureAndKeepsBranchWhenArchiveTagConflicts() throws Exception {
        createMergedTaskBranch();
        createUnmergedAttempt();
        String tag = BranchNaming.archiveTag(REJECTED_BRANCH);
        try (Git git = Git.open(platformRepo.toFile())) {
            Repository repository = git.getRepository();
            // 已有一个同名归档 tag 指向别的提交：不能覆盖归档证据
            try (RevWalk walk = new RevWalk(repository)) {
                git.tag().setName(tag).setObjectId(walk.parseCommit(repository.resolve("master"))).call();
            }
        }
        GitExecutorBranchCleanupService.TaskCleanupResult result = service.cleanupTask(TASK_ID);

        assertThat(result.ok()).isFalse();
        GitRemoteGateway.FetchResult after = gateway.fetchInto(platformRepo);
        assertThat(after.remoteRefs()).containsKey(REJECTED_BRANCH);
        assertThat(taskContext.get(GitExecutorBranchCleanupService.STATUS_KEY)).isEqualTo("FAILED");
        assertThat(String.valueOf(taskContext.get(GitExecutorBranchCleanupService.ERROR_KEY)))
                .isNotBlank();
        assertThat(events).anyMatch(e -> e.type().equals("git_executor_branch_cleanup_failed")
                && "archive_tag".equals(e.payload().get("stage")));
    }

    @Test
    @DisplayName("终态清扫入口：扫描 pending 任务并累计清理结果")
    void sweepPendingProcessesDueTasks() throws Exception {
        createMergedTaskBranch();
        when(contextPort.listTasksPendingExecutorBranchCleanup(10)).thenReturn(List.of(TASK_ID));

        GitExecutorBranchCleanupService.SweepReport report = service.sweepPending(10);

        assertThat(report.scanned()).isEqualTo(1);
        assertThat(report.cleanedBranches()).isGreaterThan(0);
        assertThat(report.failedBranches()).isZero();
        assertThat(taskContext.get(GitExecutorBranchCleanupService.STATUS_KEY)).isEqualTo("DONE");
    }

    private String createMergedTaskBranch() throws Exception {
        try (Git git = Git.open(platformRepo.toFile())) {
            Repository repo = git.getRepository();
            String base = repo.resolve("master").getName();
            git.branchCreate().setName(TASK_BRANCH).setStartPoint(base).call();
            git.branchCreate().setName(MERGED_BRANCH).setStartPoint(base).call();
            git.checkout().setName(MERGED_BRANCH).call();
            writeFile(platformRepo.resolve("executor.txt"), "merged attempt\n");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("executor work").setAuthor("e", "e@local").call();
            git.push().setRemote("origin").setRefSpecs(new RefSpec(
                    "refs/heads/" + MERGED_BRANCH + ":refs/heads/" + MERGED_BRANCH)).call();
            git.checkout().setName(TASK_BRANCH).call();
            git.merge().include(repo.resolve(MERGED_BRANCH))
                    .setFastForward(MergeCommand.FastForwardMode.NO_FF).setCommit(true).call();
            String tip = repo.resolve(TASK_BRANCH).getName();
            git.push().setRemote("origin").setRefSpecs(new RefSpec(
                    "refs/heads/" + TASK_BRANCH + ":refs/heads/" + TASK_BRANCH)).call();
            return tip;
        }
    }

    private String createUnmergedAttempt() throws Exception {
        try (Git git = Git.open(platformRepo.toFile())) {
            Repository repo = git.getRepository();
            String base = repo.resolve("master").getName();
            git.checkout().setName(TASK_BRANCH).call();
            git.branchCreate().setName(REJECTED_BRANCH).setStartPoint(base).call();
            git.checkout().setName(REJECTED_BRANCH).call();
            writeFile(platformRepo.resolve("rejected.txt"), "rejected attempt\n");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("rejected work").setAuthor("e", "e@local").call();
            String sha = repo.resolve(REJECTED_BRANCH).getName();
            git.push().setRemote("origin").setRefSpecs(new RefSpec(
                    "refs/heads/" + REJECTED_BRANCH + ":refs/heads/" + REJECTED_BRANCH)).call();
            git.checkout().setName(TASK_BRANCH).call();
            return sha;
        }
    }

    private String remoteSha(String branch) throws Exception {
        GitRemoteGateway.FetchResult fetched = gateway.fetchInto(platformRepo);
        assertThat(fetched.ok()).as(fetched.message()).isTrue();
        return fetched.remoteRefs().get(branch);
    }

    private static void writeFile(Path path, String content) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }
}
