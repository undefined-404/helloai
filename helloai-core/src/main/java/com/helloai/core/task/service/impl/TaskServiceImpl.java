package com.helloai.core.task.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.FinalReportStatus;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskPriority;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.constant.TeamStatus;
import com.helloai.core.shared.event.TaskTerminalStateEvent;
import com.helloai.core.shared.util.CurrentUser;
import com.helloai.core.agent.port.TeamMemberView;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.service.AgentInboxService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ProjectCatalogService;
import com.helloai.core.agent.service.TeamService;
import com.helloai.core.task.entity.Attachment;
import com.helloai.core.task.entity.Module;
import com.helloai.core.task.mapper.AttachmentMapper;
import com.helloai.core.task.mapper.ModuleMapper;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.port.TaskDraft;
import com.helloai.core.task.entity.TaskTimeline;
import com.helloai.core.task.mapper.SubTaskMapper;
import com.helloai.core.task.mapper.TaskAgentMemberMapper;
import com.helloai.core.task.mapper.TaskExecutionRecordMapper;
import com.helloai.core.task.mapper.TaskIterationMapper;
import com.helloai.core.task.mapper.TaskMapper;
import com.helloai.core.task.mapper.TaskRunningSpecMapper;
import com.helloai.core.task.mapper.TaskTimelineMapper;
import com.helloai.core.task.workflow.mapper.WorkflowInstanceMapper;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.agent.runtime.workspace.RepoUrlNormalizer;
import com.helloai.core.task.policy.TaskAgentPolicy;
import com.helloai.core.task.policy.TeamPolicyExpander;
import com.helloai.core.task.port.ReviewPort;
import com.helloai.core.task.port.TaskPlanDraftPort;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.statemachine.FinalReportStateMachine;
import com.helloai.core.task.support.AttachmentObjectPurgeSupport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 任务核心服务实现。负责任务级联删除、关联统计、重新发布。
 * 为避免循环依赖，本 Service 直接注入 Mapper 而非依赖其他 Service
 * （AgentInboxService 为无回向依赖的叶子服务，注入以复用门铃链路；
 * AgentService 经 §6.140 收口承接 agent 域数据访问，不再直捅 agent.mapper）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskServiceImpl extends ServiceImpl<TaskMapper, Task> implements TaskService {

    /** {@code listRecentViews} 的默认条数（与拆解期快照「历史任务 ≤5 条」预算一致）。 */
    private static final int DEFAULT_RECENT_TASK_LIMIT = 5;

    private final SubTaskMapper subTaskMapper;
    private final ModuleMapper moduleMapper;
    private final TaskRunningSpecMapper taskRunningSpecMapper;
    private final TaskExecutionRecordMapper taskExecutionRecordMapper;
    private final TaskAgentMemberMapper taskAgentMemberMapper;
    // D-1：task_id 语义列但无外键/原级联漏删的 task 域子表
    private final TaskIterationMapper taskIterationMapper;
    private final WorkflowInstanceMapper workflowInstanceMapper;
    private final ReviewPort reviewPort;
    private final TaskTimelineMapper taskTimelineMapper;
    private final AttachmentMapper attachmentMapper;
    /** 对象存储回收（P3-3）：级联删除提交后 best-effort 删对象；独立无环承载点，见其类注释。 */
    private final AttachmentObjectPurgeSupport attachmentObjectPurgeSupport;
    private final AgentInboxService agentInboxService;
    private final AgentService agentService;
    private final SubTaskService subTaskService;
    private final TeamService teamService;
    private final TaskPlanDraftPort taskPlanDraftPort;
    /**
     * `SL-2`：任务终态事件的发布口。消费方在 agent 域
     * （`SandboxTaskTerminalListener`）——task 域只声明「任务终结」这一事实，
     * 不感知沙箱实现（`CODE_STYLE` §6：发布方不依赖消费方）。
     */
    private final ApplicationEventPublisher applicationEventPublisher;
    /** GT-14-F2：任务创建守卫——继承到的 workspace 所属项目已下架时 fail-close（禁回落 task-{T}）。 */
    private final ProjectCatalogService projectCatalogService;

    // ══════════════════════════════════════════════════════════════
    //  基础 CRUD（§6.3 收口：条件构造与写操作归 Service）
    // ══════════════════════════════════════════════════════════════

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Task createTask(String title, String description) {
        return createTask(title, description, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Task createTask(String title, String description, Integer slaMinutes) {
        return createTask(title, description, slaMinutes, null, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Task createTask(String title, String description, Integer slaMinutes,
                           Map<String, Object> agentPolicy, List<String> requiredSkills) {
        return createTask(title, description, slaMinutes, agentPolicy, requiredSkills, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Task createTask(String title, String description, Integer slaMinutes,
                           Map<String, Object> agentPolicy, List<String> requiredSkills,
                           String taskArchetype) {
        return createTask(title, description, slaMinutes, agentPolicy, requiredSkills, taskArchetype, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Task createTask(String title, String description, Integer slaMinutes,
                           Map<String, Object> agentPolicy, List<String> requiredSkills,
                           String taskArchetype, Map<String, Object> context) {
        Task task = new Task();
        task.setTitle(title);
        task.setDescription(description);
        task.setSlaMinutes(slaMinutes);
        task.setAgentPolicy(expandAgentPolicy(agentPolicy));
        task.setRequiredSkills(requiredSkills);
        task.setPriority(TaskPriority.DEFAULT().name());
        task.setStatus(TaskStatus.PENDING);
        task.setTaskArchetype(TaskArchetype.parse(taskArchetype));
        // 建任务时 context 仅来自请求（新行没有既有键），故这里 putAll 与「合并」等价；
        // 仍显式走 Map 拷贝而不直接引用，避免把请求对象交给持久层（调用方后续改动会影响落库）
        if (context != null && !context.isEmpty()) {
            task.setContext(new HashMap<>(context));
        }
        task.setDeliveryState(initialDeliveryState(task.getContext()));
        // PA-1：创建即落归属（人侧消息钩子按 owner 投递，无主任务会被跳过）；无用户态（外部通道）保持 null
        task.setOwnerId(CurrentUser.userId());
        save(task);
        log.info("任务创建: id={}, title={}, slaMinutes={}, agentPolicy={}, requiredSkills={}, "
                        + "taskArchetype={}, contextKeys={}",
                task.getId(), title, slaMinutes, agentPolicy, requiredSkills, task.getTaskArchetype(),
                task.getContext() == null ? "[]" : task.getContext().keySet());
        return task;
    }

    /**
     * 任务创建时展开 {@code agent_policy.teamId} 槽位快照（N-002，C2-S2）。
     *
     * <p>无 teamId 零开销直通；有 teamId 校验 Team 已 ACTIVE 后按成员展开
     * executor/planner/reviewer 槽位（显式指定槽位保留），展开结果落库，
     * 后续派发不受 Team 成员变更影响（快照隔离，C2 决策 2）。</p>
     */
    private Map<String, Object> expandAgentPolicy(Map<String, Object> agentPolicy) {
        Long teamId = TaskAgentPolicy.teamId(agentPolicy);
        if (teamId == null) {
            return agentPolicy;
        }
        if (teamService.getTeamStatus(teamId) != TeamStatus.ACTIVE) {
            throw new BizException("Team 未发布（非 ACTIVE），不可作为 agent_policy 展开源: teamId=" + teamId);
        }
        List<TeamMemberView> members = teamService.listMemberViews(teamId);
        if (members.isEmpty()) {
            throw new BizException("Team 无成员，无法展开 agent_policy: teamId=" + teamId);
        }
        return TeamPolicyExpander.expand(agentPolicy, members);
    }

    @Override
    public IPage<Task> pageTasks(TaskStatus status, Integer page, int pageSize) {
        Long ownerId = CurrentUser.userId();
        if (ownerId == null) {
            // 无法识别调用者（如外部 Agent 通道无用户态）时不外泄任何任务
            return new Page<>(page == null || page <= 0 ? 1 : page, Math.max(pageSize, 1));
        }
        LambdaQueryWrapper<Task> wrapper = new LambdaQueryWrapper<Task>()
                .eq(status != null, Task::getStatus, status)
                // PA-1 宽松并入：仅当前用户可见「自己的」或「无归属（老数据/异步创建）」的任务
                .and(w -> w.isNull(Task::getOwnerId)
                        .or().eq(Task::getOwnerId, ownerId))
                .orderByDesc(Task::getCreateTime);
        if (page == null || page <= 0) {
            List<Task> all = list(wrapper);
            Page<Task> full = new Page<>(1, Math.max(all.size(), 1));
            full.setRecords(all);
            full.setTotal(all.size());
            return full;
        }
        return page(new Page<>(page, pageSize), wrapper);
    }

    @Override
    public List<Task> listActiveTasksForOwner(int limit) {
        Long ownerId = CurrentUser.userId();
        if (ownerId == null) {
            return List.of();
        }
        int cap = limit <= 0 ? DEFAULT_RECENT_TASK_LIMIT : limit;
        return list(new LambdaQueryWrapper<Task>()
                .in(Task::getStatus, TaskStatus.PLANNING, TaskStatus.AWAITING_PLAN_CONFIRM,
                        TaskStatus.QUEUED, TaskStatus.IN_PROGRESS)
                // PA-1 宽松并入：仅当前用户可见「自己的」或「无归属（老数据/异步创建）」的任务
                .and(w -> w.isNull(Task::getOwnerId)
                        .or().eq(Task::getOwnerId, ownerId))
                .orderByDesc(Task::getUpdateTime)
                .orderByDesc(Task::getCreateTime)
                .last("LIMIT " + cap));
    }

    @Override
    public List<Task> listActiveTasksByOwner(Long ownerId, int limit) {
        if (ownerId == null) {
            return List.of();
        }
        int cap = limit <= 0 ? DEFAULT_RECENT_TASK_LIMIT : limit;
        return list(new LambdaQueryWrapper<Task>()
                .in(Task::getStatus, TaskStatus.PLANNING, TaskStatus.AWAITING_PLAN_CONFIRM,
                        TaskStatus.QUEUED, TaskStatus.IN_PROGRESS)
                .and(w -> w.isNull(Task::getOwnerId)
                        .or().eq(Task::getOwnerId, ownerId))
                .orderByDesc(Task::getUpdateTime)
                .orderByDesc(Task::getCreateTime)
                .last("limit " + cap));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Task updateStatus(Long id, TaskStatus status) {
        Task task = getById(id);
        if (task == null) {
            return null;
        }
        task.setStatus(status);
        updateById(task);
        // 停止任务：任务置 CANCELLED 时级联取消全部未终态子任务（含草案），
        // 防止“任务已取消但子任务仍被自动派单/继续流转”的割裂；DONE/CANCELLED 跳过。
        if (status == TaskStatus.CANCELLED) {
            int cancelled = 0;
            List<SubTask> subs = subTaskService.lambdaQuery()
                    .eq(SubTask::getTaskId, id)
                    .list();
            for (SubTask st : subs) {
                SubTaskStatus s = st.getStatus();
                if (s != SubTaskStatus.DONE && s != SubTaskStatus.CANCELLED) {
                    subTaskService.changeStatus(st.getId(), SubTaskStatus.CANCELLED, null,
                            Map.of("cancelledByTask", "task_cancelled"));
                    cancelled++;
                }
            }
            TaskTimeline tl = new TaskTimeline();
            tl.setTaskId(id);
            tl.setEventType("task_cancelled");
            tl.setRole(AgentRole.SYSTEM);
            tl.setPayload(Map.of("cancelledSubTaskCount", cancelled));
            taskTimelineMapper.insert(tl);
        }
        // `SL-2`：任务进入终态 ⇒ 发布回收事件（沙箱等任务级资源在提交后销毁）。
        // 本方法在事务内发布，消费方以 AFTER_COMMIT 承接——避免「状态未提交、沙箱先没」。
        // 只认 DONE / CANCELLED：本方法同时服务 PENDING / IN_PROGRESS 等非终态写入（重发布、启动）。
        if (status == TaskStatus.DONE || status == TaskStatus.CANCELLED) {
            applicationEventPublisher.publishEvent(
                    new TaskTerminalStateEvent(id, status, "status_changed"));
        }
        log.info("任务状态变更: id={}, status={}", id, status);
        return task;
    }

    @Override
    public boolean casStatus(Long taskId, TaskStatus expect, TaskStatus target) {
        if (taskId == null || expect == null || target == null || expect == target) {
            return false;
        }
        // WHERE status = expect：并发改过的任务必须 0 行，由调用方决定回滚还是跳过；
        // `version = coalesce(version,0) + 1` 显式自增——wrapper 式 update 不走 @Version 拦截器，
        // 不自增会让乐观锁基线停滞，后续 updateById 的冲突检测失去意义。
        boolean updated = lambdaUpdate()
                .eq(Task::getId, taskId)
                .eq(Task::getStatus, expect)
                .set(Task::getStatus, target)
                .setSql("version = coalesce(version, 0) + 1")
                .update();
        log.info("任务状态 CAS: id={}, expect={}, target={}, hit={}", taskId, expect, target, updated);
        return updated;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Task updatePriority(Long id, String priority) {
        Task task = getById(id);
        if (task == null) {
            return null;
        }
        task.setPriority(TaskPriority.normalize(priority));
        updateById(task);
        log.info("任务优先级更新: id={}, priority={}", id, task.getPriority());
        return task;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Task updateTask(Long id, String title, String description) {
        return updateTask(id, title, description, null, null, null, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Task updateTask(Long id, String title, String description, Integer slaMinutes,
                           Map<String, Object> agentPolicy, List<String> requiredSkills, String taskArchetype) {
        Task task = getById(id);
        if (task == null) {
            return null;
        }
        if (title != null) {
            task.setTitle(title);
        }
        if (description != null) {
            task.setDescription(description);
        }
        if (slaMinutes != null) {
            task.setSlaMinutes(slaMinutes);
        }
        if (agentPolicy != null) {
            task.setAgentPolicy(agentPolicy);
        }
        if (requiredSkills != null) {
            task.setRequiredSkills(requiredSkills);
        }
        if (taskArchetype != null && !taskArchetype.isBlank()) {
            // TD-1：人工编辑为权威输入，不做强校验；非法值回落 BUILD（TaskArchetype.parse 收口）
            task.setTaskArchetype(TaskArchetype.parse(taskArchetype));
        }
        updateById(task);
        log.info("任务更新: id={}, slaMinutes={}, agentPolicy={}, requiredSkills={}, taskArchetype={}",
                id, slaMinutes, agentPolicy, requiredSkills, taskArchetype);
        return task;
    }

    // ══════════════════════════════════════════════════════════════
    //  关联统计（删除前风险提示）
    // ══════════════════════════════════════════════════════════════

    @Override
    public Map<String, Object> getRelatedCounts(Long taskId) {
        Task task = getById(taskId);
        if (task == null) throw new BizException("任务不存在: " + taskId);

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("taskId", taskId);
        counts.put("taskTitle", task.getTitle());
        counts.put("subTaskCount", subTaskMapper.selectCount(
                new LambdaQueryWrapper<SubTask>().eq(SubTask::getTaskId, taskId)).intValue());
        // 正在执行中的子任务：删除后其在途执行结果会被平台丢弃（回查 DB 拿不到子任务）
        counts.put("activeSubTaskCount", subTaskMapper.selectCount(
                new LambdaQueryWrapper<SubTask>().eq(SubTask::getTaskId, taskId)
                        .in(SubTask::getStatus, SubTaskStatus.ASSIGNED, SubTaskStatus.IN_PROGRESS)).intValue());
        counts.put("deadLetterCount", subTaskMapper.selectCount(
                new LambdaQueryWrapper<SubTask>().eq(SubTask::getTaskId, taskId)
                        .eq(SubTask::getStatus, SubTaskStatus.DEAD_LETTER)).intValue());
        counts.put("moduleCount", moduleMapper.selectCount(
                new LambdaQueryWrapper<Module>().eq(Module::getTaskId, taskId)).intValue());
        // reviewPort.countByTaskId 签名返回 long，必须显式 (int) 收口，
        // 否则 Map 装箱为 Long，Controller.toRelatedCounts 的 (Integer) 强转会抛 ClassCastException → related-counts 接口稳定 500。
        counts.put("reviewCount", (int) reviewPort.countByTaskId(taskId));
        counts.put("executionCount", agentService.countExecutionByTaskId(taskId));
        counts.put("unreadInboxCount", agentService.countUnreadInboxByTaskRef(taskId));
        counts.put("timelineCount", taskTimelineMapper.selectCount(
                new LambdaQueryWrapper<TaskTimeline>().eq(TaskTimeline::getTaskId, taskId)).intValue());
        return counts;
    }

    // ══════════════════════════════════════════════════════════════
    //  级联删除
    // ══════════════════════════════════════════════════════════════

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> deleteTaskCascade(Long taskId, String confirmTitle) {
        Task task = getById(taskId);
        if (task == null) throw new BizException("任务不存在: " + taskId);
        // O-1：确认标题不匹配属调用方入参错误，应收敛为 400。
        // BizException(String) 默认 code=500（GlobalExceptionHandler 据 code 设置 HTTP 状态），
        // 此前误将「标题不匹配」打成 HTTP 500；与 P2-3/P3 口径对齐改为 BizException(400, ...)。
        if (!task.getTitle().equals(confirmTitle)) {
            throw new BizException(400, "任务标题不匹配");
        }

        // 先统计（结果返回给前端展示删除影响面）
        Map<String, Object> counts = getRelatedCounts(taskId);

        // 清理级联数据（物理删除：@TableLogic 会把普通 delete 改写为软删，
        // 这里走 Mapper 自定义 DELETE SQL 真删，不留残留行）。
        // 外键引用 sub_task.id 的 5 张表与 inbox 的 SQL 均依赖 sub_task 子查询，必须先于 sub_task 删除。
        // agent 域痕迹（inbox/execution_record/archive/message）经 AgentService 收口执行，
        // 与任务域删除同一事务，顺序语义保持（inbox 依赖 sub_task/review_record 子查询）。
        int traceCleaned = agentService.physicalDeleteTaskTrace(taskId);
        // §6.146 域迁移：review_record 级联删除经 ReviewPort 收口（review 域同事务执行）
        reviewPort.physicalDeleteByTaskId(taskId);
        // P3-3：删行前捞取该任务对象引用（与 physicalDeleteByTaskId 一致），
        // 事务提交后同步回收对象存储。此前级联删除只物理删 DB 行、从不触对象存储，
        // 导致 L4 反复 create/delete 时桶内孤儿持续堆积；回收为 best-effort + 事务后置，
        // 失败不回滚、不 500（见 AttachmentObjectPurgeSupport）。
        List<Attachment> taskAttachments = attachmentMapper.selectByTaskId(taskId);
        attachmentMapper.physicalDeleteByTaskId(taskId);
        attachmentObjectPurgeSupport.purgeAfterCommit(taskAttachments);
        taskTimelineMapper.physicalDeleteByTaskId(taskId);
        // P2-4：引用 task.id 的子表共 5 张 —— module / sub_task /
        // task_running_spec / task_execution_record / task_agent_member。此前只清前两张，
        // 漏掉承载 Running Spec 与执行记录/成员的三张 → 物理删除 task 行时撞
        // task_running_spec_task_id_fkey 等外键 → HTTP 500。全部先于 task 本体删除。
        taskRunningSpecMapper.physicalDeleteByTaskId(taskId);
        taskExecutionRecordMapper.physicalDeleteByTaskId(taskId);
        taskAgentMemberMapper.physicalDeleteByTaskId(taskId);
        // D-1：task 域另两张带 task_id 但无外键的子表，原级联静默漏删
        // （全库孤儿实测：task_iteration 2；workflow_instance 现网 0）。均须先于 task 本体删除。
        taskIterationMapper.deleteByTaskId(taskId);
        workflowInstanceMapper.physicalDeleteByTaskId(taskId);
        subTaskMapper.physicalDeleteByTaskId(taskId);
        moduleMapper.physicalDeleteByTaskId(taskId);
        baseMapper.physicalDeleteById(taskId);
        // `SL-2`：任务行已物理删除 ⇒ 发布回收事件（沙箱等任务级资源在提交后销毁）。
        // status 取删除前快照——行已不在，消费方无从回查；该值只进日志，不参与判定。
        applicationEventPublisher.publishEvent(
                new TaskTerminalStateEvent(taskId, task.getStatus(), "deleted"));

        log.info("任务级联删除完成: id={}, title={}, subTask={}, deadLetter={}, traceCleaned={}",
                taskId, task.getTitle(), counts.get("subTaskCount"),
                counts.get("deadLetterCount"), traceCleaned);
        return counts;
    }

    // ══════════════════════════════════════════════════════════════
    //  重新发布
    // ══════════════════════════════════════════════════════════════

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Task republish(Long taskId) {
        Task task = getById(taskId);
        if (task == null) throw new BizException("任务不存在: " + taskId);
        if (task.getStatus() == TaskStatus.DONE) {
            throw new BizException("已完成的任务不允许重新发布: " + taskId);
        }

        task.setStatus(TaskStatus.PENDING);
        updateById(task);

        List<AgentProfileSnapshot> planners = agentService.listProfilesByRole(AgentRole.PLANNER);
        String eventId = "task.republish." + taskId + "." + System.currentTimeMillis();
        for (AgentProfileSnapshot planner : planners) {
            agentInboxService.send(planner.id(), eventId, "task.republished",
                    "任务重新发布: " + task.getTitle(),
                    task.getDescription() != null ? task.getDescription() : "请查看详情",
                    "task", taskId, "HIGH");
        }
        log.info("任务重新发布: id={}, title={}, 已通知 {} 个 PLANNER", taskId, task.getTitle(), planners.size());
        return task;
    }

    // ══════════════════════════════════════════════════════════════
    //  最终整合报告状态机写口（§12.5）
    // ══════════════════════════════════════════════════════════════

    @Override
    public boolean transitFinalReportStatus(Long taskId, FinalReportStatus from, FinalReportStatus to) {
        // 迁移合法性单点校验：非法迁移是编程错误，快速失败暴露（不静默改状态）
        FinalReportStateMachine.assertTransit(from, to);
        boolean updated = lambdaUpdate()
                .eq(Task::getId, taskId)
                .eq(Task::getFinalReportStatus, from)
                .set(Task::getFinalReportStatus, to)
                .update();
        if (!updated) {
            log.debug("最终报告状态迁移 CAS 未命中（已被其它链路接管）: taskId={}, {} -> {}",
                    taskId, from, to);
        }
        return updated;
    }

    @Override
    public boolean convergeFinalReportToDone(Long taskId, OffsetDateTime reportTime) {
        boolean updated = lambdaUpdate()
                .eq(Task::getId, taskId)
                .eq(Task::getFinalReportStatus, FinalReportStatus.REVIEWING)
                // 陈旧守卫：report_time 变了说明版本已被新生成/回滚接管，旧链不得覆盖新链状态。
                // 注：此处等值由 PG 侧按 timestamptz 语义判定，**天然是瞬间比较**（不由 JVM 侧偏移决定），
                // 与 FinalReportReviewServiceImpl 的 isStale 口径一致；请勿"对称地"改回 Java 侧 equals 比较。
                .eq(Task::getFinalReportTime, reportTime)
                .set(Task::getFinalReportStatus, FinalReportStatus.DONE)
                .update();
        if (!updated) {
            log.debug("最终报告审查收敛放弃（版本已更新或已被收敛）: taskId={}, reportTime={}",
                    taskId, reportTime);
        }
        return updated;
    }

    @Override
    public List<Task> listFinalReportReviewOrphans(int thresholdSeconds, int limit) {
        // 兜底默认与 AgentDispatchProperties.finalReportReviewOrphanThresholdSeconds 同口径（660s），
        // 同样守住「≥ 防双审锁 TTL 600s」不变量，避免非法配置回退到会把在途审查误判孤儿的 300s
        int threshold = thresholdSeconds > 0 ? thresholdSeconds : 660;
        int batch = limit > 0 ? limit : 20;
        OffsetDateTime deadline = OffsetDateTime.now().minusSeconds(threshold);
        List<Task> orphans = baseMapper.selectStaleFinalReportReviewing(deadline, batch);
        return orphans != null ? orphans : List.of();
    }

    @Override
    public List<Task> listTimedOutPlanning(OffsetDateTime now, int limit) {
        return baseMapper.selectTimedOutPlanning(now, limit);
    }

    @Override
    public List<Long> listTasksPendingRemoteBranch(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return baseMapper.selectTasksPendingRemoteBranch(limit);
    }

    @Override
    public List<Long> listTasksPendingExecutorBranchCleanup(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<Long> ids = baseMapper.selectTasksPendingExecutorBranchCleanup(limit);
        return ids == null ? List.of() : ids;
    }

    @Override
    public TaskStatus recoverTimedOutDecompose(Long taskId) {
        if (taskId == null) {
            return null;
        }
        // 判活只看租约；暂存区是否有草案只决定「回收成什么状态」。
        TaskStatus target = taskPlanDraftPort.hasActiveDrafts(taskId)
                ? TaskStatus.AWAITING_PLAN_CONFIRM : TaskStatus.PENDING;
        boolean updated = lambdaUpdate()
                .eq(Task::getId, taskId)
                .eq(Task::getStatus, TaskStatus.PLANNING)
                .set(Task::getStatus, target)
                .update();
        return updated ? target : null;
    }

    // ── 只读快照（RM5 批 4）──

    @Override
    public TaskView getView(Long taskId) {
        Task t = getById(taskId);
        return t == null ? null : toView(t);
    }

    @Override
    public List<TaskView> listRecentViews(int limit) {
        int size = limit > 0 ? limit : DEFAULT_RECENT_TASK_LIMIT;
        // ★必须 new 一个 LambdaQueryWrapper，不能把页面的 lambdaQuery() 直接传进来：后者是
        // 链式包装器 LambdaQueryChainWrapper（继承 AbstractChainWrapper），它的 getSqlFirst()
        // 是**故意抛异常**的（"can not use this method for \"getSqlFirst\""，见
        // AbstractChainWrapper），而分页 SQL 注入时恰好要读它 ⇒ 拆解期历史任务快照恒降级。
        // 链式包装器的正确用法是 `.page(Page)`（自己执行），一旦当 Wrapper 传出去就必然炸。
        LambdaQueryWrapper<Task> wrapper = new LambdaQueryWrapper<Task>()
                .orderByDesc(Task::getCreateTime);
        IPage<Task> page = page(new Page<>(1, size), wrapper);
        List<Task> records = page != null ? page.getRecords() : null;
        return records == null ? List.of() : records.stream().map(TaskServiceImpl::toView).toList();
    }

    /** 实体 → 只读快照（`getView` / `listRecentViews` / `TaskDerivationServiceImpl` 共用，防字段集漂移）。 */
    static TaskView toView(Task t) {
        return new TaskView(t.getId(), t.getTitle(), t.getDescription(), t.getFinalReport(),
                t.getFinalReportStatus(), t.getFinalReportAgentId(), t.getFinalReportTime(),
                t.getAgentPolicy(), t.getStatus(), t.getSlaMinutes(), t.getPriority(), t.getContext(),
                t.getRequiredSkills(), t.getCreateTime(), t.getUpdateTime(), t.getTaskArchetype(),
                t.getDepth(), t.getRootTaskId(), t.getDeliveryState(), t.getParentTaskId(),
                t.getParentSubTaskId(), t.getDerivationReason(), t.getDerivationRound());
    }

    /** 建档初始交付状态（`GT-15` / `B4-1`）：有仓库 ⇒ PREPARING，无仓库 ⇒ NOT_REQUIRED。 */
    private static DeliveryState initialDeliveryState(Map<String, Object> context) {
        Object repoUrl = context == null ? null : context.get(RepoDeclaration.KEY_REPO_URL);
        return repoUrl instanceof String text && !text.isBlank()
                ? DeliveryState.PREPARING : DeliveryState.NOT_REQUIRED;
    }

    // ── 写命令（RM5 批 5a）──

    @Override
    public String beginDecompose(Long taskId, int leaseMinutes) {
        if (taskId == null) {
            return null;
        }
        // 状态 / 租约 / attemptId 必须同一条 UPDATE：分步写会留「已 PLANNING 但租约或
        // attemptId 为空」的窗口——租约为空被巡检漏检（永久卡死），attemptId 为空让幂等键失效。
        String attemptId = UUID.randomUUID().toString();
        boolean updated = lambdaUpdate()
                .eq(Task::getId, taskId)
                .eq(Task::getStatus, TaskStatus.PENDING)
                .set(Task::getStatus, TaskStatus.PLANNING)
                .set(Task::getDecomposeLeaseUntil,
                        OffsetDateTime.now().plusMinutes(Math.max(1, leaseMinutes)))
                .set(Task::getDecomposeAttemptId, attemptId)
                .update();
        return updated ? attemptId : null;
    }

    @Override
    public String currentDecomposeAttempt(Long taskId) {
        if (taskId == null) {
            return null;
        }
        // 只取单列：拆解入口不关心任务其它字段，也不需要走 getView 的视图投影
        Task task = lambdaQuery()
                .select(Task::getId, Task::getStatus, Task::getDecomposeAttemptId)
                .eq(Task::getId, taskId)
                .one();
        if (task == null || task.getStatus() != TaskStatus.PLANNING) {
            return null;
        }
        return task.getDecomposeAttemptId();
    }

    @Override
    public boolean renewDecomposeLease(Long taskId, String attemptId, OffsetDateTime leaseUntil) {
        if (taskId == null || attemptId == null || attemptId.isBlank() || leaseUntil == null) {
            return false;
        }
        // 与 beginDecompose 同一组归属条件：状态 + attemptId 同时命中才续，避免把
        // 新一轮的 PLANNING 租约续给旧代（那会让旧代继续跑、新代被巡检误判）。
        return lambdaUpdate()
                .eq(Task::getId, taskId)
                .eq(Task::getStatus, TaskStatus.PLANNING)
                .eq(Task::getDecomposeAttemptId, attemptId)
                .set(Task::getDecomposeLeaseUntil, leaseUntil)
                .update();
    }

    @Override
    public boolean casStatusForAttempt(Long taskId, TaskStatus expect, TaskStatus target,
                                       String attemptId) {
        if (taskId == null || attemptId == null) {
            return false;
        }
        // 比状态之外还要比 attemptId，原因见 TaskService#casStatusForAttempt 的时序说明：
        // 只比状态时，上一轮拆解（A）苏醒后的 CAS 会命中下一轮拆解（B）写的 PLANNING，
        // 两批草案同时入库。唯一索引只挡同 attempt，这一步是跨 attempt 的唯一闸门。
        return lambdaUpdate()
                .eq(Task::getId, taskId)
                .eq(Task::getStatus, expect)
                .eq(Task::getDecomposeAttemptId, attemptId)
                .set(Task::getStatus, target)
                .update();
    }

    @Override
    public TaskView createFromDraft(TaskDraft draft) {
        if (draft.workspaceId() != null && !projectCatalogService.isWorkspaceUsable(draft.workspaceId())) {
            throw new BizException(400, ProjectCatalogService.PROJECT_RETIRED_MESSAGE);
        }
        Task task = new Task();
        task.setTitle(draft.title());
        task.setDescription(draft.description());
        task.setStatus(draft.status());
        task.setContext(draft.context());
        // TD-4：archetype 由消费方（澄清链路终稿判定）显式传入；null/非法值回落 BUILD（TaskArchetype.parse 收口）
        task.setTaskArchetype(com.helloai.common.constant.TaskArchetype.parse(draft.taskArchetype()));
        // 对话「＋→技能」选中的技能包随草稿下发；空列表保持库默认值（行为与改造前一致）
        if (!draft.requiredSkills().isEmpty()) {
            task.setRequiredSkills(draft.requiredSkills());
        }
        // PA-1：建任务时继承草稿 owner（澄清链路为会话 owner），宽松并入
        task.setOwnerId(draft.ownerId());
        // GT-14：会话已绑定 workspace 时，新任务直接继承，省去派发时二次建档；
        // 若任务声明了仓库且与继承工作区所属项目仓库不一致（历史错绑：先选 A 项目后确认 B 仓库），
        // 放弃继承，交由 workspaceAuto 建档按声明仓库绑定正确工作区。
        task.setWorkspaceId(resolveWorkspaceForRepo(
                draft.workspaceId(), draft.context(), projectCatalogService));
        task.setDeliveryState(initialDeliveryState(task.getContext()));
        save(task);
        return getView(task.getId());
    }

    /**
     * 继承工作区前的仓库一致性守卫：任务上下文声明了仓库、且继承的 workspace 所属项目仓库
     * 归一化后与声明不一致时，返回 {@code null}（放弃继承，交给自动建档按声明仓库重建绑定）。
     *
     * <p>只处理「双方都能解析且确实不同」的情形：未声明仓库 / 地址无法归一化 / 工作区归属
     * 不可解析时保持原继承语义，不扩大变更面。历史脏会话（先绑 A 项目后确认 B 仓库）在终稿
     * 建任务这一步兜底；新会话在 {@code updateGitGate} 已提前解绑。</p>
     */
    static Long resolveWorkspaceForRepo(Long workspaceId, Map<String, Object> context,
                                        ProjectCatalogService catalog) {
        if (workspaceId == null || context == null || catalog == null) {
            return workspaceId;
        }
        Object raw = context.get(RepoDeclaration.KEY_REPO_URL);
        if (!(raw instanceof String repoUrl) || repoUrl.isBlank()) {
            return workspaceId;
        }
        String declared = RepoUrlNormalizer.normalize(repoUrl);
        if (declared == null) {
            return workspaceId;
        }
        ProjectCatalogService.WorkspaceBindingCheck check = catalog.checkWorkspaceBinding(workspaceId);
        String bound = check == null ? null : RepoUrlNormalizer.normalize(check.repoUrl());
        if (bound != null && !declared.equals(bound)) {
            log.warn("任务声明仓库与继承的工作区不一致，放弃继承 workspace（改由自动建档按声明仓库绑定）: "
                    + "workspaceId={}, declaredRepo={}, workspaceRepo={}", workspaceId, declared, bound);
            return null;
        }
        return workspaceId;
    }

    @Override
    public void updateContext(Long taskId, Map<String, Object> context) {
        if (context == null || context.isEmpty()) {
            return;
        }
        Task task = getById(taskId);
        if (task == null) {
            return;
        }
        Map<String, Object> merged = task.getContext() == null
                ? new HashMap<>() : new HashMap<>(task.getContext());
        merged.putAll(context);
        task.setContext(merged);
        // updateById 带 @Version：版本不符时返回 false 而非抛错（§15 不绕过乐观锁）。
        // 此处不能再读-改-写重试（审计写点无幂等保证），但必须留痕——静默 false 会让
        // 「findings 已写」与「库里没有」两个事实分叉，且 S5 消费方看的是库。
        if (!updateById(task)) {
            log.warn("task.context 按键合并写入未生效（版本冲突）: taskId={}, keys={}",
                    taskId, context.keySet());
        }
    }

    /** 审计模式的 context 写点：挂起外层事务独立提交，外层回滚不影响已写的 findings。 */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void updateContextInNewTx(Long taskId, Map<String, Object> context) {
        updateContext(taskId, context);
    }
}
