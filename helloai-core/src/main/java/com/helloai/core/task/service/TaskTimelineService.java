package com.helloai.core.task.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.helloai.common.constant.AgentRole;
import com.helloai.core.task.entity.TaskTimeline;
import com.helloai.core.task.port.TaskTimelineDigest;

import java.util.List;
import java.util.Map;

/**
 * 任务事件时间线服务。
 *
 * <p>提供事件记录的入口：
 * <ul>
 *   <li>{@link #recordEvent}：通用事件记录（用于 AgentHealthCheckTask 等）</li>
 * </ul>
 * </p>
 *
 * <p>设计原则：
 * <ul>
 *   <li>幂等性：recordEvent 不去重（事件本身就是审计，重写是 OK 的）</li>
 *   <li>异步写：单条插入同步完成（数据库写入毫秒级），无需异步队列</li>
 *   <li>payload 自由：调用方传入 Map，JSONB 存储</li>
 * </ul>
 * </p>
 */
public interface TaskTimelineService extends IService<TaskTimeline> {

    /**
     * 记录一条任务事件。
     *
     * @param taskId     主任务 ID（可空，用于系统级事件如 agent_offline）
     * @param subTaskId  子任务 ID（可空）
     * @param eventType  事件类型（snake_case，如 agent_offline / task_assigned）
     * @param role       事件产生方角色（PLANNER / EXECUTOR / REVIEWER / SYSTEM）
     * @param agentId    关联 Agent ID（可空）
     * @param payload    事件负载（可空，空时存空 Map）
     */
    void recordEvent(Long taskId,
                     Long subTaskId,
                     String eventType,
                     AgentRole role,
                     Long agentId,
                     Map<String, Object> payload);

    /**
     * 同 {@link #recordEvent}，但以 `REQUIRES_NEW` 独立事务提交——**失败路径的审计写点专用**。
     *
     * <p>带事务的业务方法（如 `TD-9` 单条展开）在抛 {@code BizException} 时，同一事务里
     * 已写的时间线会随业务一起回滚；而「为什么失败」恰是排障唯一需要的证据，不能与业务
     * 共命运。默认 {@link #recordEvent} 保持 {@code REQUIRED}，让正常路径的事件与业务同生共死。</p>
     */
    void recordEventInNewTx(Long taskId,
                            Long subTaskId,
                            String eventType,
                            AgentRole role,
                            Long agentId,
                            Map<String, Object> payload);

    /**
     * 查询指定子任务的时间线条目，按时间升序（派发控制台联调）。
     *
     * <p>供 {@code GET /api/sub-tasks/{id}/timeline} 调用。
     * 返回该子任务的 <b>合并时间线</b>：task_timeline 粗粒度业务/角色事件
     * + agent_event 细粒度执行轨迹（A6 并轨），按 createTime ASC（同刻按 id）有序；
     * 不含系统级事件（如 agent_offline）。</p>
     *
     * @param subTaskId 子任务 ID；为空时返回空集合
     * @return 时间线条目列表（按时间升序）；不存在子任务时返回空集合
     */
    List<TaskTimeline> listBySubTaskId(Long subTaskId);

    /**
     * 按任务与事件类型取最近一条时间线记录（按主键倒序）；无记录返回 {@code null}。
     *
     * @param taskId    任务 ID（为空返回 {@code null}）
     * @param eventType 事件类型（为空返回 {@code null}）
     */
    TaskTimeline latestByTaskIdAndEventType(Long taskId, String eventType);

    /** 最近一条任务时间线事件摘要（按 id 倒序）；无记录返回 null。 */
    TaskTimelineDigest latestEventByTaskId(Long taskId);
}
