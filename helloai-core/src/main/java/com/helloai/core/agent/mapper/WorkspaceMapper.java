package com.helloai.core.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.agent.runtime.workspace.Workspace;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * `G-066` 项目工作区（V167）。
 *
 * <p>并发首建走 {@code ON CONFLICT (project_id, base_branch) WHERE deleted = 0 DO NOTHING} + 回查：
 * 冲突目标必须带与部分唯一索引一致的谓词。插入 0 行 ⇒ 竞争失败，回查复用同一行
 * （两个任务同时首建不许各 clone 一份）。</p>
 */
@Mapper
public interface WorkspaceMapper extends BaseMapper<Workspace> {

    @Insert("""
            INSERT INTO workspace (id, project_id, base_branch,
                                   deleted, create_by, update_by, create_time, update_time, remark)
            VALUES (#{id}, #{projectId}, #{baseBranch}, 0, '', '', now(), now(), '')
            ON CONFLICT (project_id, base_branch) WHERE deleted = 0 DO NOTHING
            """)
    int insertIfAbsent(@Param("id") Long id, @Param("projectId") Long projectId,
                       @Param("baseBranch") String baseBranch);

    @Select("""
            SELECT * FROM workspace
            WHERE project_id = #{projectId} AND base_branch = #{baseBranch} AND deleted = 0
            LIMIT 1
            """)
    Workspace selectByProjectAndBranch(@Param("projectId") Long projectId,
                                       @Param("baseBranch") String baseBranch);

    /**
     * 某项目下全部在线工作区（`GT-14-F1` 下架前占用检查用）。
     *
     * <p>一个项目可有多条（不同 {@code base_branch}），下架必须逐条检查：只查「任一条」会漏掉
     * 另一条基线上正在跑的任务。</p>
     */
    @Select("SELECT * FROM workspace WHERE project_id = #{projectId} AND deleted = 0")
    List<Workspace> selectLiveByProjectId(@Param("projectId") Long projectId);

    /**
     * `RT-3`：认领一次工作区同步（CAS）。
     *
     * <p>只有非 SYNCING，或 SYNCING 已超过 staleBefore 的行才能被认领。认领时把
     * {@code sync_attempted_at} 写成调用方给的 claimAt，后续完成写以此做 fencing：
     * 被回收的旧 syncer 即使跑完，也写不回新认领结果。</p>
     *
     * @return 1 = 本次认领成功；0 = 另有 syncer 正在持有且未过期
     */
    @Update("""
            UPDATE workspace
            SET sync_status = 'SYNCING',
                sync_error_code = NULL,
                sync_error = NULL,
                sync_attempted_at = #{claimAt},
                update_time = now()
            WHERE id = #{workspaceId} AND deleted = 0
              AND (sync_status IS NULL OR sync_status <> 'SYNCING'
                   OR sync_attempted_at IS NULL OR sync_attempted_at < #{staleBefore})
            """)
    int claimSync(@Param("workspaceId") Long workspaceId,
                  @Param("claimAt") OffsetDateTime claimAt,
                  @Param("staleBefore") OffsetDateTime staleBefore);

    /** `RT-3`：完成写；仅当仍是本次认领且状态为 SYNCING 时生效。 */
    @Update("""
            UPDATE workspace
            SET sync_status = 'READY',
                sync_head_sha = #{headSha},
                sync_error_code = NULL,
                sync_error = NULL,
                update_time = now()
            WHERE id = #{workspaceId} AND deleted = 0
              AND sync_status = 'SYNCING'
              AND sync_attempted_at = #{claimAt}
            """)
    int markSyncReady(@Param("workspaceId") Long workspaceId,
                      @Param("headSha") String headSha,
                      @Param("claimAt") OffsetDateTime claimAt);

    /** `RT-3`：失败写；仅当仍是本次认领且状态为 SYNCING 时生效。 */
    @Update("""
            UPDATE workspace
            SET sync_status = 'FAILED',
                sync_error_code = #{errorCode},
                sync_error = #{error},
                update_time = now()
            WHERE id = #{workspaceId} AND deleted = 0
              AND sync_status = 'SYNCING'
              AND sync_attempted_at = #{claimAt}
            """)
    int markSyncFailed(@Param("workspaceId") Long workspaceId,
                       @Param("errorCode") String errorCode,
                       @Param("error") String error,
                       @Param("claimAt") OffsetDateTime claimAt);

    /**
     * 按 id 读工作区行，<b>不过滤 {@code deleted}</b>——回收扫描必须区分三种情形：
     * 行活着（判项目是否已下架）、行已软删（目录是上次删除失败的残留，可直接再删）、行不存在（无主目录）。
     *
     * <p>{@code selectById} 不行：{@code @TableLogic} 会给它自动补 {@code deleted = 0}，
     * 已软删的行永远查不到，残留目录就永远清不掉。</p>
     */
    @Select("SELECT id, project_id, base_branch, deleted FROM workspace WHERE id = #{id}")
    Workspace selectIncludingDeletedById(@Param("id") Long id);

    /**
     * 工作区行落软删——目录已确认删除后由回收服务调用（`GT-14-F1` 第 6 条）。
     *
     * <p>与 {@code ProjectMapper#retireById} 同一理由：显式写 {@code update_time}，不依赖
     * 逻辑删除路线是否触发自动填充。{@code WHERE deleted = 0} 使重复调用幂等（0 行不报错）。</p>
     *
     * <p>副作用是有意的：行软删后 {@code uk_workspace_project_branch}（带 {@code WHERE deleted = 0}）
     * 释放，同一项目同一基线将来可重新建档，不会因「历史行占位」被永久挡住。</p>
     *
     * @return 受影响行数（1 = 本次落删；0 = 不存在或已软删）
     */
    @Update("""
            UPDATE workspace SET deleted = 1, update_time = now()
            WHERE id = #{id} AND deleted = 0
            """)
    int retireById(@Param("id") Long id);
}
