package com.helloai.core.task.projection;

import com.helloai.core.task.entity.ConstraintRef;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.entity.Uncertainty;
import com.helloai.core.task.port.ConstraintRefDraft;
import com.helloai.core.task.port.ConstraintRefView;
import com.helloai.core.task.port.SubTaskDraft;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.UncertaintyView;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code task.entity.SubTask} ⇄ 只读视图（{@link SubTaskView}）/ 写入物料（{@link SubTaskDraft}）的映射（task 域侧）。
 *
 * <p><b>为什么集中一处</b>：与 {@link SubTaskSnapshotProjection} 同款模式 —— 该快照投影把「事件发布 + 只读查询」
 * 两份口径收敛到一处，本类把「视图投影 + 物料反投影」收敛到一处。RM9-b 拆分后视图投影有<b>三处</b>调用方
 * （只读查询簇 {@code SubTaskQueryService}、租约巡检簇 {@code SubTaskLeaseService#listReviewOrphanViews}、
 * 门面草稿写入 {@code SubTaskServiceImpl#saveDrafts}），集中一处可避免多份映射口径漂移。</p>
 *
 * <p><b>为什么必须独立成类（RM9-b 微调①）</b>：原两个映射方法是 {@code SubTaskServiceImpl} 的
 * {@code private static}；<b>Java 静态成员不可跨类继承</b>，新建的职责类无法复用，故随「主要调用方」
 * 外置为同域工具类（与 RM9-a「{@code parseInboxId} 随唯一调用方 {@code ack} 迁移」同族判据）。
 * 本类为<b>纯函数</b>（零状态、零依赖），不是 §9.2 所禁的「{@code FooHelper} 相互转发」。</p>
 *
 * <p><b>命名（命名整改）</b>：原名 {@code SubTaskProjectionMapper}。§17 将 {@code *Mapper} 保留给
 * MyBatis 持久化映射，本类与 DB 无关（纯内存投影），故去 {@code Mapper} 后缀并迁出 {@code service.impl}
 * （该包只应容纳 {@code *ServiceImpl}），置入 {@code task.projection}。</p>
 *
 * <p><b>映射纪律</b>：只做逐字段投影，<b>不做业务判定</b>；{@code uncertainties} 逐项投影、null 元素跳过，
 * 空值语义与调用方原状保持一致（入参 null 返回 null）。</p>
 */
public final class SubTaskProjection {

    private SubTaskProjection() {
    }

    /**
     * 实体 → 只读快照（提供方映射，消费方零映射）。
     * 入参 {@code null} 返回 {@code null}（保持调用方原空值语义）；{@code uncertainties} 逐项投影、null 元素跳过。
     */
    public static SubTaskView toView(SubTask st) {
        if (st == null) {
            return null;
        }
        List<UncertaintyView> uncertainties = st.getUncertainties() == null ? List.of()
                : st.getUncertainties().stream()
                        .filter(u -> u != null)
                        .map(u -> new UncertaintyView(u.getKind(), u.getNote(), u.getRef(), u.getBlockedBy(), u.getImpact()))
                        .toList();
        return new SubTaskView(st.getId(), st.getTaskId(), st.getStatus(), st.getAssignedAgentId(),
                st.getReworkCount(), st.getTitle(), st.getContent(), st.getDeliverable(),
                st.getAcceptance(), st.getAcceptanceKind(), st.getConstraints(), st.getContext(), uncertainties,
                st.dependsOnIdList(), st.getDeadline(), st.getPriority(), st.getIsContract(),
                st.getRequiredSkills(), st.getModuleId(), st.getScoreFactors(), st.getCompositeScore(),
                st.getScoreGrade(), st.getTimeoutCount(), st.getCreateTime(), st.getUpdateTime(),
                st.getDraftCode(), toConstraintRefViews(st.getConstraintRefs()));
    }

    /** 写入物料 → 实体（提供方内部映射，消费方零实体依赖）；{@code uncertainties} 逐项投影、null 元素跳过。 */
    public static SubTask toEntity(SubTaskDraft d) {
        SubTask st = new SubTask();
        st.setTaskId(d.taskId());
        st.setTitle(d.title());
        st.setContent(d.content());
        st.setDeliverable(d.deliverable());
        st.setAcceptance(d.acceptance());
        // TD-2：验收判据随草案落库；null 原样透传（DB 默认值 + CHECK 兜底 AUTOMATED）
        st.setAcceptanceKind(d.acceptanceKind());
        st.setPriority(d.priority());
        st.setIsContract(d.isContract());
        // TD-16d 位置身份：planner 侧算好后原样落库，落库侧不重算（两处各算一次必分叉）
        st.setDraftCode(d.draftCode());
        st.setRequiredSkills(d.requiredSkills());
        st.setConstraints(d.constraints());
        // G-037：类型化约束引用（Draft → 实体逐字段投影，null 透传——DB 默认空数组兜底）
        st.setConstraintRefs(toConstraintRefEntities(d.constraintRefs()));
        st.setStatus(d.status());
        st.setContext(d.context());
        st.setUncertainties(d.uncertainties() == null ? null : d.uncertainties().stream()
                .filter(u -> u != null)
                .map(u -> {
                    Uncertainty entity = new Uncertainty();
                    entity.setKind(u.kind());
                    entity.setNote(u.note());
                    // TD-11：`ref` 必须一起落库——`acceptancePreconditions` 存的是标签（U1/U2），
                    // 标签本身不落到 JSONB 里，核验侧就永远「解析不到引用 ⇒ 不豁免」，
                    // 等于把「fail-safe 保持严格」变成常态。发生（`LOG-20261025-016`）。
                    entity.setRef(u.ref());
                    // TD-13 S2：「这个缺口卡住哪几条草案」。纯 JSONB 键、零迁移；
                    // 归一化（越界 / 自引用 / 去重）已在落库侧完成，这里只做逐字段投影。
                    entity.setBlockedBy(u.blockedBy());
                    // SP-9：猜错代价——draft 侧紧凑构造器已归一为 MEDIUM，这里逐字段透传
                    entity.setImpact(u.impact());
                    return entity;
                })
                .toList());
        return st;
    }

    /** G-037：实体 → 视图投影（逐字段透传，null 元素跳过）。 */
    private static List<ConstraintRefView> toConstraintRefViews(List<ConstraintRef> refs) {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        List<ConstraintRefView> views = new ArrayList<>(refs.size());
        for (ConstraintRef r : refs) {
            if (r != null) {
                views.add(new ConstraintRefView(r.getKind(), r.getRef(), r.getScope()));
            }
        }
        return views;
    }

    /** G-037：写入物料 → 实体（逐字段透传，null 元素跳过）。 */
    private static List<ConstraintRef> toConstraintRefEntities(List<ConstraintRefDraft> refs) {
        if (refs == null || refs.isEmpty()) {
            return null;
        }
        List<ConstraintRef> entities = new ArrayList<>(refs.size());
        for (ConstraintRefDraft r : refs) {
            if (r != null) {
                entities.add(new ConstraintRef(r.kind(), r.ref(), r.scope()));
            }
        }
        return entities;
    }
}
