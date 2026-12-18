package com.helloai.core.agent.port;

import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.TeamStatus;

/**
 * Agent 的 Team 归属只读快照（管理端 Agent 详情用）。
 *
 * <p>一条记录表达「某 Agent 在某个 Team 中占据的槽位」；只读，不参与派发。
 * 放在 agent 域的 port 包，供 API 层读取而不直接接触 Team/TeamMember 实体。</p>
 */
public record TeamMembershipView(
        Long teamId,
        String teamName,
        TeamStatus teamStatus,
        AgentRole slotRole,
        Integer weight
) {
}
