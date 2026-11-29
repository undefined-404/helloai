package com.helloai.core.agent.runtime.git;

/**
 * 触发一次新执行的原因（`GT-11`）——起点策略的输入。
 *
 * <p><b>为什么用「原因」而不是用状态或布尔值</b>：返工入口有五个，但决定起点的只有「活儿干完了没有」。
 * 用原因做输入，映射表才能一眼核对（见 {@link StartPointPolicy}）；若传 {@code rework=true}
 * 之类的布尔，就必须在各调用点各自判断自己是哪一类，判断逻辑散开后再没人能回答
 * 「哪些路径会从失败的基线上继续」。</p>
 */
public enum StartTrigger {

    /** 租约超时：执行方没在期限内回报，活儿<b>没干完</b>。 */
    LEASE_TIMEOUT,

    /** agent 离线被回收：同上，<b>没干完</b>。 */
    AGENT_OFFLINE,

    /** 审核驳回：活儿干完了但<b>不合格</b>。 */
    REVIEW_REJECTED,

    /** 人裁定返工（{@code rework} / {@code reworkFresh}）——起点必须由人指定。 */
    MANUAL_REWORK,

    /** 死信重派（{@code redispatchDeadLetter}）——起点必须由人指定。 */
    MANUAL_REDISPATCH
}
