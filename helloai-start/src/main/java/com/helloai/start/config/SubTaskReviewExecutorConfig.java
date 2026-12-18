package com.helloai.start.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 子任务自动核验（L1，{@code @Async("subTaskReviewExecutor")}）专用线程池（HRD-3）。
 *
 * <p>自动核验会调用 LLM、耗时以秒到分钟计；此前与派发 / 报告 / 告警共用
 * {@code appEventExecutor}，并发的慢核验会把新子任务派发堵在同一个队列里。
 * 本池按「阻塞形态」隔离：只承载提交后自动核验（含其内部的双审并行子任务）。
 * 核验不丢——队列满时 CallerRunsPolicy 回压到提交线程兜底直跑，保流程继续。</p>
 */
@Configuration
public class SubTaskReviewExecutorConfig {

    @Bean("subTaskReviewExecutor")
    public Executor subTaskReviewExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("subtask-review-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }
}
