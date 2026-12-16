package com.helloai.api.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.helloai.api.dto.PageResult;
import com.helloai.api.dto.subtask.ConversationMessageItem;
import com.helloai.api.dto.subtask.CreateSubTaskRequest;
import com.helloai.api.dto.subtask.ReassignRequest;
import com.helloai.api.dto.subtask.ReworkRequest;
import com.helloai.api.dto.subtask.RestructureUpdateRequest;
import com.helloai.api.dto.subtask.SubTaskExecutionResultAssembler;
import com.helloai.api.dto.subtask.SubTaskExecutionResultResponse;
import com.helloai.api.dto.subtask.SubTaskResponse;
import com.helloai.api.dto.subtask.SubTaskResponseMapper;
import com.helloai.api.dto.subtask.TaskTimelineItem;
import com.helloai.common.base.BizException;
import com.helloai.common.base.R;
import com.helloai.common.config.AgentDispatchProperties;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskPriority;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.domain.ExecutionCommand;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.entity.ConversationMessage;
import com.helloai.core.agent.output.ExecutionRecordProtocol;
import com.helloai.core.agent.service.AgentExecutionRecordService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ConversationService;
import com.helloai.core.agent.service.ExecutionCommandService;
import com.helloai.core.planner.service.PlannerAnalysisService;
import com.helloai.core.planner.service.RestructureSessionService;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.entity.TaskTimeline;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.service.SubTaskDispatchService;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.SubTaskViewGuard;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/sub-tasks")
@RequiredArgsConstructor
public class SubTaskController {

    private final SubTaskService subTaskService;
    private final TaskService taskService;
    private final AgentService agentService;
    private final SubTaskDispatchService subTaskDispatchService;
    private final ExecutionCommandService executionCommandService;
    private final AgentExecutionRecordService agentExecutionRecordService;
    private final HttpServletRequest request;
    private final AgentDispatchProperties agentDispatchProperties;
    private final TaskTimelineService taskTimelineService;
    private final ConversationService conversationService;
    /** 子任务视图读权限收口（判据：根任务 Task-Team 成员，与附件读侧同源）。 */
    private final SubTaskViewGuard subTaskViewGuard;
    /** `TD-9` 单条草案 regenerate 编排收口（core 层，Controller 只做薄转发）。 */
    private final PlannerAnalysisService plannerAnalysisService;
    /** ADR-008 §13：执行期重构派生会话（四段上下文 + 定稿建 Y）。 */
    private final RestructureSessionService restructureSessionService;

    @SaCheckPermission("subtask:add")
    @PostMapping
    public R<SubTaskResponse> create(@Valid @RequestBody CreateSubTaskRequest req) {
        SubTask subTask = toEntity(req, resolveTaskPriority(req.getTaskId()));
        Long assignedAgent = req.getAssignedAgent();
        subTask = subTaskService.create(subTask, null);
        log.info("子任务创建: id={}, title={}, taskId={}", subTask.getId(), req.getTitle(), req.getTaskId());

        if (assignedAgent != null) {
            // 指派必须走派发入口：git 任务要先补 gitDispatch，再触发 claim。
            subTaskDispatchService.assignPendingSubTask(subTask.getId(), assignedAgent);
            subTask = subTaskService.getById(subTask.getId());
        } else if (agentDispatchProperties.isAutoAssignOnCreate()) {
            subTaskDispatchService.dispatchPendingSubTaskAuto(subTask.getId(), AgentRole.EXECUTOR);
            subTask = subTaskService.getById(subTask.getId());
        }

        return R.ok(SubTaskResponseMapper.toResponse(subTask));
    }

