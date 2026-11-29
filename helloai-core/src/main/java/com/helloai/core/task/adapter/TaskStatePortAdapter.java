package com.helloai.core.task.adapter;

import com.helloai.core.agent.port.TaskStatePort;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.service.TaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * {@link TaskStatePort} 的提供方（task 域）实现 —— 薄委托，只把实体映射成快照。
 *
 * <p>本类位于提供方 {@code task} 域，依赖消费方 {@code agent} 定义的端口，方向为
 * {@code task → agent}，属 CODE_STYLE §6 <b>顺向合法</b>。</p>
 *
 * <p><b>映射只有一处派生</b>：{@code exists} 由「取到实体与否」决定，不额外查一次存在性——
 * {@code getById} 返回 {@code null} 已经表达「物理删除或从未存在」，再查一次会多一次往返
 * 且在两次查询之间可能被删（判据 4：同一事实只能有一个事实源）。</p>
 */
@Service
@RequiredArgsConstructor
public class TaskStatePortAdapter implements TaskStatePort {

    private final TaskService taskService;

    @Override
    public TaskStateSnapshot findState(Long taskId) {
        if (taskId == null) {
            return TaskStateSnapshot.absent();
        }
        Task task = taskService.getById(taskId);
        if (task == null) {
            return TaskStateSnapshot.absent();
        }
        return new TaskStateSnapshot(true, task.getStatus());
    }
}