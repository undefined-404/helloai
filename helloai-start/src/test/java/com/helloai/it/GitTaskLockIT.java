package com.helloai.it;

import com.helloai.common.config.GitProperties;
import com.helloai.core.agent.mapper.GitTaskLockMapper;
import com.helloai.core.agent.runtime.git.GitTaskLockService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * `B-3` 任务级数据库租约锁真实 PostgreSQL 集成测试（V170 {@code git_task_lock}）。
 *
 * <p>验证原子抢锁 SQL 的真实语义：跨实例互斥、租约过期后允许抢占、旧持有者不能续期或误删
 * 新持有者、巡检续期延长租约、超时 fail-close 抛 {@code TASK_LOCK_TIMEOUT}。</p>
 */
@DisplayName("B-3: git_task_lock 数据库租约锁（真实 PG）")
class GitTaskLockIT extends AbstractItTestBase {

    private static final long BASE_ID = 9_900_000L;

    @Autowired
    private GitTaskLockMapper mapper;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private DataSource dataSource;

    private GitProperties properties;
    private GitTaskLockService serviceA;
    private GitTaskLockService serviceB;

    @BeforeEach
    void setUp() {
        properties = new GitProperties();
        properties.getLock().setTtlSeconds(900);
        properties.getLock().setPollIntervalMs(10);
        properties.getLock().setAcquireTimeoutMs(120);
        serviceA = new GitTaskLockService(mapper, properties, transactionManager);
        serviceB = new GitTaskLockService(mapper, properties, transactionManager);
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("DELETE FROM git_task_lock WHERE task_id BETWEEN ? AND ?",
                BASE_ID, BASE_ID + 100);
    }

    @Test
    @DisplayName("★跨实例互斥：A 持有期间 B 抢不到且超时 fail-close（TASK_LOCK_TIMEOUT），A 释放后 B 可抢")
    void mutualExclusionAndTimeoutFailClose() {
        long taskId = BASE_ID + 1;

        serviceA.acquireOrThrow(taskId);

        assertEquals(serviceA.holder(), mapper.findHolder(taskId));
        assertTrue(serviceA.heldTasks().contains(taskId));
        assertFalse(serviceB.tryAcquire(taskId));

        GitTaskLockService.TaskLockTimeoutException timeout = assertThrows(
                GitTaskLockService.TaskLockTimeoutException.class,
                () -> serviceB.acquireOrThrow(taskId));
        assertEquals(taskId, timeout.taskId());
        assertEquals(GitTaskLockService.REASON_TASK_LOCK_TIMEOUT, timeout.reason());
        assertTrue(timeout.getMessage().contains("TASK_LOCK_TIMEOUT"));
        assertEquals(serviceA.holder(), mapper.findHolder(taskId), "超时期间不得替换持有者");
        assertTrue(serviceB.heldTasks().isEmpty());

        serviceA.release(taskId);
        assertNull(mapper.findHolder(taskId));
        assertTrue(serviceB.tryAcquire(taskId));
        assertEquals(serviceB.holder(), mapper.findHolder(taskId));
        serviceB.release(taskId);
    }

    @Test
    @DisplayName("★租约过期后可被抢占：旧持有者续期返回 false，release 不能误删新持有者的行")
    void expiredLeaseCanBePreemptedAndOldHolderCannotRenewOrDelete() {
        long taskId = BASE_ID + 2;
        serviceA.acquireOrThrow(taskId);

        jdbcTemplate.update("""
                UPDATE git_task_lock
                   SET acquired_at = now() - interval '20 minutes',
                       heartbeat_at = now() - interval '20 minutes',
                       expires_at = now() - interval '1 second'
                 WHERE task_id = ?
                """, taskId);

        assertTrue(serviceB.tryAcquire(taskId), "过期租约应允许新持有者原子接管");
        assertEquals(serviceB.holder(), mapper.findHolder(taskId));
        assertFalse(serviceA.renew(taskId), "旧持有者不能给已抢占的锁续命");
        assertFalse(serviceA.heldTasks().contains(taskId));

        serviceA.release(taskId);
        assertEquals(serviceB.holder(), mapper.findHolder(taskId),
                "旧持有者 release 必须带 holder 条件，不能删掉新持有者的行");

        serviceB.release(taskId);
        assertNull(mapper.findHolder(taskId));
    }

