package com.helloai.common.constant;

/**
 * 任务交付状态（`GT-15` / `B4-1`，与 {@link TaskStatus} 正交）。
 *
 * <p><b>为什么单开一轴而不是扩展 {@code TaskStatus}</b>：任务主状态表达「调度到哪了」，
 * 交付状态表达「代码从准备到可验收到哪了」。合并会让排队 / 阻塞 / 审核等语义互斥，
 * 例如交付被拦（{@code DELIVERY_BLOCKED}）时任务必须留在原主状态等人工处置，
 * 不能把阻塞写成任务状态。排队仍由 {@link TaskStatus#QUEUED} 表达，本枚举不重复表达排队。</p>
 *
 * <p><b>B4-1 过渡期实序</b>：{@code PREPARING → EXECUTING → REVIEWING → INTEGRATING →
 * VERIFYING → READY_FOR_HUMAN}（现有链路是「先审后合、合完再验」，与设计图「合前验」
 * 的长期顺序不同；本批不伪造中间状态，顺序回归留待 `B4-2` 候选集成）。</p>
 *
 * <p>持久化按枚举名写入 {@code task.delivery_state}，数据库 CHECK 约束冻结九值。</p>
 */
public enum DeliveryState {
    /** 无仓库 / 无需交付（文档类）；存量占位不代表该任务无需交付。 */
    NOT_REQUIRED,
    /** 有仓库，准备项目工作区 / 仓库登记。 */
    PREPARING,
    /** 持有工作区租约，执行子任务中。 */
    EXECUTING,
    /** 子任务已提交，核验 / 审核中。 */
    REVIEWING,
    /** 审核通过后合并执行者分支到任务分支。 */
    INTEGRATING,
    /** 合并完成，运行结构化验收与三 sha 断言。 */
    VERIFYING,
    /** 已发布，等待人工验收。 */
    READY_FOR_HUMAN,
    /** 人工验收通过（吸收态）。 */
    HUMAN_ACCEPTED,
    /** 交付链路阻塞，需人工处置（B4-1 中为吸收态）。 */
    DELIVERY_BLOCKED
}
