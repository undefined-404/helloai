package com.helloai.api.dto.agent;

import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.TeamStatus;
import lombok.Data;

/**
 * Agent 详情页的 Team 归属条目（只读，展示「在哪些 Team 中占哪个槽位」）。
 */
@Data
public class AgentTeamMembershipVO {
    private Long teamId;
    private String teamName;
    private TeamStatus teamStatus;
    private AgentRole slotRole;
    private Integer weight;
}
