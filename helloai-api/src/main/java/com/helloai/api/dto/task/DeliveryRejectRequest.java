package com.helloai.api.dto.task;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 人工驳回 Git 交付（`GT-16b`）。
 *
 * <p>{@code reason} 必填：空/空白由 {@code @Valid} 直接 400，且 Service 侧再兜底一次空白校验，
 * 确保不写库。</p>
 */
@Data
public class DeliveryRejectRequest {
    @NotBlank(message = "驳回原因不能为空")
    private String reason;
}
