package com.helloai.job.task;

import com.helloai.core.agent.runtime.git.GitRemoteBranchPreparer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 远端任务分支异步建立（`GT-7`）——`confirmPlan` 落意图，本任务把它兑现。
 *
 * <h2>为什么这条链必须存在（而不是「建分支时顺手建」）</h2>
 * <p>纯外部 agent 按派发载荷里的 {@code repoUrl} / {@code branchName} <b>自行 clone</b>，
 * 远端没有那条分支时它<b>只能自建</b>——落在别的起点上，于是分叉。而派发与执行都会「成功」，
 * 没有任何一处报错；下游 agent clone 到的是分叉后的历史，合并时才发现，而那时已无法归因。</p>
 *
 * <p>建分支本身是 fetch + push 的网络动作，不能挂在 {@code confirmPlan} 的同步 HTTP 路径上
 * （`GT-7` 明文禁止；`ADR-008` §18.2 / §13.5④ 也否掉 git IO 混入单事务）。故走
 * 「意图落库 → 本任务异步兑现」。</p>
 *
 * <h2>为什么周期是 30s 而不是更短</h2>
 * <p>它是<b>补偿节奏</b>而非延迟来源：正常情况下意图落下后应立即被扫到，30s 足够；
 * 更短的周期只会在「远端不可达」时把失败次数打得更快、更早阻塞任务，而不会更早成功
 * （远端不可达的成因不会在 30s 内自愈）。与 {@code PlanAttemptDispatchTask} 同周期，
 * 保持「意图类补偿」的统一节奏。</p>
 *
 * <h2>ShedLock 实例级互斥</h2>
 * <p>多实例同时扫同一批任务会让 {@code createRemoteBranch} 的 fetch/push 并发跑在同一份本地仓库上
 * ——而 `GT-0` ⑤ 已实测：并发 JGit 操作的失败形态是 Windows 文件句柄冲突（跨平台形态还不一致），
 * <b>不可当可重试判据</b>。故在入口就串行化（判据 26 反向：能在入口串行化的事，不要指望下游设施替你做）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GitRemoteBranchPrepareTask {

    private final GitRemoteBranchPreparer gitRemoteBranchPreparer;

    /** 单轮处理上限（防单轮阻塞调度；一条任务一次 fetch+push 是秒级）。 */
    private static final int BATCH_LIMIT = GitRemoteBranchPreparer.DEFAULT_BATCH_LIMIT;

    @Scheduled(fixedDelay = 30_000)
    @SchedulerLock(name = "gitRemoteBranchPrepare", lockAtMostFor = "PT300S")
    public void scan() {
        try {
            GitRemoteBranchPreparer.Report report = gitRemoteBranchPreparer.prepareOnce(BATCH_LIMIT);
            if (!report.isEmpty()) {
                log.info("远端任务分支建立轮次完成: 扫描={}, 成功={}, 失败={}",
                        report.scanned(), report.prepared(), report.failed());
            }
        } catch (Exception e) {
            // 单轮失败不抛出：定时任务抛异常会污染下一轮调度日志，且下一轮本来就会重扫
            // （与 PlanAttemptDispatchTask / ReviewerRecheckTask 的口径一致）
            log.error("远端任务分支建立轮次失败: {}", e.getMessage(), e);
        }
    }
}