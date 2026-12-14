package com.helloai.job.task;

import com.helloai.core.agent.runtime.sandbox.WorkspaceRetentionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 宿主工作区目录回收（`GT-2` 兜底层 + 配额层）。
 *
 * <h2>为什么必须有定时任务（而不是只靠任务终态事件）</h2>
 * <p>主通道是「任务终态 <b>且</b> 执行者分支已发布到远端 ⇒ 回收」，但它依赖「发布成功」这个事实
 * 已落库——而该事实目前只存在于 {@code GitBoundarySyncService} 的返回值里，没有持久化。缺它时
 * 若按「终态即删」，恰好会在 {@code GT-12B} 发布失败时删掉代码的唯一副本。</p>
 * <p>故当前由本任务以<b>更保守的时间窗</b>覆盖：只动「已终态 / 无主 <b>且</b> 超保留期」的目录。
 * 它同时兜住另一类事件通道覆盖不到的情况——进程在任务终态前退出、事件丢失、任务行被手工删除
 * （此时目录无人认领，事件永远不会来）。</p>
 *
 * <h2>ShedLock 是刚需（与沙箱空闲回收刻意相反）</h2>
 * <p>{@code SandboxIdleReaperTask} <b>不加</b> {@code @SchedulerLock}，因为它管的是<b>进程内</b>槽池，
 * 每个实例只持有自己创建的容器，加锁会让其余实例的槽无人回收。本任务相反：目录在<b>共享宿主
 * 文件系统</b>上，所有实例看的是同一份磁盘——不加锁就是 N 个实例同时对同一批目录做
 * 「查状态 → 判容器 → 删」，而删除本身不是幂等友好的（第二个实例会把「刚被别人删掉」当失败，
 * 统计口径与告警一起坏掉）。故本任务<b>必须</b>加锁。</p>
 *
 * <h2>节奏</h2>
 * <p>默认 1 小时一轮（{@code helloai.workspace.retention.scan-interval-ms}）。回收不是延迟敏感动作，
 * 而一轮要遍历目录 + 每任务若干次查询；更密只会增加 DB 压力，不会更早腾出空间。</p>
 *
 * <p><b>功能关闭时空转</b>：{@code helloai.workspace.retention.enabled=false}（默认）时整个 Bean
 * 不装配（{@code @ConditionalOnProperty}），连枚举目录都不做——避免「关着还在扫」这种
 * 既耗资源又让人误以为在生效的状态。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "helloai.workspace.retention", name = "enabled", havingValue = "true")
public class WorkspaceRetentionTask {

    private final WorkspaceRetentionService workspaceRetentionService;

    /**
     * 回收一轮超期 / 超额的工作区目录。
     *
     * <p>结论计数逐档打印：合成一个总数会让「为什么一个都没删」无从判断——
     * 「任务还在跑」「容器还在用」「交付物没归档」「未到保留期」「所属项目仍在线」五档的处置动作
     * 完全不同。★末档（{@code 活项目}）必须与「未推提交」分开打：前者<b>永远</b>不回收
     * （推到远端也没用），后者推上去就能回收——合成一档会让运维去做无效操作。</p>
     */
    @Scheduled(fixedDelayString = "${helloai.workspace.retention.scan-interval-ms:3600000}")
    @SchedulerLock(name = "workspaceRetention", lockAtMostFor = "PT30M")
    public void reap() {
        try {
            WorkspaceRetentionService.Report report = workspaceRetentionService.reapOnce();
            if (report.nothingHappened()) {
                return;
            }
            log.info("工作区目录回收: 扫描={}, 删除={}（超期 {} / 配额 {} / 共享 {}）, 失败={}, dryRun={}, "
                            + "跳过[在跑={}, 在池={}, 未归档={}, 未到期={}], "
                            + "共享目录跳过[活项目={}, 仍有活跃任务={}, 未推提交={}]",
                    report.scanned(), report.deleted(), report.deletedByAge(), report.deletedByQuota(),
                    report.deletedWorkspace(), report.failed(), report.dryRun(),
                    report.skippedActive(), report.skippedInUse(),
                    report.skippedUnarchived(), report.skippedNotDue(),
                    report.skippedLiveProject(), report.skippedWorkspaceActive(), report.skippedUnpushed());
        } catch (Exception e) {
            // 单轮失败不抛出：调度线程不能因一次 IO / DB 抖动停摆，下一轮自然重试
            // （与 SandboxIdleReaperTask / PlanAttemptDispatchTask 同一口径）
            log.error("WorkspaceRetentionTask 执行异常", e);
        }
    }
}