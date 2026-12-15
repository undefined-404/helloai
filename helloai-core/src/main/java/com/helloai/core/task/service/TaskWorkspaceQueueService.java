package com.helloai.core.task.service;

import com.helloai.common.constant.TaskStatus;

/**
 * 项目工作区执行队列（`GT-14-C`）：串行租约的 task 侧编排。
 *
 * <p><b>为什么编排在 task 域</b>：准入 / 排队 / 接续 / 对账都要读任务状态、写任务状态、触发
 * 子任务派发——全部是 task 域的事实。租约本身的存取在 agent 域
 * （{@code WorkspaceLeaseService}），本服务只表达业务意图。</p>
 *
 * <p><b>不让位（D2）</b>：同一 workspace 同时只允许一个任务执行。抢不到租约的任务置
 * {@link TaskStatus#QUEUED}，子任务保持 {@code PENDING}，等前序任务释放后接续。</p>
 */
public interface TaskWorkspaceQueueService {

    /**
     * 准入并推进状态：为任务争取工作区执行权，并在**同一事务内**把任务推进到
     * {@code IN_PROGRESS}（获租约）或 {@code QUEUED}（未获租约，附排队事件）。
     *
     * <p>非项目任务（未绑定 workspace 且无自动建档标记）直接按 {@code IN_PROGRESS} 放行，
     * 不碰租约。状态推进未落库时抛异常并回滚整个事务——不允许「持租约但仍 QUEUED」
     * 的半状态留存。调用方的派发动作须在事务提交后进行。</p>
     *
     * @param trigger 排队事件上的触发来源（如 {@code plan_confirm}）
     * @return true = 已准入（任务已是 {@code IN_PROGRESS}）；false = 已排队
     */
    boolean admitAndAdvance(Long taskId, String trigger);

    /**
     * 任务终态补偿释放：软删该任务持有的租约并接续同 workspace 的排队任务。
     *
     * <p>由终态事件监听器异步调用；租约已不在册时幂等返回。物理删除的任务行无法回查，
     * 只按租约行的 {@code task_id} 定位。</p>
     */
    void onTaskTerminal(Long taskId);

    /**
     * 交付待人工签收（全部子任务终态、{@code delivery_state = READY_FOR_HUMAN}）：交出执行权
     * 并接续同 workspace 的排队任务。任务本身保持 {@code IN_PROGRESS} 等人工通过验收后才收尾。
     *
     * <p>与 {@link #onTaskTerminal(Long)} 同一释放实现，仅释放原因与时间线 reason 不同；
     * 幂等（租约已不在册时只做接续尝试）。</p>
     */
    void onAwaitingHumanAcceptance(Long taskId);

    /**
     * 人工强制释放（`D2` 唯一让位口）：{@code release_reason} 必填。
     *
     * @param reason 释放原因（空白即拒绝）
     * @throws com.helloai.common.base.BizException 原因为空 / 任务不存在 / 未持有租约
     */
    void releaseManually(Long taskId, String reason);

    /**
     * 排队位置（现算，不落列）：同 workspace 内 {@code QUEUED} + {@code IN_PROGRESS}
     * 按创建时间排序，本任务的位置（从 1 开始）。
     *
     * <p>非排队 / 非执行中的任务返回 {@code position=0}；未绑定工作区的任务
     * {@code total=0}。</p>
     */
    QueuePosition queuePosition(Long taskId);

    /**
     * 巡检对账（由既有生命周期对账任务按轮调用）：
     * TTL 到期回收 → 有效租约续租 / 终态补偿释放 → 无租约 workspace 的排队任务接续。
     */
    ReconcileReport reconcile(int limit);

    /**
     * 派发已接续任务的 PENDING 子任务。
     *
     * <p><b>只由接续监听器（`WorkspaceQueueResumeListener`）调用，且必须在事务外</b>：
     * 内含克隆级预置，不能圈进状态推进的事务。单条子任务失败只 warn 保持 PENDING。</p>
     */
    void dispatchResumed(Long taskId);

    /** 排队位置快照。{@code status} 为任务当前主状态（便于调用方确认是否真在队列里）。 */
    record QueuePosition(Long taskId, TaskStatus status, Long workspaceId, int position, int total) {
    }

    /** 单轮对账计数（逐档打印，便于判断「为什么没接续」）。 */
    record ReconcileReport(int expired, int released, int renewed, int resumed) {
    }
}
