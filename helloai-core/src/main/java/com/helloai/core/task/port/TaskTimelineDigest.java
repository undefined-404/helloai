package com.helloai.core.task.port;

import java.time.OffsetDateTime;

/** 任务时间线最近一条事件的只读摘要（`RT-9` ProgressLedger 投影用）。 */
public record TaskTimelineDigest(
        Long id,
        Long taskId,
        Long subTaskId,
        String eventType,
        String role,
        OffsetDateTime at) {
}