    @Test
    @DisplayName("续期延长 expires_at（心跳刷新）；巡检续期对本实例全部持有任务生效")
    void renewAndPatrolExtendLease() {
        long taskId1 = BASE_ID + 3;
        long taskId2 = BASE_ID + 4;
        serviceA.acquireOrThrow(taskId1);
        serviceA.acquireOrThrow(taskId2);

        jdbcTemplate.update("""
                UPDATE git_task_lock
                   SET heartbeat_at = now() - interval '10 minutes',
                       expires_at = now() + interval '30 seconds'
                 WHERE task_id IN (?, ?)
                """, taskId1, taskId2);

        serviceA.renewHeldLocks();

        for (long taskId : new long[]{taskId1, taskId2}) {
            Boolean extended = jdbcTemplate.queryForObject("""
                    SELECT expires_at > now() + interval '60 seconds'
                           AND heartbeat_at > now() - interval '10 seconds'
                      FROM git_task_lock WHERE task_id = ?
                    """, Boolean.class, taskId);
            assertEquals(Boolean.TRUE, extended,
                    "巡检续期应刷新 heartbeat_at 并把 expires_at 延长到 TTL 之后: taskId=" + taskId);
            assertFalse(serviceB.tryAcquire(taskId), "续期后的租约不得被他人抢走");
        }
        assertEquals(2, serviceA.heldTasks().size());

        serviceA.release(taskId1);
        serviceA.release(taskId2);
        assertNull(mapper.findHolder(taskId1));
        assertNull(mapper.findHolder(taskId2));
    }

    @Test
    @DisplayName("释放只认 holder：非持有者 release 不删行；对不存在的行幂等无异常")
    void releaseIsHolderScopedAndIdempotent() {
        long taskId = BASE_ID + 5;
        serviceA.acquireOrThrow(taskId);

        serviceB.release(taskId);
        assertEquals(serviceA.holder(), mapper.findHolder(taskId));
        assertTrue(serviceA.heldTasks().contains(taskId));

        serviceA.release(taskId);
        assertNull(mapper.findHolder(taskId));
        serviceA.release(taskId);
        serviceB.release(taskId);
        assertNull(mapper.findHolder(taskId));
    }

    @Test
    @DisplayName("★S2: 外层事务未提交时，独立连接可见抢锁/续期/释放结果（REQUIRES_NEW 不被外层并单）")
    void lockOperationsCommitIndependentlyOfOuterTransaction() throws Exception {
        long taskId = BASE_ID + 8;
        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        outer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        outer.executeWithoutResult(status -> {
            assertTrue(serviceA.tryAcquire(taskId));
            try {
                assertEquals(serviceA.holder(), holderOnFreshConnection(taskId),
                        "抢锁行必须在独立事务提交，外部连接立即可见");

                try (Connection conn = dataSource.getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "UPDATE git_task_lock SET heartbeat_at = now() - interval '10 minutes' WHERE task_id = ?")) {
                    ps.setLong(1, taskId);
                    ps.executeUpdate();
                }
                assertTrue(serviceA.renew(taskId));
                try (Connection conn = dataSource.getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "SELECT heartbeat_at > now() - interval '1 minute' FROM git_task_lock WHERE task_id = ?")) {
                    ps.setLong(1, taskId);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals(Boolean.TRUE, rs.getBoolean(1),
                                "续期必须在独立事务提交，外部连接立即可见新心跳");
                    }
                }

                serviceA.release(taskId);
                assertNull(holderOnFreshConnection(taskId),
                        "释放必须在独立事务提交，外部连接立即可见删除");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    @DisplayName("不同任务互不阻塞：同实例可同时持有多个任务租约，各自独立释放")
    void differentTasksDoNotBlockEachOther() {
        long t1 = BASE_ID + 6;
        long t2 = BASE_ID + 7;

        serviceA.acquireOrThrow(t1);
        serviceB.acquireOrThrow(t2);

        assertEquals(serviceA.holder(), mapper.findHolder(t1));
        assertEquals(serviceB.holder(), mapper.findHolder(t2));
        serviceA.release(t1);
        assertNull(mapper.findHolder(t1));
        assertEquals(serviceB.holder(), mapper.findHolder(t2), "释放 t1 不影响 t2 租约");
        serviceB.release(t2);
    }

    private String holderOnFreshConnection(long taskId) throws Exception {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT holder FROM git_task_lock WHERE task_id = ?")) {
            ps.setLong(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }
}
