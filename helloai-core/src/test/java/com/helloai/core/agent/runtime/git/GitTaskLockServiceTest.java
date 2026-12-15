package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.core.agent.mapper.GitTaskLockMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * `B-3` 任务级数据库租约锁单测（抢锁 / 超时 fail-close / 续期 / 释放 / 本地重入）。
 *
 * <p>真实 PostgreSQL 原子抢占与过期覆盖由 {@code GitTaskLockIT} 验证；本类钉的是控制流：
 * 只有受影响行数 1 才算抢到、超时必须抛 {@code TASK_LOCK_TIMEOUT}、续期失败要摘掉本地持有标记、
 * 同一线程重入不能重复抢 DB 租约。</p>
 */
@DisplayName("GitTaskLockService（B-3 数据库租约锁）")
class GitTaskLockServiceTest {

    private static final long TASK_ID = 88L;

    private GitTaskLockMapper mapper;
    private GitProperties properties;
    private RecordingTxManager txManager;
    private GitTaskLockService service;

    private static final class RecordingTxManager implements PlatformTransactionManager {
        private final List<Integer> propagations = new ArrayList<>();

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            propagations.add(definition.getPropagationBehavior());
            return mock(TransactionStatus.class);
        }

        @Override
        public void commit(TransactionStatus status) {
        }

