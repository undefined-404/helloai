package com.helloai.core.shared.event;

import lombok.Getter;

/**
 * 排队任务已接续为 IN_PROGRESS，请异步派发其 PENDING 子任务（`GT-14-D`）。
 *
 * <p><b>为什么单独发事件而不在接续处直接调</b>：接续有三个调用方（终态事件线程 / 人工释放
 * HTTP 线程 / 30s 对账轮），派发含克隆级预置（6.5s 量级），同步跑会把耗时摊给接口和调度轮。</p>
 *
 * <p><b>发布点无活动事务</b>（`txTemplate().execute(...)` 已返回）⇒ 消费方必须
 * {@code @EventListener}，或 {@code @TransactionalEventListener(AFTER_COMMIT, fallbackExecution = true)}；
 * 只写 {@code AFTER_COMMIT} 不写 fallback 会「事件发了、监听器不跑、任务卡 PENDING 且无异常」。</p>
 */
@Getter
public class WorkspaceQueueResumeEvent {

    private final Long taskId;
    private final Long workspaceId;
    private final String trigger;

    public WorkspaceQueueResumeEvent(Long taskId, Long workspaceId, String trigger) {
        this.taskId = taskId;
        this.workspaceId = workspaceId;
        this.trigger = trigger;
    }
}
