package com.helloai.common.constant;

import java.util.Set;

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

    /**
     * reviewer 判定通过，但平台对同一提交复跑验收命令失败（`GT-6②`）。
     *
     * <p>语义 = 「模型结论与确定性证据冲突」：不自动返工（避免用一条失败命令消耗返工预算），
     * 停 REVIEW 转人工裁决。与 {@code reviewer_score_inconsistent} 同族，区别是冲突源是
     * 平台实测而非评分区间。</p>
     */
    public static final String REVIEW_VERIFICATION_FAILED = "review_verification_failed";

    /**
     * reviewer 判定通过，但平台规范命中检查发现提交含敏感文件或构建产物（`GT-6②` 第三问）。
     *
     * <p>与 {@link #REVIEW_VERIFICATION_FAILED} 分开：前者是「验收命令跑失败」（代码行为问题），
     * 后者是「提交内容越过规范禁区」（交付卫生问题）。处置同为停 REVIEW 转人工，但原因不同、
     * 可独立统计——合成一个码会让「该补测试」与「该删密钥」混成一类。</p>
     */
    public static final String REVIEW_SPEC_VIOLATION = "review_spec_violation";

    // ══════════════════════════════════════════════════════════════
    //  git 边界收口失败（`GT-8`/`GT-12`）
    // ══════════════════════════════════════════════════════════════

    /**
     * 审核已通过，但合并 / 验收 / 发布未完成。
     *
     * <p><b>语义</b>：审核结论（DONE）成立，但「交付已发布到远端」不成立——合并失败、
     * 合并后验收未过、验收机环境不满足、工作区前进受阻或单向发布失败。写入方是
     * {@code GitBoundarySyncService}（人工与自动两个审核入口共用）。</p>
     *
     * <p><b>为什么纳入自动收尾闸门</b>：这些标记存在时子任务仍可为 DONE（审核结论不因
     * 搬运失败回滚），若任务照常自动收尾，"任务 DONE" 会被读成「产出已发布到远端」——
     * 真机上出现过「任务 DONE、最终报告已生成，而远端任务分支不含该提交」。
     * 故 {@code TaskLifecycleServiceImpl#tryCloseTask} 对它们 fail-close，等人工处置。</p>
     */
    public static final String GIT_MERGE_FAILED = "git_merge_failed";
    public static final String GIT_PUBLISH_FAILED = "git_publish_failed";
    public static final String GIT_WORKSPACE_ADVANCE_BLOCKED = "git_workspace_advance_blocked";
    public static final String GIT_ACCEPTANCE_FAILED = "git_acceptance_failed";
    public static final String GIT_ACCEPTANCE_ENV_UNAVAILABLE = "git_acceptance_env_unavailable";

    /**
     * 代码类子任务未声明可执行的验收命令 ⇒ 合并成功但拒绝发布（`GT-13①`，`D4`）。
     *
     * <p><b>为什么要独立一个码</b>：它不是「验收不通过」（命令根本没跑），也不是
     * 「环境不可用」（平台没缺任何东西）——处置动作是<b>补声明</b>，与改代码 / 修镜像都不同。
     * 与 {@link #GIT_ACCEPTANCE_ENV_UNAVAILABLE} 合并会让「没写测试」被当成基础设施问题，
     * 于是每次都在查镜像而不补验收。</p>
     */
    public static final String GIT_ACCEPTANCE_NOT_DECLARED = "git_acceptance_not_declared";

    /**
     * 三 sha 交付闸门拦截：验证过的 sha / 审核过的提交 / 待发布 tip 对不上（`GT-13②`）。
     *
     * <p><b>与 {@link #GIT_ACCEPTANCE_FAILED} 分开</b>：那条是「命令跑了但没过」，这条是
     * 「过没过不知道，但可以确定<b>要发布的东西不是验过的那个</b>」（并发推进 / 审核提交缺失）。
     * 处置动作是先查任务分支上多了谁的提交，不是改代码。</p>
     */
    public static final String GIT_DELIVERY_MISMATCH = "git_delivery_mismatch";

    /** 未收口的 git 交付原因集合：命中任一项时任务不得自动收尾。 */
    public static final Set<String> UNSETTLED_GIT_DELIVERY = Set.of(
            GIT_MERGE_FAILED,
            GIT_PUBLISH_FAILED,
            GIT_WORKSPACE_ADVANCE_BLOCKED,
            GIT_ACCEPTANCE_FAILED,
            GIT_ACCEPTANCE_ENV_UNAVAILABLE,
            GIT_ACCEPTANCE_NOT_DECLARED,
            GIT_DELIVERY_MISMATCH);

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
