package com.helloai.api.dto.agent;

import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.ExecutionStatus;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * Agent 详情页的最近执行记录（消息来自 agent_execution_record，只读投影）。
 */
@Data
public class AgentRecentExecutionVO {
    private Long id;
    private Long subTaskId;
    private Long taskId;
    private String subTaskTitle;
    private ExecutionStatus status;
    private AgentAccessType accessType;
    private String triggerType;
    private String workerNode;
    private Integer retryCount;
    private Integer tokenUsage;
    private OffsetDateTime createTime;
    private OffsetDateTime startTime;
    private OffsetDateTime endTime;
    private OffsetDateTime lastProgressAt;
    private String errorMsg;
}
