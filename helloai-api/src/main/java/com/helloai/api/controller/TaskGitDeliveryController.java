package com.helloai.api.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.helloai.api.dto.task.DeliveryRejectRequest;
import com.helloai.common.base.R;
import com.helloai.core.task.port.TaskGitDeliveryView;
import com.helloai.core.task.service.TaskGitDeliveryService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Git 交付面板端点（`GT-15` / `B4-3` + `GT-16b`）。
 *
 * <p>权限码沿用 {@code task:edit}（权限种子无 {@code task:view}，不得自创）。
 * 写端点只改 {@code delivery_state}，不动 {@code task.status}、不触发 merge / publish。</p>
 *
 * <p><b>权限码之上还有一层归属校验（服务内）</b>：{@code task:edit} 只是「能改任务」，
 * 不等于「能改这个任务」。三个端点都在 {@code TaskGitDeliveryService} 内判
 * {@code owner_id} 本人或 {@code task:manage}，越权一律 403 且不落库——读端点返回的
 * {@code files[].diff} 是完整源码，写端点进的是吸收态（不可逆）。</p>
 */
@RestController
@RequestMapping("/api/tasks")
@RequiredArgsConstructor
public class TaskGitDeliveryController {

    private final TaskGitDeliveryService taskGitDeliveryService;

    @SaCheckPermission("task:edit")
    @GetMapping("/{taskId}/git-delivery")
    public R<TaskGitDeliveryView> get(@PathVariable("taskId") Long taskId) {
        return R.ok(taskGitDeliveryService.get(taskId));
    }

    @SaCheckPermission("task:edit")
    @PostMapping("/{taskId}/delivery/accept")
    public R<Void> accept(@PathVariable("taskId") Long taskId) {
        taskGitDeliveryService.accept(taskId);
        return R.ok();
    }

    @SaCheckPermission("task:edit")
    @PostMapping("/{taskId}/delivery/reject")
    public R<Void> reject(@PathVariable("taskId") Long taskId,
                          @Valid @RequestBody DeliveryRejectRequest req) {
        taskGitDeliveryService.reject(taskId, req.getReason());
        return R.ok();
    }

    @SaCheckPermission("task:edit")
    @PostMapping("/{taskId}/delivery/rerun")
    public R<Void> rerun(@PathVariable("taskId") Long taskId) {
        taskGitDeliveryService.rerun(taskId);
        return R.ok();
    }
}
