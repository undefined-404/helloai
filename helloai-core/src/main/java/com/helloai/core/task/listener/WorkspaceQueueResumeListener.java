package com.helloai.core.task.listener;

import com.helloai.core.shared.event.WorkspaceQueueResumeEvent;
import com.helloai.core.task.service.TaskWorkspaceQueueService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/** 排队任务接续后的异步派发（`GT-14-D`）。失败只 warn：子任务保持 PENDING，由孤儿扫描兜底。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkspaceQueueResumeListener {

    private final TaskWorkspaceQueueService taskWorkspaceQueueService;

    @Async("appEventExecutor")
    @EventListener
    public void onResumed(WorkspaceQueueResumeEvent event) {
        if (event == null || event.getTaskId() == null) {
            return;
        }
        try {
            taskWorkspaceQueueService.dispatchResumed(event.getTaskId());
        } catch (Exception e) {
            log.warn("接续派发失败（子任务保持 PENDING 由孤儿扫描兜底）: taskId={}, workspaceId={}, trigger={}, err={}",
                    event.getTaskId(), event.getWorkspaceId(), event.getTrigger(), e.getMessage());
        }
    }
}
