package com.helloai.core.agent.port;

import java.time.OffsetDateTime;

/**
 * 工作区回收要问的四个「生命周期事实」（`GT-14-F1`）。
 *
 * <h2>★为什么收成一个窄口，而不是让回收服务直连三个 Mapper</h2>
 * <ul>
 *   <li><b>判据要能单测</b>：{@code WorkspaceRetentionService} 的失败形态是「删错目录」（不可逆），
 *       故每一条判据都必须有「设了就不删、不设就会删」的反证。直连 Mapper 会让每个用例都要
 *       mock 三张表 + 拼 {@code OffsetDateTime}，最后没人愿意写反证，只剩「绿着但没验」。</li>
 *   <li><b>物理细节不外泄</b>：{@code project} 的「下架时刻」存在 {@code update_time} 上（不另开列），
 *       这是本批的一个取舍；把它挡在实现类里，回收侧只看到「下架了没有」这一件事。</li>
 * </ul>
 *
 * <h2>★「谁在用」只认租约，不认任务状态</h2>
 * <p>{@link #hasActiveLease} 是<b>权威</b>判据。不能用「该 workspace 下有没有非终态任务」替代：
 * 任务已 `CANCELLED`、而释放监听器还在 {@code appEventExecutor} 队列里时，任务状态是终态而租约
 * 仍 {@code deleted = 0} —— 那一瞬间删目录，就是把别人正在退房的房间拆了。</p>
 */
public interface WorkspaceRetentionPort {

    /**
     * 工作区行（不过滤软删）。
     *
     * @param projectId 所属项目 id
     * @param live      {@code deleted = 0} 为 {@code true}；已软删为 {@code false}（目录属残留）
     */
    record WorkspaceRow(Long projectId, boolean live) {
    }

    /**
     * 按 workspace id 查行。
     *
     * @return {@code null} = 行不存在（目录属无主残留，可回收）
     */
    WorkspaceRow findWorkspace(Long workspaceId);

    /**
     * 项目下架时刻。
     *
     * @return 已下架 ⇒ 下架时刻（= 软删时的 {@code update_time}）；项目活着或不存在 ⇒ {@code null}
     */
    OffsetDateTime projectRetiredAt(Long projectId);

    /** 该工作区是否仍有活跃租约（{@code deleted = 0}，含已到期但巡检尚未回收的）。 */
    boolean hasActiveLease(Long workspaceId);

    /** 工作区行落软删（目录已确认删除后调用；幂等）。 */
    void softDeleteWorkspace(Long workspaceId);
}
