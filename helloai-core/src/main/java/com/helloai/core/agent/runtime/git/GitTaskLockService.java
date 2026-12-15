package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.util.HostNameUtils;
import com.helloai.core.agent.mapper.GitTaskLockMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * `B4-2` / `B-3` 任务级交付锁的数据库租约层（V170 {@code git_task_lock}）。
 *
 * <p>职责边界：只做「跨实例互斥 + 租约续期 + 释放」，不负责本机重入——本机重入由
 * {@link GitMergeCoordinator} 的 {@code ReentrantLock} 承担，只有最外层持有才抢 DB 租约。
 * 超时 fail-close：抛出 {@link TaskLockTimeoutException}（原因码 {@link #REASON_TASK_LOCK_TIMEOUT}），
 * 调用方不得继续合并 / 验收 / 发布。</p>
 */
@Service
public class GitTaskLockService {

    private static final Logger log = LoggerFactory.getLogger(GitTaskLockService.class);

    /** 超时 fail-close 的原因码（写入交付证据 / 时间线 / 人工标记）。 */
    public static final String REASON_TASK_LOCK_TIMEOUT = "TASK_LOCK_TIMEOUT";

    private final GitTaskLockMapper mapper;
    private final GitProperties gitProperties;
    private final String holder;
    private final Set<Long> heldTasks = ConcurrentHashMap.newKeySet();
    /**
     * 抢锁 / 续期 / 释放各自在独立事务内提交。锁行是跨实例协调状态而非业务事务的旁路数据：
     * 外层事务未提交时其他实例也必须立刻看见锁的取得、续期与释放；且若并入外层事务，
     * 同一连接上的行列锁会阻塞其他实例抢锁直到外层提交（自锁）。故此处按
     * 数据库租约操作显式使用 REQUIRES_NEW（CODE_STYLE §14.5 的协调状态例外）。
     */
    private final TransactionTemplate requiresNewTx;

    @Autowired
    public GitTaskLockService(GitTaskLockMapper mapper, GitProperties gitProperties,
                              PlatformTransactionManager transactionManager) {
        this(mapper, gitProperties, HostNameUtils.getHostName() + "-" + UUID.randomUUID(), transactionManager);
    }

    GitTaskLockService(GitTaskLockMapper mapper, GitProperties gitProperties, String holder,
                       PlatformTransactionManager transactionManager) {
        this.mapper = mapper;
        this.gitProperties = gitProperties;
        this.holder = holder;
        this.requiresNewTx = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager"));
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 当前实例持有者标识（host + 启动 UUID）。 */
    public String holder() {
        return holder;
    }

    /** 单次原子抢锁；失败不等待。 */
    public boolean tryAcquire(long taskId) {
        GitProperties.Lock config = lockConfig();
        int rows = requiresNewTx.execute(status -> mapper.acquire(taskId, holder, config.getTtlSeconds()));
        if (rows == 1) {
            heldTasks.add(taskId);
            return true;
        }
        return false;
    }

    /**
     * 在等待上限内轮询抢锁；超时抛 {@link TaskLockTimeoutException}（fail-close）。
     */
    public void acquireOrThrow(long taskId) {
        GitProperties.Lock config = lockConfig();
        long pollMs = Math.max(1L, config.getPollIntervalMs());
        long timeoutMs = Math.max(0L, config.getAcquireTimeoutMs());
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            if (tryAcquire(taskId)) {
                return;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                throw new TaskLockTimeoutException(taskId,
                        "等待任务交付锁超时（" + REASON_TASK_LOCK_TIMEOUT + "）: taskId=" + taskId
                                + "，已等待 " + timeoutMs + "ms，holder=" + holder);
            }
            try {
                Thread.sleep(Math.min(pollMs, remaining));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TaskLockTimeoutException(taskId,
                        "等待任务交付锁被中断（" + REASON_TASK_LOCK_TIMEOUT + "）: taskId=" + taskId);
            }
        }
    }

    /** 续期当前实例持有的租约；返回是否续上。 */
    public boolean renew(long taskId) {
        long ttlSeconds = lockConfig().getTtlSeconds();
        int rows = requiresNewTx.execute(status -> mapper.renew(taskId, holder, ttlSeconds));
        if (rows != 1) {
            heldTasks.remove(taskId);
            log.warn("任务交付锁续期未命中（租约可能已过期被抢占）: taskId={}, holder={}", taskId, holder);
            return false;
        }
        return true;
    }

    /** 释放租约；未删到行只告警（TTL 兜底），不抛异常。 */
    public void release(long taskId) {
        heldTasks.remove(taskId);
        try {
            int rows = requiresNewTx.execute(status -> mapper.release(taskId, holder));
            if (rows != 1) {
                log.warn("任务交付锁释放未命中（已过期或不属于本实例，TTL 兜底）: taskId={}, holder={}, rows={}",
                        taskId, holder, rows);
            }
        } catch (Exception e) {
            log.warn("任务交付锁释放失败（TTL 到期自动失效）: taskId={}, holder={}, err={}",
                    taskId, holder, e.toString());
        }
    }

    /** 巡检续期本实例仍持有的租约（默认每 60s；配置项 {@code helloai.git.lock.renew-interval-ms}）。 */
    @Scheduled(fixedDelayString = "${helloai.git.lock.renew-interval-ms:60000}")
    public void renewHeldLocks() {
        for (Long taskId : heldTasks) {
            try {
                renew(taskId);
            } catch (Exception e) {
                log.warn("任务交付锁巡检续期异常: taskId={}, holder={}, err={}", taskId, holder, e.toString());
            }
        }
    }

    /** 当前实例在本地记录为已持有的任务（诊断 / 单测用）。 */
    public Set<Long> heldTasks() {
        return Set.copyOf(heldTasks);
    }

    private GitProperties.Lock lockConfig() {
        GitProperties.Lock lock = gitProperties == null ? null : gitProperties.getLock();
        return lock == null ? new GitProperties.Lock() : lock;
    }

    /** 抢锁超时（fail-close；调用方不得继续发布）。 */
    public static class TaskLockTimeoutException extends RuntimeException {

        private final long taskId;

        public TaskLockTimeoutException(long taskId, String message) {
            super(message);
            this.taskId = taskId;
        }

        public long taskId() {
            return taskId;
        }

        public String reason() {
            return REASON_TASK_LOCK_TIMEOUT;
        }
    }
}
