package com.helloai.core.task.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.projection.ActiveAgentLoadRow;
import com.helloai.core.task.projection.OwnedTaskOverviewRow;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

@Mapper
public interface SubTaskMapper extends BaseMapper<SubTask> {

    /**
     * 清掉当前会话的 L1 缓存，使随后 {@code selectById} 一定回源。
     *
     * <p>{@code context} 有多个事务写方（{@code gitDispatch} / {@code lastExecution} /
     * {@code reviewHistory}），状态流转若拿着同一会话缓存过的旧快照整行回写，会静默清掉这些键。
     * 这里只做一个最便宜的语句触发刷新，读取仍走标准 {@code selectById}，保留自动结果映射与
     * JSONB typeHandler。</p>
     */
    @Select("SELECT 1")
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    Integer flushSessionCache();

    /**
     * 原子认领子任务：仅当 status='PENDING' 且 (assigned_agent IS NULL OR assigned_agent = agentId) 时才更新。
     * 返回 affected rows（1=认领成功，0=竞争失败）。
     */
    int claimAtomic(@Param("subTaskId") Long subTaskId, @Param("agentId") Long agentId);




    // ══════════════════════════════════════════════════════════════
    //  N11 阈值回退：外部回退次数 + 仍属于某 Agent 的在跑子任务
    //  详见 SubTaskMapper.xml 对应 SQL 注释
    // ══════════════════════════════════════════════════════════════

    /**
     * 原子累加 sub_task.external_fallback_count。
     *
     * @return 1 = 成功累加；0 = 子任务不存在或已删除
     */
    int incrementExternalFallbackCount(@Param("subTaskId") Long subTaskId,
                                       @Param("now") OffsetDateTime now);

    /**
     * 原子累加 sub_task.attempt_total（全局共享重试预算）。
     *
     * <p>替代原 reassign_attempt_count 计数：所有类型的重分配入口
     * （离线重派、超时回收、N11回退、阻塞重试）都通过本方法累加。
     * 达到 max-reassign-attempts 阈值后由
     * {@link com.helloai.core.task.service.SubTaskDispatchService} 判定熔断
     * （坑点 3「单一权威」：同预算还供返工 / 超时后续并入）。</p>
     *
     * <p><b>V102</b>：同批写入 {@code last_attempt_time}，作为重派退避窗口
     * 时钟。退避时钟与「尝试」严格同源——只在本方法（唯一累加尝试处）写入，
     * {@code updateById} 一律不写，杜绝 block/resume/changeStatus 等状态流转自我刷新时钟。</p>
     *
     * @return 1 = 成功累加；0 = 子任务不存在或已删除
     */
    int incrementAttemptTotal(@Param("subTaskId") Long subTaskId,
                              @Param("now") OffsetDateTime now);

    /**
     * 重置 sub_task.attempt_total 为 0（人工兜底）。
     *
     * <p>仅由 {@link com.helloai.core.task.service.SubTaskDispatchService#redispatchDeadLetter}
     * 在人工指派 DEAD_LETTER 子任务前调用，避免重新投入调度链后立即再次熔断。</p>
     *
     * @return 1 = 成功重置；0 = 子任务不存在或已删除
     */
    int resetAttemptTotal(@Param("subTaskId") Long subTaskId,
                          @Param("now") OffsetDateTime now);

    /**
     * 写入子任务依赖 id 数组（JSON 字符串，SQL 内显式 ::jsonb 转换）。
     *
     * <p>专供 PlannerAnalysisService 拆解落库后做"序号→真实 id"回写；
     * 不走 updateById 全列覆盖，避免乐观锁 version 依赖与并发冲突。</p>
     *
     * @return 1 = 成功写入；0 = 子任务不存在或已删除
     */
    int updateDependsOn(@Param("subTaskId") Long subTaskId,
                        @Param("dependsOnJson") String dependsOnJson,
                        @Param("now") OffsetDateTime now);

    /**
     * 查询某 Agent 处于 IN_PROGRESS/ASSIGNED/REWORK 的子任务列表（按 id 升序，limit 上限）。
     */
    List<SubTask> selectInFlightByAgent(@Param("agentId") Long agentId,
                                        @Param("limit") int limit);

    /**
     * 统计某 Agent 在飞子任务数（E2 并发额度占用口径）。
     *
     * <p>与 {@link #selectInFlightByAgent} 同一口径：
     * ASSIGNED / IN_PROGRESS / REWORK 且 deleted = 0，供
     * {@code ConcurrencyQuotaServiceImpl} 实时统计占用，完成/改派/回收后自然释放。</p>
     *
     * @param agentId Agent ID
     * @return 在飞任务数（&gt;= 0）
     */
    int countInFlightByAgent(@Param("agentId") Long agentId);

