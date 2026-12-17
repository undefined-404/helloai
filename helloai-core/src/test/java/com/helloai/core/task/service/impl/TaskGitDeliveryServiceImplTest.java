package com.helloai.core.task.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.ReviewResult;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.runtime.git.GitWorkspaceLocator;
import com.helloai.core.agent.runtime.workspace.WorkspaceLease;
import com.helloai.core.agent.runtime.workspace.WorkspaceLeaseService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ProjectCatalogService;
import com.helloai.core.agent.service.ProjectCatalogService.WorkspaceDetails;
import com.helloai.core.agent.service.ProjectCatalogService.WorkspaceStatus;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.entity.TaskTimeline;
import com.helloai.core.task.mapper.SubTaskMapper;
import com.helloai.core.task.mapper.TaskMapper;
import com.helloai.core.task.port.LatestReview;
import com.helloai.core.task.port.ReviewPort;
import com.helloai.core.task.port.TaskGitDeliveryView;
import com.helloai.core.task.service.DeliveryStateService;
import com.helloai.core.task.service.TaskLifecycleService;
import com.helloai.core.task.service.TaskTimelineService;
import com.helloai.core.task.service.TaskWorkspaceQueueService;
import com.helloai.core.shared.util.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link TaskGitDeliveryServiceImpl} 单测（`GT-15` / `B4-3` + `GT-16b`）。
 *
 * <p>覆盖四区组装规则（无 workspace 显式 null + warnings、验收证据优先/时间线回落、提交一致性
 * 现有语义、reviewer 映射、actions 与 blockedReason 人话）、三端点的归属校验（D1/D2）与
 * 写端点三段门禁（D3 状态 / D5 未完成子任务）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TaskGitDeliveryServiceImpl（GT-15 / GT-16b 交付面板聚合）")
class TaskGitDeliveryServiceImplTest {

    private static final Long TASK_ID = 7L;
    private static final Long WS_ID = 77L;
    /** 当前登录用户（本人任务 owner_id 同值）。 */
    private static final Long USER_ID = 1001L;
    /** 他人用户（用于归属反证；无 Sa-Token 上下文 ⇒ hasPermission 恒 false）。 */
    private static final Long OTHER_USER_ID = 2002L;

    @Mock
    private TaskMapper taskMapper;
    @Mock
    private SubTaskMapper subTaskMapper;
    @Mock
    private TaskTimelineService taskTimelineService;
    @Mock
    private TaskWorkspaceQueueService taskWorkspaceQueueService;
    @Mock
    private DeliveryStateService deliveryStateService;
    @Mock
    private ProjectCatalogService projectCatalogService;
    @Mock
    private GitWorkspaceLocator gitWorkspaceLocator;
    @Mock
    private WorkspaceLeaseService workspaceLeaseService;
    @Mock
    private ReviewPort reviewPort;
    @Mock
    private AgentService agentService;
    @Mock
    private TaskLifecycleService taskLifecycleService;

    @InjectMocks
    private TaskGitDeliveryServiceImpl service;

    @BeforeEach
    void bindCurrentUser() {
        UserContext.set(USER_ID);
    }

    @AfterEach
    void clearCurrentUser() {
        // ThreadLocal 不清会串到下一个用例（Sa-Token 无上下文，唯一来源就是它）
        UserContext.clear();
    }

    @Test
    @DisplayName("任务不存在 ⇒ BizException(400)")
    void missingTaskThrows400() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(null);