        @Override
        public void rollback(TransactionStatus status) {
        }
    }

    @BeforeEach
    void setUp() {
        mapper = mock(GitTaskLockMapper.class);
        properties = new GitProperties();
        txManager = new RecordingTxManager();
        service = new GitTaskLockService(mapper, properties, "host-test-holder-1", txManager);
    }

    @Test
    @DisplayName("默认 TTL=900 秒且不落在 yml：抢锁/续期把 900 传给 SQL")
    void defaultsPassTtl900ToMapper() {
        assertThat(properties.getLock().getTtlSeconds()).isEqualTo(900);
        when(mapper.acquire(TASK_ID, "host-test-holder-1", 900)).thenReturn(1);
        when(mapper.renew(TASK_ID, "host-test-holder-1", 900)).thenReturn(1);

        assertThat(service.tryAcquire(TASK_ID)).isTrue();
        assertThat(service.renew(TASK_ID)).isTrue();
        verify(mapper).acquire(TASK_ID, "host-test-holder-1", 900);
        verify(mapper).renew(TASK_ID, "host-test-holder-1", 900);
    }

    @Test
    @DisplayName("★S2: 抢锁/续期/落实各自在 REQUIRES_NEW 独立事务内提交（含巡检续期）")
    void lockOperationsUseRequiresNewTransactions() {
        when(mapper.acquire(TASK_ID, "host-test-holder-1", 900)).thenReturn(1);
        when(mapper.renew(TASK_ID, "host-test-holder-1", 900)).thenReturn(1);
        when(mapper.release(TASK_ID, "host-test-holder-1")).thenReturn(1);

        service.tryAcquire(TASK_ID);
        service.renew(TASK_ID);
        service.renewHeldLocks();
        service.release(TASK_ID);

        verify(mapper).acquire(TASK_ID, "host-test-holder-1", 900);
        verify(mapper, times(2)).renew(TASK_ID, "host-test-holder-1", 900);
        verify(mapper).release(TASK_ID, "host-test-holder-1");
        assertThat(txManager.propagations).hasSize(4)
                .containsOnly(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Test
    @DisplayName("抢锁：affected rows=1 才算成功并记入 heldTasks；0 表示被他人持有")
    void tryAcquireHonorsAffectedRows() {
        when(mapper.acquire(TASK_ID, "host-test-holder-1", 900)).thenReturn(1, 0);

        assertThat(service.tryAcquire(TASK_ID)).isTrue();
        assertThat(service.heldTasks()).containsExactly(TASK_ID);
        assertThat(service.tryAcquire(TASK_ID)).isFalse();
        assertThat(service.heldTasks()).containsExactly(TASK_ID);
        verify(mapper, times(2)).acquire(TASK_ID, "host-test-holder-1", 900);
    }

    @Test
    @DisplayName("★抢锁超时 ⇒ 抛 TaskLockTimeoutException（TASK_LOCK_TIMEOUT fail-close），不记为持有")
    void acquireTimeoutFailsClosed() {
        properties.getLock().setAcquireTimeoutMs(25);
        properties.getLock().setPollIntervalMs(5);
        when(mapper.acquire(anyLong(), anyString(), anyLong())).thenReturn(0);

        long start = System.nanoTime();
        assertThatThrownBy(() -> service.acquireOrThrow(TASK_ID))
                .isInstanceOf(GitTaskLockService.TaskLockTimeoutException.class)
                .satisfies(e -> {
                    GitTaskLockService.TaskLockTimeoutException ex =
                            (GitTaskLockService.TaskLockTimeoutException) e;
                    assertThat(ex.taskId()).isEqualTo(TASK_ID);
                    assertThat(ex.reason()).isEqualTo(GitTaskLockService.REASON_TASK_LOCK_TIMEOUT);
                    assertThat(ex.getMessage()).contains("TASK_LOCK_TIMEOUT").contains("88");
                });
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertThat(elapsedMs).isGreaterThanOrEqualTo(20);
        assertThat(service.heldTasks()).isEmpty();
        assertThat(service.renew(TASK_ID)).isFalse();
    }

    @Test
    @DisplayName("等待期内他人释放后抢到锁：轮询重试直到 rows=1")
    void acquireRetriesUntilAvailable() {
        properties.getLock().setAcquireTimeoutMs(300);
        properties.getLock().setPollIntervalMs(5);
        when(mapper.acquire(TASK_ID, "host-test-holder-1", 900)).thenReturn(0, 0, 1);

        service.acquireOrThrow(TASK_ID);

        verify(mapper, times(3)).acquire(TASK_ID, "host-test-holder-1", 900);
        assertThat(service.heldTasks()).containsExactly(TASK_ID);
    }

    @Test
    @DisplayName("释放：按 holder 删行并摘掉本地持有标记；删不到行只告警不抛")
    void releaseDeletesByHolderAndNeverThrows() {
        when(mapper.acquire(TASK_ID, "host-test-holder-1", 900)).thenReturn(1);
        when(mapper.release(TASK_ID, "host-test-holder-1")).thenReturn(1, 0);
        service.tryAcquire(TASK_ID);

        service.release(TASK_ID);
        assertThat(service.heldTasks()).isEmpty();
        verify(mapper).release(TASK_ID, "host-test-holder-1");

        when(mapper.acquire(TASK_ID, "host-test-holder-1", 900)).thenReturn(1);
        service.tryAcquire(TASK_ID);
        service.release(TASK_ID); // rows=0：租约已过期或不属于本实例
        assertThat(service.heldTasks()).isEmpty();
    }

    @Test
    @DisplayName("释放时 DB 异常不冒泡（TTL 兜底），本地持有标记仍移除")
    void releaseSwallowsDbFailure() {
        when(mapper.release(TASK_ID, "host-test-holder-1"))
                .thenThrow(new RuntimeException("db down"));
        when(mapper.acquire(TASK_ID, "host-test-holder-1", 900)).thenReturn(1);
        service.tryAcquire(TASK_ID);

        service.release(TASK_ID);

        assertThat(service.heldTasks()).isEmpty();
    }

    @Test
    @DisplayName("★续期未命中（租约过期被抢占）⇒ 返回 false 并摘掉本地持有标记，防旧持有者继续续命")
    void renewMissRemovesHeldMarker() {
        when(mapper.acquire(TASK_ID, "host-test-holder-1", 900)).thenReturn(1);
        when(mapper.renew(TASK_ID, "host-test-holder-1", 900)).thenReturn(1, 0);
        service.tryAcquire(TASK_ID);

        assertThat(service.renew(TASK_ID)).isTrue();
        assertThat(service.heldTasks()).containsExactly(TASK_ID);
        assertThat(service.renew(TASK_ID)).isFalse();
        assertThat(service.heldTasks()).isEmpty();
    }

    @Test
    @DisplayName("★巡检续期：逐任务续期；异常 / 未命中都不冒泡，未命中任务被摘除")
    void renewHeldLocksRenewsEachHeldTaskAndIsolatesFailures() {
        long t1 = 101L;
        long t2 = 102L;
        long t3 = 103L;
        when(mapper.acquire(t1, "host-test-holder-1", 900)).thenReturn(1);
        when(mapper.acquire(t2, "host-test-holder-1", 900)).thenReturn(1);
        when(mapper.acquire(t3, "host-test-holder-1", 900)).thenReturn(1);
        service.tryAcquire(t1);
        service.tryAcquire(t2);
        service.tryAcquire(t3);
        when(mapper.renew(t1, "host-test-holder-1", 900)).thenReturn(1);
        when(mapper.renew(t2, "host-test-holder-1", 900)).thenThrow(new RuntimeException("db err"));
        when(mapper.renew(t3, "host-test-holder-1", 900)).thenReturn(0);

        service.renewHeldLocks();

        verify(mapper).renew(t1, "host-test-holder-1", 900);
        verify(mapper).renew(t2, "host-test-holder-1", 900);
        verify(mapper).renew(t3, "host-test-holder-1", 900);
        assertThat(service.heldTasks()).containsExactlyInAnyOrder(t1, t2);
    }

    @Test
    @DisplayName("★同一线程本地重入：只在本机最外层抢/放一次 DB 租约，异常路径也释放")
    void reentrantWithTaskLockAcquiresAndReleasesDbOnce() {
        GitTaskLockService lockService = mock(GitTaskLockService.class);
        GitMergeCoordinator coordinator = new GitMergeCoordinator(properties, lockService);
        AtomicInteger acquisitions = new AtomicInteger();

        String out = coordinator.withTaskLock(TASK_ID, () -> {
            acquisitions.incrementAndGet();
            return coordinator.withTaskLock(TASK_ID, () -> {
                acquisitions.incrementAndGet();
                return coordinator.withTaskLock(TASK_ID, () -> "inner");
            });
        });

        assertThat(out).isEqualTo("inner");
        assertThat(acquisitions.get()).isEqualTo(2);
        verify(lockService, times(1)).acquireOrThrow(TASK_ID);
        verify(lockService, times(1)).release(TASK_ID);
    }

    @Test
    @DisplayName("异常路径：动作抛异常仍释放 DB 租约与本地锁；下个任务互不阻塞")
    void exceptionReleasesDbAndLocalLock() {
        GitTaskLockService lockService = mock(GitTaskLockService.class);
        GitMergeCoordinator coordinator = new GitMergeCoordinator(properties, lockService);

        assertThatThrownBy(() -> coordinator.withTaskLock(TASK_ID, () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class).hasMessage("boom");

        verify(lockService).acquireOrThrow(TASK_ID);
        verify(lockService).release(TASK_ID);
        assertThat(coordinator.withTaskLock(TASK_ID, () -> "again")).isEqualTo("again");
        verify(lockService, times(2)).acquireOrThrow(TASK_ID);
        verify(lockService, times(2)).release(TASK_ID);
    }

    @Test
    @DisplayName("★抢 DB 租约超时：动作不执行、不释放 DB、本地锁已解锁可再次尝试")
    void dbAcquireTimeoutSkipsActionAndUnlocksLocal() {
        GitTaskLockService lockService = mock(GitTaskLockService.class);
        doAnswer(inv -> {
            throw new GitTaskLockService.TaskLockTimeoutException(TASK_ID, "timeout");
        }).doNothing().when(lockService).acquireOrThrow(TASK_ID);
        GitMergeCoordinator coordinator = new GitMergeCoordinator(properties, lockService);
        AtomicInteger actions = new AtomicInteger();

        assertThatThrownBy(() -> coordinator.withTaskLock(TASK_ID, () -> {
            actions.incrementAndGet();
            return "never";
        })).isInstanceOf(GitTaskLockService.TaskLockTimeoutException.class);

        assertThat(actions.get()).isZero();
        verify(lockService, never()).release(anyLong());
        assertThat(coordinator.withTaskLock(TASK_ID, () -> "retry")).isEqualTo("retry");
        assertThat(actions.get()).isZero();
        verify(lockService, times(2)).acquireOrThrow(TASK_ID);
        verify(lockService, times(1)).release(TASK_ID);
    }

    @Test
    @DisplayName("不同任务不共用本机锁：串行嵌套各自抢/放；兼容构造（无 DB 层）仍可工作")
    void differentTasksAcquireIndependently() {
        GitTaskLockService lockService = mock(GitTaskLockService.class);
        GitMergeCoordinator coordinator = new GitMergeCoordinator(properties, lockService);

        String out = coordinator.withTaskLock(1L, () -> coordinator.withTaskLock(2L, () -> "ok"));

        assertThat(out).isEqualTo("ok");
        verify(lockService).acquireOrThrow(1L);
        verify(lockService).acquireOrThrow(2L);
        verify(lockService).release(1L);
        verify(lockService).release(2L);

        GitMergeCoordinator localOnly = new GitMergeCoordinator(properties);
        assertThat(localOnly.withTaskLock(3L, () -> "local")).isEqualTo("local");
        verify(lockService, never()).acquireOrThrow(3L);
    }

    @Test
    @DisplayName("持有者标识：不同实例默认 holder 不同（host + 启动 UUID）")
    void defaultHoldersAreDistinct() {
        GitTaskLockMapper otherMapper = mock(GitTaskLockMapper.class);
        GitTaskLockService a = new GitTaskLockService(otherMapper, properties, txManager);
        GitTaskLockService b = new GitTaskLockService(otherMapper, properties, txManager);

        assertThat(a.holder()).isNotBlank().isNotEqualTo(b.holder());
        assertThat(a.holder()).contains("-");
    }

    @Test
    @DisplayName("抢锁异常（DB 故障）不吞：向上抛出由调用方 fail-close")
    void mapperExceptionPropagates() {
        when(mapper.acquire(eq(TASK_ID), anyString(), anyLong()))
                .thenThrow(new RuntimeException("connection refused"));

        assertThatThrownBy(() -> service.tryAcquire(TASK_ID))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("connection refused");
        assertThat(service.heldTasks()).isEmpty();
    }
}
