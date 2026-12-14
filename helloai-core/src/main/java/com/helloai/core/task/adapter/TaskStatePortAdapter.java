package com.helloai.core.task.adapter;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.helloai.common.constant.TaskStatus;
import com.helloai.core.agent.port.TaskStatePort;
import com.helloai.core.agent.runtime.git.GitBoundarySyncService;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.service.TaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Map;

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
        return new TaskStateSnapshot(true, task.getStatus(), publishedRemote(task));
    }

    @Override
    public boolean hasActiveTaskInWorkspace(Long workspaceId) {
        if (workspaceId == null) {
            return false;
        }
        // 终态集合直接枚举：新增非终态（如 QUEUED）不会误放行；逻辑删除由 @TableLogic 自动过滤
        Long count = taskService.getBaseMapper().selectCount(new LambdaQueryWrapper<Task>()
                .eq(Task::getWorkspaceId, workspaceId)
                .notIn(Task::getStatus, TaskStatus.DONE, TaskStatus.CANCELLED));
        return count != null && count > 0;
    }

    /**
     * 读「最近一次 git 发布是否成功」（`GT-2` 第①层）。
     *
     * <p>只认 {@code ok=true}；<b>缺失 / 失败 / 非法形态一律 false</b>——回收方向必须保守
     * （没证明发布成功就不提前删）。兼容布尔形态是为将来简化写入时不必迁移存量。</p>
     */
    private static boolean publishedRemote(Task task) {
        Map<String, Object> context = task.getContext();
        if (context == null) {
            return false;
        }
        Object raw = context.get(GitBoundarySyncService.KEY_PUBLISHED);
        if (raw instanceof Map<?, ?> map) {
            Object ok = map.get("ok");
            return Boolean.TRUE.equals(ok) || "true".equalsIgnoreCase(String.valueOf(ok));
        }
        return Boolean.TRUE.equals(raw);
    }
}