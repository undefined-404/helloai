package com.helloai.api.dto.agent;

import com.helloai.common.constant.AgentDutyLeaseStatus;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * Agent 详情页的当前值班租约（只读；仅展示当前 ACTIVE 租约与额度解析所需字段）。
 */
@Data
public class AgentDutyLeaseVO {
    private AgentDutyLeaseStatus status;
    private String workMode;
    private Integer maxConcurrent;
    private OffsetDateTime startTime;
    private OffsetDateTime expireTime;
}
