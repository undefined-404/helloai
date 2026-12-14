package com.helloai.core.system.port;

/**
 * 任务 → 项目工作区的查询与绑定端口（`GT-14`，对齐 `plan/HelloAI 项目级工作区与串行交付实施计划` §3④）。
 *
 * <p><b>为什么需要它</b>：{@code GitWorkspaceLocator} 要按 {@code task.workspace_id}
 * 决定走 {@code workspace-{W}/repo} 还是回退 {@code task-{T}/repo}，但它位于 agent 域、
 * 且必须保持纯路径解析的调用面（20 处调用点签名不变）。{@code agent → task} 是 §6 反向依赖，
 * 故通道以端口形式落在 system 域，由 agent 侧实现（{@code agent → system} 为顺向合法）。</p>
 *
 * <p><b>端口只回答三个事实</b>：任务挂在哪个 workspace、任务归属谁（凭证解析用）、把任务绑到
 * workspace。不暴露 task 实体，也不提供整行更新——绑定只写 {@code workspace_id} 一列。</p>
 *
 * <p><b>缓存契约（由实现保证）</b>：读路径允许进程内缓存；失效锚只有两个——
 * {@link #bindWorkspace} 写入与 {@link #evictWorkspace}（workspace 删除）。
 * 不做 TTL 轮询：缓存里错的 workspace_id 会把读写引到别人的目录，比慢一拍贵得多。</p>
 */
public interface TaskWorkspacePort {

    /**
     * 任务绑定的 workspace id。
     *
     * @param taskId 任务 ID
     * @return workspace id；任务不存在 / 未绑定 / 已软删 ⇒ {@code null}
     */
    Long findWorkspaceIdByTaskId(Long taskId);

    /**
     * 任务归属用户 id（`PA-1`）：用于 V162 凭证解析（会话绑定 → 用户默认）。
     *
     * @return owner id；任务不存在 / 无主 ⇒ {@code null}
     */
    Long findOwnerIdByTaskId(Long taskId);

    /**
     * 把任务绑到 workspace（只写 {@code task.workspace_id} 一列并刷新缓存）。
     *
     * <p>{@code null} workspaceId 不写：与存量任务「未绑定」语义一致。</p>
     *
     * @return true = 已写入（或值本来就相同）；false = 任务不存在 / 已软删
     */
    boolean bindWorkspace(Long taskId, Long workspaceId);

    /**
     * workspace 删除后的缓存失效锚（不删任务行，只清「taskId → workspaceId」缓存）。
     *
     * @param workspaceId 被删除的 workspace id
     */
    void evictWorkspace(Long workspaceId);
}
