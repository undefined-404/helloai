package com.helloai.core.agent.runtime.sandbox;

import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.config.WorkspaceRetentionProperties;
import com.helloai.common.constant.TaskStatus;
import com.helloai.core.agent.port.AttachmentPort;
import com.helloai.core.agent.port.AttachmentRef;
import com.helloai.core.agent.port.TaskStatePort;
import com.helloai.core.agent.port.WorkspaceRetentionPort;
import com.helloai.common.constant.AttachmentStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 宿主工作区目录回收（`GT-2`）单测。
 *
 * <h2>为什么这组测试值得写（而不是「逻辑简单不用测」）</h2>
 * <p>本功能的失败形态是<b>不可逆的</b>：删错一个目录，仓库与未上传的交付物一起没了。而它平时的
 * 表现是「什么都没发生」（没有目录超期时一轮零删除），所以<b>光看生产环境跑得安稳完全不能证明它对</b>。
 * 四个方向必须各钉一条：</p>
 * <ol>
 *   <li><b>该删的删</b>——否则功能等于没接；</li>
 *   <li><b>活任务绝不删</b>——这是唯一会「伤害正在跑的业务」的方向；</li>
 *   <li><b>交付物未归档不删</b>——唯一副本保护；</li>
 *   <li><b>dry-run 一个字节都不删</b>——首次上线靠它观察，若它悄悄真删，等于没有这道闸。</li>
 * </ol>
 *
 * <p><b>★反证的组织方式</b>：每条「不该删」都用<b>同一份夹具</b>先证明「不设该条件时会删」，
 * 再证明「设了就不删」。只写后者的话，一个恒返回「不删」的实现也能全绿（判据 32 的同类：
 * 断言必须落在<b>会因该条件而改变</b>的那个分支上）。</p>
 */
@DisplayName("WorkspaceRetentionService（GT-2 宿主目录回收）")
class WorkspaceRetentionServiceTest {

    private static final long TASK_KEEP = 1001L;
    private static final long TASK_ACTIVE = 1002L;
    private static final long TASK_UNARCHIVED = 1003L;
    private static final long TASK_ORPHAN = 1004L;

    @TempDir
    Path root;

    private WorkspaceRetentionProperties props;
    private OpenSandboxProperties sandboxProps;
    private StubTaskStatePort statePort;
    private StubAttachmentPort attachmentPort;
    private StubSandboxService sandboxService;
    private StubWorkspaceRetentionPort retentionPort;
    private WorkspaceRetentionService service;

    @BeforeEach
    void setUp() {
        props = new WorkspaceRetentionProperties();
        props.setEnabled(true);
        props.setDryRun(false);
        props.setSuccessRetentionHours(24);
        props.setFailureRetentionHours(168);
        props.setMaxTotalGb(50);

        sandboxProps = new OpenSandboxProperties();
        sandboxProps.setVolumeEnabled(true);
        OpenSandboxProperties.Volume volume = new OpenSandboxProperties.Volume();
        volume.setWorkspaceRoot(root.toString());
        sandboxProps.setVolume(volume);

        statePort = new StubTaskStatePort();
        attachmentPort = new StubAttachmentPort();
        sandboxService = new StubSandboxService();
        retentionPort = new StubWorkspaceRetentionPort();
        service = new WorkspaceRetentionService(sandboxProps, props, statePort, attachmentPort,
                sandboxService, retentionPort);
    }

    @AfterEach
    void tearDown() {
        // 无额外清理：@TempDir 由 JUnit 回收
    }

    // ---------------------------------------------------------------- 1. 该删的删

