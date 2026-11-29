package com.helloai.core.agent.projection;

import com.helloai.core.agent.AgentCapability;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.port.AgentProfileSnapshot;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code agent.entity.Agent} → {@code agent.port.AgentProfileSnapshot} 的映射（agent 域侧）。
 *
 * <p><b>为什么由提供方映射</b>：映射方向是 {@code agent → agent.port}（域内同源），
 * 且快照契约已归属提供方 agent 域；集中一处可避免 planner / review / task 三域各自
 * 复制映射口径造成漂移。快照类本身位于 {@code agent.port}，<b>不得</b> import 消费方实体。</p>
 *
 * <p><b>命名（命名整改）</b>：原名 {@code AgentProfileSnapshotMapper}。§17 将 {@code *Mapper}
 * 保留给 MyBatis 持久化映射，本类与 DB 无关（纯内存投影），故去 {@code Mapper} 后缀并迁出
 * {@code service.impl}（该包只应容纳 {@code *ServiceImpl}），置入 {@code agent.projection}。后缀取
 * {@code Projection} 而非裸 {@code AgentProfileSnapshot}，以避免与 {@code agent.port.AgentProfileSnapshot}
 * 简单名混淆。</p>
 *
 * <p><b>映射纪律</b>：快照是全量<b>读投影</b>，映射<b>不做业务判定</b>——只有两处
 * <b>提供方派生</b>例外（每处都必须在类 javadoc 登记，见 CODE_STYLE §7.2 的 W11 判据）：</p>
 * <ul>
 *     <li>{@code localExecutionCapable} = {@link AgentCapability#hasLocalExecutionCapability(Agent)}
 *         （CLI_CLIENT 天然可本机操作；API_KEY_LLM 需 {@code capabilities.supportsMCP=true}）。
 *         <b>严格口径</b>：能力值非 {@code Boolean.TRUE} 即视为无能力。
 *         <p><b>口径订正</b>：「null 实体视为 true」只对 <b>非 API_KEY_LLM</b> 成立
 *         （含实体为 null）；{@code API_KEY_LLM} 即使 {@code capabilities} 为空也判 false——
 *         这正是「严格口径」的目的。本轮补单测时发现原措辞易被读成「capabilities 为空也 true」，
 *         故按代码原文收紧表述（结论未变，只是把条件写全）。</li>
 *     <li>{@code imageUnderstandable}（`G-055` ①）= {@code hasCapability(entity,
 *         SUPPORTS_IMAGE_UNDERSTANDING)}。<b>null 实体视为 false</b>——与
 *         {@code hasCapability} 的「未声明即无能力」同口径（与上一条的 null 语义相反，
 *         因为「缺省允许本机执行」是既有行为契约，「缺省允许看图」会凭空放大能力）。</li>
 * </ul>
 * <p>其余字段仅逐项原样投影，<b>不解释、不校验、不归一化</b>。</p>
 */
public final class AgentProfileSnapshotProjection {

    private AgentProfileSnapshotProjection() {
    }

    /**
     * 单条映射；入参为 {@code null} 时返回 {@code null}（保持调用方原空值语义）。
     */
    public static AgentProfileSnapshot toSnapshot(Agent agent) {
        if (agent == null) {
            return null;
        }
        return AgentProfileSnapshot.builder()
                .id(agent.getId())
                .name(agent.getName())
                .role(agent.getRole())
                .accessType(agent.getAccessType())
                .status(agent.getStatus())
                .onlineStatus(agent.getOnlineStatus())
                .score(agent.getScore())
                .modelType(agent.getModelType())
                // 提供方派生字段：口径见类 javadoc（null 已在上方提前返回，此处实体非 null）
                .localExecutionCapable(AgentCapability.hasLocalExecutionCapability(agent))
                // `G-055` ①：让 capabilities 的图片能力位接进真实判定链。
                // 取值即注册时经 convergeModalityCapabilities 收敛过的「声明 AND 模型支持」。
                .imageUnderstandable(AgentCapability.hasCapability(
                        agent, AgentCapability.SUPPORTS_IMAGE_UNDERSTANDING))
                .build();
    }

    /**
     * 批量映射；入参为 {@code null} / 空时返回空列表（绝不返回 {@code null}），
     * 逐条 {@code null} 元素跳过。
     */
    public static List<AgentProfileSnapshot> toSnapshots(List<Agent> agents) {
        if (agents == null || agents.isEmpty()) {
            return List.of();
        }
        List<AgentProfileSnapshot> snapshots = new ArrayList<>(agents.size());
        for (Agent agent : agents) {
            AgentProfileSnapshot snapshot = toSnapshot(agent);
            if (snapshot != null) {
                snapshots.add(snapshot);
            }
        }
        return snapshots;
    }
}
