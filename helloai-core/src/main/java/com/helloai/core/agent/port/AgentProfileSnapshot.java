package com.helloai.core.agent.port;

import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentOnlineStatus;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.AgentStatus;
import lombok.Builder;

/**
 * Agent 画像只读快照（agent 域对外只读投影）。
 *
 * <p><b>契约归属（CODE_STYLE §7.2 情形②「消费方高于提供方 ⇒ 契约放提供方」）</b>：
 * 提供方为 agent 域，消费方为 planner / review / task 三域。三域只读消费 Agent 的
 * 画像字段，将其收口为本快照后，依赖方向由 {@code planner/review/task → agent.port}
 * 的顺向只读依赖表达，<b>不再 import 提供方实体</b> {@code agent.entity.Agent}。</p>
 *
 * <p><b>字段范围（刻意最小）</b>：只纳入三域消费站点实际读取的字段——
 * {@code id / name / role / accessType / status / onlineStatus / score / modelType /
 * localExecutionCapable / imageUnderstandable}；<b>不含</b> {@code apiKey / modelConfig /
 * skills / labels / lastSeenTime} 等未读字段（避免契约面被动膨胀，也避免把凭证/配置类敏感字段带出域外）。</p>
 *
 * <p><b>派生字段（两处，均由提供方派生、消费方零判定）</b>：</p>
 * <ul>
 *   <li>{@code localExecutionCapable} = {@code AgentCapability.hasLocalExecutionCapability(entity)}
 *       （CLI_CLIENT 天然具备；API_KEY_LLM 需 {@code capabilities.supportsMCP=true}），
 *       <b>null 实体 / 非 API_KEY_LLM 视为 true</b>；API_KEY_LLM 缺 {@code supportsMCP}
 *       则为 false（严格口径）。</li>
 *   <li>{@code imageUnderstandable}（`G-055` ①）= {@code AgentCapability.hasCapability(entity,
 *       SUPPORTS_IMAGE_UNDERSTANDING)}，即 {@code agent.capabilities} 上
 *       <b>已收敛过的</b>「客户端声明 AND 模型支持」（收敛点在
 *       {@code AgentController.convergeModalityCapabilities}），<b>null 实体视为 false</b>
 *       （与 {@code hasCapability} 的「未声明即无能力」同口径）。
 *       <p><b>为什么必须有这个字段</b>：此前 {@code agent.capabilities} 的能力位
 *       <b>只写不读</b>——运营在注册时勾了「支持看图」，平台行为毫无变化，评审侧也无从
 *       回答「这个 Agent 到底能不能看图」。加这个派生位把它接进真实判定链
 *       （{@code ReviewExecutionEngine} 的 {@code mediaVisible}）。</p>
 *       <p><b>为什么是 AND 而不是替代模型元数据</b>：模型元数据回答「provider 收不收图」，
 *       能力位回答「这个 Agent 的运营声明是否允许收图」。前者是硬约束、后者是治理意图，
 *       两者都成立才送图；替代任一侧都会制造「声明了却被送图」或「模型支持却永不送图」。</p>
 *   </li>
 * </ul>
 *
 * @see com.helloai.core.agent.projection.AgentProfileSnapshotProjection
 */
@Builder
public record AgentProfileSnapshot(
        Long id,
        String name,
        AgentRole role,
        AgentAccessType accessType,
        AgentStatus status,
        AgentOnlineStatus onlineStatus,
        Integer score,
        String modelType,
        boolean localExecutionCapable,
        boolean imageUnderstandable
) {
}
