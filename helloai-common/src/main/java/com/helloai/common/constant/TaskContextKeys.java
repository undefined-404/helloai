package com.helloai.common.constant;

/**
 * {@code task.context} 的**跨域**键常量。
 *
 * <p>只放写入方与读取方分属不同 core 域、且反向依赖会被架构守卫拦截的键（当前仅
 * {@link #REVIEW_FOCUS}：planner 域写、review 域读）。planner 域内部的键仍收口在
 * {@code com.helloai.core.planner.policy.TaskContextKeys}，避免把一处约定拆成两份。</p>
 */
public final class TaskContextKeys {

    /**
     * 计划级审查焦点（`SP-3`，Map 数组）：{@code condition} / {@code expectedBehavior} /
     * {@code draftRef}（真实草案 code）。
     *
     * <p>写入：拆解成功后由 planner 域把模型给的 1-based 序号映射成草案 code 落库。
     * 读取：review 域的 reviewer 提示词装配按 {@code draftRef} 命中当前草案后注入。
     * 缺键 = 未产出，渲染占位，不报错。</p>
     */
    public static final String REVIEW_FOCUS = "reviewFocus";

    /**
     * 交付证据包（`GT-15` / `B4-1`）：跨 agent / task / review 域读写的固定键。
     *
     * <p>写入方 {@code GitBoundarySyncService}（agent 域，经任务锁内一次覆盖写）、
     * 读取方 C-2 交付面板聚合端点（task 域）。</p>
     */
    public static final String GIT_DELIVERY = "gitDelivery";

    private TaskContextKeys() {
    }
}