    /**
     * 批量创建子任务（派发控制台）。
     *
     * <p>同内容 fan-out 派发给多个 Agent；逐项独立创建（每项自身独立事务），
     * 单项失败不影响其余；返回成功创建的列表（不含失败项）。</p>
     */
    @SaCheckPermission("subtask:add")
    @PostMapping("/batch")
    public R<List<SubTaskResponse>> createBatch(@Valid @RequestBody List<CreateSubTaskRequest> reqs) {
        if (reqs == null || reqs.isEmpty()) {
            return R.ok(List.of());
        }
        List<SubTaskService.BatchCreateItem> items = new ArrayList<>(reqs.size());
        for (CreateSubTaskRequest req : reqs) {
            SubTaskService.BatchCreateItem it = new SubTaskService.BatchCreateItem();
            it.setSubTask(toEntity(req, resolveTaskPriority(req.getTaskId())));
            it.setAssignedAgentId(req.getAssignedAgent());
            items.add(it);
        }
        List<SubTask> created = subTaskService.createBatch(items);
        List<SubTaskResponse> resp = created.stream().map(SubTaskResponseMapper::toResponse).toList();
        log.info("子任务批量派发: requested={}, created={}", reqs.size(), resp.size());
        return R.ok(resp);
    }

    /**
     * 子任务执行时间线（派发控制台联调可视化）。
     *
     * <p>按 id 升序返回该子任务相关的所有 TaskTimeline 事件；不含系统级事件（如 agent_offline）。</p>
     */
    @GetMapping("/listTimelineBySubTaskId/{id}")
    public R<List<TaskTimelineItem>> listTimeline(@PathVariable("id") Long id,
                                                  @RequestAttribute(value = "_authType", required = false) String authType,
                                                  @RequestAttribute(value = "_authId", required = false) Long agentId) {
        assertSubTaskReadableByAgent(id, authType, agentId);
        List<TaskTimeline> rows = taskTimelineService.listBySubTaskId(id);
        List<TaskTimelineItem> items = rows.stream().map(this::toTimelineItem).toList();
        return R.ok(items);
    }

    /**
     * 子任务执行对话流（对话流可观测）。
     *
     * <p>按 seq 升序返回执行产出全文与自动核验的 Prompt / 分析原文，
     * 来源由 toolName 区分；只做实体→DTO 映射，不含编排。</p>
     */
    @GetMapping("/listConversationBySubTaskId/{id}")
    public R<List<ConversationMessageItem>> listConversation(@PathVariable("id") Long id,
                                                             @RequestAttribute(value = "_authType", required = false) String authType,
                                                             @RequestAttribute(value = "_authId", required = false) Long agentId) {
        assertSubTaskReadableByAgent(id, authType, agentId);
        List<ConversationMessage> rows = conversationService.getMessages(id);
        List<ConversationMessageItem> items = rows.stream().map(this::toConversationItem).toList();
        return R.ok(items);
    }

    /**
     * Agent 通道子任务归属校验（G-014 T04b 安全修复）。
     *
     * <p>时间线/对话流端点无鉴权注解（平台账号可用），但 Agent 通道（Bearer API Key 注入
     * {@code _authId}）此前可读**任意**子任务的执行产出与核验 Prompt 原文。此处按
     * 「请求属性 + 服务层归属比对」收口：Agent 仅可读自己名下子任务。</p>
     *
     * <p><b>通道判定以 {@code _authType} 为准</b>：平台账号的 {@code _authId} 是 admin
     * session id（非空），不能用「{@code _authId} 为空」判平台账号，否则管理端会被误伤 403。
     * 按 §10 红线不加 {@code @SaCheckPermission}。</p>
     */
    private void assertSubTaskReadableByAgent(Long subTaskId, String authType, Long agentId) {
        if (!isAgentChannel(authType, agentId)) {
            return; // 平台账号 / 无主体：由管理侧鉴权覆盖
        }
        // 判据改为「根任务 Task-Team 成员」（与附件读侧同一条，见 SubTaskViewGuard）。
        // 此前只认 assigned_agent_id —— 实测把合法团队成员也拒了（加入 team 后读附件 200、读时间线仍 403）。
        subTaskViewGuard.assertAgentCanView(subTaskId, agentId);
    }

    /** 是否 Agent 通道请求（判定基准为 {@code _authType}；与 AttachmentController 同口径）。 */
    private static boolean isAgentChannel(String authType, Long agentId) {
        return "agent".equals(authType) && agentId != null;
    }

