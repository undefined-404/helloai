package com.helloai.api.dto.task;

import com.helloai.common.constant.TaskStatus;
import lombok.Data;

/**
 * 任务在工作区执行队列中的位置（`GT-14-C`，现算不落列）。
 *
 * <p>{@code position} 从 1 开始（1 = 正在执行 / 队头）；非排队且非执行中的任务为 0。
 * {@code total} 是同一 workspace 内 {@code QUEUED + IN_PROGRESS} 的总数——包含正在跑的那一单，
 * 因为用户视角的「队列长度」含当前执行者。</p>
 */
@Data
public class TaskQueuePositionResponse {
    private Long taskId;
    private TaskStatus status;
    /** 任务借用的项目工作区；未绑定为 null。 */
    private Long workspaceId;
    /** 队内位置（1 开始；0=不在队列中）。 */
    private int queuePosition;
    /** 队内任务总数（含正在执行的一单）。 */
    private int queueTotal;
}
