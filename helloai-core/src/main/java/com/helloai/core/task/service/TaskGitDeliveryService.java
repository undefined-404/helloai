package com.helloai.core.task.service;

import com.helloai.core.task.port.TaskGitDeliveryView;
import com.helloai.core.task.port.SubTaskGitDeliveryView;

/**
 * Git 交付面板聚合服务（`GT-15` / `B4-3` + `GT-16b`）：只读组装四区 + 人工验收写入口。
 *
 * <p>写入口只委托 {@link DeliveryStateService} 改 {@code delivery_state}，不触发 merge / publish。
 * <b>2026-12-15 状态收口调整</b>：任务收尾 {@code DONE} 以交付签收为前置——任务未签收时保持
 * {@code IN_PROGRESS} 并交出执行资源；人工通过验收把交付置 {@code HUMAN_ACCEPTED} 后，由本服务
 * 重放 {@code tryCloseTask} 收尾为 {@code DONE}。任务已 {@code DONE / CANCELLED} 时交付面板
 * 只读（修改类按钮隐藏、写端点 400）。</p>
 *
 * <p><b>三个方法都必须先过归属校验</b>：仅任务 {@code owner_id} 本人或持
 * {@code task:manage} 可调（{@code owner_id} 为空按「不归属任何人」处理，fail-close）。
 * 读端点返回的 {@code files[].diff} 是完整源码；写端点进的是吸收态（`HUMAN_ACCEPTED` /
 * `DELIVERY_BLOCKED`，只能改库恢复）。</p>
 */
public interface TaskGitDeliveryService {

    /** 读取任务级 Git 交付面板数据；不存在抛 400，非本人且无 {@code task:manage} 抛 403。 */
    TaskGitDeliveryView get(Long taskId);

    /**
     * 内部只读：最终报告生成/审查在无登录上下文的后台线程读取同一交付视图。
     *
     * <p>仅供 task/review 域的最终报告链使用，不经 HTTP 暴露；不做 owner 权限检查，
     * 因为调用方已由任务事件/服务端流程确认归属。任务不存在返回 null。</p>
     */
    TaskGitDeliveryView getForInternal(Long taskId);

    /**
     * FIX-1/FIX-2：读取单个子任务范围的 Git 交付面板。
     * 仅该子任务的 boundary/acceptance/review 参与组装；越权或不存在抛 400/403。
     */
    SubTaskGitDeliveryView getSubTask(Long subTaskId);

    /**
     * 人工通过验收：{@code moveTo(HUMAN_ACCEPTED)}，随后重放任务收尾判据（全部子任务终态时任务转 DONE）。
     *
     * <p>前置：归属 + 任务未处于终态（{@code DONE / CANCELLED} ⇒ 只读 400）+ 状态恰为
     * {@code READY_FOR_HUMAN} + 无未完成子任务，任一不符 400/403 且不落库。</p>
     */
    void accept(Long taskId);

    /**
     * 人工驳回：原因必填（空白 400 且不写库）→ {@code moveTo(DELIVERY_BLOCKED, "HUMAN_REJECTED")}。
     *
     * <p>前置与 {@link #accept(Long)} 相同：越权 / 越态都不会因「原因合法」而写入。</p>
     */
    void reject(Long taskId, String reason);

    /**
     * FIX-3：受控重跑/恢复当前交付。
     *
     * <p>只在 {@code DELIVERY_BLOCKED} 时开放；仅当最新一次 git 边界事件晚于阻断事件、
     * 状态为 PUBLISHED 且所有子任务终态时，恢复为 {@code READY_FOR_HUMAN}，
     * 不直接写 DONE，仍由人工签收。</p>
     */
    void rerun(Long taskId);
}
