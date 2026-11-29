package com.helloai.core.planner.support;

import com.helloai.common.config.PlannerDecomposeProperties;
import com.helloai.core.planner.entity.PlanAttempt;
import com.helloai.core.planner.service.PlanAttemptService;
import com.helloai.core.task.service.TaskService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 拆解期间的心跳续租（`G-053` L4）。
 *
 * <p><b>为什么需要它</b>：拆解调模型可能超过 7 分钟租约，而执行线程在同步调用期间一次库都不写，
 * 没有能力证明自己活着 ⇒ 派发器判悬挂并重派，第二执行体由此产生。续租把「活着」变成可证明的
 * 周期写；只有真正失联（进程崩溃 / 线程卡死到连续租都不跑）才让租约自然过期。</p>
 *
 * <p><b>为什么续租失败不阻断主流程</b>：租约续期是旁挂可靠性设施，不承担正确性——
 * 正确性由 {@code task.decompose_attempt_id} + {@code task_plan_attempt.attempt_no} 的 fencing
 * 保证。续租失败时停掉心跳、让巡检/派发器按原语义兜底，比在 LLM 调用中途强杀更可预测。
 * 连续失败阈值 2：一次 DB 抖动不应让长拆解白跑，持续失败才说明本代已失效。</p>
 */
@Slf4j
@Component
public class DecomposeLeaseRenewer {

    /** 连续失败多少次后停止心跳（一次抖动可恢复，持续失败才放弃）。 */
    private static final int MAX_CONSECUTIVE_FAILURES = 2;

    private final TaskService taskService;
    private final PlanAttemptService planAttemptService;
    private final PlannerDecomposeProperties properties;
    private final ScheduledExecutorService scheduler;
    private final int attemptLeaseMinutes;

    public DecomposeLeaseRenewer(TaskService taskService,
                                 PlanAttemptService planAttemptService,
                                 PlannerDecomposeProperties properties,
                                 @Qualifier("plannerLeaseRenewScheduler") ScheduledExecutorService scheduler,
                                 @Value("${helloai.planner.attempt-lease-minutes:7}") int attemptLeaseMinutes) {
        this.taskService = taskService;
        this.planAttemptService = planAttemptService;
        this.properties = properties;
        this.scheduler = scheduler;
        this.attemptLeaseMinutes = attemptLeaseMinutes;
    }

    /**
     * 启动心跳；返回的 {@link Handle} 必须在 LLM 调用结束后关闭（try-with-resources）。
     *
     * <p>开关关闭 / attempt 为空 / 缺少尝试行 ⇒ {@link Handle#NOOP}，行为与未接入前一致。</p>
     */
    public Handle start(Long taskId, String attemptId, PlanAttempt attempt) {
        if (!properties.isLeaseRenewEnabled() || taskId == null || attemptId == null || attemptId.isBlank()
                || attempt == null || attempt.getId() == null || attempt.getAttemptNo() == null) {
            return Handle.NOOP;
        }
        long leaseSeconds = Math.max(60L, attemptLeaseMinutes * 60L);
        // 间隔必须显著小于租约，否则「续租还没到、租约已过期」；
        // 下限 30s 防止配置成 0 导致空转。
        long intervalSeconds = Math.max(30L,
                Math.min(properties.getLeaseRenewIntervalSeconds(), leaseSeconds - 30L));

        AtomicReference<ScheduledFuture<?>> self = new AtomicReference<>();
        AtomicInteger consecutiveFailures = new AtomicInteger();
        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(
                () -> renew(taskId, attemptId, attempt, leaseSeconds, self, consecutiveFailures),
                intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
        self.set(future);
        log.info("拆解租约续期已启动: taskId={}, attemptId={}, attemptNo={}, intervalSeconds={}, leaseSeconds={}",
                taskId, attemptId, attempt.getAttemptNo(), intervalSeconds, leaseSeconds);
        return new Handle(future);
    }

    private void renew(Long taskId, String attemptId, PlanAttempt attempt, long leaseSeconds,
                       AtomicReference<ScheduledFuture<?>> self, AtomicInteger consecutiveFailures) {
        try {
            OffsetDateTime leaseUntil = OffsetDateTime.now().plusSeconds(leaseSeconds);
            // 两套租约各自判定：任务级挡巡检回收，尝试级挡派发器判悬挂。
            boolean taskRenewed = taskService.renewDecomposeLease(taskId, attemptId, leaseUntil);
            boolean attemptRenewed = planAttemptService.renew(attempt.getId(), attempt.getAttemptNo(), leaseUntil);
            if (taskRenewed && attemptRenewed) {
                if (consecutiveFailures.getAndSet(0) > 0) {
                    log.info("拆解租约续期已恢复: taskId={}, attemptId={}", taskId, attemptId);
                }
                return;
            }
            int consecutive = consecutiveFailures.incrementAndGet();
            log.warn("拆解租约续期失败（连续第 {} 次）: taskId={}, attemptId={}, attemptNo={}, "
                            + "taskRenewed={}, attemptRenewed={}",
                    consecutive, taskId, attemptId, attempt.getAttemptNo(), taskRenewed, attemptRenewed);
            if (consecutive >= MAX_CONSECUTIVE_FAILURES) {
                cancel(self);
                log.warn("拆解租约连续续期失败，停止心跳（本代已失效，交由 fencing / 巡检兜底）: "
                        + "taskId={}, attemptId={}", taskId, attemptId);
            }
        } catch (Exception e) {
            // 调度线程里抛出的异常会让 scheduleAtFixedRate 永久停跑，必须在此兜住
            int consecutive = consecutiveFailures.incrementAndGet();
            log.warn("拆解租约续期异常（连续第 {} 次）: taskId={}, attemptId={}, err={}",
                    consecutive, taskId, attemptId, e.toString());
            if (consecutive >= MAX_CONSECUTIVE_FAILURES) {
                cancel(self);
            }
        }
    }

    private static void cancel(AtomicReference<ScheduledFuture<?>> self) {
        ScheduledFuture<?> future = self.get();
        if (future != null) {
            future.cancel(false);
        }
    }

    /** 心跳句柄；关闭只取消本次定时任务，不关闭共享调度器。 */
    public static final class Handle implements AutoCloseable {

        static final Handle NOOP = new Handle(null);

        private final ScheduledFuture<?> future;

        private Handle(ScheduledFuture<?> future) {
            this.future = future;
        }

        @Override
        public void close() {
            if (future != null) {
                future.cancel(false);
            }
        }
    }
}