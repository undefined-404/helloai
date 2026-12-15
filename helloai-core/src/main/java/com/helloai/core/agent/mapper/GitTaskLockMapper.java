package com.helloai.core.agent.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * `B4-2` / `B-3` 任务级交付锁（V170 {@code git_task_lock}）。
 *
 * <p>抢锁是单条原子 SQL：插入或仅当租约过期时更新 {@code holder}；受影响行数 1 表示抢到、
 * 0 表示仍被他人持有。续期 / 释放都带 {@code holder} 条件，租约被抢占后旧持有者不能续命或误删。</p>
 */
@Mapper
public interface GitTaskLockMapper {

    @Insert("""
            INSERT INTO git_task_lock(task_id, holder, acquired_at, heartbeat_at, expires_at)
            VALUES (#{taskId}, #{holder}, now(), now(), now() + make_interval(secs => #{ttlSeconds}))
            ON CONFLICT (task_id) DO UPDATE
              SET holder = EXCLUDED.holder, acquired_at = now(), heartbeat_at = now(),
                  expires_at = EXCLUDED.expires_at
              WHERE git_task_lock.expires_at < now()
            """)
    int acquire(@Param("taskId") Long taskId, @Param("holder") String holder,
                @Param("ttlSeconds") long ttlSeconds);

    @Update("UPDATE git_task_lock SET heartbeat_at = now(), "
            + "expires_at = now() + make_interval(secs => #{ttlSeconds}) "
            + "WHERE task_id = #{taskId} AND holder = #{holder}")
    int renew(@Param("taskId") Long taskId, @Param("holder") String holder,
              @Param("ttlSeconds") long ttlSeconds);

    @Delete("DELETE FROM git_task_lock WHERE task_id = #{taskId} AND holder = #{holder}")
    int release(@Param("taskId") Long taskId, @Param("holder") String holder);

    @Select("SELECT holder FROM git_task_lock WHERE task_id = #{taskId}")
    String findHolder(@Param("taskId") Long taskId);
}
