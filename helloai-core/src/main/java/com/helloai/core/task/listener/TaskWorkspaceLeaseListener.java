package com.helloai.core.task.listener;

import com.helloai.core.shared.event.TaskAwaitingHumanAcceptanceEvent;
import com.helloai.core.shared.event.TaskTerminalStateEvent;
import com.helloai.core.task.service.TaskWorkspaceQueueService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 任务终态 ⇒ 释放工作区租约并接续排队任务（`GT-14-C`）。
 *
 * <p><b>为什么走事件而不是在终态出口直接调</b>：与 {@code SandboxTaskTerminalListener} 同一口径
 * ——发布方只声明「任务终结」，谁关心由 task 域自己声明；终态出口分布在收尾 / 改状态 /
 * 级联删除三处，逐个改会让每个出口都感知队列实现。</p>
 *
 * <p><b>{@code fallbackExecution = true} 是刚需</b>：{@code tryCloseTask} 发布时已在提交后的
 * 异步线程、无事务上下文，默认 {@code AFTER_COMMIT} 不会触达；{@code updateStatus} 又在事务内，
 * 必须等提交。两种发布场景并存，故必须 fallback。</p>
 *
 * <p><b>失败只 warn</b>：释放失败由巡检兜底（TTL 回收 + 终态补偿释放），不能让队列异常
 * 影响任务状态事务或删除结果。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskWorkspaceLeaseListener {

    private final TaskWorkspaceQueueService taskWorkspaceQueueService;

    @Async("appEventExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTaskTerminal(TaskTerminalStateEvent event) {
        if (event == null || event.getTaskId() == null) {
            return;
        }
        try {
            taskWorkspaceQueueService.onTaskTerminal(event.getTaskId());
        } catch (Exception e) {
            log.warn("任务终态释放工作区租约失败（巡检兜底）: taskId={}, status={}, trigger={}, err={}",
                    event.getTaskId(), event.getStatus(), event.getTrigger(), e.getMessage());
        }
    }

    /**
     * 已交付待人工签收 ⇒ 交出执行权并接续排队任务（任务保持 {@code IN_PROGRESS}，等待签收后收尾）。
     */
    @Async("appEventExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onAwaitingHumanAcceptance(TaskAwaitingHumanAcceptanceEvent event) {
        if (event == null || event.getTaskId() == null) {
            return;
        }
        try {
            taskWorkspaceQueueService.onAwaitingHumanAcceptance(event.getTaskId());
        } catch (Exception e) {
            log.warn("交付待签收释放工作区租约失败（巡检兜底）: taskId={}, err={}",
                    event.getTaskId(), e.getMessage());
        }
    }
}
