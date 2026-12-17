package com.helloai.api.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.helloai.common.base.R;
import com.helloai.core.task.port.SubTaskGitDeliveryView;
import com.helloai.core.task.service.TaskGitDeliveryService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 子任务 Git 交付面板端点（FIX-1/FIX-2）：与任务面板共享读模型，不新增表。
 */
@RestController
@RequestMapping("/api/sub-tasks")
@RequiredArgsConstructor
public class SubTaskGitDeliveryController {

    private final TaskGitDeliveryService taskGitDeliveryService;

    @SaCheckPermission("task:edit")
    @GetMapping("/{subTaskId}/git-delivery")
    public R<SubTaskGitDeliveryView> get(@PathVariable("subTaskId") Long subTaskId) {
        return R.ok(taskGitDeliveryService.getSubTask(subTaskId));
    }
}
