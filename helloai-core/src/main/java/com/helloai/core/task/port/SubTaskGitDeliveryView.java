package com.helloai.core.task.port;

import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.SubTaskStatus;

import java.util.List;

/**
 * FIX-1/FIX-2：子任务范围的 Git 交付只读视图。
 *
 * <p>与任务级面板共享工作区/改动/验收/动作/告警字段，额外带子任务身份；
 * 改动与验收只读该子任务最近的 boundary / acceptance / review 事实。</p>
 */
public record SubTaskGitDeliveryView(
        Long taskId,
        String taskTitle,
        Long subTaskId,
        String subTaskTitle,
        SubTaskStatus subTaskStatus,
        DeliveryState state,
        boolean required,
        TaskGitDeliveryView.Workspace workspace,
        TaskGitDeliveryView.Changes changes,
        TaskGitDeliveryView.Acceptance acceptance,
        String checkoutCommand,
        TaskGitDeliveryView.Actions actions,
        List<String> warnings) {
}
