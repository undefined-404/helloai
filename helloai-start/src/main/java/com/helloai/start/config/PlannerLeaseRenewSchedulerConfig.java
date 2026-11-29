package com.helloai.start.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 拆解租约续期调度器（`G-053` L4）。
 *
 * <p><b>为什么单独一个池</b>：续租是「每任务每 {@code lease-renew-interval-seconds} 一次」
 * 的短 DB 写，与拆解 LLM 执行（长阻塞）和后台事件（可能排队）阻塞形态不同；共池会让
 * 一次慢事件把续租饿死，而续租一旦超时就退化成「长拆解被判悬挂」——正是本项要修的问题。
 * 单线程足够：拆解并发上限 4，每次续租是两条短 UPDATE。</p>
 *
 * <p><b>为什么返回 {@link ScheduledExecutorService} 而不是 Spring {@code TaskExecutor}</b>：
 * 它不参与「默认执行器」争夺（不实现 {@code TaskExecutor}），不会被无参 {@code @Async}
 * 误选为落点；按名 {@code @Qualifier} 注入，口径与 §7.4 一致。daemon 线程避免容器关闭时
 * 阻塞 JVM 退出。</p>
 */
@Configuration
public class PlannerLeaseRenewSchedulerConfig {

    @Bean(name = "plannerLeaseRenewScheduler", destroyMethod = "shutdown")
    public ScheduledExecutorService plannerLeaseRenewScheduler() {
        return Executors.newScheduledThreadPool(1, runnable -> {
            Thread thread = new Thread(runnable, "planner-lease-renew");
            thread.setDaemon(true);
            return thread;
        });
    }
}