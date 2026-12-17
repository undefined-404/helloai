package com.helloai.job.task;

import com.helloai.core.agent.runtime.git.GitExecutorBranchCleanupService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 任务终态兜底清理执行者分支（一个主任务只保留任务分支）。
 *
 * <p>{@code TaskLifecycleServiceImpl#tryCloseTask} 在任务 DONE 后登记 PENDING 到 task.context，
 * 本任务异步做 fetch/delete/归档 tag。不在收尾同步路径执行网络 IO；PENDING 落库后即使进程
 * 崩溃也可被下一轮重新捞到。FAILED 会有限次重试，超过上限不再打远端，保留失败时间线供排查。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GitExecutorBranchCleanupTask {

    private final GitExecutorBranchCleanupService gitExecutorBranchCleanupService;

    /** 单轮最多处理任务数：每次可能包含多次 fetch/push，限制在 10 以免拖住调度。 */
    private static final int BATCH_LIMIT = 10;

    @Scheduled(fixedDelay = 30_000)
    @SchedulerLock(name = "gitExecutorBranchCleanup", lockAtMostFor = "PT300S")
    public void scan() {
        try {
            GitExecutorBranchCleanupService.SweepReport report =
                    gitExecutorBranchCleanupService.sweepPending(BATCH_LIMIT);
            if (!report.isEmpty()) {
                log.info("执行者分支终态清理轮次完成: 扫描={}, 清理ref={}, 失败ref={}",
                        report.scanned(), report.cleanedBranches(), report.failedBranches());
            }
        } catch (Exception e) {
            log.error("执行者分支终态清理轮次失败: {}", e.getMessage(), e);
        }
    }
}