    /**
     * 统计**全平台**在飞子任务数（同 {@link #countInFlightByAgent} 的三状态口径，不带 Agent 条件）。
     *
     * <p>供 REF-2.3b 的「在线恢复拒」判定平台是否静默 —— 恢复要求停机，
     * 而停机是人的约定、不是机器事实，须由本域回答"此刻还有没有在飞任务"。</p>
     *
     * <p>口径**刻意与并发额度占用一致**（ASSIGNED / IN_PROGRESS / REWORK）：用宽口径
     * （如"未完成任务总数"）会让恢复在正常运行时也被拒，把守卫变成噪声。</p>
     *
     * @return 在飞任务数（&gt;= 0）
     */
    int countInFlightAll();

    /**
     * 个人工作台任务概况（PA-4 改版）：按任务归属聚合执行中任务数与子任务三态计数。
     *
     * @param ownerId 当前用户 id（非 null；调用方保证登录态）
     * @return 单行计数（无匹配时各列为 0，绝不返回 null）
     */
    OwnedTaskOverviewRow selectOwnedOverview(@Param("ownerId") Long ownerId);

    /**
     * 正在执行任务的活跃 Agent（按子任务 IN_PROGRESS 分组，并发条数倒序）。
     *
     * @param ownerId 当前用户 id（非 null）
     * @param limit   最多返回几个 Agent（2×2 宫格取 4）
     */
    List<ActiveAgentLoadRow> selectActiveAgentLoads(@Param("ownerId") Long ownerId,
                                                    @Param("limit") int limit);

    /**
     * 查询 ASSIGNED 超时未 claim 的子任务（按 update_time 升序，limit 上限）。
     *
     * <p>只查 status=ASSIGNED 且 update_time 早于 deadline 的记录。
     * 用于 AssignedSubTaskTimeoutTask 巡检回收。</p>
     *
     * @param deadline 超时截止时间（update_time < deadline 视为超时）
     * @param limit    单次最多返回条数
     */
    List<SubTask> selectTimedOutAssigned(@Param("deadline") OffsetDateTime deadline,
                                         @Param("limit") int limit);

    /**
     * 查询 PENDING 孤儿子任务 ID 列表。
     *
     * <p>场景：dispatch-mode=EVENT 主路径上 Spring 事务事件丢失、
     * {@code agent_execution_record} 行未被创建、但 {@code sub_task} 一直停在 PENDING。
     * 当前 التنفيذCommandPoller 扫的是 “有 execution_record 记录的孤儿”，
     * 覆盖不到“压根没建 record”的情况。本方法补上这个间隙。</p>
     *
     * <p>扫描条件：
     * <ul>
     *   <li>{@code status='PENDING'}</li>
     *   <li>{@code create_time < cutoff} （避免误伤刚创建的合法 PENDING）</li>
     *   <li>{@code deleted=0}</li>
     *   <li>{@code NOT EXISTS (SELECT 1 FROM agent_execution_record WHERE sub_task_id = st.id)}</li>
     * </ul>
     * </p>
     *
     * <p>只返回 id 列表（减少传输），调用方拿 id 后从 Service 补读最新状态后再重派，
     * 避免TOCTOU问题。</p>
     *
     * @param cutoff PENDING 阈值截止时间（create_time < cutoff 视为孤儿）
     * @param limit  单次返回最多条数
     * @return PENDING 孤儿子任务 ID 列表（按 id ASC）
     */
    List<Long> selectStalePendingWithoutExecutionRecord(@Param("cutoff") OffsetDateTime cutoff,
                                                        @Param("limit") int limit);

    /**
     * 查询“有历史 execution record、但无活跃 PENDING/RUNNING record”
     * 的 PENDING 未指派子任务 ID 列表。
     *
     * <p>职责定位：本方法与 {@link #selectStalePendingWithoutExecutionRecord}
     * 互为补充，由 {@code ExternalAgentFallbackTask} 全局兜底使用：</p>
     * <ul>
     *   <li>无任何 execution record → 由 SubTaskPendingOrphanTask / 上面的方法处理</li>
     *   <li>有历史 record 但无活跃 record + status=PENDING + assigned_agent_id IS NULL
     *       → 由本方法覆盖；这正是“离线重派在 reset 后失败留下”的典型调度链遗留</li>
     *   <li>有活跃 PENDING/RUNNING record → 继续交给 Poller/补偿链</li>
     * </ul>
     *
     * <p>扫描条件：
     * <ul>
     *   <li>{@code status='PENDING'}</li>
     *   <li>{@code assigned_agent_id IS NULL}</li>
     *   <li>{@code EXISTS} 历史 execution record（任意状态）</li>
     *   <li>{@code NOT EXISTS} 活跃（PENDING/RUNNING）execution record</li>
     *   <li>{@code deleted=0}</li>
     * </ul>
     * </p>
     *
     * <p>只返回 id 列表，调用方按 id 补读最新状态后逐条处理，避免直接根据扫描结果变更状态。
     * 本查询<b>不依赖时间字段</b>：调度链遗留可能发生在任何时间点，
     * 一旦命中就属于异常状态需尽快恢复。</p>
     *
     * @param limit 单次返回最多条数
     * @return 调度链遗留 PENDING 未指派子任务 ID 列表（按 id ASC）
     */
    List<Long> selectPendingUnassignedWithoutActiveExecutionRecord(@Param("limit") int limit);

