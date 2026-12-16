package com.helloai.core.task.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.common.config.WorkspaceLeaseProperties;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.agent.runtime.workspace.WorkspaceLease;
import com.helloai.core.agent.runtime.workspace.WorkspaceLeaseService;
import com.helloai.core.agent.runtime.workspace.WorkspaceProvisioner;
import com.helloai.core.shared.event.WorkspaceQueueResumeEvent;
import com.helloai.core.shared.util.CurrentUser;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.mapper.TaskMapper;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.service.DeliveryStateService;
import com.helloai.core.task.service.SubTaskDispatchService;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import com.helloai.core.task.service.TaskWorkspaceQueueService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

/**
 * {@link TaskWorkspaceQueueService} 实现（`GT-14-C`）。
 *
 * <p><b>状态转移只有三处写点</b>（都在本类，避免第二个地方各自解释「什么时候排队」）：</p>
 * <ol>
 *   <li>准入抢租约失败 ⇒ 本服务在同一事务内置 {@code QUEUED}；</li>
 *   <li>巡检 / 终态释放后接续 ⇒ {@code QUEUED → IN_PROGRESS}；</li>
 *   <li>人工释放只动租约，不动任务状态（任务仍由持有者链路走向终态）。</li>
 * </ol>
 *
 * <p><b>接续的安全前提是「无有效租约」</b>，不是「无 IN_PROGRESS 任务」：租约才是执行权的
 * 唯一事实源（D2）。TTL 到期 / 进程退出 / 人工释放都通过软删租约把工作区交出去；
 * 此时即使旧任务行仍是 {@code IN_PROGRESS}，它也已失去执行权，不应阻塞队列。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskWorkspaceQueueServiceImpl implements TaskWorkspaceQueueService {

    /** 巡检单轮最多接续的 workspace 数（防单轮派发风暴）。 */
    private static final int RECONCILE_WORKSPACE_CAP = 50;

    private final TaskMapper taskMapper;
    private final TaskService taskService;
    private final TaskTimelineService taskTimelineService;
    private final SubTaskService subTaskService;
    private final SubTaskDispatchService subTaskDispatchService;
    private final WorkspaceLeaseService workspaceLeaseService;
    private final WorkspaceProvisioner workspaceProvisioner;
    private final WorkspaceLeaseProperties leaseProperties;
    private final PlatformTransactionManager transactionManager;
    private final ApplicationEventPublisher eventPublisher;
    private final DeliveryStateService deliveryStateService;

    /**
     * 「租约 + 任务状态 + 时间线」段的事务边界（P1-2）。
     *
     * <p>不整体标注 {@code @Transactional}：{@link #reconcile(int)} 是批处理，整轮一个事务
     * 会让单点失败回滚全部 workspace；接续 / 释放又是同类内部调用，拆方法会绕过 AOP 代理。
     * 模板把边界写在调用点，与 {@code PlannerDecomposeAsyncServiceImpl} 同构。</p>
     */
    private TransactionTemplate transactionTemplate;

    @PostConstruct
    void initTransactionTemplate() {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** 取事务模板，未初始化时就地构造（直接 new 的单元测试没有生命周期回调）。 */
    private TransactionTemplate txTemplate() {
        TransactionTemplate template = this.transactionTemplate;
        if (template == null) {
            template = new TransactionTemplate(transactionManager);
            this.transactionTemplate = template;
        }
        return template;
    }

    @Override
    public boolean admitAndAdvance(Long taskId, String trigger) {
        Task task = taskId == null ? null : taskMapper.selectById(taskId);
        if (task == null) {
            // 任务行读不到时不制造第二套失败语义：交给后续链路按「任务不存在」处理
            return true;
        }
        // 建档/校正绑定：workspaceId 非空也要走一遍——历史错绑（先选 A 项目、后确认 B 仓库）
        // 需要在这里改绑，不能因为「已有 workspace」就跳过；无 workspaceAuto 标记的任务直接返回。
        ensureWorkspaceBinding(task);
        Boolean admitted = txTemplate().execute(status -> {
            Task current = taskMapper.selectById(taskId);
            if (current == null) {
                return true;
            }
            TaskStatus expect = current.getStatus();
            if (expect == TaskStatus.DONE || expect == TaskStatus.CANCELLED) {
                // 入口已校验 AWAITING_PLAN_CONFIRM，走到这里只可能是并发取消：不得把终态任务复活
                throw new BizException(400, "任务已处于终态，无法确认草案: taskId=" + taskId
                        + ", status=" + expect);
            }
            boolean held = true;
            if (current.getWorkspaceId() != null) {
                held = workspaceLeaseService.acquire(current.getWorkspaceId(), taskId);
                if (!held) {
                    WorkspaceLease holder =
                            workspaceLeaseService.findActiveByWorkspace(current.getWorkspaceId());
                    log.info("工作区租约被占用，任务将排队: taskId={}, workspaceId={}, holderTaskId={}",
                            taskId, current.getWorkspaceId(),
                            holder != null ? holder.getTaskId() : null);
                }
            }
            TaskStatus target = held ? TaskStatus.IN_PROGRESS : TaskStatus.QUEUED;
            if (expect != target && !taskService.casStatus(taskId, expect, target)) {
                // 状态被并发改过（例如同时点了取消）：CAS 0 行 ⇒ 抛异常回滚刚抢到的租约
                throw new BizException(400, "任务状态在确认过程中被并发修改，请刷新后重试: taskId="
                        + taskId + ", expect=" + expect + ", target=" + target);
            }
            if (!held) {
                taskTimelineService.recordEvent(taskId, null,
                        TimelineEventCode.TASK_WORKSPACE_QUEUED.code(), AgentRole.SYSTEM, null,
                        Map.of("workspaceId", current.getWorkspaceId(), "trigger", trigger));
            } else {
                moveDeliveryStateQuietly(taskId, DeliveryState.EXECUTING, "workspace_lease_acquired");
            }
            return held;
        });
        return Boolean.TRUE.equals(admitted);
    }

    @Override
    public void onTaskTerminal(Long taskId) {
        if (taskId == null) {
            return;
        }
        try {
            releaseExecution(taskId, "task_terminal:" + statusNameOf(taskId),
                    "task_terminal", "task_terminal");
        } catch (Exception e) {
            // 释放失败由巡检（TTL / 终态补偿）兜底；不能让事件线程把异常抛回发布方
            log.warn("任务终态释放工作区租约失败（巡检兜底）: taskId={}, err={}", taskId, e.getMessage());
        }
    }

    @Override
    public void onAwaitingHumanAcceptance(Long taskId) {
        if (taskId == null) {
            return;
        }
        try {
            releaseExecution(taskId, "awaiting_human_acceptance",
                    "awaiting_human_acceptance", "awaiting_human_acceptance");
        } catch (Exception e) {
            log.warn("交付待签收释放工作区租约失败（巡检兜底）: taskId={}, err={}", taskId, e.getMessage());
        }
    }

    /**
     * 交出任务持有的工作区租约并接续同 workspace 的排队任务。
     *
     * @param releaseReason  写入租约软删记录的释放原因
     * @param timelineReason 写入时间线 {@code TASK_WORKSPACE_LEASE_RELEASED} 的 reason
     * @param trigger        接续排队任务的触发来源
     */
    private void releaseExecution(Long taskId, String releaseReason, String timelineReason, String trigger) {
        Long workspaceId = txTemplate().execute(status -> {
            WorkspaceLease lease = workspaceLeaseService.findActiveByTask(taskId);
            if (lease == null) {
                return workspaceOf(taskId);
            }
            workspaceLeaseService.release(lease.getId(), releaseReason);
            taskTimelineService.recordEvent(taskId, null,
                    TimelineEventCode.TASK_WORKSPACE_LEASE_RELEASED.code(), AgentRole.SYSTEM, null,
                    Map.of("workspaceId", lease.getWorkspaceId(), "reason", timelineReason));
            log.info("任务交出工作区租约: taskId={}, workspaceId={}, reason={}",
                    taskId, lease.getWorkspaceId(), timelineReason);
            return lease.getWorkspaceId();
        });
        if (workspaceId != null) {
            resumeNext(workspaceId, trigger);
        }
    }

    @Override
    public void releaseManually(Long taskId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BizException(400, "人工释放工作区租约必须填写 release_reason（D2：不可静默让位）");
        }
        String trimmed = reason.trim();
        Long workspaceId = txTemplate().execute(status -> {
            Task task = taskId == null ? null : taskMapper.selectById(taskId);
            if (task == null) {
                throw new BizException(400, "任务不存在: " + taskId);
            }
            if (!canReleaseTask(task)) {
                throw new BizException(403, "无权释放该任务的工作区租约: taskId=" + taskId);
            }
            WorkspaceLease lease = workspaceLeaseService.findActiveByTask(taskId);
            if (lease == null) {
                throw new BizException(400, "任务未持有工作区租约: taskId=" + taskId);
            }
            workspaceLeaseService.release(lease.getId(),
                    trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed);
            taskTimelineService.recordEvent(taskId, null,
                    TimelineEventCode.TASK_WORKSPACE_LEASE_RELEASED.code(), AgentRole.SYSTEM, null,
                    Map.of("workspaceId", lease.getWorkspaceId(), "reason", "manual", "note", trimmed));
            if (task.getStatus() != TaskStatus.DONE && task.getStatus() != TaskStatus.CANCELLED) {
                // 人工释放只交出执行权，不替操作者停任务；两者并存会同时在同一个检出里改代码
                log.warn("人工释放租约时任务仍非终态（执行权已交出，旧任务若仍在跑会与新持有者并发）: "
                        + "taskId={}, status={}", taskId, task.getStatus());
            }
            return lease.getWorkspaceId();
        });
        resumeNext(workspaceId, "manual_release");
    }

    @Override
    public QueuePosition queuePosition(Long taskId) {
        Task task = taskId == null ? null : taskMapper.selectById(taskId);
        if (task == null) {
            throw new BizException(400, "任务不存在: " + taskId);
        }
        Long workspaceId = task.getWorkspaceId();
        if (workspaceId == null
                || (task.getStatus() != TaskStatus.QUEUED && task.getStatus() != TaskStatus.IN_PROGRESS)) {
            return new QueuePosition(taskId, task.getStatus(), workspaceId, 0, 0);
        }
        List<Task> queue = taskMapper.selectWorkspaceQueue(workspaceId);
        int position = 0;
        for (int i = 0; i < queue.size(); i++) {
            if (taskId.equals(queue.get(i).getId())) {
                position = i + 1;
                break;
            }
        }
        return new QueuePosition(taskId, task.getStatus(), workspaceId, position, queue.size());
    }

    @Override
    public ReconcileReport reconcile(int limit) {
        int cap = limit <= 0 ? leaseProperties.getBatchLimit() : limit;
        int expired = workspaceLeaseService.expireStale();
        int released = 0;
        int renewed = 0;
        for (WorkspaceLease lease : workspaceLeaseService.listActive(cap)) {
            Task task = taskMapper.selectById(lease.getTaskId());
            if (task == null || task.getStatus() == TaskStatus.DONE
                    || task.getStatus() == TaskStatus.CANCELLED) {
                String reason = task == null ? "task_deleted"
                        : "task_terminal:" + task.getStatus().name().toLowerCase();
                if (workspaceLeaseService.release(lease.getId(), reason)) {
                    released++;
                    log.info("补偿释放工作区租约: workspaceId={}, taskId={}, reason={}",
                            lease.getWorkspaceId(), lease.getTaskId(), reason);
                }
                continue;
            }
            if (task.getStatus() != TaskStatus.IN_PROGRESS) {
                // 持租约但不在跑 = 半态（旧版本「先插租约、后改状态」的残留，或状态被并发回退）。
                // 只对 IN_PROGRESS 续租：否则这类租约被每轮续期，同 workspace 永久堵塞、只剩人工释放。
                String reason = "holder_not_running:" + task.getStatus().name().toLowerCase();
                if (workspaceLeaseService.release(lease.getId(), reason)) {
                    released++;
                    log.info("补偿释放非执行态任务的工作区租约: workspaceId={}, taskId={}, status={}, reason={}",
                            lease.getWorkspaceId(), lease.getTaskId(), task.getStatus(), reason);
                }
                continue;
            }
            if (task.getDeliveryState() == DeliveryState.READY_FOR_HUMAN) {
                // 已交付待人工签收却仍持租约 = 交出事件丢失/发布前中断：补偿释放，避免每人等待期阻塞队列
                if (workspaceLeaseService.release(lease.getId(), "awaiting_human_acceptance_compensation")) {
                    released++;
                    log.info("补偿释放待签收任务的工作区租约: workspaceId={}, taskId={}",
                            lease.getWorkspaceId(), lease.getTaskId());
                }
                continue;
            }
            if (workspaceLeaseService.renew(lease)) {
                renewed++;
            }
        }
        int resumed = 0;
        int workspaceCap = Math.min(cap, RECONCILE_WORKSPACE_CAP);
        for (Long workspaceId : taskMapper.selectQueuedWorkspaceIds(workspaceCap)) {
            if (resumeNext(workspaceId, "reconcile")) {
                resumed++;
            }
        }
        return new ReconcileReport(expired, released, renewed, resumed);
    }

    /**
     * 接续同 workspace 的队头任务：无有效租约 ⇒ 抢租约 ⇒ {@code IN_PROGRESS} ⇒ 派发 PENDING 子任务。
     *
     * <p>状态推进段在独立事务内：租约 / 状态 / 时间线任一步失败整体回滚，不会留下
     * 「持租约仍 QUEUED」的半状态（任务保持 QUEUED，下一轮巡检重试，排队不会永久堵死）。
     * 派发经异步事件（{@link WorkspaceQueueResumeEvent}）在提交后执行，避免把派发链路圈进短事务，
     * 也避免人工释放接口与 30s 对账轮被克隆级预置拖慢。</p>
     *
     * @return true = 本轮成功接续并已发布接续事件
     */
    private boolean resumeNext(Long workspaceId, String trigger) {
        if (workspaceId == null) {
            return false;
        }
        Long resumedTaskId;
        try {
            resumedTaskId = txTemplate().execute(status -> advanceQueueHead(workspaceId, trigger));
        } catch (Exception e) {
            log.warn("排队任务接续失败（事务已回滚，任务保持 QUEUED 等待下一轮巡检）: "
                    + "workspaceId={}, trigger={}, err={}", workspaceId, trigger, e.getMessage());
            return false;
        }
        if (resumedTaskId == null) {
            return false;
        }
        eventPublisher.publishEvent(new WorkspaceQueueResumeEvent(resumedTaskId, workspaceId, trigger));
        return true;
    }

    /** 接续的状态推进段（事务内调用）：抢租约 → CAS {@code QUEUED→IN_PROGRESS} → 接续事件。 */
    private Long advanceQueueHead(Long workspaceId, String trigger) {
        if (workspaceLeaseService.findActiveByWorkspace(workspaceId) != null) {
            return null;
        }
        Task next = taskMapper.selectEarliestQueued(workspaceId);
        if (next == null) {
            return null;
        }
        if (!workspaceLeaseService.acquire(workspaceId, next.getId())) {
            return null;
        }
        if (!taskService.casStatus(next.getId(), TaskStatus.QUEUED, TaskStatus.IN_PROGRESS)) {
            Task after = taskMapper.selectById(next.getId());
            if (after != null && after.getStatus() == TaskStatus.IN_PROGRESS) {
                // 并发接续的胜者已推进（同 taskId 的 acquire 幂等，两边都可能判定"持有"）：
                // 本次事务没有自己的写入，直接按「本轮无接续」返回，不回滚也不重复派发。
                return null;
            }
            // 任务在排队期间被取消 / 删除：抛异常让事务回滚，本事务内刚插入的租约一并撤销
            throw new BizException("排队任务状态推进失败（期望 QUEUED → IN_PROGRESS，当前 "
                    + (after != null ? after.getStatus() : "任务已删除") + "），租约与状态一并回滚: taskId="
                    + next.getId());
        }
        taskTimelineService.recordEvent(next.getId(), null,
                TimelineEventCode.TASK_WORKSPACE_RESUMED.code(), AgentRole.SYSTEM, null,
                Map.of("workspaceId", workspaceId, "trigger", trigger));
        moveDeliveryStateQuietly(next.getId(), DeliveryState.EXECUTING, "queue_resumed");
        log.info("排队任务接续执行: taskId={}, workspaceId={}, trigger={}",
                next.getId(), workspaceId, trigger);
        return next.getId();
    }

    /** 派发已接续任务的 PENDING 子任务（依赖未就绪的由 ready 守卫自行跳过）。 */
    @Override
    public void dispatchResumed(Long taskId) {
        List<SubTaskView> pending = subTaskService.listViewsByTaskIdAndStatus(taskId, SubTaskStatus.PENDING);
        for (SubTaskView view : pending) {
            try {
                subTaskDispatchService.dispatchPendingSubTaskAuto(view.id(), AgentRole.EXECUTOR);
            } catch (Exception e) {
                // 单条失败保持 PENDING，由孤儿扫描 / 本次巡检的下一轮兜底
                log.warn("接续派发子任务失败（保持 PENDING 等待兜底）: subTaskId={}, taskId={}, err={}",
                        view.id(), taskId, e.getMessage());
            }
        }
    }

    /**
     * 确认草案时的建档前置：带 {@code context.workspaceAuto} 标记的任务先完成
     * project / workspace 建档（只建行、不 clone），再按 workspace 抢租约。
     *
     * <p>建档失败不拦确认：派发前置会按原有 fail-close 口径拒绝并留下理由；这里只是
     * 拿不到 workspaceId ⇒ 按非项目任务放行。</p>
     */
    private Long ensureWorkspaceBinding(Task task) {
        Map<String, Object> context = task.getContext();
        if (context == null || !Boolean.TRUE.equals(context.get(RepoDeclaration.KEY_WORKSPACE_AUTO))) {
            return null;
        }
        moveDeliveryStateQuietly(task.getId(), DeliveryState.PREPARING, "workspace_binding");
        try {
            String repoUrl = textOf(context.get(RepoDeclaration.KEY_REPO_URL));
            String branch = textOf(context.get(RepoDeclaration.KEY_BRANCH_NAME));
            Object conversationId = context.get("conversationId");
            Long conversation = conversationId instanceof Number number ? number.longValue() : null;
            WorkspaceProvisioner.Result result =
                    workspaceProvisioner.ensure(task.getId(), repoUrl, branch, conversation);
            if (!result.bound() && task.getWorkspaceId() != null) {
                // 任务已绑旧工作区但按声明仓库校正失败（如凭证缺失 / 地址非法）：不能沿用旧绑定
                // 放行确认，否则任务带着错误仓库进入派发。首次建档失败（workspaceId 为空）仍按
                // 原口径放行，由派发前置 fail-close 留理由。
                log.warn("确认草案时工作区绑定校正失败（拒绝确认）: taskId={}, workspaceId={}, reason={}",
                        task.getId(), task.getWorkspaceId(), result.message());
                throw new BizException(400, "任务绑定的工作区与声明仓库不一致，且校正失败: " + result.message());
            }
            return result.bound() ? result.workspaceId() : null;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("确认草案时项目工作区建档失败（按非项目任务放行，派发前置会 fail-close）: "
                    + "taskId={}, err={}", task.getId(), e.getMessage());
            return null;
        }
    }

    private Long workspaceOf(Long taskId) {
        try {
            Task task = taskMapper.selectById(taskId);
            return task != null ? task.getWorkspaceId() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String statusNameOf(Long taskId) {
        try {
            Task task = taskMapper.selectById(taskId);
            return task != null && task.getStatus() != null
                    ? task.getStatus().name().toLowerCase() : "deleted";
        } catch (Exception e) {
            return "unknown";
        }
    }

    /** 交付状态推进（best-effort）：失败只告警，不阻断队列状态迁移。 */
    private void moveDeliveryStateQuietly(Long taskId, DeliveryState target, String reason) {
        if (deliveryStateService == null || taskId == null) {
            return;
        }
        try {
            deliveryStateService.moveIfRequired(taskId, target, reason);
        } catch (Exception e) {
            log.warn("推进交付状态失败（不阻断工作区队列）: taskId={}, target={}, reason={}, err={}",
                    taskId, target, reason, e.getMessage());
        }
    }

    /** 人工释放归属校验（`GT-14` C-4）：任务 owner 本人或持 `task:manage` 权限。 */
    private static boolean canReleaseTask(Task task) {
        Long current = CurrentUser.userId();
        if (current != null && task.getOwnerId() != null && current.equals(task.getOwnerId())) {
            return true;
        }
        try {
            return cn.dev33.satoken.stp.StpUtil.hasPermission("task:manage");
        } catch (Exception e) {
            return false;
        }
    }

    private static String textOf(Object value) {
        return value instanceof String text && !text.isBlank() ? text.trim() : null;
    }
}
