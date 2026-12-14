package com.helloai.core.agent.runtime.workspace;

import com.helloai.core.system.port.TaskWorkspacePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link TaskWorkspacePort} 适配实现（`GT-14`，端口在 system、实现在 agent）。
 *
 * <p><b>为什么用 {@code JdbcTemplate} 而不是 {@code TaskMapper}</b>：{@code agent → task.mapper}
 * 是 §6 反向依赖（域链 {@code task(2) > agent(4)}），架构守卫生效。本端口只读/写
 * {@code task} 的 {@code workspace_id} / {@code owner_id} 两列，SQL 形态极小且由端口契约固定，
 * 不构成第二套任务业务逻辑。写入只走单列 UPDATE（不碰乐观锁 version，也不读改写整行）。</p>
 *
 * <p><b>缓存</b>：{@code taskId → workspaceId} 进程内单值缓存，失效锚只有两个——
 * {@link #bindWorkspace}（写入即更新）与 {@link #evictWorkspace}（workspace 删除）。
 * 不做 TTL：缓存错了 workspace_id 会把 git 读写引到别人的目录，比慢一拍贵得多。</p>
 */
@Slf4j
@Service
public class TaskWorkspacePortAdapter implements TaskWorkspacePort {

    private final JdbcTemplate jdbcTemplate;

    /** 缓存允许存 {@code null}（未绑定也是一条结论，避免每次回表）。 */
    private final Map<Long, Optional<Long>> workspaceCache = new ConcurrentHashMap<>();

    public TaskWorkspacePortAdapter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Long findWorkspaceIdByTaskId(Long taskId) {
        if (taskId == null) {
            return null;
        }
        return workspaceCache.computeIfAbsent(taskId, this::queryWorkspaceId).orElse(null);
    }

    @Override
    public Long findOwnerIdByTaskId(Long taskId) {
        if (taskId == null) {
            return null;
        }
        try {
            return jdbcTemplate.queryForObject(
                    "SELECT owner_id FROM task WHERE id = ? AND deleted = 0", Long.class, taskId);
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return null;
        }
    }

    @Override
    public boolean bindWorkspace(Long taskId, Long workspaceId) {
        if (taskId == null || workspaceId == null) {
            return false;
        }
        int updated = jdbcTemplate.update(
                "UPDATE task SET workspace_id = ?, update_time = now() WHERE id = ? AND deleted = 0",
                workspaceId, taskId);
        if (updated == 0) {
            return false;
        }
        workspaceCache.put(taskId, Optional.of(workspaceId));
        log.info("任务已绑定项目工作区: taskId={}, workspaceId={}", taskId, workspaceId);
        return true;
    }

    @Override
    public void evictWorkspace(Long workspaceId) {
        if (workspaceId == null) {
            return;
        }
        workspaceCache.entrySet().removeIf(e -> e.getValue().map(workspaceId::equals).orElse(false));
    }

    private Optional<Long> queryWorkspaceId(Long taskId) {
        try {
            Long workspaceId = jdbcTemplate.queryForObject(
                    "SELECT workspace_id FROM task WHERE id = ? AND deleted = 0", Long.class, taskId);
            return Optional.ofNullable(workspaceId);
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }
}
