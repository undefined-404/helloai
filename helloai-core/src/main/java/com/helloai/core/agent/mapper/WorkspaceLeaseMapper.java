package com.helloai.core.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.agent.runtime.workspace.WorkspaceLease;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * `G-066` 串行租约（V167）。
 *
 * <p>并发抢占走 {@code ON CONFLICT (workspace_id) WHERE deleted = 0 DO NOTHING} + 回查：
 * 唯一索引是<b>部分索引</b>，冲突目标必须带同样的谓词，否则 PostgreSQL 不匹配该索引。
 * 插入 0 行不是错误，表示「别人先抢到了」——调用方必须回查并比对 {@code task_id}。</p>
 *
 * <p>释放一律软删（{@code deleted=1} + {@code release_reason}）：租约历史要能回答
 * 「谁何时持有、为何释放」，物理删会让排障失去唯一证据。</p>
 */
@Mapper
public interface WorkspaceLeaseMapper extends BaseMapper<WorkspaceLease> {

    @Insert("""
            INSERT INTO workspace_lease (id, workspace_id, task_id, holder, expires_at, heartbeat_at,
                                         deleted, create_by, update_by, create_time, update_time, remark)
            VALUES (#{id}, #{workspaceId}, #{taskId}, #{holder}, #{expiresAt}, now(),
                    0, '', '', now(), now(), '')
            ON CONFLICT (workspace_id) WHERE deleted = 0 DO NOTHING
            """)
    int insertIfAbsent(@Param("id") Long id, @Param("workspaceId") Long workspaceId,
                       @Param("taskId") Long taskId, @Param("holder") String holder,
                       @Param("expiresAt") OffsetDateTime expiresAt);

    @Update("UPDATE workspace_lease SET expires_at = #{expiresAt}, heartbeat_at = now(), update_time = now() "
            + "WHERE workspace_id = #{workspaceId} AND task_id = #{taskId} AND deleted = 0")
    int renew(@Param("workspaceId") Long workspaceId, @Param("taskId") Long taskId,
              @Param("expiresAt") OffsetDateTime expiresAt);

    @Update("UPDATE workspace_lease SET deleted = 1, release_reason = #{reason}, update_time = now() "
            + "WHERE id = #{id} AND deleted = 0")
    int releaseById(@Param("id") Long id, @Param("reason") String reason);

    /** TTL 回收：到期未续租的有效租约整批软删。 */
    @Update("UPDATE workspace_lease SET deleted = 1, release_reason = 'lease_expired', update_time = now() "
            + "WHERE deleted = 0 AND expires_at <= now()")
    int expireStale();

    @Select("SELECT * FROM workspace_lease WHERE workspace_id = #{workspaceId} AND deleted = 0 LIMIT 1")
    WorkspaceLease selectActiveByWorkspace(@Param("workspaceId") Long workspaceId);

    @Select("SELECT * FROM workspace_lease WHERE task_id = #{taskId} AND deleted = 0 ORDER BY id DESC LIMIT 1")
    WorkspaceLease selectActiveByTask(@Param("taskId") Long taskId);

    @Select("SELECT * FROM workspace_lease WHERE deleted = 0 ORDER BY expires_at ASC LIMIT #{limit}")
    List<WorkspaceLease> selectActive(@Param("limit") int limit);
}
