package com.helloai.core.shared.event;

/**
 * 任务已交付待人工签收事件（执行资源交出触发源）。
 *
 * <p><b>为什么与 {@link TaskTerminalStateEvent} 分开</b>：本事件发生时任务仍是
 * {@code IN_PROGRESS}（等待人工通过验收后才收尾为 {@code DONE}），语义是「执行权已交出、
 * 资源可回收」，不是「任务生命周期终结」。混用会让终态回收/报告链把未签收任务当完成。</p>
 *
 * <p>触发条件见 {@code TaskLifecycleServiceImpl#tryCloseTask}：全部有效子任务终态 +
 * 无未收口 git 人工标记 + {@code delivery_state = READY_FOR_HUMAN}。仅在此时发布，
 * 多子任务中途的 {@code READY_FOR_HUMAN} 不会触发（仍有子任务未完成）。</p>
 *
 * <p><b>消费方</b>：工作区租约释放并接续排队任务（{@code TaskWorkspaceLeaseListener}）与
 * 复用沙箱回收（{@code SandboxTaskTerminalListener}）。两者均须幂等（重复事件无副作用），
 * 并用 {@code @TransactionalEventListener(AFTER_COMMIT, fallbackExecution = true)}。</p>
 */
public class TaskAwaitingHumanAcceptanceEvent {

    private final Long taskId;

    public TaskAwaitingHumanAcceptanceEvent(Long taskId) {
        this.taskId = taskId;
    }

    public Long getTaskId() {
        return taskId;
    }
}
