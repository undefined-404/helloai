package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.SubTaskCommandPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.port.TaskDeliveryStatePort;
import com.helloai.core.agent.port.TaskTimelinePort;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.runtime.sandbox.ExecuteResponse;
import com.helloai.core.agent.runtime.sandbox.SandboxExecutionService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 子任务边界收口单测（`B4-2` 候选集成：候选准备 + 候选验收 + 四值闸门 + FF + 发布 + 清理）。
 *
 * <p>用真本地 bare / 平台仓 / 执行方 clone 而不是 mock JGit：要断言「任务分支没被改」
 * 「远端 ref 没动」「候选父提交关系」「integration 目录已清」只能看真实仓库与 ref。</p>
 */
@DisplayName("子任务边界收口（B4-2 候选集成编排）")
class GitBoundarySyncServiceTest {

    private static final long TASK_ID = 42L;
    private static final long SUB_TASK_ID = 7L;
    private static final String SOURCE_BRANCH = "helloai/t42-s7-a1";
    private static final String TASK_BRANCH = "helloai/t42";

    @TempDir
    Path tempDir;

    private Path remoteBare;
    private Path repoDir;
    private Path integrationDir;
    private Path execRepoDir;
    private String baseSha;
    private GitProperties gitProperties;
    private OpenSandboxProperties sandboxProperties;
    private SandboxExecutionService sandboxStub;
    private AcceptanceVerifier acceptanceVerifier;

    private GitBoundarySyncService service;
    private SubTaskQueryPort subTaskQueryPort;
    private SubTaskCommandPort subTaskCommandPort;
    private TaskTimelinePort taskTimelinePort;
    private GitTaskContextPort gitTaskContextPort;
    private TaskDeliveryStatePort taskDeliveryStatePort;
    private AgentService agentService;
    private GitExecutorBranchCleanupService gitExecutorBranchCleanupService;

    private Map<String, Object> taskContext;
    private Map<String, Object> subTaskContext;
    private final List<StateMove> stateMoves = new ArrayList<>();
    private final List<ManualCall> manualCalls = new ArrayList<>();
    private final List<TimelineCall> timelineEvents = new ArrayList<>();
    private String lastAcceptanceCommand;

    private record StateMove(DeliveryState target, String reason) {
    }

    private record ManualCall(Long subTaskId, String reason, Map<String, Object> extra) {
    }

    private record TimelineCall(String eventType, Map<String, Object> payload) {
    }

    @BeforeEach
    void setUp() throws Exception {
        remoteBare = tempDir.resolve("remote.git");
        Path ws = tempDir.resolve("ws");
        repoDir = ws.resolve("task-" + TASK_ID).resolve("repo");
        integrationDir = ws.resolve("task-" + TASK_ID).resolve("integration").resolve("repo");
        execRepoDir = ws.resolve("task-" + TASK_ID).resolve("exec").resolve("s" + SUB_TASK_ID).resolve("repo");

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
        Files.createDirectories(repoDir.getParent());
        try (Git cloned = Git.cloneRepository()
                .setURI(remoteBare.toUri().toString())
                .setDirectory(repoDir.toFile())
                .call()) {
            assertThat(cloned.getRepository()).isNotNull();
        }

        gitProperties = new GitProperties();
        gitProperties.setEnabled(true);
        GitCredentialsProvider credentials = new GitCredentialsProvider(gitProperties);

        sandboxProperties = new OpenSandboxProperties();
        sandboxProperties.getVolume().setWorkspaceRoot(ws.toString());
        sandboxProperties.setEnabled(true);
        sandboxStub = mock(SandboxExecutionService.class);
        when(sandboxStub.executeForTask(anyLong(), anyLong(), any(), anyString(), any()))
                .thenAnswer(inv -> {
                    lastAcceptanceCommand = inv.getArgument(3);
                    return new ExecuteResponse("ok", 0, false);
                });
        acceptanceVerifier = new AcceptanceVerifier(sandboxStub, sandboxProperties);

        GitWorkspaceLocator locator = new GitWorkspaceLocator(gitProperties, sandboxProperties);
        subTaskQueryPort = mock(SubTaskQueryPort.class);
        subTaskCommandPort = mock(SubTaskCommandPort.class);
        taskTimelinePort = mock(TaskTimelinePort.class);
        gitTaskContextPort = mock(GitTaskContextPort.class);
        taskDeliveryStatePort = mock(TaskDeliveryStatePort.class);
        agentService = mock(AgentService.class);
        gitExecutorBranchCleanupService = mock(GitExecutorBranchCleanupService.class);

        taskContext = new HashMap<>();
        doAnswer(inv -> {
            Map<String, Object> patch = inv.getArgument(1);
            if (patch != null) {
                taskContext.putAll(patch);
            }
            return null;
        }).when(gitTaskContextPort).patchContextInNewTx(eq(TASK_ID), any());
        when(gitTaskContextPort.findContext(TASK_ID)).thenAnswer(inv -> new LinkedHashMap<>(taskContext));

        stateMoves.clear();
        manualCalls.clear();
        timelineEvents.clear();
        when(taskDeliveryStatePort.moveIfRequired(anyLong(), any(), anyString()))
                .thenAnswer(inv -> {
                    stateMoves.add(new StateMove(inv.getArgument(1), inv.getArgument(2)));
                    return true;
                });
        doAnswer(inv -> {
            manualCalls.add(new ManualCall(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)));
            return null;
        }).when(subTaskCommandPort).markManualIntervention(anyLong(), anyString(), any());
        doAnswer(inv -> {
            timelineEvents.add(new TimelineCall(inv.getArgument(2), inv.getArgument(5)));
            return null;
        }).when(taskTimelinePort).recordEvent(any(), any(), anyString(), any(), any(), any());

        subTaskContext = new HashMap<>();
        subTaskContext.put("acceptanceKindDeclared", "AUTOMATED");
        subTaskContext.put(AcceptanceCommand.CONTEXT_KEY, Map.of("cmd", "mvn test", "spec", "maven"));
        subTaskContext.put(GitDispatchPayload.KEY,
                new GitDispatchPayload("file://" + remoteBare, baseSha, SOURCE_BRANCH, "fresh").toMap());

        when(subTaskQueryPort.findById(anyLong())).thenAnswer(inv -> SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .context(new HashMap<>(subTaskContext))
                .build());

