package com.helloai.common.constant;

/**
 * 子任务人工介入标记（{@code sub_task.context.manualIntervention.reason}）的原因码。
 *
 * <p><b>为什么单独承载</b>：该原因码跨越「写入方」与「判定方」两个域——
 * 写入方在 agent 域（内部执行者自报阻塞工具 {@code internal_report_blocked}），
 * 判定方在 task 域的派发层（BLOCKED 自动重派巡检需据此区分「能力不足」与「真人工场景」）。
 * 若各自写字面量，任一处拼写漂移都会让判定<b>静默失效</b>（既不报错也不告警），
 * 故收敛到叶子域 {@code helloai-common} 作为唯一事实源（CODE_STYLE §5.6 公共常量）。</p>
 *
 * <p><b>与其它原因码的区别</b>：{@code no_candidate_long_wait} / {@code rework_budget} /
 * {@code dispatch_skip_execution_dense} / {@code fallback_skip_policy*} 均表示
 * 「自动链已穷尽手段，等人工拍板」；只有 {@link #EXECUTOR_REPORTED_BLOCKED} 表示
 * 「执行者自认无能力完成」——它仍有确定的平台处置动作（换执行者），故两者在
 * 自动重派判定中被区别对待。</p>
 */
public final class ManualInterventionReasons {

    private ManualInterventionReasons() {
    }

    /**
     * 内部执行者自报阻塞（能力不足）。
     *
     * <p>由 {@code InternalLlmExecutorTools#internalReportBlocked} 在落 {@code BLOCKED}
     * 之后写入；语义 = 「所需输入 / 原始附件不可得、需要本机环境而没有、验收证据拿不到」，
     * 即「当前执行者做不到」，而非「任务本身有缺陷」。</p>
     */
    public static final String EXECUTOR_REPORTED_BLOCKED = "executor_reported_blocked";

    // ══════════════════════════════════════════════════════════════
    //  阻塞来源（`sub_task.context.blockedSource`，`GT-5`）
    // ══════════════════════════════════════════════════════════════

    /**
     * 阻塞来源的 context 键。
     *
     * <p>写入：{@code SubTaskStateMachineServiceImpl#block}（唯一写点）。
     * 读取：{@code SubTaskBlockedAutoRedispatchTask}（据此决定要不要自动重派）。</p>
     */
    public static final String KEY_BLOCKED_SOURCE = "blockedSource";

    /** 执行方上报的阻塞（可能靠换人 / 重试缓解 ⇒ 值得自动重派）。 */
    public static final String BLOCKED_SOURCE_EXECUTOR = "executor";

    /**
     * 平台派发前判定的阻塞（配置缺项 / 环境不支持 ⇒ <b>不自动重派</b>）。
     *
     * <p><b>为什么要区分</b>（2026-11-27 实测依据）：git 开关没开时派发被 fail-close 拒，
     * 子任务留在 PENDING，孤儿巡检每 5 分钟拾起一次、每次都撞同一条错——单个探针任务
     * 在十几分钟内触发了 <b>32 次</b>孤儿巡检日志。配置不改，重派一万次结果都一样，
     * 只会烧掉重派预算、把日志刷满，而真正的动作是「人去改配置」。</p>
     */
    public static final String BLOCKED_SOURCE_PRECHECK = "precheck";
}