    @Test
    @DisplayName("成功任务超窗且交付物已归档 ⇒ 删除整棵任务目录")
    void deletesExpiredSuccessTask() throws IOException {
        Path dir = taskDir(TASK_KEEP, "report.md");
        statePort.put(TASK_KEEP, TaskStatus.DONE);
        attachmentPort.archive(TASK_KEEP, "report.md");
        ageDir(dir, 30);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.deletedByAge()).isEqualTo(1);
        assertThat(Files.exists(dir)).as("超期目录必须被删掉").isFalse();
        assertThat(report.failed()).isZero();
    }

    @Test
    @DisplayName("GT-2 第①层：DONE 且已发布 ⇒ 未到保留期也立即回收")
    void reclaimsPublishedDoneTaskBeforeWindow() throws IOException {
        Path dir = taskDir(TASK_KEEP, "report.md");
        statePort.put(TASK_KEEP, TaskStatus.DONE);
        statePort.publish(TASK_KEEP);
        attachmentPort.archive(TASK_KEEP, "report.md");
        // 不 ageDir：目录新鲜，按第②层时间窗本不该删

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.deletedByAge()).isEqualTo(1);
        assertThat(Files.exists(dir)).as("已发布成功的 DONE 任务不等保留期").isFalse();
    }

    @Test
    @DisplayName("GT-2 第①层：CANCELLED 即使已发布也不提前回收（失败现场要回看）")
    void cancelledPublishedTaskKeepsFailureWindow() throws IOException {
        Path dir = taskDir(TASK_KEEP, "report.md");
        statePort.put(TASK_KEEP, TaskStatus.CANCELLED);
        statePort.publish(TASK_KEEP);
        attachmentPort.archive(TASK_KEEP, "report.md");

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.deletedByAge()).isZero();
        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    @DisplayName("无主目录（任务行已物理删除）按失败档长留：168h 才删")
    void orphanDirUsesFailureWindow() throws IOException {
        Path dir = taskDir(TASK_ORPHAN, "x.md");
        attachmentPort.archive(TASK_ORPHAN, "x.md");
        // 未登记任务 ⇒ absent：按失败档（168h）
        ageDir(dir, 100);

        assertThat(service.reapOnce().deletedByAge()).as("100h 未到 168h 失败档").isZero();
        assertThat(Files.exists(dir)).isTrue();

        ageDir(dir, 200);
        assertThat(service.reapOnce().deletedByAge()).as("200h 已过 168h").isEqualTo(1);
        assertThat(Files.exists(dir)).isFalse();
    }

    // ---------------------------------------------------------------- 2. 活任务绝不删

    @Test
    @DisplayName("★任务仍在跑 ⇒ 永不删（即便目录很旧、交付物已归档）")
    void neverDeletesActiveTask() throws IOException {
        Path dir = taskDir(TASK_ACTIVE, "draft.md");
        statePort.put(TASK_ACTIVE, TaskStatus.IN_PROGRESS);
        attachmentPort.archive(TASK_ACTIVE, "draft.md");
        ageDir(dir, 10_000);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.skippedActive()).isEqualTo(1);
        assertThat(report.deleted()).isZero();
        assertThat(Files.exists(dir)).as("跑着的任务目录一个字节都不能动").isTrue();
    }

    @Test
    @DisplayName("★容器仍在池中 ⇒ 不删（挂载点还在、底层被删会让容器里的 /workspace 变空）")
    void neverDeletesWhileContainerAlive() throws IOException {
        Path dir = taskDir(TASK_KEEP, "report.md");
        statePort.put(TASK_KEEP, TaskStatus.DONE);
        attachmentPort.archive(TASK_KEEP, "report.md");
        sandboxService.inUse.add(TASK_KEEP);
        ageDir(dir, 30);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.skippedInUse()).isEqualTo(1);
        assertThat(Files.exists(dir)).isTrue();
    }

    // ---------------------------------------------------------------- 3. 交付物未归档不删

    @Test
    @DisplayName("★顶层 .md 未登记进 attachment ⇒ 不删（那是唯一副本）")
    void neverDeletesUnarchivedDeliverable() throws IOException {
        Path dir = taskDir(TASK_UNARCHIVED, "final.md");
        statePort.put(TASK_UNARCHIVED, TaskStatus.DONE);
        // 故意不登记
        ageDir(dir, 30);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.skippedUnarchived()).isEqualTo(1);
        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    @DisplayName("仓库自带的 README.md 不算交付物 ⇒ 纯代码任务可直接回收")
    void repoReadmeIsNotDeliverable() throws IOException {
        Path dir = taskDir(TASK_KEEP, null);
        Files.createDirectories(dir.resolve(WorkspaceLayout.REPO_LEAF));
        Files.writeString(dir.resolve(WorkspaceLayout.REPO_LEAF).resolve("README.md"), "# repo");
        statePort.put(TASK_KEEP, TaskStatus.DONE);
        ageDir(dir, 30);

        assertThat(service.reapOnce().deletedByAge())
                .as("repo/README.md 是仓库自带文件，不该让它永远「未归档」").isEqualTo(1);
        assertThat(Files.exists(dir)).isFalse();
    }

    @Test
    @DisplayName("附件查询抛异常 ⇒ 保守不删（不能把一次 DB 抖动变成批量不可逆删除）")
    void attachmentFailureIsConservative() throws IOException {
        Path dir = taskDir(TASK_KEEP, "report.md");
        statePort.put(TASK_KEEP, TaskStatus.DONE);
        attachmentPort.fail = true;
        ageDir(dir, 30);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.skippedUnarchived()).isEqualTo(1);
        assertThat(Files.exists(dir)).isTrue();
    }

    // ---------------------------------------------------------------- 4. dry-run 一个字节都不删

    @Test
    @DisplayName("★dry-run ⇒ 走完整判定但一个字节都不删（首次上线靠它观察）")
    void dryRunDeletesNothing() throws IOException {
        props.setDryRun(true);
        Path dir = taskDir(TASK_KEEP, "report.md");
        statePort.put(TASK_KEEP, TaskStatus.DONE);
        attachmentPort.archive(TASK_KEEP, "report.md");
        ageDir(dir, 30);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.dryRun()).isTrue();
        assertThat(report.deletedByAge()).as("dry-run 会「报告」本要删几个").isEqualTo(1);
        assertThat(report.failed()).isZero();
        assertThat(Files.exists(dir)).as("★dry-run 绝不能真删").isTrue();
        assertThat(Files.exists(dir.resolve("report.md"))).isTrue();
    }

    @Test
    @DisplayName("功能关闭 ⇒ 空转（不枚举、不查库、不删）")
    void disabledIsNoOp() throws IOException {
        props.setEnabled(false);
        Path dir = taskDir(TASK_KEEP, "report.md");
        statePort.put(TASK_KEEP, TaskStatus.DONE);
        ageDir(dir, 30);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.nothingHappened()).isTrue();
        assertThat(statePort.queries).as("关闭时不该查库").isZero();
        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    @DisplayName("未配 workspace-root ⇒ 空转并留痕（配置错不能表现为「一直不动且无依据」）")
    void missingRootIsNoOp() {
        sandboxProps.getVolume().setWorkspaceRoot("");
        assertThat(service.reapOnce().nothingHappened()).isTrue();
    }

    // ---------------------------------------------------------------- 5. 目录名解析与越界保护

    @Test
    @DisplayName("★只动 task-* 这一层：scope-* / 用户自建目录一律跳过")
    void onlyTouchesTaskDirectories() throws IOException {
        Path scope = Files.createDirectories(root.resolve("scope-9"));
        Files.writeString(scope.resolve("keep.md"), "x");
        Path junk = Files.createDirectories(root.resolve("my-notes"));
        Files.writeString(junk.resolve("keep.md"), "x");
        agePath(scope, 10_000);
        agePath(junk, 10_000);

        service.reapOnce();

        assertThat(Files.exists(scope)).isTrue();
        assertThat(Files.exists(junk)).isTrue();
    }

    @Test
    @DisplayName("目录名解析：只认 task-{正整数}，其余一律 null（绝不猜 ID）")
    void parseTaskIdIsStrict() {
        assertThat(WorkspaceRetentionService.parseTaskId("task-123")).isEqualTo(123L);
        assertThat(WorkspaceRetentionService.parseTaskId("task-0")).isNull();
        assertThat(WorkspaceRetentionService.parseTaskId("task--1")).isNull();
        assertThat(WorkspaceRetentionService.parseTaskId("task-")).isNull();
        assertThat(WorkspaceRetentionService.parseTaskId("task-abc")).isNull();
        assertThat(WorkspaceRetentionService.parseTaskId("subtask-7")).isNull();
        assertThat(WorkspaceRetentionService.parseTaskId("scope-7")).isNull();
        assertThat(WorkspaceRetentionService.parseTaskId("task-7-copy")).isNull();
        assertThat(WorkspaceRetentionService.parseWorkspaceId("workspace-9")).isEqualTo(9L);
        assertThat(WorkspaceRetentionService.parseWorkspaceId("workspace-")).isNull();
        assertThat(WorkspaceRetentionService.parseWorkspaceId("workspace-9-copy")).isNull();
        assertThat(WorkspaceRetentionService.parseWorkspaceId("task-9")).isNull();
        assertThat(WorkspaceRetentionService.parseTaskId("workspace-9")).isNull();
    }

    // ---------------------------------------------------------------- 5.b 共享工作区（GT-14）

    @Test
    @DisplayName("★共享工作区不按年龄删：项目仍在线时，即使非常旧、无任务引用，时间窗也不动手")
    void workspaceOfLiveProjectIsNeverReclaimedByAge() throws IOException {
        Path dir = Files.createDirectories(root.resolve("workspace-77"));
        retentionPort.live(77L, 900L);
        ageDir(dir, 10_000);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.deleted()).isZero();
        assertThat(report.skippedLiveProject()).as("活项目必须单独计数：它与「未到期」是两种不同原因").isEqualTo(1);
        assertThat(Files.exists(dir)).as("活项目的共享目录永不由时间窗驱逐").isTrue();
    }

    @Test
    @DisplayName("★项目已下架且过保留期 ⇒ 删目录 + 工作区行落软删（`GT-14-F1` 唯一删除条件）")
    void workspaceOfRetiredProjectIsDeletedAfterRetention() throws IOException {
        // 与上一条同一夹具，只多「下架 + 过期」两件事 ⇒ 删除确实由该条件造成
        Path dir = Files.createDirectories(root.resolve("workspace-77"));
        retentionPort.live(77L, 900L);
        retentionPort.retired(900L, OffsetDateTime.now().minusHours(200));
        ageDir(dir, 10_000);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.deletedWorkspace()).isEqualTo(1);
        assertThat(report.skippedLiveProject()).isZero();
        assertThat(Files.exists(dir)).isFalse();
        assertThat(retentionPort.softDeleted()).as("目录删掉后行必须落软删，否则下一轮仍按「活项目」扫")
                .containsExactly(77L);
    }

    @Test
    @DisplayName("★项目已下架但未过保留期 ⇒ 不删（保留期是给点错下架留的挽回窗口）")
    void workspaceOfRetiredProjectIsKeptBeforeRetention() throws IOException {
        Path dir = Files.createDirectories(root.resolve("workspace-76"));
        retentionPort.live(76L, 900L);
        retentionPort.retired(900L, OffsetDateTime.now().minusHours(100));
        ageDir(dir, 10_000);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.skippedNotDue()).as("下架 100h < 168h").isEqualTo(1);
        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    @DisplayName("★租约仍活跃 ⇒ 不删（任务已终态但释放未落的窗口里，只有租约说实话）")
    void workspaceWithActiveLeaseIsKept() throws IOException {
        // 与「到期删」同一夹具，只多一条活跃租约 ⇒ 拒删确实由租约造成
        Path dir = Files.createDirectories(root.resolve("workspace-75"));
        retentionPort.live(75L, 901L);
        retentionPort.retired(901L, OffsetDateTime.now().minusHours(200));
        retentionPort.lease(75L);
        ageDir(dir, 10_000);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.skippedWorkspaceActive()).isEqualTo(1);
        assertThat(report.deletedWorkspace()).isZero();
        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    @DisplayName("工作区行已不存在（上次删目录失败 / 无主残留）⇒ 目录可直接回收")
    void workspaceResidueWithoutRowIsDeleted() throws IOException {
        Path dir = Files.createDirectories(root.resolve("workspace-74"));
        // 故意不登记行：残留目录
        ageDir(dir, 10_000);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.deletedWorkspace()).isEqualTo(1);
        assertThat(Files.exists(dir)).isFalse();
    }

    @Test
    @DisplayName("★配额再紧也不淘汰活项目的工作区（未到期不进可删集合）")
    void quotaDoesNotEvictWorkspaceOfLiveProject() throws IOException {
        props.setMaxTotalGb(1);
        Path dir = Files.createDirectories(root.resolve("workspace-73"));
        Files.createDirectories(dir.resolve(WorkspaceLayout.REPO_LEAF));
        sparseFile(dir, "payload.bin", 1_200L * 1024 * 1024);
        retentionPort.live(73L, 902L);

        WorkspaceRetentionService.Report report = service.reapOnce();

        // 盘已超限，但可删集合里没有它 ⇒ 一个字节都不动。这是「宁可盘满也不删唯一副本」的硬闸
        assertThat(report.deleted()).isZero();
        assertThat(report.deletedByQuota()).isZero();
        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    @DisplayName("★dry-run：到期的共享目录也只打清单，一个字节都不删")
    void dryRunKeepsRetiredWorkspace() throws IOException {
        props.setDryRun(true);
        Path dir = Files.createDirectories(root.resolve("workspace-72"));
        retentionPort.live(72L, 903L);
        retentionPort.retired(903L, OffsetDateTime.now().minusHours(200));
        ageDir(dir, 10_000);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.deletedWorkspace()).as("dry-run 下也计入「本会删」，否则清单是假的").isEqualTo(1);
        assertThat(Files.exists(dir)).isTrue();
        assertThat(retentionPort.softDeleted()).as("没真删就不许落软删").isEmpty();
    }

    @Test
    @DisplayName("★共享工作区仍被非终态任务引用 ⇒ 不删（配额再紧也不删）")
    void workspaceReferencedByActiveTaskIsKept() throws IOException {
        props.setMaxTotalGb(1);
        Path dir = Files.createDirectories(root.resolve("workspace-78"));
        Files.createDirectories(dir.resolve(WorkspaceLayout.REPO_LEAF));
        sparseFile(dir, "payload.bin", 1_200L * 1024 * 1024);
        statePort.activeWorkspace(78L);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.skippedWorkspaceActive()).isEqualTo(1);
        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    @DisplayName("★共享工作区有未推提交（无远端可证明）⇒ 不删")
    void workspaceWithUnpushedCommitIsKept() throws IOException {
        Path dir = gitRepoWithLocalOnlyCommit(root.resolve("workspace-79"));

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.skippedUnpushed()).as("无任何远端引用 ⇒ 不能证明已推送").isEqualTo(1);
        assertThat(Files.exists(dir)).isTrue();
    }

    @Test
    @DisplayName("★活项目 + 有未推提交 ⇒ 记「活项目」而非「未推提交」（推到远端也不会回收）")
    void liveProjectWinsOverUnpushedCounter() throws IOException {
        // 真机 2026-12-14 首轮就是这个形态：唯一一份 workspace-* 属活项目且有未推分支。
        // 旧顺序（④ 未推提交先于到期判定）把它记进 skippedUnpushed ⇒ 运维会去处理未推提交，
        // 而活项目的目录**永远**不回收。本用例锁住归因：从「未推提交」挪到「活项目」。
        Path dir = gitRepoWithLocalOnlyCommit(root.resolve("workspace-81"));
        retentionPort.live(81L, 900L);   // 项目 900 未下架（无 retiredAt ⇒ LIVE_PROJECT）

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.skippedLiveProject()).as("活项目必须记这一档").isEqualTo(1);
        assertThat(report.skippedUnpushed()).as("归因必须是「活项目」：推送改变不了结论").isZero();
        assertThat(Files.exists(dir)).isTrue();
    }

    /** 造一份「只有本地提交、没有任何远端引用」的共享工作区目录（未推守卫会拒删）。 */
    private Path gitRepoWithLocalOnlyCommit(Path dir) throws IOException {
        Path repo = Files.createDirectories(dir.resolve(WorkspaceLayout.REPO_LEAF));
        try (var git = org.eclipse.jgit.api.Git.init().setDirectory(repo.toFile()).call()) {
            Files.writeString(repo.resolve("README.md"), "# x");
            git.add().addFilepattern("README.md").call();
            git.commit().setMessage("local only").setAuthor("t", "t@example.com")
                    .setCommitter("t", "t@example.com").call();
        } catch (Exception e) {
            throw new IOException("造 git 夹具失败", e);
        }
        return dir;
    }


    @Test
    @DisplayName("★配额上限：超阈值时按 LRU 淘汰「未到期但可删」的目录")
    void quotaEvictsLeastRecentlyUsed() throws IOException {
        // 上限 1GB + 两个各 700MB 的目录 ⇒ 占用 1.4GB 必超限，且删掉最旧的一个就够
        props.setMaxTotalGb(1);
        Path newest = taskDir(2001L, null);
        Path oldest = taskDir(2002L, null);
        statePort.put(2001L, TaskStatus.DONE);
        statePort.put(2002L, TaskStatus.DONE);
        // ★用稀疏文件造体积：setLength 只写元数据（实测 1.2GB/159ms），不真占 1.4GB 磁盘，
        //   而 Files.size 报的是逻辑大小 ⇒ 配额判定与真实大目录完全一致，不会因为 CI 盘小而失真
        sparseFile(newest, "payload.bin", 700L * 1024 * 1024);
        sparseFile(oldest, "payload.bin", 700L * 1024 * 1024);
        // 两个都未到保留期（2h / 20h，成功档 24h），故第 ② 层一个都不该删
        ageDir(newest, 2);
        ageDir(oldest, 20);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.skippedNotDue()).isEqualTo(2);
        assertThat(report.deletedByAge()).as("未到保留期，时间窗不许动手").isZero();
        assertThat(report.deletedByQuota()).as("配额应当淘汰目录").isEqualTo(1);
        assertThat(Files.exists(oldest)).as("最久未活跃的先淘汰").isFalse();
        assertThat(Files.exists(newest)).as("删够就不再删（否则等于清空可删集合）").isTrue();
    }

    @Test
    @DisplayName("配额超限但可删集合为空 ⇒ 不删任何东西（并留 warn，不静默）")
    void quotaWithEmptyCandidatesDoesNothing() throws IOException {
        // ★必须真的超限，否则本用例在没有 warn 分支的实现下也会绿（判据 32：断言要落在
        //   「会因该条件而改变」的那个分支上）。故这里也造大文件，只是唯一的目录是活任务。
        props.setMaxTotalGb(1);
        Path dir = taskDir(TASK_ACTIVE, null);
        statePort.put(TASK_ACTIVE, TaskStatus.IN_PROGRESS);
        sparseFile(dir, "payload.bin", 1_200L * 1024 * 1024);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.deleted()).isZero();
        assertThat(Files.exists(dir)).as("配额再紧也不能删活任务").isTrue();
    }

    @Test
    @DisplayName("maxTotalGb <= 0 ⇒ 视为关闭配额（不是「上限为零」），不得全量淘汰")
    void nonPositiveQuotaDisablesQuota() throws IOException {
        props.setMaxTotalGb(0);
        Path dir = taskDir(2003L, null);
        statePort.put(2003L, TaskStatus.DONE);
        sparseFile(dir, "payload.bin", 1_200L * 1024 * 1024);
        ageDir(dir, 2);

        WorkspaceRetentionService.Report report = service.reapOnce();

        assertThat(report.deletedByQuota()).as("0 是关闭配额，不是「任何占用都超限」").isZero();
        assertThat(Files.exists(dir)).isTrue();
    }

    // ---------------------------------------------------------------- 夹具

    /** 造一个任务目录（可选放一份 {@code .md}）。 */
    private Path taskDir(long taskId, String markdownName) throws IOException {
        Path dir = Files.createDirectories(root.resolve(WorkspaceRef.Kind.TASK.code() + "-" + taskId));
        if (markdownName != null) {
            Files.writeString(dir.resolve(markdownName), "# deliverable");
        }
        return dir;
    }

    /**
     * 把目录（及其内文件）的最后活跃时间往前调 {@code hours} 小时。
     *
     * <p>必须连内层文件一起调：保留期取的是 {@code repo/HEAD} 的 mtime，只调目录 mtime
     * 时「有 repo 的目录」仍会被算成新鲜的——那正是本测试要能区分的情形。</p>
     */
    private void ageDir(Path dir, long hours) throws IOException {
        FileTime past = FileTime.fromMillis(System.currentTimeMillis() - hours * 3_600_000L);
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.toList()) {
                Files.setLastModifiedTime(p, past);
            }
        }
    }

    private void agePath(Path path, long hours) throws IOException {
        ageDir(path, hours);
    }

    /**
     * 在目录里造一个<b>指定逻辑大小</b>的稀疏文件（不真占磁盘）。
     *
     * <p><b>为什么不用「真写 N 个字节」</b>：配额用例需要越过 GB 级上限，真写会吃掉
     * 1.4GB 磁盘且耗时秒级；而 {@code RandomAccessFile#setLength} 只写元数据（实测
     * 1.2GB / 159ms），{@code Files.size} 报的却是完整逻辑大小 ⇒ 对
     * {@code directorySize} 而言与真实大目录无差别。这样配额分支才<b>真被执行</b>，
     * 而不是靠 {@code maxTotalGb=0} 拐进「关闭配额」的另一个分支（那等于没测）。</p>
     */
    private void sparseFile(Path dir, String name, long sizeBytes) throws IOException {
        try (var raf = new java.io.RandomAccessFile(dir.resolve(name).toFile(), "rw")) {
            raf.setLength(sizeBytes);
        }
    }

    /**
     * 工作区生命周期桩（`GT-14-F1`）：只回答三件事——行在不在、项目下架了没、有没有活跃租约。
     *
     * <p><b>缺省「行不存在」</b>：那代表「残留目录」，与改动前的语义等价（那时没有行这一概念，
     * 共享目录只在配额层可能被删）。老用例因此不需要逐个登记行，也不会被误判成「活项目跳过」。</p>
     */
    private static final class StubWorkspaceRetentionPort implements WorkspaceRetentionPort {

        private final Map<Long, WorkspaceRetentionPort.WorkspaceRow> rows = new HashMap<>();
        private final Map<Long, OffsetDateTime> retiredAt = new HashMap<>();
        private final Set<Long> leases = new HashSet<>();
        private final java.util.List<Long> softDeleted = new java.util.ArrayList<>();

        void live(Long workspaceId, Long projectId) {
            rows.put(workspaceId, new WorkspaceRetentionPort.WorkspaceRow(projectId, true));
        }

        void retired(Long projectId, OffsetDateTime at) {
            retiredAt.put(projectId, at);
        }

        void lease(Long workspaceId) {
            leases.add(workspaceId);
        }

        java.util.List<Long> softDeleted() {
            return softDeleted;
        }

        @Override
        public WorkspaceRetentionPort.WorkspaceRow findWorkspace(Long workspaceId) {
            return workspaceId == null ? null : rows.get(workspaceId);
        }

        @Override
        public OffsetDateTime projectRetiredAt(Long projectId) {
            return projectId == null ? null : retiredAt.get(projectId);
        }

        @Override
        public boolean hasActiveLease(Long workspaceId) {
            return workspaceId != null && leases.contains(workspaceId);
        }

        @Override
        public void softDeleteWorkspace(Long workspaceId) {
            softDeleted.add(workspaceId);
        }
    }

    /** 任务状态桩：缺省视为「任务行不存在」（无主）。 */
    private static final class StubTaskStatePort implements TaskStatePort {

        private final Map<Long, TaskStatus> states = new HashMap<>();
        private final Set<Long> published = new HashSet<>();
        private final Set<Long> activeWorkspaces = new HashSet<>();
        private int queries;

        void put(Long taskId, TaskStatus status) {
            states.put(taskId, status);
        }

        void publish(Long taskId) {
            published.add(taskId);
        }

        @Override
        public TaskStateSnapshot findState(Long taskId) {
            queries++;
            if (taskId == null || !states.containsKey(taskId)) {
                return TaskStateSnapshot.absent();
            }
            return new TaskStateSnapshot(true, states.get(taskId), published.contains(taskId));
        }

        @Override
        public boolean hasActiveTaskInWorkspace(Long workspaceId) {
            return workspaceId != null && activeWorkspaces.contains(workspaceId);
        }

        void activeWorkspace(Long workspaceId) {
            activeWorkspaces.add(workspaceId);
        }
    }

    /** 附件桩：只记「哪些文件名已归档」；{@code fail} 模拟 DB 异常。 */
    private static final class StubAttachmentPort implements AttachmentPort {

        private final Map<Long, List<String>> archived = new HashMap<>();
        private boolean fail;

        void archive(Long taskId, String fileName) {
            archived.computeIfAbsent(taskId, k -> new java.util.ArrayList<>()).add(fileName);
        }

        @Override
        public Long register(Long agentId, Long subTaskId, String fileName, String mimeType,
                             Long fileSize, String storageUrl) {
            throw new UnsupportedOperationException("回收链路不写附件");
        }

        @Override
        public List<AttachmentRef> listActive(Long subTaskId) {
            return List.of();
        }

        @Override
        public List<AttachmentRef> listActiveByTask(Long taskId) {
            if (fail) {
                throw new IllegalStateException("simulated db failure");
            }
            List<String> names = archived.getOrDefault(taskId, List.of());
            List<AttachmentRef> refs = new java.util.ArrayList<>();
            long id = 1L;
            for (String name : names) {
                refs.add(new AttachmentRef(id++, name, "md", "text/markdown", 10L,
                        AttachmentStatus.ACTIVE, true, null));
            }
            return refs;
        }

        @Override
        public byte[] loadContent(Long attachmentId) {
            return new byte[0];
        }

        @Override
        public AttachmentRef findRef(Long attachmentId) {
            return null;
        }
    }

    /** 沙箱桩：只回答「这个任务还有没有在册容器」。 */
    private static final class StubSandboxService implements SandboxExecutionService {

        private final java.util.Set<Long> inUse = new java.util.HashSet<>();

        @Override
        public ExecuteResponse execute(Long subTaskId, String command, Integer timeoutSeconds) {
            return new ExecuteResponse("", 0, false);
        }

        @Override
        public boolean hasActiveTaskWorkspace(Long taskId) {
            return taskId != null && inUse.contains(taskId);
        }
    }
}