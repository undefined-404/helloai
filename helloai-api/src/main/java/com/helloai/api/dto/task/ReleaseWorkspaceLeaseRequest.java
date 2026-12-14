package com.helloai.api.dto.task;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 人工强制释放工作区租约（`GT-14-C`，D2 唯一让位口）。
 *
 * <p>{@code releaseReason} 必填：租约历史要能回答「为什么让位」，缺失一律拒绝。</p>
 */
@Data
public class ReleaseWorkspaceLeaseRequest {
    @NotBlank(message = "人工释放必须填写 release_reason")
    private String releaseReason;
}
