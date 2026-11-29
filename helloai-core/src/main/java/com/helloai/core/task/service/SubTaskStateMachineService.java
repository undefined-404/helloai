package com.helloai.core.task.service;

import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.task.entity.SubTask;
import java.util.Map;
import java.util.Set;

/**
 * 子任务<b>状态迁移唯一入口</b>契约（RM9-b 从 {@link SubTaskService} 实现类拆出的状态机簇）。
 *
 * <p>实现见 {@code com.helloai.core.task.service.impl.SubTaskStateMachineServiceImpl}。
 * 全部 {@code sub_task.status} 写入（含跨类调用与 SQL 级原子写）均须经本契约。
 * 按 {@code HelloAI_CODE_STYLE.md §8.1} 组织。</p>
 */
public interface SubTaskStateMachineService {

    void changeStatus(Long subTaskId, SubTaskStatus newStatus, Long agentId);

    void changeStatus(Long subTaskId, SubTaskStatus newStatus, Long agentId, Map<String, Object> contextPatch);

    void claim(Long subTaskId, Long agentId);

    void start(Long subTaskId);

    void submit(Long subTaskId);

    void pause(Long subTaskId);

    void resume(Long subTaskId);

    void cancel(Long subTaskId);

    boolean claimAtomic(Long subTaskId, Long agentId);

    boolean reclaimToPending(SubTask subTask);

    void assignNext(Long agentId, Long subTaskId);

    SubTask resetToPendingForDispatch(Long subTaskId, Set<SubTaskStatus> allowedStatuses);

    void reassign(Long subTaskId, Long newAgentId);

    void block(Long subTaskId);

    void block(Long subTaskId, String reason, Long reporterAgentId);

    /**
     * 标记阻塞并**显式声明来源**（`GT-5`）。
     *
     * <p>来源决定自动重派巡检是否跳过它：{@code precheck}（平台派发前判定，配置不改结果恒定）
     * ⇒ 永不自动重派；{@code executor}（执行者自报）⇒ 值得换人重试；{@code null} ⇒ 不写该键，
     * 读侧按非 precheck 处理（与 `GT-5` 之前一致）。</p>
     *
     * <p><b>为什么必须显式传而不能推导</b>：{@code reporterAgentId=null} 同时覆盖了
     * 「人工经 API 标记」「超时任务标记」「平台派发前置判定」三种情形，用 null 推导会把前两种
     * 也标成 precheck，让它们永久失去自动重派机会。</p>
     */
    void block(Long subTaskId, String reason, Long reporterAgentId, String blockedSource);

    void complete(Long subTaskId);

    boolean rework(Long subTaskId, Long reworkAgentId);

    /**
     * 返工（带触发原因与显式起点，`GT-11`）。
     *
     * <p>起点策略的输入是「为什么又要跑一次」而不是「rework 被调了」：自动核验驳回
     * （活儿干完但不合格）应当从任务基线重来，租约超时（活儿没干完）应当在上一版上接着做。
     * 在实现里靠间接证据推断，判错时<b>不报错</b>，只表现为「返工了但毛病还在」。
     * 映射表唯一实现是 {@code StartPointPolicy}。</p>
     *
     * @param trigger  触发原因；决定起点映射
     * @param explicit 人裁定时的显式起点（{@code MANUAL_REWORK} / {@code MANUAL_REDISPATCH}
     *                 无默认值，必须给）；机器触发传 {@code null}
     */
    boolean rework(Long subTaskId, Long reworkAgentId,
                   com.helloai.core.agent.runtime.git.StartTrigger trigger,
                   com.helloai.core.agent.runtime.git.StartFrom explicit);

    void reworkFresh(Long subTaskId, Long reworkAgentId);

    /**
     * 人工驳回重置（带显式起点，`GT-11`）。
     *
     * @param startFrom {@code FRESH} = 从任务基线重来；{@code CONTINUE} = 在上一版上接着改
     */
    void reworkFresh(Long subTaskId, Long reworkAgentId,
                     com.helloai.core.agent.runtime.git.StartFrom startFrom);

    void markManualIntervention(Long subTaskId, String reason, Map<String, Object> extra);

    void clearManualIntervention(Long subTaskId);

}
