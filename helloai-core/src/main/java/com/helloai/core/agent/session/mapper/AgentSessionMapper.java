package com.helloai.core.agent.session.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.agent.session.entity.AgentSession;
import com.helloai.core.shared.handler.PgJsonbTypeHandler;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Agent 执行会话 Mapper（{@code agent_session} 表）。
 *
 * <p>读取一律取最新（{@code create_time + id} 倒序）：turn 在计数器清零后
 * 可能复用，不能用 (sub_task_id, turn) 唯一推断当前会话。</p>
 */
@Mapper
public interface AgentSessionMapper extends BaseMapper<AgentSession> {

    /**
     * 物理删除某任务下全部执行会话（cascade：task_id / 所辖 sub_task_id 双匹配）。
     *
     * <p>2026-10-05 D-1：{@code agent_session} 带 task_id/sub_task_id 语义列但无外键，
     * 任务级联删除时被静默漏删（10 行孤儿）。供任务级联删除使用，须在 sub_task 行删除前执行。</p>
     */
    @Delete("DELETE FROM agent_session WHERE task_id = #{taskId} "
            + "OR sub_task_id IN (SELECT id FROM sub_task WHERE task_id = #{taskId})")
    int physicalDeleteByTaskId(@Param("taskId") Long taskId);

    /** 物理删除某 Agent 的全部执行会话（cascade：agent_id 语义列无外键，供 Agent 级联删除使用）。 */
    @Delete("DELETE FROM agent_session WHERE agent_id = #{agentId}")
    int physicalDeleteByAgentId(@Param("agentId") Long agentId);

    /**
     * 读取指定子任务的最新 ACTIVE 会话（中断点载体；无则返回 null）。
     *
     * <p>显式 SQL 而非 LambdaQueryWrapper：纯单元测试（无 MyBatis 容器）下
     * lambda 缓存不可用（同 AgentEventMapper.selectLastEventTypeBySubTaskId 先例）。</p>
     */
    @Select("SELECT * FROM agent_session "
            + "WHERE sub_task_id = #{subTaskId} AND status = 'ACTIVE' AND deleted = 0 "
            + "ORDER BY create_time DESC, id DESC LIMIT 1")
    @Results(id = "agentSessionResult", value = {
            @Result(column = "snapshot", property = "snapshot", typeHandler = PgJsonbTypeHandler.class)
    })
    AgentSession selectLatestActiveBySubTaskId(@Param("subTaskId") Long subTaskId);

    /**
     * 读取指定子任务的最新会话（任意状态；无则返回 null）。
     *
     * <p>N-007 B1 prompt 续接查询源：由服务层判定是否 ABORTED/FAILED 中断会话——
     * 不能按状态过滤，否则「最新 COMPLETED」之后的更早中断会话会被误当续接上下文
     * （返工场景已有 reviewHistory 注入，不得重复）。同前例用显式 SQL，
     * 纯单元测试（无 MyBatis 容器）下 lambda 缓存不可用。</p>
     */
    @Select("SELECT * FROM agent_session "
            + "WHERE sub_task_id = #{subTaskId} AND deleted = 0 "
            + "ORDER BY create_time DESC, id DESC LIMIT 1")
    @ResultMap("agentSessionResult")
    AgentSession selectLatestBySubTaskId(@Param("subTaskId") Long subTaskId);

    /**
     * 把指定子任务的全部 ACTIVE 会话置为 ABORTED（回收/重派中断，幂等防重入）。
     *
     * @return 实际更新行数
     */
    @Update("UPDATE agent_session SET status = 'ABORTED', update_time = CURRENT_TIMESTAMP "
            + "WHERE sub_task_id = #{subTaskId} AND status = 'ACTIVE' AND deleted = 0")
    int abortActiveBySubTaskId(@Param("subTaskId") Long subTaskId);

    /**
     * 推进 ACTIVE 会话的中断点 step（LLM 调用完成后）。
     *
     * <p>显式 SQL 而非 LambdaUpdateWrapper：纯单元测试（无 MyBatis 容器）下 lambda
     * 缓存不可用，会抛 {@code can not find lambda cache}（同 B3
     * {@code selectLastEventTypeBySubTaskId} 的 @Select 先例）。</p>
     *
     * @return 实际更新行数
     */
    @Update("UPDATE agent_session SET step = #{step}, update_time = CURRENT_TIMESTAMP "
            + "WHERE sub_task_id = #{subTaskId} AND turn = #{turn} AND status = 'ACTIVE' AND deleted = 0")
    int advanceStep(@Param("subTaskId") Long subTaskId, @Param("turn") int turn, @Param("step") int step);

    /**
     * ACTIVE 会话终态 → COMPLETED（执行成功）。
     *
     * @return 实际更新行数
     */
    @Update("UPDATE agent_session SET status = 'COMPLETED', update_time = CURRENT_TIMESTAMP "
            + "WHERE sub_task_id = #{subTaskId} AND turn = #{turn} AND status = 'ACTIVE' AND deleted = 0")
    int completeBySubTaskAndTurn(@Param("subTaskId") Long subTaskId, @Param("turn") int turn);

    /**
     * ACTIVE 会话终态 → FAILED + error（执行失败，error 截断 500）。
     *
     * @return 实际更新行数
     */
    @Update("UPDATE agent_session SET status = 'FAILED', error = #{error}, update_time = CURRENT_TIMESTAMP "
            + "WHERE sub_task_id = #{subTaskId} AND turn = #{turn} AND status = 'ACTIVE' AND deleted = 0")
    int failBySubTaskAndTurn(@Param("subTaskId") Long subTaskId, @Param("turn") int turn,
                             @Param("error") String error);

    /**
     * HRD-8：同 turn 重入时刷新 step/snapshot，<b>条件写</b>（仅当该行仍是 ACTIVE 且 turn 匹配）。
     *
     * <p>旧实现读-改-写后无条件 {@code updateById}：租约回收把会话置 ABORTED 后，
     * 旧循环仍可能把它写回 ACTIVE / 覆盖快照。此处把状态守卫下沉到 SQL 原子判定，
     * 返回 0 表示已被并发回收，调用方不得回写。</p>
     *
     * @return 实际更新行数（0 = 状态 / turn 已变化，旧写入被拒）
     */
    @Update("UPDATE agent_session SET step = #{step}, snapshot = #{snapshot,"
            + "typeHandler=com.helloai.core.shared.handler.PgJsonbTypeHandler}, "
            + "update_time = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND sub_task_id = #{subTaskId} AND turn = #{turn} "
            + "AND status = 'ACTIVE' AND deleted = 0")
    int updateActiveSnapshot(@Param("id") Long id, @Param("subTaskId") Long subTaskId,
                             @Param("turn") int turn, @Param("step") int step,
                             @Param("snapshot") java.util.Map<String, Object> snapshot);

    /**
     * HRD-8：循环检查点写入 snapshot，<b>条件写</b>（仅 ACTIVE + turn 匹配的行）。
     *
     * @return 实际更新行数（0 = 已被回收 / turn 已变化，旧检查点被丢弃）
     */
    @Update("UPDATE agent_session SET snapshot = #{snapshot,"
            + "typeHandler=com.helloai.core.shared.handler.PgJsonbTypeHandler}, "
            + "update_time = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND sub_task_id = #{subTaskId} AND turn = #{turn} "
            + "AND status = 'ACTIVE' AND deleted = 0")
    int updateActiveLoopCheckpoint(@Param("id") Long id, @Param("subTaskId") Long subTaskId,
                                   @Param("turn") int turn,
                                   @Param("snapshot") java.util.Map<String, Object> snapshot);
}
