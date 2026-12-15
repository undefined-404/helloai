package com.helloai.core.task.listener;

import com.helloai.core.shared.event.TaskDeliveryReadyForHumanEvent;
import com.helloai.core.task.service.TaskLifecycleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 交付待签收 ⇒ 重放任务收尾判据（`TaskLifecycleServiceImpl#tryCloseTask`）。
 *
 * <p>为什么必须重放：子任务终态事件与交付状态推进谁先到达不确定。若子任务先终态，收尾判据
 * 当时看到的交付状态还在中途，不会交出执行资源；反之若交付先到，子任务完成监听器随后会触发。
 * 两个入口都收敛到 {@code tryCloseTask} 同一判据，谁后到谁生效。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskDeliveryReadyForHumanListener {

    private final TaskLifecycleService taskLifecycleService;

    @Async("appEventExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onReadyForHuman(TaskDeliveryReadyForHumanEvent event) {
        if (event == null || event.getTaskId() == null) {
            return;
        }
        try {
            taskLifecycleService.tryCloseTask(event.getTaskId());
        } catch (Exception e) {
            log.warn("交付待签收触发收尾判据失败（巡检兜底）: taskId={}, err={}",
                    event.getTaskId(), e.getMessage());
        }
    }
}
