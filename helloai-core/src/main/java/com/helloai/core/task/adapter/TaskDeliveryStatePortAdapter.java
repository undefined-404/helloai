package com.helloai.core.task.adapter;

import com.helloai.common.constant.DeliveryState;
import com.helloai.core.agent.port.TaskDeliveryStatePort;
import com.helloai.core.task.service.DeliveryStateService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * {@link TaskDeliveryStatePort} 的 task 侧实现（`GT-15` / `B4-1`）。
 *
 * <p>薄委托 task 域唯一写点 {@link DeliveryStateService#moveIfRequired}，
 * 保持 {@code task → agent} 顺向合法依赖，不重复状态矩阵。</p>
 */
@Component
@RequiredArgsConstructor
public class TaskDeliveryStatePortAdapter implements TaskDeliveryStatePort {

    private final DeliveryStateService deliveryStateService;

    @Override
    public boolean moveIfRequired(Long taskId, DeliveryState target, String reason) {
        return deliveryStateService.moveIfRequired(taskId, target, reason);
    }
}
