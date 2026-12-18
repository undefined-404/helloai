package com.helloai.api.dto.agent;

import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.OffsetDateTime;
import java.util.List;

@Data
@EqualsAndHashCode(callSuper = true)
public class AgentDetailVO extends AgentListItemVO {
    private int totalAgents;
    private int rewardCount;
    private int penaltyCount;
    private int totalRewardRecords;
    private String modelType;

    /* ── 身份与在线态 ── */
    // onlineStatus 继承自 AgentListItemVO（与列表共用同一字段，避免遮蔽）
    private String offlineReason;
    private OffsetDateTime offlineAt;

    /* ── 能力与 Team ── */
    private List<AgentTeamMembershipVO> teams;

    /* ── 运行健康与调度容量 ── */
    private AgentRuntimeSummaryVO runtime;

    /* ── 质量画像 ── */
    private AgentQualitySummaryVO quality;

    /* ── 最近执行 ── */
    private List<AgentRecentExecutionVO> recentExecutions;
}
