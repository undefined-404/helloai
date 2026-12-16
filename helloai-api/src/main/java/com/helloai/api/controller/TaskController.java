package com.helloai.api.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.helloai.api.dto.PageResult;
import com.helloai.api.dto.subtask.DraftUpdateRequest;
import com.helloai.api.dto.task.CreateTaskRequest;
import com.helloai.api.dto.task.ReleaseWorkspaceLeaseRequest;
import com.helloai.api.dto.task.ResolvePlanDecisionsRequest;
import com.helloai.api.dto.task.TaskQueuePositionResponse;
import com.helloai.api.dto.task.TaskFinalReportResponse;
import com.helloai.api.dto.task.TaskMemberView;
import com.helloai.api.dto.task.TaskRelatedCounts;
import com.helloai.api.dto.task.UpdateTaskStatusRequest;
import com.helloai.common.base.R;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.FinalReportStatus;
import com.helloai.common.constant.TaskStatus;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.planner.service.PlannerAnalysisService;
import com.helloai.core.planner.service.PlanDecisionService;
import com.helloai.core.planner.port.PlanReviewView;
import com.helloai.core.planner.service.ProgressLedgerService;
import com.helloai.core.planner.port.ProgressLedgerView;
import com.helloai.core.planner.service.RestructureSessionService;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.entity.TaskIteration;
import com.helloai.core.agent.service.AgentInboxService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.task.service.TaskAgentMemberService;
import com.helloai.core.task.service.TaskDeliverableService;
import com.helloai.core.task.service.TaskFinalReportService;
import com.helloai.core.task.service.TaskIterationService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskWorkspaceQueueService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/tasks")
@RequiredArgsConstructor
public class TaskController {

    private final TaskService taskService;
    /** ADR-008 §5：草案期「拆出去」开派生会话（对话确认终稿后再建 Y）。 */
    private final RestructureSessionService restructureSessionService;
    /** 任务实际参与成员（详情页成员区）。 */
    private final TaskAgentMemberService taskAgentMemberService;
    private final AgentService agentService;
    private final AgentInboxService agentInboxService;
    private final PlannerAnalysisService plannerAnalysisService;
    /** 方案审阅阶段的高影响未决项：用户决策 / 显式假设写回并重新自检。 */
    private final PlanDecisionService planDecisionService;
    /** `RT-9`：需求 → 任务 → 验收 / 派生任务的只读进度投影。 */
    private final ProgressLedgerService progressLedgerService;
    private final TaskDeliverableService taskDeliverableService;
    private final TaskFinalReportService taskFinalReportService;
    private final TaskIterationService taskIterationService;
    /** `GT-14-C`：工作区执行队列（排队位置 / 人工释放）。 */
    private final TaskWorkspaceQueueService taskWorkspaceQueueService;

    @SaCheckPermission("task:add")
    @PostMapping
    public R<Task> create(@Valid @RequestBody CreateTaskRequest req) {
        // GT-5：context 是白名单键，不是自由透传。非法键整单拒绝而非静默丢弃——
        // 静默丢弃会让调用方以为「仓库地址已写入」，直到派发时才报「未声明 context.repoUrl」。
        List<String> illegalKeys = illegalContextKeys(req.getContext());
        if (!illegalKeys.isEmpty()) {
            return R.fail("context 含不允许写入的键: " + illegalKeys
                    + "；本接口只接受 " + CreateTaskRequest.ALLOWED_CONTEXT_KEYS
                    + "（其余键各有专门写方，直写会与拆解链 / 派发链抢写）");
        }
        Task task = taskService.createTask(req.getTitle(), req.getDescription(), req.getSlaMinutes(),
                req.getAgentPolicy(), req.getRequiredSkills(), req.getTaskArchetype(), req.getContext());

        // 修复: 创建任务后通知所有 PLANNER
        try {
            List<Agent> planners = agentService.listByRole(AgentRole.PLANNER);
            String eventId = "task.create." + task.getId() + "." + System.currentTimeMillis();
            for (Agent planner : planners) {
                agentInboxService.send(planner.getId(), eventId, "task.created",
                        "新任务需要规划: " + req.getTitle(),
                        req.getDescription() != null ? req.getDescription() : "请查看详情",
                        "task", task.getId(), "HIGH");
            }
            log.info("已通知 {} 个 PLANNER Agent", planners.size());
        } catch (Exception e) {
            log.warn("任务创建后通知 PLANNER 失败: taskId={}", task.getId(), e);
        }

        return R.ok(task);
    }

