package com.helloai.core.shared.event;

/**
 * 交付状态进入 {@code READY_FOR_HUMAN} 事件（交付轴推进触发源）。
 *
 * <p><b>为什么由交付状态迁移发布、而不是在审核链路里各自补一次</b>：发布成功写
 * {@code READY_FOR_HUMAN} 有多个出口（人工审核 / 自动核验 / Git 边界服务），逐个补会漏；
 * 由 {@code DeliveryStateService} 唯一写点发布后，收尾判据只需在
 * {@code TaskLifecycleServiceImpl#tryCloseTask} 一处重放（判据 4：同一事实不留两套）。</p>
 *
 * <p><b>事务语义</b>：迁移可能在事务内也可能在事务外，消费方用
 * {@code @TransactionalEventListener(phase = AFTER_COMMIT, fallbackExecution = true)}
 * 并在监听器里重新查库判定（多子任务中途的 {@code READY_FOR_HUMAN} 不能提前交出执行权）。</p>
 *
 * @see TaskAwaitingHumanAcceptanceEvent
 */
public class TaskDeliveryReadyForHumanEvent {

    private final Long taskId;

    public TaskDeliveryReadyForHumanEvent(Long taskId) {
        this.taskId = taskId;
    }

    public Long getTaskId() {
        return taskId;
    }
}