    /**
     * 查询「已 BLOCKED 且停滞超过阈值」的子任务 ID 列表（按 update_time 升序，limit 上限）。
     *
     * <p>供 {@code SubTaskBlockedAutoRedispatchTask} 巡检自动重派使用（plan §10.7.6 方案 b）。
     * BLOCKED 此前只有人工重派入口，无人干预时下游依赖恒 PENDING、流水线永久停摆。</p>
     *
     * <p>扫描条件：
     * <ul>
     *   <li>{@code status='BLOCKED'}</li>
     *   <li>{@code update_time < cutoff}（阈值由配置 {@code blocked-redispatch-threshold-minutes} 决定，
     *       避免与人工处置抢跑）</li>
     *   <li>{@code deleted=0}</li>
     * </ul>
     * </p>
     *
     * <p><b>为什么用 {@code update_time} 而非 {@code context.blockedAt}</b>：{@code blockedAt} 是
     * {@code block()} 写进 JSONB 的自由文本，无法建索引；BLOCKED 行最后一次写入即 {@code block()}，
     * 二者等价（同 {@link #selectTimedOutAssigned} 的口径）。</p>
     *
     * <p>只返回 id 列表（减少传输），调用方拿 id 后从 Service 补读最新状态与 context 再判定，
     * 避免 TOCTOU。</p>
     *
     * @param cutoff BLOCKED 阈值截止时间（update_time &lt; cutoff 视为停滞）
     * @param limit  单次返回最多条数
     * @return 停滞 BLOCKED 子任务 ID 列表（按 update_time ASC）
     */
    List<Long> selectStaleBlockedSubTaskIds(@Param("cutoff") OffsetDateTime cutoff,
                                            @Param("limit") int limit);

    /** 物理删除某任务下全部子任务（含 DEAD_LETTER 死信行，仅供任务级联删除使用）。 */
    @Delete("DELETE FROM sub_task WHERE task_id = #{taskId}")
    int physicalDeleteByTaskId(@Param("taskId") Long taskId);

    /**
     * 重新拆解前物理清理**从未执行过**的 CANCELLED 旧草案（§6.100）。
     *
     * <p><b>为什么不用 {@link #physicalDeleteByTaskId}</b>：那个是 {@code DELETE ... WHERE task_id=?}
     * ——<b>无状态过滤</b>，安全性完全依赖调用方「先确认非 CANCELLED 计数为 0」这个前置。
     * 这是「规则存在 ≠ 全路径强制」：下一个人新增调用点忘了那句 count，就会把
     * `IN_PROGRESS` / `DONE` 的行连执行痕迹一起抹掉。过滤下沉到 SQL 后，
     * 这条约束对**任何**调用方都成立，不靠记性。</p>
     *
     * <p><b>为什么还要 {@code NOT EXISTS agent_execution_record}</b>：§6.100 的删除理由
     * 自述「该场景草案从未执行，无关联执行记录」——这是个**假设**，不是约束。
     * 子任务执行过再被取消（取消前已派发 / 已跑过一轮）时该假设不成立，
     * 此时删行会留下指向不存在子任务的事件与审查记录（`task_timeline` / `review_record`
     * 的 {@code sub_task_id} 是无外键的软引用，DB 不会拦）。故把假设写成 SQL 条件：
     * 有执行记录的 CANCELLED 行**保留**，调用方按「删除数 &lt; CANCELLED 数」记 WARN。</p>
     *
     * <p><b>代价（如实记录）</b>：保留的行使 §6.100 要解决的「幽灵依赖」在新一轮里仍可能残留，
     * 但那只影响新草案的依赖解析（可见、可重拆），而错删执行痕迹是**不可恢复**的。
     * 两者不对称，故选保留。</p>
     *
     * @return 实际删除行数；正常情况等于该任务的 CANCELLED 行数
     */
    @Delete("""
            DELETE FROM sub_task st
             WHERE st.task_id = #{taskId}
               AND st.status = 'CANCELLED'
               AND NOT EXISTS (SELECT 1 FROM agent_execution_record r WHERE r.sub_task_id = st.id)
            """)
    int physicalDeleteNeverExecutedCancelled(@Param("taskId") Long taskId);

}