        assertThatThrownBy(() -> service.get(TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("任务不存在")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(400);
    }

    @Test
    @DisplayName("未绑定 workspace ⇒ workspace=null + warnings；NOT_REQUIRED 非代码交付不可验收")
    void unboundWorkspaceReturnsNullAndWarnings() {
        Task task = task(DeliveryState.NOT_REQUIRED, null, new HashMap<>());
        when(taskMapper.selectById(TASK_ID)).thenReturn(task);
        when(gitWorkspaceLocator.repoDir(TASK_ID)).thenReturn(null);

        TaskGitDeliveryView view = service.get(TASK_ID);

        assertThat(view.workspace()).isNull();
        assertThat(view.required()).isFalse();
        assertThat(view.warnings()).anyMatch(w -> w.contains("未绑定项目工作区"));
        assertThat(view.changes().baseSha()).isNull();
        assertThat(view.changes().mergedSha()).isNull();
        assertThat(view.changes().commitCount()).isZero();
        assertThat(view.acceptance().status()).isEqualTo("NOT_EXECUTED");
        assertThat(view.acceptance().consistency()).isEqualTo("NOT_VERIFIED");
        assertThat(view.acceptance().kind()).isEqualTo(AcceptanceKind.AUTOMATED);
        assertThat(view.acceptance().reviewer().verdict()).isEqualTo("PENDING");
        assertThat(view.acceptance().reviewer().agentName()).isEqualTo("—");
        assertThat(view.actions().canApprove()).isFalse();
        assertThat(view.actions().canReject()).isFalse();
        assertThat(view.actions().canRerun()).isFalse();
        assertThat(view.actions().blockedReason()).isEqualTo("非代码交付任务，无需人工验收");
        assertThat(view.checkoutCommand())
                .isEqualTo("git fetch origin helloai/t7 && git checkout -b review/t7 FETCH_HEAD");
        verify(projectCatalogService, never()).describeWorkspace(anyLong());
        verifyNoInteractions(taskWorkspaceQueueService, workspaceLeaseService);
    }

    @Test
    @DisplayName("绑定 workspace + READY_FOR_HUMAN：四区字段按证据包/时间线/审查记录组装")
    void readyForHumanAssemblesAllSections() {
        Map<String, Object> evidence = new HashMap<>();
        evidence.put("baseSha", "base-sha");
        evidence.put("acceptanceCommand", "mvn test");
        evidence.put("exitCode", 0);
        evidence.put("durationMs", 1200L);
        evidence.put("env", "linux");
        evidence.put("verifiedSha", "pub-sha");
        evidence.put("publishedSha", "pub-sha");
        evidence.put("reviewedSha", "pub-sha");
        Map<String, Object> context = new HashMap<>();
        context.put(DeliveryStateService.KEY_DELIVERY_EVIDENCE, evidence);
        Task task = task(DeliveryState.READY_FOR_HUMAN, WS_ID, context);

        when(taskMapper.selectById(TASK_ID)).thenReturn(task);
        when(projectCatalogService.describeWorkspace(WS_ID)).thenReturn(new WorkspaceDetails(
                WorkspaceStatus.USABLE, WS_ID, 88L, "Alpha", "https://github.com/acme/alpha",
                "main"));
        when(gitWorkspaceLocator.repoDir(TASK_ID)).thenReturn(null);
        when(gitWorkspaceLocator.workspaceRepoPath(WS_ID)).thenReturn(Path.of("/srv/workspace-77/repo"));

        WorkspaceLease lease = new WorkspaceLease();
        lease.setWorkspaceId(WS_ID);
        lease.setTaskId(TASK_ID);
        when(workspaceLeaseService.findActiveByWorkspace(WS_ID)).thenReturn(lease);
        when(taskWorkspaceQueueService.queuePosition(TASK_ID)).thenReturn(
                new TaskWorkspaceQueueService.QueuePosition(TASK_ID, TaskStatus.IN_PROGRESS,
                        WS_ID, 1, 2));

        TaskTimeline acceptanceTimeline = timeline(501L, 300L,
                Map.of("status", "PASSED", "cmd", "mvn test", "exitCode", 0,
                        "output", "tests passed"));
        TaskTimeline boundaryTimeline = timeline(502L, null,
                Map.of("mergedSha", "pub-sha", "mergeStatus", "MERGED"));
        when(taskTimelineService.latestByTaskIdAndEventType(TASK_ID,
                TimelineEventCode.GIT_ACCEPTANCE_VERIFIED.code())).thenReturn(acceptanceTimeline);
        when(taskTimelineService.latestByTaskIdAndEventType(TASK_ID,
                TimelineEventCode.GIT_BOUNDARY_SYNCED.code())).thenReturn(boundaryTimeline);

        SubTask subTask = new SubTask();
        subTask.setId(300L);
        subTask.setAcceptanceKind(AcceptanceKind.STRUCTURAL);
        when(subTaskMapper.selectById(300L)).thenReturn(subTask);

        LatestReview latestReview = new LatestReview(300L, 41L, ReviewResult.APPROVED,
                "looks good", OffsetDateTime.parse("2026-12-14T10:00:00Z"));
        when(reviewPort.latestReviewByTaskId(TASK_ID)).thenReturn(latestReview);
        when(agentService.getProfileById(41L)).thenReturn(
                AgentProfileSnapshot.builder().id(41L).name("Reviewer-A").build());

        TaskGitDeliveryView view = service.get(TASK_ID);

        assertThat(view.state()).isEqualTo(DeliveryState.READY_FOR_HUMAN);
        assertThat(view.required()).isTrue();
        TaskGitDeliveryView.Workspace ws = view.workspace();
        assertThat(ws).isNotNull();
        assertThat(ws.projectName()).isEqualTo("Alpha");
        assertThat(ws.repoUrl()).isEqualTo("https://github.com/acme/alpha");
        assertThat(ws.projectId()).isEqualTo(88L);
        assertThat(ws.workspaceId()).isEqualTo(WS_ID);
        assertThat(ws.workspacePath()).isEqualTo(Path.of("/srv/workspace-77/repo").toString());
        assertThat(ws.baseBranch()).isEqualTo("main");
        assertThat(ws.branch()).isEqualTo("helloai/t7");
        assertThat(ws.headSha()).isNull();
        assertThat(ws.leaseOwner()).isEqualTo("task:7");
        assertThat(ws.queuePosition()).isEqualTo(1);
        assertThat(ws.queueTotal()).isEqualTo(2);
        assertThat(view.warnings()).anyMatch(w -> w.contains("任务仓库不可读"));

        TaskGitDeliveryView.Changes changes = view.changes();
        assertThat(changes.baseSha()).isEqualTo("base-sha");
        assertThat(changes.mergedSha()).isEqualTo("pub-sha");
        assertThat(changes.commitCount()).isZero();

        TaskGitDeliveryView.Acceptance acc = view.acceptance();
        assertThat(acc.kind()).isEqualTo(AcceptanceKind.STRUCTURAL);
        assertThat(acc.command()).isEqualTo("mvn test");
        assertThat(acc.status()).isEqualTo("PASSED");
        assertThat(acc.exitCode()).isZero();
        assertThat(acc.durationMs()).isEqualTo(1200L);
        assertThat(acc.environment()).isEqualTo("linux");
        assertThat(acc.executedAt()).isNotBlank();
        assertThat(acc.verifiedSha()).isEqualTo("pub-sha");
        assertThat(acc.publishedSha()).isEqualTo("pub-sha");
        assertThat(acc.consistency()).isEqualTo("MATCH");
        assertThat(acc.outputSummary()).isEqualTo("tests passed");
        assertThat(acc.reviewer().verdict()).isEqualTo("APPROVED");
        assertThat(acc.reviewer().agentName()).isEqualTo("Reviewer-A");
        assertThat(acc.reviewer().comment()).isEqualTo("looks good");
        assertThat(acc.reviewer().at()).isEqualTo("2026-12-14T10:00Z");

        assertThat(view.actions().canApprove()).isTrue();
        assertThat(view.actions().canReject()).isTrue();
        assertThat(view.actions().canRerun()).isFalse();
        assertThat(view.actions().taskTerminal()).isFalse();
        assertThat(view.actions().blockedReason()).isNull();
    }

    @Test
    @DisplayName("无证据包时验收字段回落 git_acceptance_verified 时间线；reviewer REJECTED 映射 CHANGES_REQUESTED")
    void acceptanceFallsBackToTimeline() {
        Task task = task(DeliveryState.DELIVERY_BLOCKED, null, new HashMap<>());
        when(taskMapper.selectById(TASK_ID)).thenReturn(task);
        when(gitWorkspaceLocator.repoDir(TASK_ID)).thenReturn(null);
        when(taskTimelineService.latestByTaskIdAndEventType(TASK_ID,
                TimelineEventCode.GIT_ACCEPTANCE_VERIFIED.code()))
                .thenReturn(timeline(601L, null, Map.of(
                        "status", "FAILED", "cmd", "npm test", "exitCode", 2,
                        "output", "1 failing", "verifiedSha", "v-sha")));
        when(reviewPort.latestReviewByTaskId(TASK_ID)).thenReturn(new LatestReview(
                300L, 42L, ReviewResult.REJECTED, "fix it",
                OffsetDateTime.parse("2026-12-14T11:00:00Z")));
        when(agentService.getProfileById(42L)).thenReturn(null);
        when(subTaskMapper.selectById(300L)).thenReturn(null);

        TaskGitDeliveryView view = service.get(TASK_ID);

        TaskGitDeliveryView.Acceptance acc = view.acceptance();
        assertThat(acc.command()).isEqualTo("npm test");
        assertThat(acc.status()).isEqualTo("FAILED");
        assertThat(acc.exitCode()).isEqualTo(2);
        assertThat(acc.verifiedSha()).isEqualTo("v-sha");
        assertThat(acc.publishedSha()).isNull();
        assertThat(acc.consistency()).isEqualTo("NOT_PUBLISHED");
        assertThat(acc.outputSummary()).isEqualTo("1 failing");
        assertThat(acc.executedAt()).isNotBlank();
        assertThat(acc.reviewer().verdict()).isEqualTo("CHANGES_REQUESTED");
        assertThat(acc.reviewer().agentName()).isEqualTo("—");
        assertThat(view.actions().canApprove()).isFalse();
        assertThat(view.actions().canRerun()).isTrue();
        assertThat(view.actions().blockedReason()).isEqualTo("交付受阻，请查看验收结论与告警信息");
    }

    @Test
    @DisplayName("未知时间线 status 归一为 NOT_EXECUTED（不编造 PASSED）")
    void unknownTimelineStatusNormalized() {
        Task task = task(DeliveryState.VERIFYING, null, new HashMap<>());
        when(taskMapper.selectById(TASK_ID)).thenReturn(task);
        when(gitWorkspaceLocator.repoDir(TASK_ID)).thenReturn(null);
        when(taskTimelineService.latestByTaskIdAndEventType(TASK_ID,
                TimelineEventCode.GIT_ACCEPTANCE_VERIFIED.code()))
                .thenReturn(timeline(602L, null, Map.of("status", "SOMETHING_ELSE")));

        TaskGitDeliveryView view = service.get(TASK_ID);

        assertThat(view.acceptance().status()).isEqualTo("NOT_EXECUTED");
        assertThat(view.acceptance().consistency()).isEqualTo("NOT_VERIFIED");
        assertThat(view.actions().blockedReason()).isEqualTo("验收中，暂不可验收");
    }

    @Test
    @DisplayName("证据包 verifiedSha 与 publishedSha 不等 ⇒ MISMATCH；reviewedSha 缺失也 fail-close 为 MISMATCH")
    void consistencyMismatchCases() {
        Map<String, Object> evidence = new HashMap<>();
        evidence.put("verifiedSha", "sha-a");
        evidence.put("publishedSha", "sha-b");
        evidence.put("reviewedSha", "sha-a");
        Map<String, Object> context = new HashMap<>();
        context.put(DeliveryStateService.KEY_DELIVERY_EVIDENCE, evidence);
        Task task = task(DeliveryState.HUMAN_ACCEPTED, null, context);
        when(taskMapper.selectById(TASK_ID)).thenReturn(task);
        when(gitWorkspaceLocator.repoDir(TASK_ID)).thenReturn(null);

        assertThat(service.get(TASK_ID).acceptance().consistency()).isEqualTo("MISMATCH");

        Map<String, Object> reviewedMissing = new HashMap<>();
        reviewedMissing.put("verifiedSha", "same");
        reviewedMissing.put("publishedSha", "same");
        Map<String, Object> context2 = new HashMap<>();
        context2.put(DeliveryStateService.KEY_DELIVERY_EVIDENCE, reviewedMissing);
        Task task2 = task(DeliveryState.HUMAN_ACCEPTED, null, context2);
        when(taskMapper.selectById(TASK_ID)).thenReturn(task2);

        TaskGitDeliveryView view = service.get(TASK_ID);
        assertThat(view.acceptance().consistency()).isEqualTo("MISMATCH");
        assertThat(view.actions().blockedReason()).isEqualTo("已人工通过验收，交付流程已结束");
        verify(gitWorkspaceLocator, org.mockito.Mockito.times(2)).repoDir(TASK_ID);
    }

    @Test
    @DisplayName("空证据包但 verified 存在 ⇒ published 缺失为 NOT_PUBLISHED")
    void notPublishedWhenPublishedMissing() {
        Map<String, Object> evidence = new HashMap<>();
        evidence.put("verifiedSha", "v-sha");
        Map<String, Object> context = new HashMap<>();
        context.put(DeliveryStateService.KEY_DELIVERY_EVIDENCE, evidence);
        Task task = task(DeliveryState.PREPARING, null, context);
        when(taskMapper.selectById(TASK_ID)).thenReturn(task);
        when(gitWorkspaceLocator.repoDir(TASK_ID)).thenReturn(null);

        assertThat(service.get(TASK_ID).acceptance().consistency()).isEqualTo("NOT_PUBLISHED");
    }

    @Test
    @DisplayName("D2 读端点归属反证：他人任务 ⇒ 403，且不读项目/时间线/仓库（源码 diff 不外泄）")
    void getRejectsNonOwner() {
        Task other = task(DeliveryState.READY_FOR_HUMAN, WS_ID, new HashMap<>());
        other.setOwnerId(OTHER_USER_ID);
        when(taskMapper.selectById(TASK_ID)).thenReturn(other);

        assertThatThrownBy(() -> service.get(TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权访问")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(403);
        verifyNoInteractions(projectCatalogService, taskTimelineService, gitWorkspaceLocator,
                workspaceLeaseService, taskWorkspaceQueueService, reviewPort, subTaskMapper);
    }

    @Test
    @DisplayName("D2 存量 owner_id 为空 ⇒ 非 task:manage 一律 403（不按「无主即可读」放行）")
    void getRejectsLegacyTaskWithoutOwner() {
        Task legacy = task(DeliveryState.READY_FOR_HUMAN, WS_ID, new HashMap<>());
        legacy.setOwnerId(null);
        when(taskMapper.selectById(TASK_ID)).thenReturn(legacy);

        assertThatThrownBy(() -> service.get(TASK_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(403);
        verifyNoInteractions(projectCatalogService);
    }

    @Test
    @DisplayName("accept 委托 DeliveryStateService.moveTo(HUMAN_ACCEPTED)，随后重放收尾判据")
    void acceptDelegatesMoveTo() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(
                task(DeliveryState.READY_FOR_HUMAN, WS_ID, new HashMap<>()));
        when(subTaskMapper.selectCount(any())).thenReturn(0L);

        service.accept(TASK_ID);

        verify(deliveryStateService).moveTo(TASK_ID, DeliveryState.HUMAN_ACCEPTED, "HUMAN_ACCEPTED");
        verify(taskLifecycleService).tryCloseTask(TASK_ID);
    }

    @Test
    @DisplayName("任务已 DONE：面板只读（修改类动作全 false + taskTerminal + 只读原因）")
    void doneTaskActionsAreReadOnly() {
        Task done = task(DeliveryState.READY_FOR_HUMAN, WS_ID, new HashMap<>());
        done.setStatus(TaskStatus.DONE);
        when(taskMapper.selectById(TASK_ID)).thenReturn(done);
        when(gitWorkspaceLocator.repoDir(TASK_ID)).thenReturn(null);

        TaskGitDeliveryView view = service.get(TASK_ID);

        assertThat(view.actions().canApprove()).isFalse();
        assertThat(view.actions().canReject()).isFalse();
        assertThat(view.actions().canRerun()).isFalse();
        assertThat(view.actions().taskTerminal()).isTrue();
        assertThat(view.actions().blockedReason()).isEqualTo("任务已结束，交付信息只读");
    }

    @Test
    @DisplayName("任务已 DONE：accept / reject 均 400 且零写库（已完成不可再改交付状态）")
    void doneTaskAcceptsNoWrites() {
        Task done = task(DeliveryState.READY_FOR_HUMAN, WS_ID, new HashMap<>());
        done.setStatus(TaskStatus.DONE);
        when(taskMapper.selectById(TASK_ID)).thenReturn(done);

        assertThatThrownBy(() -> service.accept(TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("任务已结束，交付状态只读")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(400);
        assertThatThrownBy(() -> service.reject(TASK_ID, "已完成再驳回"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("任务已结束，交付状态只读")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(400);
        verifyNoInteractions(deliveryStateService, taskLifecycleService);
    }

    @Test
    @DisplayName("D1 写端点归属反证：他人任务 ⇒ accept / reject 均 403 且零写库")
    void writeEndpointsRejectNonOwner() {
        Task other = task(DeliveryState.READY_FOR_HUMAN, WS_ID, new HashMap<>());
        other.setOwnerId(OTHER_USER_ID);
        when(taskMapper.selectById(TASK_ID)).thenReturn(other);

        assertThatThrownBy(() -> service.accept(TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权访问")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(403);
        assertThatThrownBy(() -> service.reject(TASK_ID, "越权驳回"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(403);
        verifyNoInteractions(deliveryStateService);
    }

    @Test
    @DisplayName("D3 状态门禁：非 READY_FOR_HUMAN（EXECUTING）⇒ accept / reject 均 400 且零写库")
    void writeEndpointsRejectWrongState() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(
                task(DeliveryState.EXECUTING, WS_ID, new HashMap<>()));

        assertThatThrownBy(() -> service.accept(TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("仅「待人工验收」状态可通过验收")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(400);
        assertThatThrownBy(() -> service.reject(TASK_ID, "执行中就驳回"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("仅「待人工验收」状态可驳回")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(400);
        verifyNoInteractions(deliveryStateService);
        // 状态未到可验收，不该再去统计子任务（门禁顺序：状态先于子任务）
        verify(subTaskMapper, never()).selectCount(any());
    }

    @Test
    @DisplayName("D5 有未完成子任务 ⇒ accept 400 且零写库（多子任务中途不可收尾）")
    void acceptRejectsUnfinishedSubTasks() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(
                task(DeliveryState.READY_FOR_HUMAN, WS_ID, new HashMap<>()));
        when(subTaskMapper.selectCount(any())).thenReturn(2L);

        assertThatThrownBy(() -> service.accept(TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("2 个子任务未完成")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(400);
        verifyNoInteractions(deliveryStateService);
    }

    @Test
    @DisplayName("D5 子任务计数查询失败 ⇒ fail-close 400（不假定「没有未完成子任务」）")
    void acceptFailsClosedWhenSubTaskCountThrows() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(
                task(DeliveryState.READY_FOR_HUMAN, WS_ID, new HashMap<>()));
        when(subTaskMapper.selectCount(any())).thenThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> service.accept(TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无法确认任务子任务完成情况")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(400);
        verifyNoInteractions(deliveryStateService);
    }

    @Test
    @DisplayName("reject 空白原因 ⇒ 400 且不触达任何写库")
    void rejectBlankReasonThrows400() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(
                task(DeliveryState.READY_FOR_HUMAN, WS_ID, new HashMap<>()));
        when(subTaskMapper.selectCount(any())).thenReturn(0L);

        assertThatThrownBy(() -> service.reject(TASK_ID, "  "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("驳回原因不能为空")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(400);
        assertThatThrownBy(() -> service.reject(TASK_ID, null))
                .isInstanceOf(BizException.class);
        verifyNoInteractions(deliveryStateService);
    }

    @Test
    @DisplayName("reject 有效原因 ⇒ moveTo(DELIVERY_BLOCKED, HUMAN_REJECTED)")
    void rejectDelegatesMoveTo() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(
                task(DeliveryState.READY_FOR_HUMAN, WS_ID, new HashMap<>()));
        when(subTaskMapper.selectCount(any())).thenReturn(0L);

        service.reject(TASK_ID, "验收命令未通过");

        verify(deliveryStateService).moveTo(TASK_ID, DeliveryState.DELIVERY_BLOCKED,
                "HUMAN_REJECTED");
        verify(taskTimelineService, never()).latestByTaskIdAndEventType(anyLong(), anyString());
    }

    @Test
    @DisplayName("FIX-1：子任务范围只读取本子任务的 boundary / acceptance / review，任务级概览含全部子任务")
    void subTaskScopeIsolatesOwnBoundaryAcceptanceAndReview() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(
                task(DeliveryState.READY_FOR_HUMAN, null, new HashMap<>()));
        SubTask codeSub = subTask(300L, "导入页面", AcceptanceKind.AUTOMATED);
        SubTask docSub = subTask(301L, "验收文档", AcceptanceKind.STRUCTURAL);
        when(subTaskMapper.selectById(300L)).thenReturn(codeSub);
        when(subTaskMapper.selectList(any())).thenReturn(List.of(codeSub, docSub));

        TaskTimeline codeAcceptance = timeline(501L, 300L, Map.of(
                "status", "PASSED", "cmd", "mvn test", "exitCode", 0,
                "verifiedSha", "cand300", "candidateSha", "cand300"));
        codeAcceptance.setEventType(TimelineEventCode.GIT_ACCEPTANCE_VERIFIED.code());
        TaskTimeline docAcceptance = timeline(502L, 301L, Map.of(
                "status", "NOT_APPLICABLE", "candidateSha", "cand301"));
        docAcceptance.setEventType(TimelineEventCode.GIT_ACCEPTANCE_VERIFIED.code());
        TaskTimeline codeBoundary = timeline(503L, 300L, Map.of(
                "baseSha", "base300", "candidateSha", "cand300",
                "publishedSha", "cand300", "publishStatus", "PUBLISHED"));
        codeBoundary.setEventType(TimelineEventCode.GIT_BOUNDARY_SYNCED.code());
        TaskTimeline docBoundary = timeline(504L, 301L, Map.of(
                "baseSha", "cand300", "candidateSha", "cand301",
                "publishedSha", "cand301", "publishStatus", "PUBLISHED"));
        docBoundary.setEventType(TimelineEventCode.GIT_BOUNDARY_SYNCED.code());
        java.util.concurrent.atomic.AtomicInteger listCall = new java.util.concurrent.atomic.AtomicInteger();
        when(taskTimelineService.list(
                any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenAnswer(invocation ->
                listCall.getAndIncrement() % 2 == 0
                        ? List.of(codeAcceptance, docAcceptance)
                        : List.of(codeBoundary, docBoundary));
        when(reviewPort.latestReviewBySubTaskId(300L)).thenReturn(
                new LatestReview(300L, 41L, ReviewResult.APPROVED, "代码已核验",
                        OffsetDateTime.parse("2026-12-17T06:05:00Z")));

        var codeView = service.getSubTask(300L);

        assertThat(codeView.changes().baseSha()).isEqualTo("base300");
        assertThat(codeView.changes().mergedSha()).isEqualTo("cand300");
        assertThat(codeView.acceptance().kind()).isEqualTo(AcceptanceKind.AUTOMATED);
        assertThat(codeView.acceptance().status()).isEqualTo("PASSED");
        assertThat(codeView.acceptance().verifiedSha()).isEqualTo("cand300");
        assertThat(codeView.acceptance().reviewer().verdict()).isEqualTo("APPROVED");
        assertThat(codeView.actions().canApprove()).isFalse();
        assertThat(codeView.actions().canRerun()).isFalse();
        assertThat(codeView.warnings()).anyMatch(w -> w.contains("仓库不可读"));

        TaskGitDeliveryView taskView = service.get(TASK_ID);
        assertThat(taskView.subTasks()).extracting(TaskGitDeliveryView.SubTaskSummary::subTaskId)
                .containsExactly(300L, 301L);
        assertThat(taskView.subTasks().get(0).acceptanceStatus()).isEqualTo("PASSED");
        assertThat(taskView.subTasks().get(1).acceptanceStatus()).isEqualTo("NOT_APPLICABLE");
        assertThat(taskView.acceptance().status()).isEqualTo("PASSED");
        assertThat(taskView.acceptance().kind()).isEqualTo(AcceptanceKind.AUTOMATED);
    }

    @Test
    @DisplayName("FIX-3：stale blocked 且最新发布晚于阻断事件 ⇒ 仅恢复到 READY_FOR_HUMAN")
    void rerunRecoversOnlyWhenLatestPublishIsNewerThanBlock() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(
                task(DeliveryState.DELIVERY_BLOCKED, null, new HashMap<>()));
        when(subTaskMapper.selectCount(any())).thenReturn(0L);
        TaskTimeline blocked = timeline(601L, null, Map.of(
                "from", "VERIFYING", "to", "DELIVERY_BLOCKED", "reason", "candidate_prepare_failed"));
        blocked.setEventType(TimelineEventCode.TASK_DELIVERY_STATE_CHANGED.code());
        TaskTimeline published = timeline(602L, 301L, Map.of(
                "publishedSha", "pub-sha", "publishStatus", "PUBLISHED"));
        published.setEventType(TimelineEventCode.GIT_BOUNDARY_SYNCED.code());
        when(taskTimelineService.latestByTaskIdAndEventType(TASK_ID,
                TimelineEventCode.GIT_BOUNDARY_SYNCED.code())).thenReturn(published);
        when(taskTimelineService.latestByTaskIdAndEventType(TASK_ID,
                TimelineEventCode.TASK_DELIVERY_STATE_CHANGED.code())).thenReturn(blocked);

        service.rerun(TASK_ID);

        verify(deliveryStateService).recoverBlockedToReadyForHuman(
                TASK_ID, "RERUN_LATEST_PUBLISHED:pub-sha");
        verify(deliveryStateService, never()).moveTo(anyLong(), any(), anyString());
    }

    @Test
    @DisplayName("FIX-3：真正失败候选/阻断后无新发布 ⇒ 拒绝恢复并保留失败事实")
    void rerunRejectsWhenLatestPublishNotNewerThanBlock() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(
                task(DeliveryState.DELIVERY_BLOCKED, null, new HashMap<>()));
        when(subTaskMapper.selectCount(any())).thenReturn(0L);
        TaskTimeline blocked = timeline(612L, null,
                Map.of("to", "DELIVERY_BLOCKED", "reason", "candidate_prepare_failed"));
        blocked.setEventType(TimelineEventCode.TASK_DELIVERY_STATE_CHANGED.code());
        TaskTimeline published = timeline(611L, 301L, Map.of(
                "publishedSha", "old-sha", "publishStatus", "PUBLISHED"));
        published.setEventType(TimelineEventCode.GIT_BOUNDARY_SYNCED.code());
        when(taskTimelineService.latestByTaskIdAndEventType(TASK_ID,
                TimelineEventCode.GIT_BOUNDARY_SYNCED.code())).thenReturn(published);
        when(taskTimelineService.latestByTaskIdAndEventType(TASK_ID,
                TimelineEventCode.TASK_DELIVERY_STATE_CHANGED.code())).thenReturn(blocked);

        assertThatThrownBy(() -> service.rerun(TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("没有新的发布证据")
                .extracting(e -> ((BizException) e).getCode())
                .isEqualTo(400);
        verifyNoInteractions(deliveryStateService);
    }

    private static SubTask subTask(Long id, String title, AcceptanceKind kind) {
        SubTask subTask = new SubTask();
        subTask.setId(id);
        subTask.setTaskId(TASK_ID);
        subTask.setTitle(title);
        subTask.setAcceptanceKind(kind);
        return subTask;
    }

    private static Task task(DeliveryState state, Long workspaceId, Map<String, Object> context) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setTitle("交付面板测试任务");
        task.setOwnerId(USER_ID);
        task.setWorkspaceId(workspaceId);
        task.setDeliveryState(state);
        task.setContext(context);
        return task;
    }

    private static TaskTimeline timeline(Long id, Long subTaskId, Map<String, Object> payload) {
        TaskTimeline timeline = new TaskTimeline();
        timeline.setId(id);
        timeline.setTaskId(TASK_ID);
        timeline.setSubTaskId(subTaskId);
        timeline.setPayload(new HashMap<>(payload));
        timeline.setCreateTime(OffsetDateTime.parse("2026-12-14T09:30:00Z"));
        return timeline;
    }
}
