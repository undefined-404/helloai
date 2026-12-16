package com.helloai.core.task.port;

import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.FinalReportStatus;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskStatus;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 顶层任务只读快照（task 域对外契约，RM5 批 4）。
 *
 * <p><b>归属判据（CODE_STYLE §7.2 情形②）</b>：消费方 review 域（下标 1）【高于】提供方
 * task 域（下标 2），故读契约落【提供方】{@code task.port}；消费方 {@code review → task.port}
 * 属顺向合法，从此不再 import {@code task.entity.Task}。</p>
 *
 * <p><b>字段只纳入消费方实际读取项</b>（review 域实测）：{@code id} / {@code title} /
 * {@code description} / {@code finalReport} / {@code finalReportStatus} /
 * {@code finalReportAgentId} / {@code finalReportTime} / {@code agentPolicy}。</p>
 *
 * <p><b>`TD-1` 增列</b>：{@code taskArchetype} —— 唯一消费方是 planner 拆解（`TD-3` 按 archetype
 * 取用拆分维度块）。review 域不读，故不纳入兼容构造。</p>
 */
public record TaskView(
        Long id,
        String title,
        String description,
        String finalReport,
        FinalReportStatus finalReportStatus,
        Long finalReportAgentId,
        OffsetDateTime finalReportTime,
        Map<String, Object> agentPolicy,
        TaskStatus status,
        Integer slaMinutes,
        String priority,
        Map<String, Object> context,
        List<String> requiredSkills,
        OffsetDateTime createTime,
        OffsetDateTime updateTime,
        TaskArchetype taskArchetype,
        /** 派生层级（`ADR-008`）：根 0，全局 ≤2；派生入口按它判深度。 */
        Integer depth,
        /** 根链 id（根任务 = 自身 id）。 */
        Long rootTaskId,
        /** 交付状态轴（`GT-15` / `B4-1`）：文档任务恒 NOT_REQUIRED。 */
        DeliveryState deliveryState,
        /** ADR-008 派生血缘：草案期派生父任务 / 执行期派生父 SubTask。 */
        Long parentTaskId,
        Long parentSubTaskId,
        /** ADR-008 派生原因（PLAN / RESTRUCTURE）与轮次；ProgressLedger 投影用。 */
        String derivationReason,
        Integer derivationRound
) {

    /** 兼容构造：`RT-9` 之前的调用方按 19 个字段构造，派生元数据补 null。 */
    public TaskView(Long id, String title, String description, String finalReport,
                    FinalReportStatus finalReportStatus, Long finalReportAgentId,
                    OffsetDateTime finalReportTime, Map<String, Object> agentPolicy,
                    TaskStatus status, Integer slaMinutes, String priority, Map<String, Object> context,
                    List<String> requiredSkills, OffsetDateTime createTime, OffsetDateTime updateTime,
                    TaskArchetype taskArchetype, Integer depth, Long rootTaskId, DeliveryState deliveryState) {
        this(id, title, description, finalReport, finalReportStatus, finalReportAgentId,
                finalReportTime, agentPolicy, status, slaMinutes, priority, context,
                requiredSkills, createTime, updateTime, taskArchetype, depth, rootTaskId,
                deliveryState, null, null, null, null);
    }

    /** 兼容构造：不含 planner 侧扩展字段（review 场景）。 */
    public TaskView(Long id, String title, String description, String finalReport,
                    FinalReportStatus finalReportStatus, Long finalReportAgentId,
                    OffsetDateTime finalReportTime, Map<String, Object> agentPolicy) {
        this(id, title, description, finalReport, finalReportStatus, finalReportAgentId,
                finalReportTime, agentPolicy, null, null, null, null, null, null, null, null, null, null, null);
    }

    /** 兼容构造：不含派生层级字段（存量调用方按 16 个字段构造）。 */
    public TaskView(Long id, String title, String description, String finalReport,
                    FinalReportStatus finalReportStatus, Long finalReportAgentId,
                    OffsetDateTime finalReportTime, Map<String, Object> agentPolicy,
                    TaskStatus status, Integer slaMinutes, String priority, Map<String, Object> context,
                    List<String> requiredSkills, OffsetDateTime createTime, OffsetDateTime updateTime,
                    TaskArchetype taskArchetype) {
        this(id, title, description, finalReport, finalReportStatus, finalReportAgentId,
                finalReportTime, agentPolicy, status, slaMinutes, priority, context, requiredSkills,
                createTime, updateTime, taskArchetype, null, null, null);
    }

    /** 兼容构造：不含交付状态字段（存量调用方按 18 个字段构造）。 */
    public TaskView(Long id, String title, String description, String finalReport,
                    FinalReportStatus finalReportStatus, Long finalReportAgentId,
                    OffsetDateTime finalReportTime, Map<String, Object> agentPolicy,
                    TaskStatus status, Integer slaMinutes, String priority, Map<String, Object> context,
                    List<String> requiredSkills, OffsetDateTime createTime, OffsetDateTime updateTime,
                    TaskArchetype taskArchetype, Integer depth, Long rootTaskId) {
        this(id, title, description, finalReport, finalReportStatus, finalReportAgentId,
                finalReportTime, agentPolicy, status, slaMinutes, priority, context, requiredSkills,
                createTime, updateTime, taskArchetype, depth, rootTaskId, null);
    }
}
