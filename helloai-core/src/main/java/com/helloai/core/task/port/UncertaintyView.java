package com.helloai.core.task.port;

import com.helloai.common.constant.UncertaintyImpact;

import java.util.List;

/**
 * 不确定项只读快照（task 域对外契约，RM5 批 4）。
 *
 * <p><b>归属判据（CODE_STYLE §7.2 情形②）</b>：消费方 review 域（依赖链下标 1）【高于】
 * 提供方 task 域（下标 2），故读契约落【提供方】{@code task.port}；
 * 消费方 {@code review → task.port} 为顺向合法，从此不再 import {@code task.entity.Uncertainty}。</p>
 *
 * <p><b>字段只纳入消费方实际读取项</b>：review 侧渲染 {@code [kind] note}；
 * 不携带 {@code Uncertainty.KIND_*} 常量依赖（消费方零常量 import）。</p>
 *
 * <p><b>`TD-11` 增列 {@code ref}</b>：核验侧要按 {@code context.acceptancePreconditions}
 * 里的标签（{@code U1}/{@code U2}）定位到具体缺口原文，才能把「这条验收卡在哪」写进驳回理由。
 * 与 {@code UncertaintyDraft#ref()} / {@code Uncertainty#ref} 同名同形。</p>
 *
 * <p><b>`TD-13 S2` 增列 {@code blockedBy}</b>：只读消费方（review 记录 / 任务详情页）要能展示
 * 「这个缺口卡住哪几条草案」。与 {@code UncertaintyDraft#blockedBy()} / {@code Uncertainty#blockedBy}
 * 同名同形；存量行为 {@code null}（= 未申报影响面，与「申报为空数组」语义不同）。</p>
 *
 * <p><b>`SP-9` 增列 {@code impact}</b>：猜错该缺口的代价（`LOW` / `MEDIUM` / `HIGH`，缺省 `MEDIUM`）。
 * 确认页与 review 侧只读展示；存量行缺键由本 record 紧凑构造器归一为 `MEDIUM`。</p>
 */
public record UncertaintyView(
        String kind,
        String note,
        /** 缺口引用标签（`TD-11`，形如 {@code U1}；存量行可能为 {@code null}）。 */
        String ref,
        /** 该缺口卡住本批哪几条草案（`TD-13 S2`，1-based 草案序号；存量行可能为 {@code null}）。 */
        List<Integer> blockedBy,
        /** 猜错该缺口的代价（`SP-9`：`LOW` / `MEDIUM` / `HIGH`，缺省 `MEDIUM`）。 */
        String impact
) {

    public UncertaintyView {
        impact = UncertaintyImpact.normalize(impact);
    }

    /** 兼容构造：`TD-11` 之前的读取方与测试沿用（无 ref、无 blockedBy；impact 缺省 MEDIUM）。 */
    public UncertaintyView(String kind, String note) {
        this(kind, note, null, null, null);
    }

    /** 兼容构造：`TD-13 S2` 之前的读取方与测试沿用（无 blockedBy；impact 缺省 MEDIUM）。 */
    public UncertaintyView(String kind, String note, String ref) {
        this(kind, note, ref, null, null);
    }

    /** 兼容构造：`SP-9` 之前的读取方与测试沿用（impact 缺省 MEDIUM）。 */
    public UncertaintyView(String kind, String note, String ref, List<Integer> blockedBy) {
        this(kind, note, ref, blockedBy, null);
    }
}
