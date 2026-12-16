package com.helloai.core.task.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.common.config.WorkspaceLeaseProperties;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.runtime.workspace.WorkspaceLease;
import com.helloai.core.agent.runtime.workspace.WorkspaceLeaseService;
import com.helloai.core.agent.runtime.workspace.WorkspaceProvisioner;
import com.helloai.core.shared.event.WorkspaceQueueResumeEvent;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.mapper.TaskMapper;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.service.DeliveryStateService;
import com.helloai.core.task.service.SubTaskDispatchService;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import com.helloai.core.task.service.TaskWorkspaceQueueService;
import com.helloai.core.shared.util.UserContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.helloai.common.constant.AgentRole;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * `GT-14-C` 队列编排：排队位置现算、准入不让位、人工释放原因必填、终态补偿释放 + 接续。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TaskWorkspaceQueueService —— GT-14-C 串行租约编排")
class TaskWorkspaceQueueServiceImplTest {

    private static final Long WS = 9001L;

    @Mock
    private TaskMapper taskMapper;
    @Mock
    private TaskService taskService;
    @Mock
    private TaskTimelineService taskTimelineService;
    @Mock
    private SubTaskService subTaskService;
    @Mock
    private SubTaskDispatchService subTaskDispatchService;
    @Mock
    private WorkspaceLeaseService workspaceLeaseService;
    @Mock
    private WorkspaceProvisioner workspaceProvisioner;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private DeliveryStateService deliveryStateService;

    private TaskWorkspaceQueueServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new TaskWorkspaceQueueServiceImpl(taskMapper, taskService, taskTimelineService,
                subTaskService, subTaskDispatchService, workspaceLeaseService, workspaceProvisioner,
                new WorkspaceLeaseProperties(), noopTransactionManager(), eventPublisher,
                deliveryStateService);
    }

    @Test
    @DisplayName("queuePosition：同 workspace 内 QUEUED+IN_PROGRESS 按创建时间排序，第二个任务 = 2/2")
    void queuePosition_countsHolderAndEarlierQueued() {
        Task holder = task(1L, TaskStatus.IN_PROGRESS, WS);
        Task queued = task(2L, TaskStatus.QUEUED, WS);
        when(taskMapper.selectById(2L)).thenReturn(queued);
        when(taskMapper.selectWorkspaceQueue(WS)).thenReturn(List.of(holder, queued));

        TaskWorkspaceQueueService.QueuePosition position = service.queuePosition(2L);

        assertThat(position.position()).isEqualTo(2);
        assertThat(position.total()).isEqualTo(2);
        assertThat(position.status()).isEqualTo(TaskStatus.QUEUED);
        assertThat(position.workspaceId()).isEqualTo(WS);
    }

    @Test
    @DisplayName("queuePosition：未绑定工作区的任务返回 0/0（不参与串行队列）")
    void queuePosition_noWorkspace_returnsZero() {
        when(taskMapper.selectById(3L)).thenReturn(task(3L, TaskStatus.IN_PROGRESS, null));

        TaskWorkspaceQueueService.QueuePosition position = service.queuePosition(3L);

        assertThat(position.position()).isZero();
        assertThat(position.total()).isZero();
    }

    @Test
    @DisplayName("admitAndAdvance：租约被占 => 同一事务置 QUEUED 并留排队事件，返回 false")
    void admitAndAdvance_leaseBusy_queuesTask() {
        Task initial = task(2L, TaskStatus.AWAITING_PLAN_CONFIRM, WS);
        when(taskMapper.selectById(2L)).thenReturn(initial);
        when(workspaceLeaseService.acquire(WS, 2L)).thenReturn(false);
        when(workspaceLeaseService.findActiveByWorkspace(WS)).thenReturn(lease(1L, WS));
        when(taskService.casStatus(2L, TaskStatus.AWAITING_PLAN_CONFIRM, TaskStatus.QUEUED))
                .thenReturn(true);

        assertThat(service.admitAndAdvance(2L, "plan_confirm")).isFalse();

        verify(taskTimelineService).recordEvent(eq(2L), isNull(),
                eq(TimelineEventCode.TASK_WORKSPACE_QUEUED.code()), eq(AgentRole.SYSTEM),
                isNull(), anyMap());
        verify(taskTimelineService, never()).recordEvent(eq(2L), isNull(),
                eq(TimelineEventCode.TASK_WORKSPACE_RESUMED.code()), any(), isNull(), anyMap());
    }

    @Test
    @DisplayName("admitAndAdvance：非项目任务（未绑定且无建档标记）直接放行，不碰租约")
    void admitAndAdvance_nonProjectTask_admits() {
        Task task = task(4L, TaskStatus.AWAITING_PLAN_CONFIRM, null);
        task.setContext(Map.of("foo", "bar"));
        when(taskMapper.selectById(4L)).thenReturn(task);
        when(taskService.casStatus(4L, TaskStatus.AWAITING_PLAN_CONFIRM, TaskStatus.IN_PROGRESS))
                .thenReturn(true);

        assertThat(service.admitAndAdvance(4L, "plan_confirm")).isTrue();
        verify(workspaceLeaseService, never()).acquire(anyLong(), anyLong());
        verify(workspaceProvisioner, never()).ensure(anyLong(), any(), any(), any());
    }

    @Test
    @DisplayName("admitAndAdvance：已绑定 workspace 的存量任务也走 ensure 校正绑定（错绑可改绑）")
    void admitAndAdvance_boundTaskStillEnsuresWorkspace() {
        Task stale = task(5L, TaskStatus.AWAITING_PLAN_CONFIRM, 777L);
        stale.setContext(Map.of("workspaceAuto", true,
                "repoUrl", "https://gitee.com/undefined_404/trade-cloud"));
        Task rebound = task(5L, TaskStatus.AWAITING_PLAN_CONFIRM, WS);
        when(taskMapper.selectById(5L)).thenReturn(stale, rebound);
        when(workspaceProvisioner.ensure(eq(5L), eq("https://gitee.com/undefined_404/trade-cloud"),
                any(), any())).thenReturn(new WorkspaceProvisioner.Result(
                WorkspaceProvisioner.Status.BOUND, WS,
                "https://gitee.com/undefined_404/trade-cloud", "main", "改绑完成"));
        when(workspaceLeaseService.acquire(WS, 5L)).thenReturn(true);
        when(taskService.casStatus(5L, TaskStatus.AWAITING_PLAN_CONFIRM, TaskStatus.IN_PROGRESS))
                .thenReturn(true);

        assertThat(service.admitAndAdvance(5L, "plan_confirm")).isTrue();

        verify(workspaceProvisioner).ensure(eq(5L), eq("https://gitee.com/undefined_404/trade-cloud"),
                any(), any());
        verify(workspaceLeaseService).acquire(WS, 5L);
        verify(workspaceLeaseService, never()).acquire(777L, 5L);
    }

    @Test
    @DisplayName("admitAndAdvance：错绑工作区且校正失败 ⇒ 拒绝确认（400），不抢租约")
    void admitAndAdvance_rebindRejected_blocksConfirm() {
        Task stale = task(6L, TaskStatus.AWAITING_PLAN_CONFIRM, 777L);
        stale.setContext(Map.of("workspaceAuto", true,
                "repoUrl", "https://gitee.com/undefined_404/trade-cloud"));
        when(taskMapper.selectById(6L)).thenReturn(stale);
        when(workspaceProvisioner.ensure(eq(6L), any(), any(), any()))
                .thenReturn(new WorkspaceProvisioner.Result(WorkspaceProvisioner.Status.REJECTED,
                        null, "https://gitee.com/undefined_404/trade-cloud", null, "未命中凭证绑定"));

        assertThatThrownBy(() -> service.admitAndAdvance(6L, "plan_confirm"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("校正失败");
        verify(workspaceLeaseService, never()).acquire(anyLong(), anyLong());
    }

    @Test
    @DisplayName("releaseManually：release_reason 缺失 => 400 拒绝，不释放")
    void releaseManually_blankReason_rejected() {
        assertThatThrownBy(() -> service.releaseManually(1L, "  "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("release_reason");
        verify(workspaceLeaseService, never()).release(anyLong(), anyString());
    }

    @Test
    @DisplayName("releaseManually：release_reason 为 null => 400 拒绝，不释放")
    void releaseManually_nullReason_rejected() {
        assertThatThrownBy(() -> service.releaseManually(1L, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("release_reason");
        verify(workspaceLeaseService, never()).release(anyLong(), anyString());
    }

    @Test
    @DisplayName("reconcile：终态任务的租约补偿释放，并接续排队队头为 IN_PROGRESS")
    void reconcile_releasesTerminalAndResumesQueue() {
        WorkspaceLease lease = lease(1L, WS);
        lease.setId(11L);
        when(workspaceLeaseService.expireStale()).thenReturn(0);
        when(workspaceLeaseService.listActive(anyInt())).thenReturn(List.of(lease));
        when(taskMapper.selectById(1L)).thenReturn(task(1L, TaskStatus.DONE, WS));
        when(workspaceLeaseService.release(11L, "task_terminal:done")).thenReturn(true);
        when(taskMapper.selectQueuedWorkspaceIds(anyInt())).thenReturn(List.of(WS));
        when(workspaceLeaseService.findActiveByWorkspace(WS)).thenReturn(null);
        when(taskMapper.selectEarliestQueued(WS)).thenReturn(task(2L, TaskStatus.QUEUED, WS));
        when(workspaceLeaseService.acquire(WS, 2L)).thenReturn(true);
        when(taskService.casStatus(2L, TaskStatus.QUEUED, TaskStatus.IN_PROGRESS)).thenReturn(true);

        TaskWorkspaceQueueService.ReconcileReport report = service.reconcile(50);

        assertThat(report.released()).isEqualTo(1);
        assertThat(report.resumed()).isEqualTo(1);
        verify(taskService).casStatus(2L, TaskStatus.QUEUED, TaskStatus.IN_PROGRESS);
        verify(taskTimelineService).recordEvent(eq(2L), isNull(),
                eq(TimelineEventCode.TASK_WORKSPACE_RESUMED.code()), eq(AgentRole.SYSTEM),
                isNull(), anyMap());
    }

    @Test
    @DisplayName("onAwaitingHumanAcceptance：租约按待签收原因释放并接续排队任务")
    void onAwaitingHumanAcceptance_releasesAndResumes() {
        WorkspaceLease lease = lease(1L, WS);
        lease.setId(11L);
        when(workspaceLeaseService.findActiveByTask(1L)).thenReturn(lease);
        when(workspaceLeaseService.release(11L, "awaiting_human_acceptance")).thenReturn(true);
        when(workspaceLeaseService.findActiveByWorkspace(WS)).thenReturn(null);
        when(taskMapper.selectEarliestQueued(WS)).thenReturn(task(2L, TaskStatus.QUEUED, WS));
        when(workspaceLeaseService.acquire(WS, 2L)).thenReturn(true);
        when(taskService.casStatus(2L, TaskStatus.QUEUED, TaskStatus.IN_PROGRESS)).thenReturn(true);

        service.onAwaitingHumanAcceptance(1L);

        verify(workspaceLeaseService).release(11L, "awaiting_human_acceptance");
        verify(taskTimelineService).recordEvent(eq(1L), isNull(),
                eq(TimelineEventCode.TASK_WORKSPACE_LEASE_RELEASED.code()), eq(AgentRole.SYSTEM),
                isNull(), anyMap());
        verify(taskService).casStatus(2L, TaskStatus.QUEUED, TaskStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("reconcile：待人工签收却仍持租约 ⇒ 补偿释放（不续租、不长期阻塞队列）")
    void reconcile_releasesAwaitingAcceptanceLease() {
        WorkspaceLease lease = lease(1L, WS);
        lease.setId(11L);
        Task awaiting = task(1L, TaskStatus.IN_PROGRESS, WS);
        awaiting.setDeliveryState(DeliveryState.READY_FOR_HUMAN);
        when(workspaceLeaseService.expireStale()).thenReturn(0);
        when(workspaceLeaseService.listActive(anyInt())).thenReturn(List.of(lease));
        when(taskMapper.selectById(1L)).thenReturn(awaiting);
        when(workspaceLeaseService.release(11L, "awaiting_human_acceptance_compensation")).thenReturn(true);
        when(taskMapper.selectQueuedWorkspaceIds(anyInt())).thenReturn(List.of());

        TaskWorkspaceQueueService.ReconcileReport report = service.reconcile(50);

        assertThat(report.released()).isEqualTo(1);
        verify(workspaceLeaseService).release(11L, "awaiting_human_acceptance_compensation");
        verify(workspaceLeaseService, never()).renew(lease);
    }

    @Test
    @DisplayName("reconcile：在跑任务的租约续租（TTL 不误回收）")
    void reconcile_renewsActiveLease() {
        WorkspaceLease lease = lease(1L, WS);
        when(workspaceLeaseService.expireStale()).thenReturn(0);
        when(workspaceLeaseService.listActive(anyInt())).thenReturn(List.of(lease));
        when(taskMapper.selectById(1L)).thenReturn(task(1L, TaskStatus.IN_PROGRESS, WS));
        when(workspaceLeaseService.renew(lease)).thenReturn(true);
        when(taskMapper.selectQueuedWorkspaceIds(anyInt())).thenReturn(List.of());

        TaskWorkspaceQueueService.ReconcileReport report = service.reconcile(50);

        assertThat(report.renewed()).isEqualTo(1);
        assertThat(report.released()).isZero();
        assertThat(report.resumed()).isZero();
        verify(workspaceLeaseService, never()).release(anyLong(), anyString());
    }

    @Test
    @DisplayName("reconcile：接续时任务已取消（CAS 0 行）=> 事务回滚，不接续、不派发")
    void reconcile_resumeAdvanceMiss_rollsBack() {
        WorkspaceLease lease = lease(1L, WS);
        lease.setId(11L);
        when(workspaceLeaseService.expireStale()).thenReturn(0);
        when(workspaceLeaseService.listActive(anyInt())).thenReturn(List.of(lease));
        when(taskMapper.selectById(1L)).thenReturn(task(1L, TaskStatus.DONE, WS));
        when(workspaceLeaseService.release(11L, "task_terminal:done")).thenReturn(true);
        when(taskMapper.selectQueuedWorkspaceIds(anyInt())).thenReturn(List.of(WS));
        when(workspaceLeaseService.findActiveByWorkspace(WS)).thenReturn(null);
        when(taskMapper.selectEarliestQueued(WS)).thenReturn(task(2L, TaskStatus.QUEUED, WS));
        when(workspaceLeaseService.acquire(WS, 2L)).thenReturn(true);
        when(taskService.casStatus(2L, TaskStatus.QUEUED, TaskStatus.IN_PROGRESS)).thenReturn(false);
        when(taskMapper.selectById(2L)).thenReturn(task(2L, TaskStatus.CANCELLED, WS));

        TaskWorkspaceQueueService.ReconcileReport report = service.reconcile(50);

        assertThat(report.released()).isEqualTo(1);
        assertThat(report.resumed()).isZero();
        verify(taskTimelineService, never()).recordEvent(eq(2L), isNull(),
                eq(TimelineEventCode.TASK_WORKSPACE_RESUMED.code()), any(), isNull(), anyMap());
        verify(subTaskService, never()).listViewsByTaskIdAndStatus(anyLong(), any());
    }

    @Test
    @DisplayName("admitAndAdvance：CAS 0 行（状态被并发改过）=> 抛 400，且不写排队事件")
    void admitAndAdvance_casMiss_throws() {
        Task initial = task(2L, TaskStatus.AWAITING_PLAN_CONFIRM, WS);
        when(taskMapper.selectById(2L)).thenReturn(initial);
        when(workspaceLeaseService.acquire(WS, 2L)).thenReturn(true);
        when(taskService.casStatus(2L, TaskStatus.AWAITING_PLAN_CONFIRM, TaskStatus.IN_PROGRESS))
                .thenReturn(false);

        assertThatThrownBy(() -> service.admitAndAdvance(2L, "plan_confirm"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("并发修改");
        verify(taskTimelineService, never()).recordEvent(eq(2L), isNull(),
                eq(TimelineEventCode.TASK_WORKSPACE_QUEUED.code()), any(), isNull(), anyMap());
    }

    @Test
    @DisplayName("admitAndAdvance：任务已终态 => 抛 400，不抢租约、不把取消的任务复活")
    void admitAndAdvance_terminalTask_throws() {
        when(taskMapper.selectById(2L)).thenReturn(task(2L, TaskStatus.CANCELLED, WS));

        assertThatThrownBy(() -> service.admitAndAdvance(2L, "plan_confirm"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("终态");
        verify(workspaceLeaseService, never()).acquire(anyLong(), anyLong());
        verify(taskService, never()).casStatus(anyLong(), any(), any());
    }

    @Test
    @DisplayName("reconcile：队头 CAS 落空但已是 IN_PROGRESS（并发胜者）=> 不派发、不记接续事件、不抛")
    void reconcile_resumeCasMiss_wonByPeer() {
        WorkspaceLease lease = lease(1L, WS);
        lease.setId(11L);
        when(workspaceLeaseService.expireStale()).thenReturn(0);
        when(workspaceLeaseService.listActive(anyInt())).thenReturn(List.of(lease));
        when(taskMapper.selectById(1L)).thenReturn(task(1L, TaskStatus.DONE, WS));
        when(workspaceLeaseService.release(11L, "task_terminal:done")).thenReturn(true);
        when(taskMapper.selectQueuedWorkspaceIds(anyInt())).thenReturn(List.of(WS));
        when(workspaceLeaseService.findActiveByWorkspace(WS)).thenReturn(null);
        when(taskMapper.selectEarliestQueued(WS)).thenReturn(task(2L, TaskStatus.QUEUED, WS));
        when(workspaceLeaseService.acquire(WS, 2L)).thenReturn(true);
        when(taskService.casStatus(2L, TaskStatus.QUEUED, TaskStatus.IN_PROGRESS)).thenReturn(false);
        when(taskMapper.selectById(2L)).thenReturn(task(2L, TaskStatus.IN_PROGRESS, WS));

        TaskWorkspaceQueueService.ReconcileReport report = service.reconcile(50);

        assertThat(report.resumed()).isZero();
        verify(taskTimelineService, never()).recordEvent(eq(2L), isNull(),
                eq(TimelineEventCode.TASK_WORKSPACE_RESUMED.code()), any(), isNull(), anyMap());
        verify(subTaskService, never()).listViewsByTaskIdAndStatus(anyLong(), any());
    }

    @Test
    @DisplayName("reconcile：持租约但任务非执行态（半态）=> 释放而非续租，避免永久堵塞")
    void reconcile_leaseOnNonRunningTask_released() {
        WorkspaceLease lease = lease(1L, WS);
        lease.setId(12L);
        when(workspaceLeaseService.expireStale()).thenReturn(0);
        when(workspaceLeaseService.listActive(anyInt())).thenReturn(List.of(lease));
        when(taskMapper.selectById(1L)).thenReturn(task(1L, TaskStatus.AWAITING_PLAN_CONFIRM, WS));
        when(workspaceLeaseService.release(12L, "holder_not_running:awaiting_plan_confirm"))
                .thenReturn(true);
        when(taskMapper.selectQueuedWorkspaceIds(anyInt())).thenReturn(List.of());

        TaskWorkspaceQueueService.ReconcileReport report = service.reconcile(50);

        assertThat(report.released()).isEqualTo(1);
        assertThat(report.renewed()).isZero();
        verify(workspaceLeaseService, never()).renew(any());
    }

    @Test
    @DisplayName("releaseManually：本人释放后只发布接续事件，不同步派发子任务")
    void releaseManually_publishesResumeEvent_noSyncDispatch() {
        WorkspaceLease lease = lease(1L, WS);
        lease.setId(11L);
        Task owned = task(1L, TaskStatus.IN_PROGRESS, WS);
        owned.setOwnerId(7L);
        when(taskMapper.selectById(1L)).thenReturn(owned);
        when(workspaceLeaseService.findActiveByTask(1L)).thenReturn(lease);
        when(workspaceLeaseService.release(11L, "手动释放")).thenReturn(true);
        when(workspaceLeaseService.findActiveByWorkspace(WS)).thenReturn(null);
        when(taskMapper.selectEarliestQueued(WS)).thenReturn(task(2L, TaskStatus.QUEUED, WS));
        when(workspaceLeaseService.acquire(WS, 2L)).thenReturn(true);
        when(taskService.casStatus(2L, TaskStatus.QUEUED, TaskStatus.IN_PROGRESS)).thenReturn(true);

        UserContext.set(7L);
        try {
            service.releaseManually(1L, " 手动释放 ");
        } finally {
            UserContext.clear();
        }

        verify(workspaceLeaseService).release(11L, "手动释放");

        ArgumentCaptor<WorkspaceQueueResumeEvent> captor =
                ArgumentCaptor.forClass(WorkspaceQueueResumeEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().getTaskId()).isEqualTo(2L);
        assertThat(captor.getValue().getWorkspaceId()).isEqualTo(WS);
        assertThat(captor.getValue().getTrigger()).isEqualTo("manual_release");
        verify(subTaskDispatchService, never()).dispatchPendingSubTaskAuto(anyLong(), any());
    }

    @Test
    @DisplayName("releaseManually：非本人且无 task:manage 权限 => 403 拒绝，零写入")
    void releaseManually_nonOwner_forbiddenNoWrite() {
        Task owned = task(1L, TaskStatus.IN_PROGRESS, WS);
        owned.setOwnerId(8L);
        when(taskMapper.selectById(1L)).thenReturn(owned);
        UserContext.set(7L);
        try {
            assertThatThrownBy(() -> service.releaseManually(1L, "越权释放"))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode()).isEqualTo(403));
        } finally {
            UserContext.clear();
        }
        verify(workspaceLeaseService, never()).findActiveByTask(anyLong());
        verify(workspaceLeaseService, never()).release(anyLong(), anyString());
        verify(taskTimelineService, never()).recordEvent(anyLong(), any(), anyString(), any(), any(), anyMap());
    }

    @Test
    @DisplayName("reconcile：接续计数但不同步派发（派发经异步事件）")
    void reconcile_resumeCountsButDoesNotDispatchInline() {
        WorkspaceLease lease = lease(1L, WS);
        lease.setId(11L);
        when(workspaceLeaseService.expireStale()).thenReturn(0);
        when(workspaceLeaseService.listActive(anyInt())).thenReturn(List.of(lease));
        when(taskMapper.selectById(1L)).thenReturn(task(1L, TaskStatus.DONE, WS));
        when(workspaceLeaseService.release(11L, "task_terminal:done")).thenReturn(true);
        when(taskMapper.selectQueuedWorkspaceIds(anyInt())).thenReturn(List.of(WS));
        when(workspaceLeaseService.findActiveByWorkspace(WS)).thenReturn(null);
        when(taskMapper.selectEarliestQueued(WS)).thenReturn(task(2L, TaskStatus.QUEUED, WS));
        when(workspaceLeaseService.acquire(WS, 2L)).thenReturn(true);
        when(taskService.casStatus(2L, TaskStatus.QUEUED, TaskStatus.IN_PROGRESS)).thenReturn(true);

        TaskWorkspaceQueueService.ReconcileReport report = service.reconcile(50);

        assertThat(report.resumed()).isEqualTo(1);
        verify(eventPublisher).publishEvent(any(WorkspaceQueueResumeEvent.class));
        verify(subTaskDispatchService, never()).dispatchPendingSubTaskAuto(anyLong(), any());
    }

    @Test
    @DisplayName("dispatchResumed：首条子任务派发抛异常，后续仍继续派发（循环不中断）")
    void dispatchResumed_firstSubTaskThrows_secondStillDispatched() {
        Long first = 101L;
        Long second = 102L;
        when(subTaskService.listViewsByTaskIdAndStatus(9L, SubTaskStatus.PENDING))
                .thenReturn(List.of(view(first, 9L), view(second, 9L)));
        when(subTaskDispatchService.dispatchPendingSubTaskAuto(first, AgentRole.EXECUTOR))
                .thenThrow(new IllegalStateException("clone failed"));

        service.dispatchResumed(9L);

        verify(subTaskDispatchService).dispatchPendingSubTaskAuto(first, AgentRole.EXECUTOR);
        verify(subTaskDispatchService).dispatchPendingSubTaskAuto(second, AgentRole.EXECUTOR);
    }

    private static Task task(Long id, TaskStatus status, Long workspaceId) {
        Task task = new Task();
        task.setId(id);
        task.setStatus(status);
        task.setWorkspaceId(workspaceId);
        task.setCreateTime(OffsetDateTime.now());
        return task;
    }

    private static SubTaskView view(Long id, Long taskId) {
        return new SubTaskView(id, taskId, SubTaskStatus.PENDING, null, 0,
                "subtask-" + id, null, null, null, null, Map.of(), List.of());
    }

    private static WorkspaceLease lease(Long taskId, Long workspaceId) {
        WorkspaceLease lease = new WorkspaceLease();
        lease.setWorkspaceId(workspaceId);
        lease.setTaskId(taskId);
        lease.setHolder("test");
        lease.setExpiresAt(OffsetDateTime.now().plusMinutes(10));
        return lease;
    }

    /** 无资源事务管理器：模板回调就地执行，提交 / 回滚为空操作（单测不连库）。 */
    private static PlatformTransactionManager noopTransactionManager() {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
    }
}