    /** 从 CreateSubTaskRequest 装配 SubTask 实体（Controller 唯一装配点）。 */
    private SubTask toEntity(CreateSubTaskRequest req, String taskPriority) {
        SubTask subTask = new SubTask();
        subTask.setTaskId(req.getTaskId());
        subTask.setModuleId(req.getModuleId());
        subTask.setTitle(req.getTitle());
        subTask.setContent(req.getDescription());
        subTask.setDeliverable(req.getDeliverable());
        subTask.setAcceptance(req.getAcceptance());
        // 优先级继承（N-006，C4-S1）：请求显式值优先；未给 → 继承 task.priority
        subTask.setPriority(req.getPriority() != null ? req.getPriority() : TaskPriority.normalize(taskPriority));
        subTask.setStatus(SubTaskStatus.PENDING);
        return subTask;
    }

    /** 解析任务级优先级（N-006 继承用）；task 缺失返回 null（回落 MEDIUM）。 */
    private String resolveTaskPriority(Long taskId) {
        if (taskId == null) {
            return null;
        }
        Task task = taskService.getById(taskId);
        return task != null ? task.getPriority() : null;
    }

    /** TaskTimeline 实体 → TaskTimelineItem DTO。 */
    private TaskTimelineItem toTimelineItem(TaskTimeline e) {
        TaskTimelineItem it = new TaskTimelineItem();
        it.setId(e.getId());
        it.setEventType(e.getEventType());
        it.setRole(e.getRole() != null ? e.getRole().name() : null);
        it.setAgentId(e.getAgentId());
        it.setPayload(e.getPayload());
        it.setCreateTime(e.getCreateTime());
        return it;
    }

    /**
     * 对话消息 → 展示项。
     *
     * <p><b>执行产出在读侧剥掉 {@code EXECUTION_RECORD} 回填块</b>：该块是给回填侧解析用的机器块
     * （生成侧与解析侧同源于 {@link ExecutionRecordProtocol}），对人不具可读性，落到 Markdown 渲染
     * 会变成一个正经二级标题 + {@code SUMMARY:} 行。写侧<b>不改</b>——{@code conversation_message.content}
     * 仍是原始产出，回填链读的也是它；只在返回给客户端这一层剥离，保证 Web / 移动端 / 小程序
     * 拿到的是同一份可读正文，不必各自实现一遍剥离规则。</p>
     */
    private ConversationMessageItem toConversationItem(ConversationMessage m) {
        ConversationMessageItem it = new ConversationMessageItem();
        it.setId(m.getId());
        it.setRole(m.getRole());
        it.setSenderType(m.getSenderType());
        it.setSenderId(m.getSenderId());
        it.setContent(displayContent(m));
        it.setContentType(m.getContentType());
        it.setToolName(m.getToolName());
        it.setSeq(m.getSeq());
        it.setCreateTime(m.getCreateTime());
        return it;
    }

    /** 执行产出剥掉机器回填块；其余消息（用户提问 / 核验结论 / 失败回执）原样返回。 */
    private String displayContent(ConversationMessage m) {
        String content = m.getContent();
        if (content == null || !TimelineEventCode.SUB_TASK_EXECUTE.code().equals(m.getToolName())) {
            return content;
        }
        return ExecutionRecordProtocol.strip(content);
    }