    @GetMapping("/list")
    public R<?> list(
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "pageSize", defaultValue = "20") int pageSize,
            @RequestParam(value = "status", required = false) String status) {
        TaskStatus taskStatus = (status != null && !status.isBlank()) ? TaskStatus.valueOf(status) : null;
        IPage<Task> result = taskService.pageTasks(taskStatus, page, pageSize);

        // 前端直接使用列表（不传 page 时返回全部）
        if (page == null || page <= 0) {
            return R.ok(result.getRecords());
        }
        return R.ok(PageResult.of(result));
    }

    @GetMapping("/getById/{id}")
    public R<Task> getById(@PathVariable("id") Long id) {
        Task task = taskService.getById(id);
        if (task == null) return R.fail("任务不存在");
        return R.ok(task);
    }

    /** `RT-9` ProgressLedger 只读投影（既有任务详情族；不推进任何状态）。 */
    @GetMapping("/getById/{id}/progressLedger")
    public R<ProgressLedgerView> progressLedger(@PathVariable("id") Long id) {
        return R.ok(progressLedgerService.getByTaskId(id));
    }

    /**
     * 任务的实际参与成员。
     *
     * <p><b>为什么单开一个端点而不塞进 getById</b>：成员是列表型附加信息，
     * 塞进任务主体会让每个任务查询都多一次成员表扫描；且详情页可单独刷新成员
     * （执行中成员会变化），不必重拉整个任务。</p>
     *
     * <p>口径：只返回 {@code task_agent_member}（实际参与，加入过即成员），
     * 不含团队编制成员（{@code team_member}，后续归入「专家团」）。</p>
     */
    @GetMapping("/getById/{id}/members")
    public R<List<TaskMemberView>> listMembers(@PathVariable("id") Long id) {
        List<com.helloai.core.task.entity.TaskAgentMember> members =
                taskAgentMemberService.listMembers(id);
        if (members.isEmpty()) {
            return R.ok(List.of());
        }
        // 批量补 Agent 展示属性（一次查询；缺失的 Agent 说明已删除，name 置 null 由前端回退短 ID）
        List<Long> agentIds = members.stream()
                .map(com.helloai.core.task.entity.TaskAgentMember::getAgentId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, com.helloai.core.agent.port.AgentProfileSnapshot> profiles =
                agentService.listProfilesByIds(agentIds).stream()
                        .collect(java.util.stream.Collectors.toMap(
                                com.helloai.core.agent.port.AgentProfileSnapshot::id,
                                p -> p, (a, b) -> a));
        List<TaskMemberView> views = members.stream()
                .map(m -> {
                    var p = m.getAgentId() != null ? profiles.get(m.getAgentId()) : null;
                    return new TaskMemberView(
                            m.getAgentId(),
                            p != null ? p.name() : null,
                            p != null && p.role() != null ? p.role().name() : null,
                            p != null && p.accessType() != null ? p.accessType().name() : null,
                            p != null && p.onlineStatus() != null ? p.onlineStatus().name() : null,
                            m.getJoinSource(),
                            m.getStatus(),
                            m.getJoinTime());
                })
                .toList();
        return R.ok(views);
    }

    @SaCheckPermission("task:edit")
    @PostMapping("/updateStatusById/{id}")
    public R<Task> updateStatus(@PathVariable("id") Long id,
                                 @Valid @RequestBody UpdateTaskStatusRequest req) {
        Task task = taskService.updateStatus(id, TaskStatus.valueOf(req.getStatus()));
        if (task == null) return R.fail("任务不存在");
        return R.ok(task);
    }

    /**
     * `GT-14-C`：任务在工作区执行队列中的位置（现算，不落列）。
     *
     * <p>按 API 字段断言即可验证串行口径：同 workspace 内第二个任务应返回
     * {@code queuePosition=2 / queueTotal=2}（第一单 IN_PROGRESS 占队头）。</p>
     */
    @GetMapping("/queuePosition/{id}")
    public R<TaskQueuePositionResponse> queuePosition(@PathVariable("id") Long id) {
        TaskWorkspaceQueueService.QueuePosition position = taskWorkspaceQueueService.queuePosition(id);
        TaskQueuePositionResponse resp = new TaskQueuePositionResponse();
        resp.setTaskId(position.taskId());
        resp.setStatus(position.status());
        resp.setWorkspaceId(position.workspaceId());
        resp.setQueuePosition(position.position());
        resp.setQueueTotal(position.total());
        return R.ok(resp);
    }

    /**
     * `GT-14-C`：人工强制释放工作区租约（D2 唯一让位口，{@code release_reason} 必填）。
     */
    @SaCheckPermission("task:edit")
    @PostMapping("/workspaceLease/releaseById/{id}")
    public R<Void> releaseWorkspaceLease(@PathVariable("id") Long id,
                                         @Valid @RequestBody ReleaseWorkspaceLeaseRequest req) {
        taskWorkspaceQueueService.releaseManually(id, req.getReleaseReason());
        return R.ok();
    }

    @SaCheckPermission("task:edit")
    @PutMapping("/updateById/{id}")
    public R<Task> update(@PathVariable("id") Long id, @RequestBody CreateTaskRequest req) {
        // GT-5：更新路径刻意不支持改 context。改了 repoUrl 意味着「已克隆的仓库要换」——
        // 旧仓库目录、已建的执行者分支、已落库的 gitDispatch 全都属旧地址，
        // 换地址的正确处置（是否保留旧分支、已提交的代码怎么办）尚未定义，
        // 静默改掉只会让审计去读一份地址与声明不符的仓库。显式拒绝好过假装成功。
        if (req.getContext() != null && !req.getContext().isEmpty()) {
            return R.fail("当前不支持通过更新接口修改 context（含仓库声明）："
                    + "已克隆的仓库与已建的执行者分支都绑定在原地址上，换地址的处置尚未定义。"
                    + "如需改仓库，请新建任务。");
        }
        Task task = taskService.updateTask(id, req.getTitle(), req.getDescription(), req.getSlaMinutes(),
                req.getAgentPolicy(), req.getRequiredSkills(), req.getTaskArchetype());
        if (task == null) return R.fail("任务不存在");
        return R.ok(task);
    }

    // ══════════════════════════════════════════════════════════
    //  重新发布（重置 PENDING + 重新通知 PLANNER，不触碰子任务）
    // ══════════════════════════════════════════════════════════

    @SaCheckPermission("task:republish")
    @PostMapping("/republishById/{id}")
    public R<Task> republish(@PathVariable("id") Long id) {
        return R.ok(taskService.republish(id));
    }

    // ══════════════════════════════════════════════════════
    //  Planner 平台内拆解（草案生成 / 查看 / 确认 / 拒绝，编排全在 core）
    // ══════════════════════════════════════════════════════

    @SaCheckPermission("task:plan")
    @PostMapping("/planById/{id}")
    public R<List<SubTaskView>> plan(@PathVariable("id") Long id) {
        return R.ok(plannerAnalysisService.decompose(id));
    }

    @GetMapping("/findPlanByTaskId/{id}")
    public R<List<SubTaskView>> listPlanDrafts(@PathVariable("id") Long id) {
        // `TD-16d-4` 读侧换源：草案列表从暂存区取；镜像无当前轮 ACTIVE 行时
        // 服务内部回落 sub_task（存量未双写草案），对外契约不变。
        return R.ok(plannerAnalysisService.listDraftsFromStaging(id));
    }

    @SaCheckPermission("task:confirm-plan")
    @PostMapping("/confirmPlanByTaskId/{id}")
    public R<List<SubTaskView>> confirmPlan(@PathVariable("id") Long id) {
        return R.ok(plannerAnalysisService.confirmPlan(id));
    }

    @SaCheckPermission("task:reject-plan")
    @PostMapping("/rejectPlanByTaskId/{id}")
    public R<Map<String, Object>> rejectPlan(@PathVariable("id") Long id) {
        int cancelled = plannerAnalysisService.rejectPlan(id);
        return R.ok(Map.of("taskId", id, "cancelledCount", cancelled));
    }

    // ══════════════════════════════════════════════════════════════
    //  `d-3b-2`：草案写路径按位置编号 code 定位（取代 /sub-tasks/*DraftById/{id}）
    //
    //  为什么必须带 taskId：code 只在任务内唯一，不同任务同日拆解必然同码。
    // ══════════════════════════════════════════════════════════════

    /** 草案人工修订（按 code）：技能指派 / 执行约束 / 不确定性 / 验收判据，null = 不修改。 */
    @SaCheckPermission("subtask:edit")
    @PutMapping("/updateDraftByCode/{taskId}/{code}")
    public R<Void> updateDraftByCode(@PathVariable("taskId") Long taskId,
                                     @PathVariable("code") String code,
                                     @Valid @RequestBody DraftUpdateRequest req) {
        plannerAnalysisService.updateDraftByCode(taskId, code, req.getRequiredSkills(),
                req.getConstraints(), req.getUncertainties(), req.getAcceptanceKind());
        log.info("草案修订（按 code）: taskId={}, code={}", taskId, code);
        return R.ok();
    }

    /**
     * 单条草案派生（按 code，ADR-008 §5）：一条草案 → 独立任务 `Y` 并触发 `Y` 的拆解。
     *
     * <p>幂等：同一草案重复调用返回同一个 `Y`，仅在其仍未开始拆解时补触发。草案本身
     * 不被修改（`node_state` 保持 `ACTIVE`），确认时才物化为 `AWAITING_DERIVED` / `DONE`。</p>
     */
    @SaCheckPermission("task:plan")
    @PostMapping("/deriveDraftByCode/{taskId}/{code}")
    public R<TaskView> deriveDraftByCode(@PathVariable("taskId") Long taskId,
                                         @PathVariable("code") String code) {
        TaskView derived = plannerAnalysisService.deriveDraftByCode(taskId, code);
        log.info("草案派生（按 code）: taskId={}, code={}, derivedTaskId={}",
                taskId, code, derived == null ? null : derived.id());
        return R.ok(derived);
    }

    /**
     * 单条草案派生**会话**（按 code，ADR-008 §5 对话版）：
     * 先开一条 ACTIVE 需求会话，把草案四要素 / 上下游草案 / 已声明的执行环境写进首条用户
     * 消息，让用户与 Planner 把「仓库在哪、运行时有什么、数据源是哪种」问清楚；定稿时由
     * {@code ClarifyFinalizeServiceImpl} 建派生任务 `Y`。
     *
     * <p><b>为什么不再直接派生</b>：直接派生时 Y 立刻自拆，拆解提示词看不到任何执行前提，
     * 子任务只能写「仓库中」这类无指代表述，执行侧必然因缺仓库检出而人工介入。</p>
     *
     * <p>幂等：同一草案已有 ACTIVE 派生会话时返回同一个 id。</p>
     */
    @SaCheckPermission("task:plan")
    @PostMapping("/draftDeriveSession/{taskId}/{code}")
    public R<Long> startDraftDeriveSession(@PathVariable("taskId") Long taskId,
                                           @PathVariable("code") String code,
                                           @RequestParam(value = "plannerAgentId", required = false)
                                           Long plannerAgentId) {
        Long conversationId = restructureSessionService.startDraftSession(taskId, code, plannerAgentId);
        log.info("草案派生会话已就绪: taskId={}, code={}, conversationId={}", taskId, code, conversationId);
        return R.ok(conversationId);
    }

    /** 单条草案重生成（按 code）：同粒度重写四要素（title / dependsOn 不变量）。 */
    @SaCheckPermission("subtask:edit")
    @PostMapping("/regenerateDraftByCode/{taskId}/{code}")
    public R<SubTaskView> regenerateDraftByCode(@PathVariable("taskId") Long taskId,
                                                @PathVariable("code") String code) {
        SubTaskView updated = plannerAnalysisService.regenerateDraftByCode(taskId, code);
        log.info("草案重生成（按 code）: taskId={}, code={}", taskId, code);
        return R.ok(updated);
    }

    /**
     * 删除单条草案（`SP-16` 人工收尾）：作废该位置并清理其余草案对它的依赖引用。
     *
     * <p>与整批「拒绝并重拆」不同，这是批内减法：其余草案保持 ACTIVE，删完后可再调
     * {@link #recheckPlanDrafts} 重新自检。已派生草案、唯一草案、非待确认态一律 400。</p>
     */
    @SaCheckPermission("subtask:edit")
    @DeleteMapping("/deleteDraftByCode/{taskId}/{code}")
    public R<Map<String, Object>> deleteDraftByCode(@PathVariable("taskId") Long taskId,
                                                    @PathVariable("code") String code) {
        Map<String, Object> result = plannerAnalysisService.deleteDraftByCode(taskId, code);
        log.info("草案已删除（按 code）: taskId={}, code={}", taskId, code);
        return R.ok(result);
    }

    /**
     * 重新自检当前草案批（`SP-16`）：只跑规则闸并回写 {@code context.gateFindings}。
     *
     * <p>不推任务态、不触发语义门模型调用（语义门仍只在确认时付一次），供人工删改草案后
     * 确认方案已收敛。</p>
     */
    @SaCheckPermission("task:plan")
    @PostMapping("/recheckPlanDrafts/{taskId}")
    public R<Map<String, Object>> recheckPlanDrafts(@PathVariable("taskId") Long taskId) {
        Map<String, Object> result = plannerAnalysisService.recheckPlanDrafts(taskId);
        log.info("草案重新自检: taskId={}, result={}", taskId, result);
        return R.ok(result);
    }

    /**
     * 方案审阅阶段处理高影响未决项：写回任务规划输入副本（不改 final_package），
     * 立即重新自检并返回新的只读审阅摘要。
     */
    @SaCheckPermission("task:plan")
    @PostMapping("/{id}/decisions")
    public R<PlanReviewView> resolvePlanDecisions(@PathVariable("id") Long id,
                                                  @RequestBody ResolvePlanDecisionsRequest request) {
        List<PlanDecisionService.Decision> decisions = request == null
                || request.getDecisions() == null ? List.of()
                : request.getDecisions().stream()
                .map(item -> new PlanDecisionService.Decision(
                        item == null ? null : item.getRequirementRef(),
                        item == null ? null : item.getMode(),
                        item == null ? null : item.getAnswer(),
                        item == null ? null : item.getReason()))
                .toList();
        PlanReviewView result = planDecisionService.resolve(id, decisions);
        log.info("方案未决项已处理: taskId={}, decisions={}, pending={}", id, decisions.size(),
                result.pendingDecisions() == null ? 0 : result.pendingDecisions().size());
        return R.ok(result);
    }

    // ══════════════════════════════════════════════════════════
    //  交付物下载（实时聚合 zip，聚合编排全在 TaskDeliverableService）
    // ══════════════════════════════════════════════════════════

    @GetMapping("/downloadDeliverablesByTaskId/{id}")
    public ResponseEntity<byte[]> downloadDeliverables(@PathVariable("id") Long id) {
        TaskDeliverableService.DeliverablePackage pkg = taskDeliverableService.buildZip(id);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(pkg.fileName(), StandardCharsets.UTF_8)
                .build());
        headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        return new ResponseEntity<>(pkg.content(), headers, HttpStatus.OK);
    }

    // ══════════════════════════════════════════════════════════
    //  最终整合报告（Planner 整合全部子任务产出，编排全在 TaskFinalReportService）
    // ══════════════════════════════════════════════════════════

    @GetMapping("/findFinalReportByTaskId/{id}")
    public R<TaskFinalReportResponse> getFinalReport(@PathVariable("id") Long id) {
        Task task = taskService.getById(id);
        if (task == null) {
            return R.fail(404, "任务不存在: " + id);
        }
        return R.ok(toFinalReportResponse(task));
    }

    @SaCheckPermission("task:report")
    @PostMapping("/generateFinalReportByTaskId/{id}")
    public R<TaskFinalReportResponse> generateFinalReport(@PathVariable("id") Long id) {
        return R.ok(toFinalReportResponse(taskFinalReportService.generate(id)));
    }

    @SaCheckPermission("task:report")
    @PostMapping("/rollbackFinalReportByTaskId/{id}")
    public R<TaskFinalReportResponse> rollbackFinalReport(@PathVariable("id") Long id) {
        return R.ok(toFinalReportResponse(taskFinalReportService.rollback(id)));
    }

    // ══════════════════════════════════════════════════════════
    //  历史任务迭代记录回填（一次性，按需触发）
    // ══════════════════════════════════════════════════════════

    @SaCheckPermission("task:report")
    @PostMapping("/backfillTaskIterations")
    public R<Map<String, Object>> backfillTaskIterations() {
        int count = taskIterationService.backfillHistory();
        return R.ok(Map.of("backfilledCount", count));
    }

    @GetMapping("/findTaskIterationsByTaskId/{id}")
    public R<List<TaskIteration>> findTaskIterationsByTaskId(@PathVariable("id") Long id) {
        return R.ok(taskIterationService.listByTaskId(id));
    }

    private TaskFinalReportResponse toFinalReportResponse(Task task) {
        TaskFinalReportResponse vo = new TaskFinalReportResponse();
        vo.setTaskId(task.getId());
        vo.setContent(task.getFinalReport());
        vo.setAgentId(task.getFinalReportAgentId());
        vo.setGeneratedAt(task.getFinalReportTime());
        vo.setStatus(task.getFinalReportStatus());
        // §12.1 上一版槽：hasPrev 驱动前端「恢复上一版」按钮显隐；prevGeneratedAt 供展示上一版生成时间
        vo.setHasPrev(task.getFinalReportPrev() != null && !task.getFinalReportPrev().isBlank());
        vo.setPrevGeneratedAt(task.getFinalReportPrevTime());
        if (task.getFinalReportAgentId() != null) {
            Agent agent = agentService.getById(task.getFinalReportAgentId());
            vo.setAgentName(agent != null ? agent.getName() : null);
        }
        return vo;
    }

    // ══════════════════════════════════════════════════════════
    //  关联数据统计（删除前风险提示）
    // ══════════════════════════════════════════════════════════

    @GetMapping("/listRelatedCountsByTaskId/{id}")
    public R<TaskRelatedCounts> listRelatedCounts(@PathVariable("id") Long id) {
        return R.ok(toRelatedCounts(taskService.getRelatedCounts(id)));
    }

    // ══════════════════════════════════════════════════════════
    //  级联删除（子任务/死信/收件箱未读消息一并物理清理）
    //  注：DELETE 带 body 不符合语义，按 §10.2 路由风格改为 POST
    // ══════════════════════════════════════════════════════════

    @SaCheckPermission("task:delete")
    @PostMapping("/deleteById/{id}")
    public R<TaskRelatedCounts> delete(@PathVariable("id") Long id,
                                       @RequestBody Map<String, String> body) {
        String confirmTitle = body.get("confirmTitle");
        if (confirmTitle == null || confirmTitle.isBlank()) {
            return R.fail("请输入任务标题以确认删除");
        }
        return R.ok(toRelatedCounts(taskService.deleteTaskCascade(id, confirmTitle)));
    }

    /**
     * 挑出 {@code context} 里不在白名单内的键（`GT-5`）。
     *
     * <p><b>为什么返回列表而不是第一个非法键</b>：调用方一次写错多个键时，逐个报错要试多轮；
     * 一次列全才能一次改完。</p>
     *
     * <p><b>为什么 null 键也算非法</b>：JSON 的 {@code "": {...}} 会被反序列化成空串键，
     * 落进 {@code context} 后既取不到也用不上，且会让「context 到底有哪些键」不可枚举。</p>
     */
    private static List<String> illegalContextKeys(Map<String, Object> context) {
        if (context == null || context.isEmpty()) {
            return List.of();
        }
        return context.keySet().stream()
                .filter(key -> key == null || !CreateTaskRequest.ALLOWED_CONTEXT_KEYS.contains(key))
                .toList();
    }

    private TaskRelatedCounts toRelatedCounts(Map<String, Object> counts) {
        TaskRelatedCounts vo = new TaskRelatedCounts();
        vo.setTaskId((Long) counts.get("taskId"));
        vo.setTaskTitle((String) counts.get("taskTitle"));
        vo.setSubTaskCount((Integer) counts.get("subTaskCount"));
        vo.setActiveSubTaskCount((Integer) counts.get("activeSubTaskCount"));
        vo.setDeadLetterCount((Integer) counts.get("deadLetterCount"));
        vo.setModuleCount((Integer) counts.get("moduleCount"));
        vo.setReviewCount((Integer) counts.get("reviewCount"));
        vo.setExecutionCount((Integer) counts.get("executionCount"));
        vo.setUnreadInboxCount((Integer) counts.get("unreadInboxCount"));
        vo.setTimelineCount((Integer) counts.get("timelineCount"));
        return vo;
    }
}
