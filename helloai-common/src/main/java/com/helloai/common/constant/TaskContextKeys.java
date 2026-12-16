package com.helloai.common.constant;

/**
 * {@code task.context} 的**跨域**键常量。
 *
 * <p>只放写入方与读取方分属不同 core 域、且反向依赖会被架构守卫拦截的键。
 * planner 域内部的键仍收口在 {@code com.helloai.core.planner.policy.TaskContextKeys}；
 * 后者对需求 / Plan / PlanCheck 快照的常量直接转发本类，避免把一处约定拆成两份。</p>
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

    /**
     * 需求包快照（`RT-2`）：`task.context` 的终稿需求包副本，planner 拆解与
     * `RequirementSpec` 派生共用；task 域（派生继承 / ProgressLedger）只需按键名读取。
     */
    public static final String REQUIREMENT_PACKAGE = "requirementPackage";

    /** 需求规格快照（`RT-2`）：带稳定 ID 的 `RequirementSpec` JSON；派生任务继承原始需求 ID。 */
    public static final String REQUIREMENT_SPEC = "requirementSpec";

    /** Plan 快照（`RT-5`）：`PlanSnapshot` JSON；派生 / ProgressLedger 只读其版本与证据摘要。 */
    public static final String CHANGE_PLAN = "changePlan";

    /**
     * PlanCheck 确认结论快照（`RT-9`）：结构同 `DraftGateChecker.payload`，确认时从待转正草案
     * 的 `gateFindings` 汇总；派生任务据此继承原始检查结论。不是门禁输入，也不替代当前 findings。
     */
    public static final String PLAN_CHECK = "planCheck";

    private TaskContextKeys() {
    }
}
