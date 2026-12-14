package com.helloai.core.agent.port;

import com.helloai.common.constant.DeliveryState;

/**
 * 任务交付状态推进端口 —— agent 侧（消费方）定义的窄契约（`GT-15` / `B4-1`）。
 *
 * <p><b>为什么需要端口</b>：{@code GitBoundarySyncService} 位于 agent 域，需要写任务交付状态，
 * 但 {@code agent < task} 不能反向依赖 task 域服务。按 CODE_STYLE §7.2 端口落消费方
 * {@code agent.port}，实现落提供方 task 侧（{@code TaskDeliveryStatePortAdapter}）。</p>
 *
 * <p><b>薄委托</b>：实现只转调 task 域唯一写点 {@code DeliveryStateService#moveIfRequired}，
 * 不在适配器重复校验迁移矩阵或补默认值。</p>
 */
public interface TaskDeliveryStatePort {

    /**
     * 仅对需要交付的任务推进交付状态；文档 / 无仓库任务静默跳过。
     *
     * @param taskId 任务 ID
     * @param target 目标状态
     * @param reason 迁移原因
     * @return true = 实际写入了状态迁移
     */
    boolean moveIfRequired(Long taskId, DeliveryState target, String reason);
}
