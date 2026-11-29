package com.helloai.core.agent.runtime.git;

/**
 * 返工起点（`GT-11`）：新的执行者分支从哪儿拉出来。
 *
 * <p><b>为什么起点必须显式建模、不能默认「接着上次改」</b>：起点选错不会报错，只会让返工变成
 * 「在上次失败的基线上继续改」——于是同一处错误被保留、被叠加，而结果看起来像「agent 没修好」。
 * 两种起点的语义是互斥的：</p>
 *
 * <ul>
 *   <li>{@link #CONTINUE}：<b>活儿没干完</b>（租约超时 / agent 掉线）⇒ 上次的进展仍然有效，
 *       从 {@code a{n}} 的 HEAD 接着做，否则重跑一遍等于把已完成的半截活扔掉；</li>
 *   <li>{@link #FRESH}：<b>活儿干完了但不合格</b>（审核驳回）⇒ 那版实现整体被否，
 *       从任务基线 {@code helloai/t{taskId}} 重来，带着错误起点返工会把错误一起继承。</li>
 * </ul>
 *
 * <p>第三个情形——人裁定（{@code reworkFresh} / {@code redispatchDeadLetter}）——<b>没有默认值</b>，
 * 见 {@link StartPointPolicy}。</p>
 */
public enum StartFrom {

    /** 从该子任务上一次执行的分支 HEAD 接着做（未跑完的活儿）。 */
    CONTINUE,

    /** 从任务基线重新开始（这版实现被否，不继承）。 */
    FRESH
}