    /**
     * 子任务列表查询（主任务 / 状态 / 负责 Agent 组合过滤）。
     *
     * <p>双返回兼容：不传 page（或 page<=0）返回全量数组，保持 SKILL.md 外部 Agent
     * 不分页调用契约；传 page 返回 {@link PageResult} 分页结构（管理台真分页）。
     * 条件构造已按 §6.3 下沉至 {@link SubTaskService#list}。</p>
     */
    @GetMapping("/list")
    public R<?> list(
            @RequestParam(value = "taskId", required = false) Long taskId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "assignedAgent", required = false) Long assignedAgent,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "pageSize", defaultValue = "20") int pageSize) {
        SubTaskStatus statusFilter = (status != null && !status.isBlank()) ? SubTaskStatus.valueOf(status) : null;
        IPage<SubTaskResponse> result = subTaskService
                .list(taskId, statusFilter, assignedAgent, page, pageSize)
                .convert(SubTaskResponseMapper::toResponse);
        attachTaskTitles(result.getRecords());
        attachAgentNames(result.getRecords());
        if (page == null || page <= 0) {
            return R.ok(result.getRecords());
        }
        return R.ok(PageResult.of(result));
    }

    @GetMapping("/getById/{id}")
    public R<SubTaskResponse> getById(@PathVariable("id") Long id,
                                      @RequestAttribute(value = "_authType", required = false) String authType,
                                      @RequestAttribute(value = "_authId", required = false) Long agentId) {
        // 补主体校验 —— 此前**无任何校验**，任何有效 Agent API Key 都能读任意子任务详情
        // （实测 200；与附件侧修过的 G-014 T04b「凭 attachmentId 读任意附件」同形状）。
        assertSubTaskReadableByAgent(id, authType, agentId);
        SubTask subTask = subTaskService.getById(id);
        if (subTask == null) return R.fail("子任务不存在");
        SubTaskResponse response = SubTaskResponseMapper.toResponse(subTask);
        attachTaskTitles(List.of(response));
        attachAgentNames(List.of(response));
        return R.ok(response);
    }

    /**
     * 执行结果公开读取契约（{@code MA1-2}~{@code MA1-4}，蓝图 §4 MA-1）。
     *
     * <p>只做「选择 + 打包」不重新投影：读 {@code sub_task.context.lastExecution} 组装
     * {@code {format, markdown | parts, sections}}，供各端（Web / 移动端 / 小程序）以声明格式渲染。
     * 独立端点、不塞 {@code SubTaskResponse}：{@code parts} 单行上界约 1.28M 字符，塞进被列表接口
     * 共用的 mapper 会无条件拖大列表 JSON。</p>
     *
     * <p>纯读、无副作用：不写 context、不回填、不落任何状态；主体校验与 {@code getById} 同一条
     * {@link #assertSubTaskReadableByAgent}（Agent 通道仅可读自己名下 / 根任务 Team 成员）。</p>
     */
    @GetMapping("/getExecutionResultById/{id}")
    public R<SubTaskExecutionResultResponse> getExecutionResult(@PathVariable("id") Long id,
                                                                @RequestAttribute(value = "_authType", required = false) String authType,
                                                                @RequestAttribute(value = "_authId", required = false) Long agentId) {
        assertSubTaskReadableByAgent(id, authType, agentId);
        SubTask subTask = subTaskService.getById(id);
        if (subTask == null) return R.fail("子任务不存在");
        SubTaskExecutionResultResponse result =
                SubTaskExecutionResultAssembler.assemble(subTask.getContext(), id);
        return R.ok(result);
    }

    // ══════════════════════════════════════════════════════════
    //  ADR-008 执行期重构：入口 / 编辑 / 回链
    // ══════════════════════════════════════════════════════════

    /**
     * 进入人工重构：{@code BLOCKED} / {@code DEAD_LETTER} / {@code REWORK} / {@code PAUSED}
     * → {@code RESTRUCTURING}。守卫与轮次递增在 Service 内收口。
     */
    @SaCheckPermission("subtask:restructure")
    @PostMapping("/enterRestructuringById/{id}")
    public R<Void> enterRestructuring(@PathVariable("id") Long id,
                                      @RequestParam(value = "reason", required = false) String reason) {
        subTaskService.enterRestructuring(id, reason);
        log.info("子任务进入人工重构: id={}, reason={}", id, reason);
        return R.ok();
    }

    /**
     * 执行期编辑四要素（仅 {@code RESTRUCTURING}）：改动前的值追加进
     * {@code context.restructureHistory}，供回链时的 G5 与后续追溯使用。
     */
    @SaCheckPermission("subtask:restructure")
    @PostMapping("/updateRestructureById/{id}")
    public R<SubTaskView> updateRestructure(@PathVariable("id") Long id,
                                            @RequestBody RestructureUpdateRequest req) {
        Long editorId = StpUtil.isLogin() ? StpUtil.getLoginIdAsLong() : null;
        SubTaskView updated = subTaskService.updateRestructureContent(id, req.getTitle(), req.getContent(),
                req.getDeliverable(), req.getAcceptance(), req.getConstraints(), req.getAcceptanceKind(), editorId);
        log.info("重构要求修订: id={}, editorId={}", id, editorId);
        return R.ok(updated);
    }

    /**
     * 整改完成回派发（{@code RESTRUCTURING → PENDING}）：先跑确定性 G5
     * （下游引用了整改前产出标识而新要求不再产出 → 拒绝并说明是哪条下游、哪个标识）。
     */
    @SaCheckPermission("subtask:restructure")
    @PostMapping("/applyRestructureById/{id}")
    public R<SubTaskView> applyRestructure(@PathVariable("id") Long id) {
        SubTaskView updated = subTaskService.applyRestructure(id);
        log.info("重构整改完成回派发: id={}", id);
        return R.ok(updated);
    }

    /**
     * 「拆出去当主任务」：为重构中的子任务开 ACTIVE 派生会话（幂等）。
     *
     * <p>四段上下文（原要求 / 失败轨迹 / 上游产出 / 下游期待）作为首条用户消息写入；
     * 会话定稿后由 {@code ClarifyFinalizeServiceImpl} 建独立任务 `Y` 并把本子任务置
     * `AWAITING_DERIVED`。</p>
     */
    @SaCheckPermission("subtask:derive")
    @PostMapping("/restructureSessionById/{id}")
    public R<Long> startRestructureSession(@PathVariable("id") Long id,
                                           @RequestParam(value = "plannerAgentId", required = false) Long plannerAgentId) {
        Long conversationId = restructureSessionService.startSession(id, plannerAgentId);
        log.info("重构派生会话已就绪: subTaskId={}, conversationId={}", id, conversationId);
        return R.ok(conversationId);
    }

    @SaCheckPermission("subtask:status")
    @PostMapping("/changeStatus")
    public R<Void> changeStatus(@RequestBody Map<String, Object> body) {
        Long subTaskId = Long.valueOf(body.get("subTaskId").toString());
        String newStatus = (String) body.get("newStatus");
        switch (SubTaskStatus.valueOf(newStatus)) {
            case ASSIGNED -> {
                Object agentId = body.get("agentId");
                if (agentId != null) {
                    subTaskDispatchService.assignPendingSubTask(subTaskId, Long.valueOf(agentId.toString()));
                }
            }
            case IN_PROGRESS -> subTaskService.start(subTaskId);
            case REVIEW -> subTaskService.submit(subTaskId);
            case BLOCKED -> subTaskService.block(subTaskId);
            case DONE -> subTaskService.complete(subTaskId);
            case CANCELLED -> subTaskService.cancel(subTaskId);
            default -> log.warn("不支持的 change-status 操作: {}", newStatus);
        }
        return R.ok();
    }

    @SaCheckPermission("subtask:claim")
    @PostMapping("/claimById/{id}")
    public R<Void> claim(@PathVariable("id") Long id, @RequestParam("agentId") Long agentId) {
        subTaskDispatchService.assignPendingSubTask(id, agentId);
        return R.ok();
    }

    @SaCheckPermission("subtask:execute")
    @PostMapping("/startById/{id}")
    public R<Void> start(@PathVariable("id") Long id) {
        subTaskService.start(id);
        return R.ok();
    }

    @SaCheckPermission("subtask:submit")
    @PostMapping("/submitById/{id}")
    public R<Void> submit(@PathVariable("id") Long id) {
        subTaskService.submit(id);
        return R.ok();
    }

    @SaCheckPermission("subtask:complete")
    @PostMapping("/completeById/{id}")
    public R<Void> complete(@PathVariable("id") Long id) {
        subTaskService.complete(id);
        return R.ok();
    }

    @SaCheckPermission("subtask:rework")
    @PostMapping("/reworkById/{id}")
    public R<Void> rework(@PathVariable("id") Long id, @RequestBody ReworkRequest req) {
        subTaskService.rework(id, req.getReworkAgentId());
        return R.ok();
    }

    @SaCheckPermission("subtask:block")
    @PostMapping("/blockById/{id}")
    public R<Void> block(@PathVariable("id") Long id) {
        subTaskService.block(id);
        return R.ok();
    }

    @SaCheckPermission("subtask:reassign")
    @PostMapping("/reassignById/{id}")
    public R<SubTaskDispatchService.RedispatchResult> reassign(@PathVariable("id") Long id, @Valid @RequestBody ReassignRequest req) {
        // 804：被退避/熔断闸门拦截时返回明确语义（applied=false + reason + nextAllowed），
        // 不再静默返回 code=200 让前端误判「换人成功」。
        return R.ok(subTaskDispatchService.dispatchBlockedSubTask(id, req.getAgentId()));
    }

    /**
     * 人工换人：将 ASSIGNED / IN_PROGRESS / PAUSED 子任务先标记 BLOCKED，
     * 再重新进入调度链改派给指定 Agent。
     *
     * <p>外部 Agent 长时间未完成任务（心跳正常但停滞）、或首个分配不当（子任务卡在
     * ASSIGNED 未开工）时的人工换人入口：后端先 {@code SubTaskService.block} 报告人工阻塞，
     * 再复用 {@code dispatchBlockedSubTask} 走既有熔断 + 选人 + fallback 重调度链。
     * 重派失败时任务停留在 BLOCKED，可再次调用重新调度接口。</p>
     *
     * <p><b>2026-10-05 修 804</b>：闸门判定已提到 {@code block()} 之前，退避时钟改绑
     * {@code last_attempt_time}——「换人」不再被自身刷新的时钟拦截；若确在退避窗口内，
     * 返回 {@code applied=false} + {@code nextAllowed} 且**不改动任务状态**。</p>
     *
     * <p>放开 {@code ASSIGNED}——原先三个改派入口均不收该状态，
     * 人工无法介入「已指派未开工」的子任务，只能等 {@code dispatch.assigned-timeout-minutes}
     * （默认 10 分钟）自动回收。仍受同一重派闸门约束。</p>
     */
    @SaCheckPermission("subtask:redispatch")
    @PostMapping("/redispatchInProgressById/{id}")
    public R<SubTaskDispatchService.RedispatchResult> redispatchInProgress(@PathVariable("id") Long id,
                                        @Valid @RequestBody ReassignRequest req) {
        return R.ok(subTaskDispatchService.redispatchInProgress(id, req.getAgentId()));
    }

    /**
     * 死信人工兜底指派：将 DEAD_LETTER 子任务直接指派给指定 Agent。
     *
     * <p>重分配熔断（reassign_attempt_count 达阈值）后子任务进入 DEAD_LETTER 死信池，
     * 由人工确认目标 Agent 后调用本接口：熔断计数清零 + 直接 ASSIGNED。
     * 死信列表复用现有列表接口按 status=DEAD_LETTER 过滤。</p>
     */
    @SaCheckPermission("subtask:redispatch")
    @PostMapping("/redispatchDeadLetterById/{id}")
    public R<Void> redispatchDeadLetter(@PathVariable("id") Long id,
                                        @Valid @RequestBody ReassignRequest req) {
        subTaskDispatchService.redispatchDeadLetter(id, req.getAgentId());
        return R.ok();
    }

    @SaCheckPermission("subtask:pause")
    @PostMapping("/pauseById/{id}")
    public R<Void> pause(@PathVariable("id") Long id) {
        subTaskService.pause(id);
        return R.ok();
    }

    @SaCheckPermission("subtask:resume")
    @PostMapping("/resumeById/{id}")
    public R<Void> resume(@PathVariable("id") Long id) {
        subTaskService.resume(id);
        return R.ok();
    }

    @SaCheckPermission("subtask:execute")
    @PostMapping("/executeById/{id}")
    public R<Map<String, Object>> execute(@PathVariable("id") Long id) {
        requireAdmin();

        // 1. subTask 存在
        SubTask subTask = subTaskService.getById(id);
        if (subTask == null) {
            return R.fail("子任务不存在");
        }

        // 2. assignedAgent != null
        if (subTask.getAssignedAgentId() == null) {
            return R.fail("子任务未分配 Agent");
        }

        // 3. status 仅允许 ASSIGNED / REWORK / PAUSED
        SubTaskStatus status = subTask.getStatus();
        if (status != SubTaskStatus.ASSIGNED
                && status != SubTaskStatus.REWORK
                && status != SubTaskStatus.PAUSED) {
            return R.fail("子任务状态不允许执行: " + status);
        }

        // 4. 不存在 PENDING/RUNNING 执行记录，防重复发命令
        if (agentExecutionRecordService.hasPendingOrRunning(id)) {
            return R.fail("子任务已有进行中的执行记录，请勿重复触发");
        }

        // LOG-20260904-009：requiredSkills 装箱透传
        // （task 域数据随命令正向传入执行侧，执行侧不再反向查询 task）
        // G-010：改用并集装箱（子任务级 ∪ 任务级），与执行链其余装箱点同源
        ExecutionCommand command = executionCommandService.createAssignedCommand(
                id, subTask.getAssignedAgentId(), "admin-execute",
                subTaskService.mergeSkills(subTask));

        return R.ok(Map.of(
                "recordId", command.getRecordId(),
                "eventId", command.getEventId(),
                "subTaskId", command.getSubTaskId(),
                "agentId", command.getAgentId(),
                "trigger", command.getTrigger()));
    }

    private void requireAdmin() {
        Object type = request.getAttribute(com.helloai.api.interceptor.AuthInterceptor.AUTH_TYPE_KEY);
        if (type == null || !"admin".equals(type.toString())) {
            throw new com.helloai.common.base.BizException(403, "admin only");
        }
    }

    @GetMapping("/listAvailable")
    public R<List<SubTaskResponse>> listAvailable() {
        List<SubTask> list = subTaskService.listAvailable();
        return R.ok(list.stream().map(SubTaskResponseMapper::toResponse).toList());
    }

    @GetMapping("/listMine")
    public R<List<SubTaskResponse>> listMine(@RequestParam("agentId") Long agentId) {
        List<SubTaskResponse> list = subTaskService.listMine(agentId).stream().map(SubTaskResponseMapper::toResponse).toList();
        attachTaskTitles(list);
        attachAgentNames(list);
        return R.ok(list);
    }

    /** 批量回填主任务标题（一次 listByIds 查询，避免逐条 N+1）。 */
    private void attachTaskTitles(List<SubTaskResponse> responses) {
        Set<Long> taskIds = responses.stream()
                .map(SubTaskResponse::getTaskId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (taskIds.isEmpty()) {
            return;
        }
        Map<Long, String> titleMap = new HashMap<>();
        for (Task task : taskService.listByIds(taskIds)) {
            titleMap.put(task.getId(), task.getTitle());
        }
        responses.forEach(r -> r.setTaskTitle(titleMap.get(r.getTaskId())));
    }

    /** 批量回填 Agent 名称（一次 listByIds 查询，避免逐条 N+1）。 */
    private void attachAgentNames(List<SubTaskResponse> responses) {
        Set<Long> agentIds = responses.stream()
                .map(SubTaskResponse::getAssignedAgent)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (agentIds.isEmpty()) {
            return;
        }
        Map<Long, String> nameMap = new HashMap<>();
        agentService.listByIds(agentIds).forEach(a -> nameMap.put(a.getId(), a.getName()));
        responses.forEach(r -> r.setAssignedAgentName(nameMap.get(r.getAssignedAgent())));
    }
}
