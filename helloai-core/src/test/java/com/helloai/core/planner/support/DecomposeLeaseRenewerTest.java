package com.helloai.core.planner.support;

import com.helloai.common.config.PlannerDecomposeProperties;
import com.helloai.core.planner.entity.PlanAttempt;
import com.helloai.core.planner.service.PlanAttemptService;
import com.helloai.core.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 拆解租约心跳单测（`G-053` L4）。
 *
 * <p>钉住四件事：开关关闭不调度、attempt 为空不调度、续租成功不取消、连续失败两次后取消；
 * 以及句柄关闭会取消定时任务。续租本身是旁挂设施，失败不得抛回调度线程。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("拆解租约续期（G-053 L4）")
class DecomposeLeaseRenewerTest {

    private static final Long TASK_ID = 1L;
    private static final String ATTEMPT_ID = "att-uuid";

    @Mock
    private TaskService taskService;
    @Mock
    private PlanAttemptService planAttemptService;
    @Mock
    private PlannerDecomposeProperties properties;
    @Mock
    private ScheduledExecutorService scheduler;
    @Mock
    private ScheduledFuture<?> future;

    private DecomposeLeaseRenewer renewer;

    @BeforeEach
    void setUp() {
        renewer = new DecomposeLeaseRenewer(taskService, planAttemptService, properties, scheduler, 7);
    }

    @Test
    @DisplayName("开关关闭 ⇒ NOOP，不调度")
    void disabledDoesNotSchedule() {
        when(properties.isLeaseRenewEnabled()).thenReturn(false);

        DecomposeLeaseRenewer.Handle handle = renewer.start(TASK_ID, ATTEMPT_ID, attempt());

        handle.close();
        verify(scheduler, never()).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(),
                any(TimeUnit.class));
    }

    @Test
    @DisplayName("attempt 为空 ⇒ NOOP，不调度")
    void missingAttemptDoesNotSchedule() {
        when(properties.isLeaseRenewEnabled()).thenReturn(true);

        DecomposeLeaseRenewer.Handle handle = renewer.start(TASK_ID, ATTEMPT_ID, null);

        handle.close();
        verify(scheduler, never()).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(),
                any(TimeUnit.class));
    }

    @Test
    @DisplayName("续租成功 ⇒ 两套租约都被推后，不取消")
    void renewsBothLeases() {
        when(properties.isLeaseRenewEnabled()).thenReturn(true);
        when(properties.getLeaseRenewIntervalSeconds()).thenReturn(120);
        doReturn(future).when(scheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
        when(taskService.renewDecomposeLease(eq(TASK_ID), eq(ATTEMPT_ID), any(OffsetDateTime.class)))
                .thenReturn(true);
        when(planAttemptService.renew(eq(10L), eq(1), any(OffsetDateTime.class))).thenReturn(true);

        renewer.start(TASK_ID, ATTEMPT_ID, attempt());
        Runnable beat = capturedBeat();
        beat.run();

        verify(taskService).renewDecomposeLease(eq(TASK_ID), eq(ATTEMPT_ID), any(OffsetDateTime.class));
        verify(planAttemptService).renew(eq(10L), eq(1), any(OffsetDateTime.class));
        verify(future, never()).cancel(false);
    }

    @Test
    @DisplayName("连续两次续租失败 ⇒ 取消心跳（一次抖动仍重试）")
    void cancelsAfterConsecutiveFailures() {
        when(properties.isLeaseRenewEnabled()).thenReturn(true);
        when(properties.getLeaseRenewIntervalSeconds()).thenReturn(120);
        doReturn(future).when(scheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
        when(taskService.renewDecomposeLease(anyLong(), anyString(), any(OffsetDateTime.class))).thenReturn(false);
        when(planAttemptService.renew(anyLong(), anyInt(), any(OffsetDateTime.class))).thenReturn(false);

        renewer.start(TASK_ID, ATTEMPT_ID, attempt());
        Runnable beat = capturedBeat();
        beat.run();
        verify(future, never()).cancel(false);
        beat.run();
        verify(future).cancel(false);
    }

    @Test
    @DisplayName("关闭句柄 ⇒ 取消定时任务")
    void closeCancels() {
        when(properties.isLeaseRenewEnabled()).thenReturn(true);
        when(properties.getLeaseRenewIntervalSeconds()).thenReturn(120);
        doReturn(future).when(scheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));

        DecomposeLeaseRenewer.Handle handle = renewer.start(TASK_ID, ATTEMPT_ID, attempt());
        handle.close();

        verify(future).cancel(false);
    }

    private Runnable capturedBeat() {
        ArgumentCaptor<Runnable> captor = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleAtFixedRate(captor.capture(), anyLong(), anyLong(), any(TimeUnit.class));
        return captor.getValue();
    }

    private static PlanAttempt attempt() {
        PlanAttempt attempt = new PlanAttempt();
        attempt.setId(10L);
        attempt.setAttemptNo(1);
        return attempt;
    }
}