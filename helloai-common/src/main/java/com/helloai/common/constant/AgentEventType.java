package com.helloai.common.constant;

/**
 * Agent 事件类型（ADR-001 Run/Turn/Step 模型配套）。
 *
 * <p>事件分类（写 {@code agent_event.event_type}，snake_case）：
 * <ul>
 *   <li><b>Run 级</b>：{@link #RUN_CREATED} / {@link #RUN_COMPLETED}（一次需求完整执行）</li>
 *   <li><b>Task 级</b>：{@link #TASK_CREATED} / {@link #TASK_ASSIGNED}</li>
 *   <li><b>Turn 级</b>：{@link #AGENT_STARTED} / {@link #SKILL_RESOLVED} /
 *       {@link #CONTEXT_BUILT} / {@link #AGENT_COMPLETED}（一次 Agent 工作周期）</li>
 *   <li><b>Step 级</b>：{@link #TOOL_CALL_STARTED} / {@link #TOOL_CALL_COMPLETED}（Turn 内原子动作）</li>
 *   <li><b>Review 级</b>：{@link #REVIEW_STARTED} / {@link #REVIEW_APPROVED} /
 *       {@link #REVIEW_REJECTED} / {@link #REWORK_STARTED}</li>
 * </ul>
 * </p>
 *
 * <p>事件仅 write-only（append-only 轨迹），不参与任何业务决策（B2 埋点纪律）。</p>
 */
public enum AgentEventType {

    RUN_CREATED("run_created"),
    TASK_CREATED("task_created"),
    TASK_ASSIGNED("task_assigned"),
    AGENT_STARTED("agent_started"),
    SKILL_RESOLVED("skill_resolved"),
    TOOL_RESOLVED("tool_resolved"),
    ENVIRONMENT_RESOLVED("environment_resolved"),
    CONTEXT_BUILT("context_built"),
    TOOL_CALL_STARTED("tool_call_started"),
    TOOL_CALL_COMPLETED("tool_call_completed"),
    /** REF-8.2.3 上下文压缩（对齐 DSH `compaction-basic`）：本轮模型调用前发生剪枝/摘要的审计事实。 */
    CONTEXT_COMPACTED("context_compacted"),
    AGENT_COMPLETED("agent_completed"),
    /**
     * 结果回写（ExecutionResultHandler）：子任务执行结果提交事务中发出。
     * HRD-8 起与「turn 终态完成」{@link #AGENT_COMPLETED}（仅 RuntimeTurnExecutor 写）分开，
     * 不再重复写 AGENT_COMPLETED。恢复/对账消费约定：AGENT_COMPLETED 与 AGENT_RESULT_SUBMITTED
     * 都表示该轮已闭合（外部 Agent 无 RuntimeTurnExecutor，只会有本事件）。
     */
    AGENT_RESULT_SUBMITTED("agent_result_submitted"),
    REVIEW_STARTED("review_started"),
    REVIEW_REJECTED("review_rejected"),
    REWORK_STARTED("rework_started"),
    REVIEW_APPROVED("review_approved"),
    RUN_COMPLETED("run_completed");

    private final String code;

    AgentEventType(String code) {
        this.code = code;
    }

    /** 数据库存储值（snake_case 字符串）。 */
    public String code() {
        return code;
    }
}