        service = newService(new GitRemoteGateway(gitProperties, credentials),
                new GitMergeCoordinator(gitProperties));
    }

    private GitBoundarySyncService newService(GitRemoteGateway gateway, GitMergeCoordinator coordinator) {
        return new GitBoundarySyncService(gitProperties,
                new GitWorkspaceLocator(gitProperties, sandboxProperties),
                gateway, coordinator,
                new ExecutorBranchService(url -> java.util.Set.of()),
                subTaskQueryPort, subTaskCommandPort, taskTimelinePort, acceptanceVerifier,
                gitTaskContextPort, null, taskDeliveryStatePort, agentService,
                gitExecutorBranchCleanupService);
    }

    private void withInternalExecPayload() {
        subTaskContext.put(GitDispatchPayload.KEY,
                new GitDispatchPayload("file://" + remoteBare, baseSha, SOURCE_BRANCH, "fresh",
                        "/workspace/exec/s" + SUB_TASK_ID + "/repo").toMap());
    }

    private void withDocKind() {
        subTaskContext.put("acceptanceKindDeclared", "STRUCTURAL");
        subTaskContext.remove(AcceptanceCommand.CONTEXT_KEY);
    }

    private void withNoCommandCodeKind() {
        subTaskContext.put("acceptanceKindDeclared", "AUTOMATED");
        subTaskContext.remove(AcceptanceCommand.CONTEXT_KEY);
    }

    private void sandboxExit(int exitCode, String output) {
        when(sandboxStub.executeForTask(anyLong(), anyLong(), any(), anyString(), any()))
                .thenAnswer(inv -> {
                    lastAcceptanceCommand = inv.getArgument(3);
                    return new ExecuteResponse(output, exitCode, false);
                });
    }

    private String externalAgentPush(String branch, String file, String content) throws Exception {
        return externalAgentPushFrom(branch, "master", file, content);
    }

    private String externalAgentPushFrom(String branch, String startRef, String file, String content) throws Exception {
        Path ext = tempDir.resolve("ext-" + branch.replace('/', '-') + "-" + System.nanoTime());
        try (Git cloned = Git.cloneRepository()
                .setURI(remoteBare.toUri().toString())
                .setDirectory(ext.toFile()).call()) {
            assertThat(cloned.getRepository()).isNotNull();
        }
        String sha;
        try (Git git = Git.open(ext.toFile())) {
            git.checkout().setCreateBranch(true).setName(branch)
                    .setStartPoint("refs/remotes/origin/" + startRef).call();
            Path target = ext.resolve(file);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content);
            git.add().addFilepattern(".").call();
            sha = git.commit().setMessage(file + " by external agent")
                    .setAuthor("ext", "ext@local").call().getName();
            git.push().setRemote(remoteBare.toUri().toString())
                    .setRefSpecs(new RefSpec("refs/heads/" + branch + ":refs/heads/" + branch)).call();
        }
        return sha;
    }

    /**
     * 把平台任务仓替换成 depth=1 的浅克隆（真实部署 cloneDepth 默认 1）。
     * JGit 从浅克隆源再 clone 不会继承 .git/shallow，因此这里必须保留该文件供回归复现。
     */
    private void shallowClonePlatformRepo() throws Exception {
        if (Files.exists(repoDir)) {
            org.eclipse.jgit.util.FileUtils.delete(repoDir.toFile(), org.eclipse.jgit.util.FileUtils.RECURSIVE);
        }
        Files.createDirectories(repoDir.getParent());
        try (Git ignored = Git.cloneRepository()
                .setURI(remoteBare.toUri().toString())
                .setDirectory(repoDir.toFile())
                .setBranch("master")
                .setDepth(1)
                .call()) {
            // close
        }
        assertThat(repoDir.resolve(".git/shallow")).isRegularFile();
    }

    /** 内部执行方独立 clone：在 exec/s7/repo 里建执行者分支并提交（不推远端）。 */
    private String internalExecutorCommit(String file, String content) throws Exception {
        try (Git cloned = Git.cloneRepository()
                .setURI(remoteBare.toUri().toString())
                .setDirectory(execRepoDir.toFile()).call()) {
            assertThat(cloned.getRepository()).isNotNull();
        }
        try (Git git = Git.open(execRepoDir.toFile())) {
            git.checkout().setCreateBranch(true).setName(SOURCE_BRANCH)
                    .setStartPoint("origin/master").call();
            Path target = execRepoDir.resolve(file);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content);
            git.add().addFilepattern(".").call();
            return git.commit().setMessage(file + " by internal executor")
                    .setAuthor("e", "e@local").call().getName();
        }
    }

    /** 建任务分支（本地 + 远端）指向 baseSha，模拟已有任务分支基线。 */
    private void seedTaskBranchAtBase() throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            RefUpdate update = git.getRepository().updateRef(Constants.R_HEADS + TASK_BRANCH);
            update.setNewObjectId(ObjectId.fromString(baseSha));
            update.setForceUpdate(false);
            update.update();
        }
        try (Git bare = Git.open(remoteBare.toFile())) {
            RefUpdate update = bare.getRepository().updateRef(Constants.R_HEADS + TASK_BRANCH);
            update.setNewObjectId(ObjectId.fromString(baseSha));
            update.setForceUpdate(false);
            update.update();
        }
    }

    /** 在远端任务分支上追加一个提交（任务分支前进，用于候选基线移动 / 冲突夹具）。 */
    private String advanceTaskBranchOnRemote(String file, String content) throws Exception {
        Path mover = tempDir.resolve("mover-" + System.nanoTime());
        try (Git cloned = Git.cloneRepository()
                .setURI(remoteBare.toUri().toString())
                .setDirectory(mover.toFile()).call()) {
            assertThat(cloned.getRepository()).isNotNull();
        }
        try (Git git = Git.open(mover.toFile())) {
            boolean exists = git.getRepository().exactRef("refs/remotes/origin/" + TASK_BRANCH) != null;
            if (exists) {
                git.checkout().setCreateBranch(true).setName(TASK_BRANCH)
                        .setStartPoint("refs/remotes/origin/" + TASK_BRANCH).call();
            } else {
                git.checkout().setCreateBranch(true).setName(TASK_BRANCH)
                        .setStartPoint("refs/remotes/origin/master").call();
            }
            Path target = mover.resolve(file);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content);
            git.add().addFilepattern(".").call();
            String sha = git.commit().setMessage(file + " moves task branch")
                    .setAuthor("m", "m@local").call().getName();
            git.push().setRemote(remoteBare.toUri().toString())
                    .setRefSpecs(new RefSpec("refs/heads/" + TASK_BRANCH + ":refs/heads/" + TASK_BRANCH))
                    .call();
            return sha;
        }
    }

    private String remoteSha(String branch) throws Exception {
        try (Git bare = Git.open(remoteBare.toFile())) {
            var ref = bare.getRepository().exactRef(Constants.R_HEADS + branch);
            return ref == null || ref.getObjectId() == null ? null : ref.getObjectId().getName();
        }
    }

    private String localSha(String branch) throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            var ref = git.getRepository().exactRef(Constants.R_HEADS + branch);
            return ref == null || ref.getObjectId() == null ? null : ref.getObjectId().getName();
        }
    }

    private String headSha() throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            ObjectId id = git.getRepository().resolve(Constants.HEAD);
            return id == null ? null : id.getName();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> deliveryEvidence() {
        Object raw = taskContext.get("gitDelivery");
        return raw instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private boolean candidateRefExistsInPlatform() throws Exception {
        try (Git git = Git.open(repoDir.toFile())) {
            var refs = git.getRepository().getRefDatabase().getRefsByPrefix("refs/helloai-candidates/");
            return !refs.isEmpty();
        }
    }

    private List<String> stateNames() {
        return stateMoves.stream().map(m -> m.target().name()).toList();
    }

    @Nested
    @DisplayName("候选成功路径：先验后审 + 四值闸门 + FF + 发布 + 清理")
    class CandidateSuccess {

        @Test
        @DisplayName("★外部执行者分支：候选验收在 /workspace/integration/repo，审核通过后 FF 任务分支并读回 publishedSha")
        void externalCandidatePrepareThenPromotePublishesFourEqualShas() throws Exception {
            String execSha = externalAgentPush(SOURCE_BRANCH, "remote-work.txt", "from remote agent\n");

            GitBoundarySyncService.Result prepared =
                    service.prepareAndVerifyForReview(SUB_TASK_ID);

            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            assertThat(prepared.published()).isFalse();
            String candidateSha = prepared.headSha();
            assertThat(candidateSha).isNotBlank().isNotEqualTo(baseSha);
            assertThat(integrationDir.resolve(".git")).isDirectory();

            Map<String, Object> evidence = deliveryEvidence();
            assertThat(evidence.get("baseSha")).isEqualTo(baseSha);
            assertThat(evidence.get("candidateSha")).isEqualTo(candidateSha);
            assertThat(evidence.get("verifiedSha")).isEqualTo(candidateSha);
            assertThat(evidence.get("candidateWorkDir")).isEqualTo("/workspace/integration/repo");
            assertThat(String.valueOf(evidence.get("candidateDiff"))).contains("remote-work.txt");
            assertThat(evidence.get("acceptanceStatus")).isEqualTo("PASSED");
            assertThat(evidence.get("integrationCleaned")).isEqualTo(false);
            assertThat(lastAcceptanceCommand)
                    .contains("cd '/workspace/integration/repo'")
                    .doesNotContain("cd '/workspace/repo'");
            assertThat(stateNames()).containsExactly("INTEGRATING", "VERIFYING", "REVIEWING");
            assertThat(remoteSha(TASK_BRANCH)).as("审核前不得发布任务分支").isNull();
            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, candidateSha)).isTrue();

            GitBoundarySyncService.Result promoted = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(promoted.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            assertThat(promoted.published()).isTrue();
            assertThat(promoted.headSha()).isEqualTo(candidateSha);
            assertThat(localSha(TASK_BRANCH)).isEqualTo(candidateSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(candidateSha);
            try (Git git = Git.open(repoDir.toFile())) {
                assertThat(git.log().add(git.getRepository().resolve(Constants.R_HEADS + TASK_BRANCH))
                        .call()).anySatisfy(c -> assertThat(c.getName()).isEqualTo(execSha));
                var candidateCommit = git.getRepository().parseCommit(ObjectId.fromString(candidateSha));
                assertThat(candidateCommit.getParentCount()).isEqualTo(2);
                assertThat(candidateCommit.getParent(0).getId().getName())
                        .as("候选第一父提交必须是任务分支基线").isEqualTo(baseSha);
            }
            Map<String, Object> finalEvidence = deliveryEvidence();
            assertThat(finalEvidence.get("candidateSha")).isEqualTo(candidateSha);
            assertThat(finalEvidence.get("verifiedSha")).isEqualTo(candidateSha);
            assertThat(finalEvidence.get("reviewedSha")).isEqualTo(candidateSha);
            assertThat(finalEvidence.get("publishedSha")).isEqualTo(candidateSha);
            assertThat(finalEvidence.get("postFfTip")).isEqualTo(candidateSha);
            assertThat(finalEvidence.get("preFfTip")).isEqualTo("ABSENT");
            assertThat(finalEvidence.get("integrationCleaned")).isEqualTo(true);
            assertThat(finalEvidence.get("reason")).isNull();
            assertThat(finalEvidence.get("publishedAt")).isNotNull();
            assertThat(integrationDir).doesNotExist();
            assertThat(stateNames()).containsExactly(
                    "INTEGRATING", "VERIFYING", "REVIEWING", "READY_FOR_HUMAN");
            assertThat(manualCalls).isEmpty();
            assertThat(timelineEvents)
                    .anySatisfy(e -> assertThat(e.eventType())
                            .isEqualTo(TimelineEventCode.GIT_BOUNDARY_SYNCED.code()))
                    .anySatisfy(e -> assertThat(e.eventType())
                            .isEqualTo(TimelineEventCode.GIT_ACCEPTANCE_VERIFIED.code()));
            TimelineCall synced = timelineEvents.stream()
                    .filter(e -> TimelineEventCode.GIT_BOUNDARY_SYNCED.code().equals(e.eventType()))
                    .findFirst().orElseThrow();
            assertThat(synced.payload()).containsEntry("candidateSha", candidateSha)
                    .containsEntry("publishedSha", candidateSha)
                    .containsEntry("baseSha", baseSha);
            verify(gitExecutorBranchCleanupService).cleanupMergedAttempt(
                    TASK_ID, SUB_TASK_ID, SOURCE_BRANCH, candidateSha, null);
        }

        @Test
        @DisplayName("★内部执行方独立 clone（带 workDir）：候选从 exec clone 取回并发布；已有任务分支基线保持第一父提交")
        void internalExecutorCloneCandidateAndExistingTaskBranch() throws Exception {
            seedTaskBranchAtBase();
            withInternalExecPayload();
            String execSha = internalExecutorCommit("exec-work.txt", "from exec clone\n");

            GitBoundarySyncService.Result prepared =
                    service.prepareAndVerifyForReview(SUB_TASK_ID);
            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            String candidateSha = prepared.headSha();
            assertThat(deliveryEvidence().get("verifiedSha")).isEqualTo(candidateSha);
            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, candidateSha)).isTrue();

            GitBoundarySyncService.Result promoted = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(promoted.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            assertThat(promoted.published()).isTrue();
            assertThat(localSha(TASK_BRANCH)).isEqualTo(candidateSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(candidateSha);
            assertThat(deliveryEvidence().get("preFfTip")).isEqualTo(baseSha);
            try (Git git = Git.open(repoDir.toFile())) {
                assertThat(git.log().add(git.getRepository().resolve(Constants.R_HEADS + TASK_BRANCH))
                        .call()).anySatisfy(c -> assertThat(c.getName()).isEqualTo(execSha));
            }
            assertThat(integrationDir).doesNotExist();
            assertThat(deliveryEvidence().get("integrationCleaned")).isEqualTo(true);
        }

        @Test
        @DisplayName("★外部执行者旧载荷带 workDir：仍从真实远端取回，不读内部 exec clone")
        void externalLegacyPayloadWithWorkDirStillFetchesRemote() throws Exception {
            externalAgentPush(SOURCE_BRANCH, "legacy-workdir.txt", "from remote agent\n");
            subTaskContext.put(GitDispatchPayload.KEY,
                    new GitDispatchPayload("file://" + remoteBare, baseSha, SOURCE_BRANCH, "fresh",
                            "/workspace/exec/s" + SUB_TASK_ID + "/repo").toMap());
            long externalAgentId = 9001L;
            when(subTaskQueryPort.findById(anyLong())).thenAnswer(inv -> SubTaskSnapshot.builder()
                    .id(SUB_TASK_ID)
                    .taskId(TASK_ID)
                    .assignedAgentId(externalAgentId)
                    .context(new HashMap<>(subTaskContext))
                    .build());
            when(agentService.getProfileById(externalAgentId)).thenReturn(AgentProfileSnapshot.builder()
                    .id(externalAgentId)
                    .accessType(AgentAccessType.CLI_CLIENT)
                    .build());

            GitBoundarySyncService.Result prepared =
                    service.prepareAndVerifyForReview(SUB_TASK_ID);

            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            assertThat(String.valueOf(deliveryEvidence().get("candidateDiff")))
                    .contains("legacy-workdir.txt");
            assertThat(String.valueOf(deliveryEvidence().get("candidateDiff")))
                    .contains("### 变更文件（1）")
                    .contains("- ADD legacy-workdir.txt");
            assertThat(String.valueOf(deliveryEvidence().get("candidateDiff")))
                    .contains("from remote agent");
        }

        @Test
        @DisplayName("★平台仓为浅克隆（depth=1）：候选集成继承边界，外部提交不再因缺父提交失败")
        void externalCandidateFromShallowPlatformRepo() throws Exception {
            shallowClonePlatformRepo();
            externalAgentPush(SOURCE_BRANCH, "shallow-platform.txt", "from remote agent\n");

            GitBoundarySyncService.Result prepared =
                    service.prepareAndVerifyForReview(SUB_TASK_ID);

            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            assertThat(String.valueOf(deliveryEvidence().get("candidateDiff")))
                    .contains("shallow-platform.txt");
        }

        @Test
        @DisplayName("FIX-7：patch 超过 64k 被截断时，从候选提交补全 changed 文件正文")
        void truncatedPatchIncludesCandidateFileContentFallback() throws Exception {
            externalAgentPush(SOURCE_BRANCH, "large-patch.txt", "x".repeat(70_000));

            GitBoundarySyncService.Result prepared =
                    service.prepareAndVerifyForReview(SUB_TASK_ID);

            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            String diff = String.valueOf(deliveryEvidence().get("candidateDiff"));
            assertThat(diff).contains("[... candidate diff 已截断，原长");
            assertThat(diff).contains("### 候选文件正文补全");
            assertThat(diff).contains("#### large-patch.txt（70000 字符）");
            assertThat(diff).contains("x".repeat(1_000));
        }

        @Test
        @DisplayName("★平台仓 HEAD 停在任务分支：发布后工作区同步到候选 tip，index 不残留，下一次前进不再报脏")
        void promoteSyncsPlatformWorktreeWhenHeadOnTaskBranch() throws Exception {
            seedTaskBranchAtBase();
            try (Git git = Git.open(repoDir.toFile())) {
                git.checkout().setName(TASK_BRANCH).call();
            }
            assertThat(headSha()).isEqualTo(baseSha);
            externalAgentPush(SOURCE_BRANCH, "remote-work.txt", "from remote agent\n");

            GitBoundarySyncService.Result prepared = service.prepareAndVerifyForReview(SUB_TASK_ID);
            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            String candidateSha = prepared.headSha();
            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, candidateSha)).isTrue();
            GitBoundarySyncService.Result promoted = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(promoted.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            assertThat(localSha(TASK_BRANCH)).isEqualTo(candidateSha);
            assertThat(headSha()).as("HEAD 应随任务分支 ref 一起前进").isEqualTo(candidateSha);
            try (Git git = Git.open(repoDir.toFile())) {
                assertThat(git.status().call().isClean())
                        .as("发布后平台仓不得残留只暂存的删除").isTrue();
            }
            assertThat(repoDir.resolve("remote-work.txt")).exists();

            GitBoundarySyncService.Result advanced = service.fastForwardWorkspace(TASK_ID);
            assertThat(advanced.outcome()).isNotEqualTo(GitBoundarySyncService.Outcome.MERGE_FAILED);
        }

        @Test
        @DisplayName("★平台仓有未提交改动：发布不覆盖用户改动，下一次前进仍 fail-close 报脏")
        void promoteKeepsDirtyWorktreeAndFastForwardStillRefuses() throws Exception {
            seedTaskBranchAtBase();
            try (Git git = Git.open(repoDir.toFile())) {
                git.checkout().setName(TASK_BRANCH).call();
            }
            Path dirty = repoDir.resolve("local-edit.txt");
            Files.writeString(dirty, "user edit\n");
            externalAgentPush(SOURCE_BRANCH, "remote-work.txt", "from remote agent\n");
            GitBoundarySyncService.Result prepared = service.prepareAndVerifyForReview(SUB_TASK_ID);
            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            String candidateSha = prepared.headSha();
            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, candidateSha)).isTrue();

            GitBoundarySyncService.Result promoted = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(promoted.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            assertThat(localSha(TASK_BRANCH)).isEqualTo(candidateSha);
            assertThat(dirty).exists();
            assertThat(Files.readString(dirty)).isEqualTo("user edit\n");
            GitBoundarySyncService.Result advanced = service.fastForwardWorkspace(TASK_ID);
            assertThat(advanced.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGE_FAILED);
            assertThat(advanced.message()).contains("未提交改动");
        }

        @Test
        @DisplayName("文档档 NOT_APPLICABLE：跳过 verified 等值，但 reviewed == published == candidate 仍成立")
        void docKindSkipsVerifiedOnly() throws Exception {
            withDocKind();
            externalAgentPush(SOURCE_BRANCH, "docs.md", "# doc\n");

            GitBoundarySyncService.Result prepared =
                    service.prepareAndVerifyForReview(SUB_TASK_ID);
            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            String candidateSha = prepared.headSha();
            assertThat(deliveryEvidence().get("acceptanceStatus")).isEqualTo("NOT_APPLICABLE");
            assertThat(deliveryEvidence().get("verifiedSha")).isNull();
            verify(sandboxStub, never()).executeForTask(anyLong(), anyLong(), any(), anyString(), any());
            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, candidateSha)).isTrue();

            GitBoundarySyncService.Result promoted = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(promoted.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            assertThat(promoted.published()).isTrue();
            Map<String, Object> evidence = deliveryEvidence();
            assertThat(evidence.get("verifiedSha")).isNull();
            assertThat(evidence.get("reviewedSha")).isEqualTo(candidateSha);
            assertThat(evidence.get("publishedSha")).isEqualTo(candidateSha);
            assertThat(evidence.get("candidateSha")).isEqualTo(candidateSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(candidateSha);
            assertThat(integrationDir).doesNotExist();
        }

        @Test
        @DisplayName("在途审核子任务（无 candidate）直接 approve ⇒ 先补候选集成 + 候选验收再 FF/publish")
        void inTransitApprovalPreparesCandidateFirst() throws Exception {
            externalAgentPush(SOURCE_BRANCH, "in-transit.txt", "retrofit\n");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            assertThat(result.published()).isTrue();
            String candidateSha = result.headSha();
            assertThat(candidateSha).isNotBlank();
            assertThat(deliveryEvidence().get("candidateSha")).isEqualTo(candidateSha);
            assertThat(deliveryEvidence().get("verifiedSha")).isEqualTo(candidateSha);
            assertThat(deliveryEvidence().get("reviewedSha")).isEqualTo(candidateSha);
            assertThat(deliveryEvidence().get("publishedSha")).isEqualTo(candidateSha);
            assertThat(stateNames()).containsExactly(
                    "INTEGRATING", "VERIFYING", "REVIEWING", "READY_FOR_HUMAN");
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(candidateSha);
            assertThat(integrationDir).doesNotExist();
        }

        @Test
        @DisplayName("重复收口（幂等）：远端已是候选 ⇒ ALREADY_SYNCED，sha 不变且候选目录清理")
        void repeatApprovalIsIdempotent() throws Exception {
            externalAgentPush(SOURCE_BRANCH, "remote-work.txt", "from remote agent\n");
            GitBoundarySyncService.Result first = service.onSubTaskApproved(SUB_TASK_ID);
            assertThat(first.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGED_AND_PUBLISHED);
            String candidateSha = first.headSha();

            GitBoundarySyncService.Result second = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(second.outcome()).isEqualTo(GitBoundarySyncService.Outcome.ALREADY_SYNCED);
            assertThat(second.published()).isTrue();
            assertThat(localSha(TASK_BRANCH)).isEqualTo(candidateSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(candidateSha);
            assertThat(deliveryEvidence().get("publishedSha")).isEqualTo(candidateSha);
            assertThat(integrationDir).doesNotExist();
        }

        @Test
        @DisplayName("★并发闭环: 候选已就绪时再次 prepareAndVerifyForReview 直接返回 CANDIDATE_READY，不重做/不清证据")
        void prepareAndVerifyForReviewIsIdempotentWhenCandidateReady() throws Exception {
            externalAgentPush(SOURCE_BRANCH, "feature.txt", "feature\n");
            GitBoundarySyncService.Result first = service.prepareAndVerifyForReview(SUB_TASK_ID);
            assertThat(first.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            String candidateSha = first.headSha();
            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, candidateSha)).isTrue();
            int movesBefore = stateMoves.size();
            int manualBefore = manualCalls.size();
            String diffBefore = String.valueOf(deliveryEvidence().get("candidateDiff"));

            GitBoundarySyncService.Result second = service.prepareAndVerifyForReview(SUB_TASK_ID);

            assertThat(second.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            assertThat(second.headSha()).isEqualTo(candidateSha);
            assertThat(stateMoves).as("已就绪不得重迁 INTEGRATING/VERIFYING/REVIEWING").hasSize(movesBefore);
            assertThat(manualCalls).hasSize(manualBefore);
            Map<String, Object> evidence = deliveryEvidence();
            assertThat(evidence.get("candidateSha")).isEqualTo(candidateSha);
            assertThat(evidence.get("verifiedSha")).isEqualTo(candidateSha);
            assertThat(evidence.get("reviewedSha")).as("先到者写入的 reviewedSha 不得被二次 prepare 清空")
                    .isEqualTo(candidateSha);
            assertThat(evidence.get("candidateDiff")).isEqualTo(diffBefore);
            assertThat(integrationDir.resolve(".git")).isDirectory();
        }
    }

    @Nested
    @DisplayName("验收失败 / 未声明 / 环境不可用：任务分支前后一致 + 候选清理")
    class AcceptanceFailures {

        @Test
        @DisplayName("★首个任务分支不存在 + 验收失败：任务分支保持 ABSENT、远端不发布、候选不可达、目录清理")
        void acceptanceFailureWithAbsentBaseline() throws Exception {
            externalAgentPush(SOURCE_BRANCH, "bad.txt", "bad\n");
            sandboxExit(1, "2 tests failed");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.ACCEPTANCE_FAILED);
            assertThat(result.published()).isFalse();
            assertThat(localSha(TASK_BRANCH)).isNull();
            assertThat(remoteSha(TASK_BRANCH)).isNull();
            assertThat(headSha()).isEqualTo(baseSha);
            assertThat(candidateRefExistsInPlatform()).isFalse();
            assertThat(integrationDir).doesNotExist();
            Map<String, Object> evidence = deliveryEvidence();
            assertThat(evidence.get("integrationCleaned")).isEqualTo(true);
            String candidateSha = String.valueOf(evidence.get("candidateSha"));
            assertThat(candidateSha).isNotBlank();
            try (Git git = Git.open(repoDir.toFile())) {
                assertThatThrownBy(() -> git.getRepository().parseCommit(ObjectId.fromString(candidateSha)))
                        .as("验收失败时候选对象不应被搬进平台仓（任务分支/对象均未变）")
                        .isInstanceOf(Exception.class);
            }
            assertThat(stateNames()).containsExactly("INTEGRATING", "VERIFYING", "DELIVERY_BLOCKED");
            assertThat(manualCalls).hasSize(1);
            assertThat(manualCalls.get(0).reason()).isEqualTo(GitBoundarySyncService.REASON_ACCEPTANCE_FAILED);
            assertThat(manualCalls.get(0).extra()).containsEntry("candidateSha", candidateSha);
            assertThat(timelineEvents).noneSatisfy(e -> assertThat(e.eventType())
                    .isEqualTo(TimelineEventCode.GIT_BOUNDARY_SYNCED.code()));
        }

        @Test
        @DisplayName("★已有任务分支基线 + 验收失败：本地/远端 ref 与 HEAD 前后完全一致")
        void acceptanceFailureWithExistingBaselineKeepsBranchUnchanged() throws Exception {
            seedTaskBranchAtBase();
            externalAgentPush(SOURCE_BRANCH, "bad.txt", "bad\n");
            String localBefore = localSha(TASK_BRANCH);
            String remoteBefore = remoteSha(TASK_BRANCH);
            String headBefore = headSha();
            sandboxExit(1, "fail");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.ACCEPTANCE_FAILED);
            assertThat(localSha(TASK_BRANCH)).isEqualTo(localBefore).isEqualTo(baseSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(remoteBefore).isEqualTo(baseSha);
            assertThat(headSha()).isEqualTo(headBefore);
            assertThat(integrationDir).doesNotExist();
            assertThat(deliveryEvidence().get("integrationCleaned")).isEqualTo(true);
            assertThat(deliveryEvidence().get("preFfTip")).isEqualTo(baseSha);
        }

        @Test
        @DisplayName("代码档未声明验收命令 ⇒ ACCEPTANCE_NOT_DECLARED（D4），任务分支不变且清理")
        void codeKindWithoutCommandBlocked() throws Exception {
            withNoCommandCodeKind();
            seedTaskBranchAtBase();
            externalAgentPush(SOURCE_BRANCH, "code.txt", "code\n");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.ACCEPTANCE_NOT_DECLARED);
            assertThat(result.published()).isFalse();
            assertThat(localSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(integrationDir).doesNotExist();
            assertThat(manualCalls).hasSize(1);
            assertThat(manualCalls.get(0).reason())
                    .isEqualTo(GitBoundarySyncService.REASON_ACCEPTANCE_NOT_DECLARED);
            assertThat(deliveryEvidence().get("integrationCleaned")).isEqualTo(true);
        }

        @Test
        @DisplayName("验收环境不可用 ⇒ 专用原因码 ACCEPTANCE_ENV_UNAVAILABLE，不当作代码不合格")
        void environmentUnavailableHasOwnReason() throws Exception {
            seedTaskBranchAtBase();
            sandboxProperties.setEnabled(false);
            externalAgentPush(SOURCE_BRANCH, "code.txt", "code\n");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.ACCEPTANCE_ENV_UNAVAILABLE);
            assertThat(result.published()).isFalse();
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(localSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(manualCalls).hasSize(1);
            assertThat(manualCalls.get(0).reason())
                    .isEqualTo(GitBoundarySyncService.REASON_ACCEPTANCE_ENV_UNAVAILABLE);
            assertThat(integrationDir).doesNotExist();
        }

        @Test
        @DisplayName("在途 approve：候选验收失败 ⇒ DELIVERY_BLOCKED 且禁止无 candidate 直接 FF/publish")
        void inTransitApprovalAcceptanceFailureBlocksWithoutPublish() throws Exception {
            seedTaskBranchAtBase();
            sandboxExit(1, "fail");
            externalAgentPush(SOURCE_BRANCH, "bad.txt", "bad\n");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.ACCEPTANCE_FAILED);
            assertThat(result.published()).isFalse();
            assertThat(localSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(stateNames()).last().isEqualTo("DELIVERY_BLOCKED");
            assertThat(integrationDir).doesNotExist();
        }
    }

    @Nested
    @DisplayName("冲突 / 基线移动 / 门禁失败：不 reset、不 force、不发布")
    class FailCloseGuards {

        @Test
        @DisplayName("★合并冲突 ⇒ MERGE_FAILED，任务分支本地/远端不变，候选目录清理")
        void mergeConflictDoesNotTouchTaskBranch() throws Exception {
            seedTaskBranchAtBase();
            String taskTip = advanceTaskBranchOnRemote("README.md", "task side\n");
            externalAgentPush(SOURCE_BRANCH, "README.md", "exec side\n");
            String headBefore = headSha();

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGE_FAILED);
            assertThat(result.published()).isFalse();
            assertThat(localSha(TASK_BRANCH)).isEqualTo(taskTip);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(taskTip);
            assertThat(headSha()).isEqualTo(headBefore);
            assertThat(integrationDir).doesNotExist();
            assertThat(manualCalls).hasSize(1);
            assertThat(manualCalls.get(0).reason()).isEqualTo(GitBoundarySyncService.REASON_MERGE_FAILED);
            assertThat(deliveryEvidence().get("integrationCleaned")).isEqualTo(true);
            assertThat(stateNames()).last().isEqualTo("DELIVERY_BLOCKED");
        }

        @Test
        @DisplayName("★候选生成后远端任务分支前进（FF / 第一父提交失败）⇒ CANDIDATE_BASE_MOVED fail-close，不 reset/不 force/不发布")
        void taskBranchMovedAfterCandidateBlocksWithoutForce() throws Exception {
            seedTaskBranchAtBase();
            externalAgentPush(SOURCE_BRANCH, "feature.txt", "feature\n");
            GitBoundarySyncService.Result prepared = service.prepareAndVerifyForReview(SUB_TASK_ID);
            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            String candidateSha = prepared.headSha();
            String movedSha = advanceTaskBranchOnRemote("other.txt", "someone else moved task\n");
            assertThat(movedSha).isNotEqualTo(baseSha).isNotEqualTo(candidateSha);
            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, candidateSha)).isTrue();
            String localBefore = localSha(TASK_BRANCH);
            String remoteBefore = remoteSha(TASK_BRANCH);

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.DELIVERY_MISMATCH);
            assertThat(result.published()).isFalse();
            assertThat(result.message()).contains("fail-close").contains("不 reset");
            assertThat(localSha(TASK_BRANCH)).isEqualTo(localBefore).isEqualTo(baseSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(remoteBefore).isEqualTo(movedSha);
            assertThat(deliveryEvidence().get("reason")).isEqualTo(GitBoundarySyncService.KEY_CANDIDATE_BASE_MOVED);
            assertThat(deliveryEvidence().get("actualTipAtFf")).isEqualTo(baseSha);
            assertThat(deliveryEvidence().get("integrationCleaned")).isEqualTo(true);
            assertThat(integrationDir).doesNotExist();
            assertThat(manualCalls).hasSize(1);
            assertThat(manualCalls.get(0).reason()).isEqualTo(GitBoundarySyncService.REASON_DELIVERY_MISMATCH);
            assertThat(manualCalls.get(0).extra())
                    .containsEntry("reason", GitBoundarySyncService.KEY_CANDIDATE_BASE_MOVED)
                    .containsEntry("candidateSha", candidateSha);
            assertThat(manualCalls.get(0).extra().get("message").toString())
                    .contains("不 reset").doesNotContain("rollbackTaskBranch 已");
            assertThat(candidateRefExistsInPlatform())
                    .as("第一父提交检查先于候选对象搬运，不留下内部候选 ref").isFalse();
            assertThat(stateNames()).last().isEqualTo("DELIVERY_BLOCKED");
        }

        @Test
        @DisplayName("★S3: 执行者分支不存在 ⇒ NOTHING_TO_SYNC（不是失败），不挂人工标记、不写 DELIVERY_BLOCKED、不发布")
        void remoteBranchAbsentIsNothingToSync() throws Exception {
            seedTaskBranchAtBase();

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.NOTHING_TO_SYNC);
            assertThat(result.ok()).isTrue();
            verify(subTaskCommandPort, never()).markManualIntervention(anyLong(), anyString(), any());
            assertThat(stateNames()).doesNotContain(DeliveryState.DELIVERY_BLOCKED.name());
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(localSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(integrationDir).doesNotExist();
        }

        @Test
        @DisplayName("★S3: 候选准备遇执行者分支不存在 ⇒ NOTHING_TO_SYNC，清候选目录写证据但不写 DELIVERY_BLOCKED")
        void prepareRemoteBranchAbsentIsNothingToSyncWithoutBlocking() throws Exception {
            seedTaskBranchAtBase();

            GitBoundarySyncService.Result result = service.prepareAndVerifyForReview(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.NOTHING_TO_SYNC);
            assertThat(result.ok()).isTrue();
            assertThat(stateNames()).doesNotContain(DeliveryState.DELIVERY_BLOCKED.name());
            assertThat(deliveryEvidence().get("integrationCleaned")).isEqualTo(true);
            assertThat(manualCalls).isEmpty();
            assertThat(integrationDir).doesNotExist();
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(localSha(TASK_BRANCH)).isEqualTo(baseSha);
        }

        @Test
        @DisplayName("★S4: 证据缺 reviewedSha ⇒ DELIVERY_MISMATCH（REVIEWED_SHA_MISSING），任务分支不动、不发布")
        void missingReviewedShaBlocksAtPrePublishGate() throws Exception {
            seedTaskBranchAtBase();
            externalAgentPush(SOURCE_BRANCH, "feature.txt", "feature\n");
            GitBoundarySyncService.Result prepared = service.prepareAndVerifyForReview(SUB_TASK_ID);
            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            assertThat(prepared.headSha()).isNotBlank();
            assertThat(deliveryEvidence().get("reviewedSha")).isNull();

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.DELIVERY_MISMATCH);
            assertThat(result.published()).isFalse();
            assertThat(localSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(candidateRefExistsInPlatform()).isFalse();
            assertThat(deliveryEvidence().get("gateReason")).isEqualTo("REVIEWED_SHA_MISSING");
            assertThat(deliveryEvidence().get("publishedSha")).isNull();
            assertThat(integrationDir).doesNotExist();
            assertThat(stateNames()).last().isEqualTo(DeliveryState.DELIVERY_BLOCKED.name());
            assertThat(manualCalls).hasSize(1);
            assertThat(manualCalls.get(0).reason()).isEqualTo(GitBoundarySyncService.REASON_DELIVERY_MISMATCH);
            assertThat(manualCalls.get(0).extra()).containsEntry("gateReason", "REVIEWED_SHA_MISSING");
        }

        @Test
        @DisplayName("★S4: reviewedSha 与 candidateSha 不等 ⇒ REVIEWED_SHA_MISMATCH，任务分支不动、不发布")
        void mismatchedReviewedShaBlocksAtPrePublishGate() throws Exception {
            seedTaskBranchAtBase();
            externalAgentPush(SOURCE_BRANCH, "feature.txt", "feature\n");
            GitBoundarySyncService.Result prepared = service.prepareAndVerifyForReview(SUB_TASK_ID);
            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, prepared.headSha())).isTrue();
            deliveryEvidence().put("reviewedSha", "1111111111111111111111111111111111111111");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.DELIVERY_MISMATCH);
            assertThat(result.published()).isFalse();
            assertThat(localSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(candidateRefExistsInPlatform()).isFalse();
            assertThat(deliveryEvidence().get("gateReason")).isEqualTo("REVIEWED_SHA_MISMATCH");
            assertThat(integrationDir).doesNotExist();
            assertThat(stateNames()).last().isEqualTo(DeliveryState.DELIVERY_BLOCKED.name());
        }

        @Test
        @DisplayName("★S4: recordReviewedSha 只接受同子任务 + 同候选 sha，拒绝错配且不改写既有证据")
        void recordReviewedShaValidatesSubTaskAndCandidateSha() throws Exception {
            externalAgentPush(SOURCE_BRANCH, "feature.txt", "feature\n");
            GitBoundarySyncService.Result prepared = service.prepareAndVerifyForReview(SUB_TASK_ID);
            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            String candidateSha = prepared.headSha();

            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, "deadbeef")).isFalse();
            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID + 1, candidateSha)).isFalse();
            assertThat(deliveryEvidence().get("reviewedSha")).isNull();
            assertThat(deliveryEvidence().get("candidateSha")).isEqualTo(candidateSha);

            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, candidateSha)).isTrue();
            assertThat(deliveryEvidence().get("reviewedSha")).isEqualTo(candidateSha);
            assertThat(deliveryEvidence().get("candidateSha")).isEqualTo(candidateSha);
            assertThat(deliveryEvidence().get("candidateDiff")).isNotNull();
        }

        @Test
        @DisplayName("执行者分支名非法 ⇒ MERGE_FAILED，远端任务分支不被创建")
        void nonExecutorBranchRejected() throws Exception {
            seedTaskBranchAtBase();
            subTaskContext.put(GitDispatchPayload.KEY,
                    new GitDispatchPayload("file://" + remoteBare, baseSha, TASK_BRANCH, "fresh").toMap());

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGE_FAILED);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(manualCalls).hasSize(1);
            assertThat(manualCalls.get(0).reason()).isEqualTo(GitBoundarySyncService.REASON_MERGE_FAILED);
        }

        @Test
        @DisplayName("内部执行方 clone 不存在 ⇒ MERGE_FAILED（不是 NOTHING_TO_SYNC）")
        void missingExecutorCloneIsMergeFailure() {
            withInternalExecPayload();

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.MERGE_FAILED);
            assertThat(manualCalls).hasSize(1);
            assertThat(manualCalls.get(0).reason()).isEqualTo(GitBoundarySyncService.REASON_MERGE_FAILED);
            assertThat(integrationDir).doesNotExist();
        }

        @Test
        @DisplayName("无 git 载荷 ⇒ NOT_GIT_TASK；git 未启用 ⇒ NOT_GIT_TASK（零副作用）")
        void nonGitAndDisabledAreNoop() throws Exception {
            subTaskContext.remove(GitDispatchPayload.KEY);
            GitBoundarySyncService.Result noPayload = service.onSubTaskApproved(SUB_TASK_ID);
            assertThat(noPayload.outcome()).isEqualTo(GitBoundarySyncService.Outcome.NOT_GIT_TASK);
            assertThat(noPayload.ok()).isTrue();
            assertThat(stateMoves).isEmpty();

            subTaskContext.put(GitDispatchPayload.KEY,
                    new GitDispatchPayload("file://" + remoteBare, baseSha, SOURCE_BRANCH, "fresh").toMap());
            gitProperties.setEnabled(false);
            GitBoundarySyncService.Result disabled = service.onSubTaskApproved(SUB_TASK_ID);
            assertThat(disabled.outcome()).isEqualTo(GitBoundarySyncService.Outcome.NOT_GIT_TASK);
            assertThat(integrationDir).doesNotExist();
        }

        @Test
        @DisplayName("发布被远端非 FF 拒绝 ⇒ PUBLISH_FAILED，不调用 rollbackTaskBranch、远端不变")
        void publishRejectionDoesNotRollback() throws Exception {
            seedTaskBranchAtBase();
            externalAgentPush(SOURCE_BRANCH, "feature.txt", "feature\n");
            GitBoundarySyncService.Result prepared = service.prepareAndVerifyForReview(SUB_TASK_ID);
            assertThat(prepared.outcome()).isEqualTo(GitBoundarySyncService.Outcome.CANDIDATE_READY);
            assertThat(service.recordReviewedSha(TASK_ID, SUB_TASK_ID, prepared.headSha())).isTrue();
            // 发布瞬间让远端前进：promote 先刷新基线 → 应识别为基线移动，不发布
            String moved = advanceTaskBranchOnRemote("race.txt", "race\n");

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.DELIVERY_MISMATCH);
            assertThat(result.published()).isFalse();
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(moved);
            assertThat(localSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(manualCalls).hasSize(1);
            assertThat(manualCalls.get(0).extra().get("message").toString())
                    .doesNotContain("rollbackTaskBranch 已");
        }
    }

    @Nested
    @DisplayName("B-3 任务锁超时 fail-close 与例外路径 finally 清理")
    class LockTimeoutAndFinallyCleanup {

        @Test
        @DisplayName("★获取任务锁超时 ⇒ TASK_LOCK_TIMEOUT fail-close：DELIVERY_BLOCKED、不发布、挂人工标记")
        void lockTimeoutFailsClosedWithoutPublish() throws Exception {
            seedTaskBranchAtBase();
            externalAgentPush(SOURCE_BRANCH, "feature.txt", "feature\n");
            GitTaskLockService lockService = mock(GitTaskLockService.class);
            doAnswer(inv -> {
                throw new GitTaskLockService.TaskLockTimeoutException(TASK_ID, "timeout");
            }).when(lockService).acquireOrThrow(TASK_ID);
            service = newService(new GitRemoteGateway(gitProperties, new GitCredentialsProvider(gitProperties)),
                    new GitMergeCoordinator(gitProperties, lockService));

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.TASK_LOCK_TIMEOUT);
            assertThat(result.published()).isFalse();
            assertThat(localSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(remoteSha(TASK_BRANCH)).isEqualTo(baseSha);
            assertThat(deliveryEvidence().get("reason")).isEqualTo(GitTaskLockService.REASON_TASK_LOCK_TIMEOUT);
            assertThat(stateMoves).anySatisfy(m -> {
                assertThat(m.target()).isEqualTo(DeliveryState.DELIVERY_BLOCKED);
                assertThat(m.reason()).isEqualTo(GitTaskLockService.REASON_TASK_LOCK_TIMEOUT);
            });
            assertThat(manualCalls).hasSize(1);
            assertThat(manualCalls.get(0).reason()).isEqualTo(GitTaskLockService.REASON_TASK_LOCK_TIMEOUT);
            assertThat(integrationDir).doesNotExist();
        }

        @Test
        @DisplayName("★S5: onSubTaskApproved 抢锁超时保留既有候选证据（candidateSha/candidateDiff/baseSha），只合并超时字段")
        void approveLockTimeoutPreservesExistingEvidence() {
            seedExistingDeliveryEvidence("cand-old", "diff-old");
            GitTaskLockService lockService = mock(GitTaskLockService.class);
            doAnswer(inv -> {
                throw new GitTaskLockService.TaskLockTimeoutException(TASK_ID, "lock wait timeout");
            }).when(lockService).acquireOrThrow(TASK_ID);
            service = newService(new GitRemoteGateway(gitProperties, new GitCredentialsProvider(gitProperties)),
                    new GitMergeCoordinator(gitProperties, lockService));

            GitBoundarySyncService.Result result = service.onSubTaskApproved(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.TASK_LOCK_TIMEOUT);
            Map<String, Object> evidence = deliveryEvidence();
            assertThat(evidence.get("candidateSha")).isEqualTo("cand-old");
            assertThat(evidence.get("candidateDiff")).isEqualTo("diff-old");
            assertThat(evidence.get("baseSha")).isEqualTo(baseSha);
            assertThat(evidence.get("reason")).isEqualTo(GitTaskLockService.REASON_TASK_LOCK_TIMEOUT);
            assertThat(String.valueOf(evidence.get("message"))).contains("lock wait timeout");
            assertThat(evidence.get("subTaskId")).isEqualTo(String.valueOf(SUB_TASK_ID));
        }

        @Test
        @DisplayName("★S5: prepareAndVerifyForReview 抢锁超时同样保留既有候选证据并合并超时字段")
        void prepareLockTimeoutPreservesExistingEvidence() {
            seedExistingDeliveryEvidence("cand-old", "diff-old");
            GitTaskLockService lockService = mock(GitTaskLockService.class);
            doAnswer(inv -> {
                throw new GitTaskLockService.TaskLockTimeoutException(TASK_ID, "lock wait timeout");
            }).when(lockService).acquireOrThrow(TASK_ID);
            service = newService(new GitRemoteGateway(gitProperties, new GitCredentialsProvider(gitProperties)),
                    new GitMergeCoordinator(gitProperties, lockService));

            GitBoundarySyncService.Result result = service.prepareAndVerifyForReview(SUB_TASK_ID);

            assertThat(result.outcome()).isEqualTo(GitBoundarySyncService.Outcome.TASK_LOCK_TIMEOUT);
            Map<String, Object> evidence = deliveryEvidence();
            assertThat(evidence.get("candidateSha")).isEqualTo("cand-old");
            assertThat(evidence.get("candidateDiff")).isEqualTo("diff-old");
            assertThat(evidence.get("baseSha")).isEqualTo(baseSha);
            assertThat(evidence.get("reason")).isEqualTo(GitTaskLockService.REASON_TASK_LOCK_TIMEOUT);
            assertThat(String.valueOf(evidence.get("message"))).contains("lock wait timeout");
            assertThat(evidence.get("subTaskId")).isEqualTo(String.valueOf(SUB_TASK_ID));
        }

        private void seedExistingDeliveryEvidence(String candidateSha, String candidateDiff) {
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("subTaskId", String.valueOf(SUB_TASK_ID));
            evidence.put("baseSha", baseSha);
            evidence.put("candidateSha", candidateSha);
            evidence.put("candidateDiff", candidateDiff);
            taskContext.put("gitDelivery", evidence);
        }

        @Test
        @DisplayName("★意外异常路径：finally 仍清理 integration clone 并落 integrationCleaned=true")
        void unexpectedExceptionStillCleansIntegrationDir() throws Exception {
            externalAgentPush(SOURCE_BRANCH, "feature.txt", "feature\n");
            AtomicInteger fetchCalls = new AtomicInteger();
            GitRemoteGateway throwingGateway = new GitRemoteGateway(gitProperties, new GitCredentialsProvider(gitProperties)) {
                @Override
                public FetchResult fetchInto(java.nio.file.Path dir, CredentialsProvider override) {
                    if (fetchCalls.getAndIncrement() >= 1) {
                        throw new IllegalStateException("gateway boom");
                    }
                    return super.fetchInto(dir, override);
                }
            };
            service = newService(throwingGateway, new GitMergeCoordinator(gitProperties));

            assertThatThrownBy(() -> service.onSubTaskApproved(SUB_TASK_ID))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("gateway boom");

            assertThat(integrationDir).doesNotExist();
            assertThat(deliveryEvidence().get("integrationCleaned")).isEqualTo(true);
            assertThat(localSha(TASK_BRANCH)).isNull();
            assertThat(remoteSha(TASK_BRANCH)).isNull();
        }
    }
}
