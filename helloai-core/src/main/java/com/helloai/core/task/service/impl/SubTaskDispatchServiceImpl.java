package com.helloai.core.task.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.common.base.NoCandidateAgentException;
import com.helloai.common.config.AgentDispatchProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.AgentStatus;
import com.helloai.common.constant.ManualInterventionReasons;
import com.helloai.common.constant.RetryPolicy;
import com.helloai.common.util.SubTaskRound;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.common.constant.TaskStatus;
import com.helloai.core.agent.AgentCapability;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.executor.AgentSelector;
import com.helloai.core.agent.executor.AgentSelector.AgentSelectionConstraints;
import com.helloai.core.agent.executor.DispatchDecisionSnapshot;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.CircuitBreakerAlertService;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.mapper.SubTaskMapper;
import com.helloai.core.task.policy.TaskAgentPolicy;
import com.helloai.core.agent.port.TaskDispatchPort;
import com.helloai.core.agent.port.TaskDispatchPort.DispatchConstraints;
import com.helloai.core.agent.runtime.git.GitDispatchPayload;
import com.helloai.core.agent.runtime.git.GitDispatchPreparer;
import com.helloai.core.agent.runtime.workspace.WorkspaceLeaseService;
import com.helloai.core.agent.runtime.git.StartFrom;
import com.helloai.core.agent.runtime.git.StartFromRecorder;
import com.helloai.core.agent.runtime.git.StartTrigger;
import com.helloai.core.task.service.SubTaskDispatchService;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.SubTaskStateMachineService;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 子任务调度分配服务实现。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SubTaskDispatchServiceImpl implements SubTaskDispatchService {

    private final SubTaskService subTaskService;
    private final TaskDispatchPort taskDispatchPort;
    private final TaskTimelineService taskTimelineService;
    private final AgentSelector agentSelector;
    private final AgentService agentService;
    private final SubTaskMapper subTaskMapper;
    private final AgentDispatchProperties agentDispatchProperties;
    private final TaskService taskService;
    /** 运行告警（熔断 / 无候选共用 webhook 通道；G-015 收口接入无候选告警）。 */
    private final CircuitBreakerAlertService alertService;
    /** 派发前的 git 前置（`GT-4`：建执行者分支 + 产出四项载荷）。 */
    private final GitDispatchPreparer gitDispatchPreparer;

    /**
     * `GT-14-C`：工作区串行租约。派发是「执行权」的唯一消费口，排队状态与租约在这里兜底：
     * 任务 {@code QUEUED} ⇒ 直接跳过；{@code IN_PROGRESS} 的项目任务若租约已失（重启 / 过期 /
     * 手工释放）则重新抢占，抢不到就回 QUEUED——保证任何派发路径都不会绕过租约执行。
     */
    private final WorkspaceLeaseService workspaceLeaseService;

    /**
     * 状态迁移唯一入口（`GT-5`：派发前置不满足时落 BLOCKED）。
     *
     * <p>直写 {@code sub_task.status} 会绕过 {@code SubTaskStateMachine} 的合法性校验与
     * 时间线 / 通知副作用（CODE_STYLE §4.3.2「所有状态写入仍须经状态机类」）。</p>
     */
    private final SubTaskStateMachineService subTaskStateMachineService;

    /**
     * `§6.52` 执行密集闸的能力侧判定（<b>含沙箱通道</b>）。
     *
     * <p>口径与 {@code ResilientDispatcher#isExecutionDenseMismatch} 严格一致，判据本体单源在
     * {@link AgentCapability#hasLocalExecutionCapability(Agent, boolean)}——两处各写一份必然分叉，
     * 症状是「首派放行、回退拦下」。</p>
     *
     * <p><b>为什么用快照上的 {@code localExecutionCapable()} 做前置短路</b>：快照字段是
     * {@code hasLocalExecutionCapability(entity)} 的<b>不含沙箱</b>版本（纯实体字段派生）。它判
     * {@code true} 时结论已定（CLI_CLIENT 或真挂了 MCP），无需再查库拿实体；只有它判 {@code false}
     * 时才需要按沙箱通道复核。这样既不改快照语义（那里还兼着 A 能力闸的读法），又不多查一次库。</p>
     *
     * @param snapshot 候选 Agent 的只读快照（可为 null：与原 {@code localExecutionCapable()} 同口径，
     *                 null 视为具备，保证「缺失提交者不误拦」）
     * @return true-具备本机执行能力
     */
    private boolean isLocalExecutionCapable(AgentProfileSnapshot snapshot) {
        if (snapshot == null || snapshot.localExecutionCapable()) {
            return true;
        }
        Agent entity = agentService.getById(snapshot.id());
        return AgentCapability.hasLocalExecutionCapability(entity, sandboxProperties.isEnabled());
    }

    /**
     * 沙箱执行通道启用事实源（`§6.52` 判据订正，2026-11-29）。
     *
     * <p><b>为什么 fallback 侧也要它</b>：执行密集闸在两处判定——派发前置（{@code ResilientDispatcher}）
     * 与 N11 外部回退（本类）。两处若口径不一致，症状是「首派放行了、回退时又拦下」，而日志两处
     * 各说各话、极难归因（判据 4：同一事实双处判定必分叉）。故同读 {@code OpenSandboxProperties#isEnabled()}，
     * 与 {@code SandboxExecutionToolContributor} 的「工具是否在册」同源。</p>
     *
     * <p><b>★只作用于执行密集闸，不作用于 A 能力闸</b>：紧邻的「需读原始附件」判定继续用
     * {@code hasStructuredAttachmentReadCapability}（判据不变）——沙箱能跑 shell 不等于能把
     * {@code xlsx} 解成结构化列。两条闸刻意分开，此处正是它兑现价值的地方。</p>
     */
    private final com.helloai.common.config.OpenSandboxProperties sandboxProperties;

    /**
     * 重派退避序列（秒）：按已消耗的 {@code attempt_total} 逐级放大（G-015 B2.2）。
     *
     * <p>背景（v3 实测）：心跳抖动会在 3 分钟内打满 5 次预算直入死信，导致下游 DAG 级联卡死。
     * 加入退避后，第 1 次重派后等 60s、第 2 次后 180s、第 3 次后 600s、第 4 次及以后 1800s，
     * 让瞬时抖动自然恢复而不是立刻耗尽预算。</p>
     *
     * <p><b>退避时钟 = {@code sub_task.last_attempt_time}（V102，804）</b>：
     * 仅由 {@code incrementAttemptTotal} 原子写入，与尝试严格同源。
     * 此前误用 {@code update_time}——而 {@code block()}/{@code resume()}/{@code changeStatus()}/
     * {@code resetToPendingForDispatch()} 都会 {@code updateById} 刷新它，导致「换人」入口
     * 先 {@code block()} 再重派时闸门读到被自身刷新的 now，{@code nextAllowed = now + 600s}
     * 必然拦截（attempt_total ≥ 1 时「换人」100% 静默失败）。</p>
     *
     * <p><b>★ 起本表只作用于 {@link GatePurpose#AUTO}</b>：人工「换人」豁免退避。
     * 实测 7443——12:14:42 由 {@code job-scheduler} 的自动重派写入 {@code last_attempt_time}
     * （attempt_total=4 ⇒ 第 4 档 1800s），随后人工 5 次点击全被判 {@code backoff}，只能干等 30 分钟；
     * 而退避本身<b>不消耗预算</b>，豁免它对熔断零副作用。</p>
     */
    private static final int[] REASSIGN_BACKOFF_SECONDS = {60, 180, 600, 1800};

    /**
     * N11 回退的排序键：{@code score} 降序（{@code null} 视为最小）。
     *
     * <p>抽成常量是为了让「选中谁」与「快照里的名次」用<b>同一个比较器</b>——
     * 两处各写一遍 {@code Comparator.comparing(...)} 迟早会漂移（判据 4）。</p>
     */
    private static final Comparator<AgentProfileSnapshot> SCORE_DESC =
            Comparator.comparing(AgentProfileSnapshot::score,
                    Comparator.nullsFirst(Comparator.naturalOrder()));

    @Override
    public RedispatchResult dispatchBlockedSubTask(Long subTaskId, Long preferredAgentId) {
        // 人工显式指令（前端「换人 / 重新调度」）
        return dispatchBlockedSubTask(subTaskId, preferredAgentId, GatePurpose.MANUAL);
    }

    /**
     * BLOCKED 重派主链（人工 / 自动共用），差异仅在闸门用途 {@link GatePurpose}。
     *
     * <p><b>为什么必须区分</b>：退避是给「自动巡检探测心跳抖动」用的时间冷却，
     * 本意是「别在 3 分钟内烧完 5 次预算」。人工「换人」是显式指令、天然不会空转，却被同一道冷却挡在门外——
     * 实测 7443：12:14:42 由 {@code job-scheduler} 的**自动**重派写入 {@code last_attempt_time}，
     * 随后人工在 12:16:58 / 12:17:06 / 12:17:32 / 12:36:03 / 12:41:00 五次点击全部被拦，
     * 每次只换来一句「最早可于 12:44:42 重试」。<b>自动路径点着的火，烧掉了人工的自救权。</b></p>
     *
     * <p>退避**不消耗预算**，故人工豁免它对熔断零副作用；熔断（预算耗尽）对人工仍生效，
     * 但**不再顺手转死信**——判定函数不该有副作用（见 {@code LOG-20261025-006} §四）。</p>
     */
    private RedispatchResult dispatchBlockedSubTask(Long subTaskId, Long preferredAgentId, GatePurpose purpose) {
        // 重分配闸门（熔断 + 退避）：命中则落 sub_task_redispatch_skipped + 返回明确语义，
        // 不再静默 return（804 可观测性）。
        ReassignGateDecision gate = evaluateReassignGate(subTaskId, purpose);
        if (gate.blocked()) {
            recordRedispatchSkipped(subTaskId, gate);
            log.info("BLOCKED 重派被闸门拦截，未改动子任务: subTaskId={}, purpose={}, reason={}, nextAllowed={}",
                    subTaskId, purpose, gate.reason(), gate.nextAllowed());
            return RedispatchResult.ofSkipped(gate.reason(), gate.nextAllowed());
        }
        accumulateReassignAttempt(subTaskId);
        // ── 派发前置：作废在飞的旧执行记录（D1）──
        // 现场（子任务 2113947248843329537）：人工 block() 后改派，旧记录仍 RUNNING
        //（模型进程还在跑，已 4 分 45 秒），createAssignedCommand 的
        //「子任务已有进行中的执行记录」守卫直接拒建命令 ⇒ 改派 100% 失败，
        // 子任务停在 ASSIGNED 无命令可消费；10 分钟后 AssignedSubTaskTimeoutTask 回收，
        // 仍被同一条记录二次挡住 ⇒ 用户反复点「改派」都只得到「暂时没有空闲的执行 Agent」。
        // 语义 = 「这次执行作废」而非「执行失败」：旧进程跑完的回写会被记录 CAS 与
        // 子任务状态守卫双重丢弃，与既有超时补偿路径同一套语义（不新增分支）。
        // best-effort：收口本身失败不阻断改派（与同链路其他观测写同口径），
        // 失败会以「派单失败 + 真实 message」暴露在时间线上，不再伪装成「没有空闲 Agent」。
        int superseded = 0;
        try {
            superseded = taskDispatchPort.releaseInFlightExecution(
                    subTaskId, "改派顶替旧执行（" + purpose + "）");
        } catch (Exception e) {
            log.warn("改派前作废在飞旧执行失败（不阻断改派）: subTaskId={}, err={}", subTaskId, e.getMessage());
        }
        SubTask subTask = subTaskService.resetToPendingForDispatch(
                subTaskId, Set.of(SubTaskStatus.BLOCKED));
        if (superseded > 0) {
            taskTimelineService.recordEvent(
                    subTask.getTaskId(),
                    subTask.getId(),
                    TimelineEventCode.SUB_TASK_EXECUTE_RESULT_DISCARDED.code(),
                    AgentRole.SYSTEM,
                    preferredAgentId,
                    Map.of("supersededRecords", superseded,
                            "cause", purpose.name().toLowerCase(java.util.Locale.ROOT)));
            log.info("改派前作废在飞旧执行: subTaskId={}, 记录数={}, purpose={}", subTaskId, superseded, purpose);
        }
        taskTimelineService.recordEvent(
                subTask.getTaskId(),
                subTask.getId(),
                TimelineEventCode.SUB_TASK_DISPATCH_PREPARE.code(),
                AgentRole.PLANNER,
                preferredAgentId,
                Map.of(
                        "trigger", "blocked_reassign",
                        "preferredAgentId", preferredAgentId));
        if (purpose == GatePurpose.MANUAL) {
            // 人工指定 = 最高权限：不走白名单/技能约束与执行密集/附件能力预检（外部 AI Agent
            // 能力全面，不需要维护平台技能标记；选错人由执行者自报阻塞 / 失败兜底）。
            taskDispatchPort.assignNextManual(preferredAgentId, subTaskId);
        } else {
            taskDispatchPort.assignNext(preferredAgentId, subTaskId, resolveConstraints(subTask));
        }
        // ★人工路径必须清人工介入标记（2026-11-29 批次 14）。
        //
        // 「manualIntervention」的语义是**等人工拍板**（见 dispatchBlockedSubTaskAuto 的注释：
        // 「人工介入标记 = 等人工拍板，自动链一律不碰」）。人工点「重新调度 / 换人」就是那个拍板动作
        // ⇒ 拍完不摘标记，等于拍板无效：子任务回到 PENDING，但 context 里仍挂着该键，
        // 于是自动巡检（本类 :242）、兜底重派（redispatchForFallback :570/623/647）、
        // PENDING 孤儿巡检、外部 agent 兜底任务**全部 skip**（reason=manual_intervention）。
        //
        // ★为什么这条对 git 是致命的：GitBoundarySyncService 在合并失败 / 验收不过 / 发布失败时
        // 都走 markManual(...) 置本标记。标记不清 ⇒ 一次 git 失败之后，该子任务**永久失去自愈能力**，
        // 每次失败都要人肉点一次，而人肉点的这一下又不清标记 —— 循环到底。
        // 这不是「无法重派」，而是「重派了也爬不起来」。
        //
        // ★只清（不重建）：标记是「状态位的残留」，清掉它不改任何业务字段；与 reworkFresh
        // （:704）同口径。放在 assignNext **之后**：先确保派单真成功了再摘标记，否则
        // 「派单失败 + 标记已清」会让自动链接手一个本该等人工的子任务（判定函数不该有副作用）。
        if (purpose == GatePurpose.MANUAL && subTask.getContext() != null
                && subTask.getContext().containsKey("manualIntervention")) {
            subTaskService.clearManualIntervention(subTaskId);
            taskTimelineService.recordEvent(
                    subTask.getTaskId(),
                    subTask.getId(),
                    TimelineEventCode.SUB_TASK_MANUAL_INTERVENTION_CLEARED.code(),
                    AgentRole.SYSTEM,
                    preferredAgentId,
                    Map.of("cause", "manual_reassign",
                            "previousReason", String.valueOf(previousMarkReason(subTask))));
        }
        // 派发同步完成后读回真实落点：首选 Agent 可能被选人约束（技能/白名单）拒绝，
        // 由 ResilientDispatcher 回退给了替代执行者。旧实现只返回 applied=true，前端一律
        // 报「已改派」，用户看到负责人变成了别的 Agent 却不知道原因（2026-12-17 真机）。
        SubTask afterAssign = subTaskService.getById(subTaskId);
        Long actualAgentId = afterAssign != null ? afterAssign.getAssignedAgentId() : null;
        String denialReason = purpose != GatePurpose.MANUAL
                && actualAgentId != null && !actualAgentId.equals(preferredAgentId)
                ? preferredDenialReason(subTask, preferredAgentId) : null;
        log.info("阻塞子任务重新进入调度: subTaskId={}, preferredAgentId={}, actualAgentId={}, purpose={}",
                subTaskId, preferredAgentId, actualAgentId, purpose);
        return RedispatchResult.ofApplied(preferredAgentId, actualAgentId, denialReason);
    }

    /**
     * 首选执行者被选人约束拒绝的原因码（仅用于「实际落点 ≠ 首选」时的可见提示）。
     * 复用 {@link AgentSelectionConstraints#denialReason}，不另写白名单/技能判定。
     */
    private String preferredDenialReason(SubTask subTask, Long preferredAgentId) {
        try {
            Agent preferred = agentService.getById(preferredAgentId);
            AgentSelectionConstraints selectorConstraints = toSelectorConstraints(resolveConstraints(subTask));
            return selectorConstraints == null ? null : selectorConstraints.denialReason(preferred);
        } catch (Exception e) {
            log.debug("解析首选执行者被拒原因失败: subTaskId={}, preferredAgentId={}, err={}",
                    subTask.getId(), preferredAgentId, e.getMessage());
            return null;
        }
    }

    /** 取旧的人工介入原因（仅用于留痕；缺失或形态异常一律空串，不抛）。 */
    private static String previousMarkReason(SubTask subTask) {
        Map<String, Object> ctx = subTask.getContext();
        if (ctx == null) {
            return "";
        }
        Object mark = ctx.get("manualIntervention");
        if (mark instanceof Map<?, ?> markMap && markMap.get("reason") != null) {
            return String.valueOf(markMap.get("reason"));
        }
        return "";
    }

    @Override
    public RedispatchResult dispatchBlockedSubTaskAuto(Long subTaskId, boolean selfReportedBlockedEligible) {
        SubTask subTask = subTaskService.getById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        if (subTask.getStatus() != SubTaskStatus.BLOCKED) {
            throw new BizException("只有 BLOCKED 状态的子任务才能自动重派: subTaskId=" + subTaskId
                    + ", status=" + subTask.getStatus());
        }
        // ★配置类阻塞不自动重派（`GT-5`）：派发前置判出来的阻塞（git 开关没开 / 卷没配 /
        // 声明缺字段）重派一万次也是同一条错——配置不改，结果恒定。放它进来只会烧掉
        // 重派预算（默认 5 次后转 DEAD_LETTER），把「等人工改配置」变成「已进死信池」，
        // 反而更难放行。与下面「人工介入标记」同一个处置方向：都等人工，只是来源不同。
        if (!isSelfReportedBlocked(subTask) && isPrecheckBlocked(subTask)) {
            log.debug("BLOCKED 自动重派跳过：派发前置阻塞（等人工改配置）: subTaskId={}", subTaskId);
            return RedispatchResult.ofSkipped("precheck_blocked", null);
        }
        // 人工介入标记 = 「等人工拍板」，自动链一律不碰；唯一例外 = 执行者自报阻塞
        //（该原因码表示「当前执行者做不到」，平台有确定处置 = 换执行者，plan §10.7.6）
        boolean selfReported = isSelfReportedBlocked(subTask);
        if (SubTaskDispatchService.isManualInterventionMarked(subTask)
                && !(selfReported && selfReportedBlockedEligible)) {
            log.debug("BLOCKED 自动重派跳过：已标记人工介入（等人工拍板）: subTaskId={}", subTaskId);
            return RedispatchResult.ofSkipped("manual_intervention", null);
        }

        // 先选人、后改状态：选不出人时保持 BLOCKED、不消耗重派预算（P1-1 口径）
        AgentRole role = resolveAgentRole(subTask.getAssignedAgentId());
        DispatchConstraints constraints = resolveConstraints(subTask);
        AgentSelector.Selection selection =
                agentSelector.pickPreferredWithSnapshot(role, toSelectorConstraints(constraints));
        var preferred = selection.agent();
        if (preferred == null) {
            log.info("BLOCKED 自动重派暂无可用候选（可自愈等待态，保持 BLOCKED）: subTaskId={}, role={}",
                    subTaskId, role);
            return RedispatchResult.ofSkipped("no_candidate", null);
        }

        RedispatchResult result = dispatchBlockedSubTask(subTaskId, preferred.getId(), GatePurpose.AUTO);
        if (result.applied()) {
            // MA-2：派单成功之后才留快照（未派出 = 不写，避免「有快照但没派出去」）
            recordDispatchSnapshot(subTaskId, selection.snapshot());
        }
        if (result.applied() && selfReported) {
            // 平台已接管「自报阻塞」的处置 ⇒ 清除人工介入标记，避免前端仍显示「等待人工介入」
            // 却与自动重派自相矛盾（同款语义见 redispatchDeadLetter 的人工拍板清理）
            subTaskService.clearManualIntervention(subTaskId);
        }
        log.info("BLOCKED 自动重派: subTaskId={}, preferredAgentId={}, applied={}, selfReported={}",
                subTaskId, preferred.getId(), result.applied(), selfReported);
        return result;
    }

    /** 是否「执行者自报阻塞」（{@code manualIntervention.reason = executor_reported_blocked}）。 */
    private static boolean isSelfReportedBlocked(SubTask subTask) {
        Map<String, Object> ctx = subTask.getContext();
        if (ctx == null) {
            return false;
        }
        Object mark = ctx.get("manualIntervention");
        if (!(mark instanceof Map<?, ?> markMap)) {
            return false;
        }
        return ManualInterventionReasons.EXECUTOR_REPORTED_BLOCKED.equals(markMap.get("reason"));
    }

    /**
     * 是否「平台派发前判定的阻塞」（{@code context.blockedSource = precheck}，`GT-5`）。
     *
     * <p><b>为什么读 {@code blockedSource} 而不读原因文案</b>：文案是为排障写给人看的，
     * 会随措辞调整而变；判别必须有一个稳定的字段。写入点唯一
     * （{@code SubTaskStateMachineServiceImpl#block}），读取点唯一（这里），
     * 两者共用 {@link ManualInterventionReasons} 的常量。</p>
     *
     * <p><b>缺键的历史数据按「非 precheck」处理</b>：本键是 `GT-5` 才加的，此前落库的 BLOCKED
     * 都没有它；把「没有标记」当成 precheck 会让所有历史阻塞子任务突然不再自动重派。</p>
     */
    private static boolean isPrecheckBlocked(SubTask subTask) {
        Map<String, Object> ctx = subTask.getContext();
        if (ctx == null) {
            return false;
        }
        return ManualInterventionReasons.BLOCKED_SOURCE_PRECHECK
                .equals(ctx.get(ManualInterventionReasons.KEY_BLOCKED_SOURCE));
    }

    /**
     * 解析原执行者角色；取不到回退 {@code EXECUTOR}。
     *
     * <p>子任务本身不存角色，BLOCKED 前必然指派过执行者，故以 {@code assignedAgentId} 的角色为准；
     * 与 {@link #redispatchForFallback} 的角色推导同口径。查询失败降级不抛错（best-effort）。</p>
     */
    private AgentRole resolveAgentRole(Long agentId) {
        if (agentId == null) {
            return AgentRole.EXECUTOR;
        }
        try {
            AgentProfileSnapshot agent = agentService.getProfileById(agentId);
            if (agent != null && agent.role() != null) {
                return agent.role();
            }
        } catch (Exception e) {
            log.debug("解析原执行者角色失败，回退 EXECUTOR: agentId={}, err={}", agentId, e.getMessage());
        }
        return AgentRole.EXECUTOR;
    }

    @Override
    public void redispatchOfflineSubTask(Long subTaskId, Long offlineAgentId) {
        // 重分配熔断检查
        if (checkReassignCircuitBreaker(subTaskId)) {
            return;
        }
        SubTask subTask = subTaskService.resetToPendingForDispatch(
                subTaskId, Set.of(SubTaskStatus.ASSIGNED, SubTaskStatus.IN_PROGRESS));
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        // 依赖 ready 守卫 —— 未就绪的离线遗留任务不重派，保持 PENDING
        // 等依赖 DONE 后由 SubTaskPendingOrphanTask / 自动分发链再次触发
        if (!subTaskService.isReady(subTask)) {
            taskTimelineService.recordEvent(
                    subTask.getTaskId(),
                    subTask.getId(),
                    TimelineEventCode.SUB_TASK_DISPATCH_SKIP_DEPENDENCY.code(),
                    AgentRole.SYSTEM,
                    offlineAgentId,
                    Map.of("trigger", TimelineEventCode.AGENT_OFFLINE.code(),
                            "reason", "dependency_not_ready",
                            "dependsOn", subTask.dependsOnIdList()));
            log.info("离线子任务依赖未就绪，保持 PENDING 等待依赖完成: subTaskId={}, dependsOn={}",
                    subTaskId, subTask.dependsOnIdList());
            return;
        }
        // 关键调度节点：离线改派（用户可观测）——独立于通用 dispatch_prepare，
        // 让用户在时间线上直观看到“Agent 心跳丢失 → 自动改派”的调度决策
        taskTimelineService.recordEvent(
                subTask.getTaskId(),
                subTask.getId(),
                TimelineEventCode.SUB_TASK_OFFLINE_REASSIGN.code(),
                AgentRole.SYSTEM,
                offlineAgentId,
                Map.of("previousAgentId", offlineAgentId));
        taskTimelineService.recordEvent(
                subTask.getTaskId(),
                subTask.getId(),
                TimelineEventCode.SUB_TASK_DISPATCH_PREPARE.code(),
                AgentRole.SYSTEM,
                offlineAgentId,
                Map.of(
                        "trigger", TimelineEventCode.AGENT_OFFLINE.code(),
                        "preferredAgentId", offlineAgentId,
                        "previousAgentId", offlineAgentId));
        taskDispatchPort.assignNext(offlineAgentId, subTaskId, resolveConstraints(subTask));
        log.info("离线子任务重新进入调度: subTaskId={}, offlineAgentId={}", subTaskId, offlineAgentId);
    }

    @Override
    public Long dispatchPendingSubTaskAuto(Long subTaskId, AgentRole role) {
        return doDispatchPendingAuto(subTaskId, role, true);
    }

    @Override
    public void assignPendingSubTask(Long subTaskId, Long agentId) {
        if (subTaskId == null || agentId == null) {
            throw new BizException("人工认领必须提供 subTaskId 和 agentId");
        }
        SubTask subTask = subTaskService.getById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        if (subTask.getStatus() != SubTaskStatus.PENDING) {
            throw new BizException("只有 PENDING 状态的子任务才能人工认领: subTaskId="
                    + subTaskId + ", status=" + subTask.getStatus());
        }
        Agent executor = agentService.getById(agentId);
        if (executor == null) {
            throw new BizException("Agent 不存在: " + agentId);
        }
        // 先把 git 派发载荷补齐，再走状态机认领；否则 git 任务会被后续 claimSubTask
        // 的 git_dispatch_not_ready 闸门拒绝，形成“已派发但无法开工”的半状态。
        prepareGitDispatch(subTask, loadTask(subTask), executor);
        subTaskService.claim(subTaskId, agentId);
        log.info("子任务人工认领: subTaskId={}, agentId={}", subTaskId, agentId);
    }

    @Override
    public Long dispatchPendingSubTaskCompensating(Long subTaskId, AgentRole role) {
        // G-015 B2.1：离线重派的补偿路径复用同一套拦截判定但**不重复计数**——
        // 首选 redispatchOfflineSubTask 已消耗本轮预算，二次选人是对同一次重派的补偿尝试，
        // 若也计数会让单轮最多累加 2 次，把 attempt_total 的 5 次预算在 3 轮内打满。
        return doDispatchPendingAuto(subTaskId, role, false);
    }

    /**
     * {@link #dispatchPendingSubTaskAuto} 与 {@link #dispatchPendingSubTaskCompensating} 的共用实现。
     *
     * <p><b>计数时机（P1-1）</b>：{@code accumulateReassignAttempt} 已后移到
     * 「选人成功之后、真正派发之前」——只有真正选出执行者、进入派发才消耗一次重派预算。
     * 「无候选」「子任务不存在」「状态非 PENDING」等<b>未派出</b>的失败不再累加
     * {@code attempt_total}，也不再推进退避时钟 {@code last_attempt_time}（二者同源于
     * {@code incrementAttemptTotal}）⇒ 等待态不会被误烧成熔断死信。</p>
     *
     * @param countAttempt true=消耗一次重派预算（常规入口）；false=只复用拦截判定不计数（偿路径）
     */
    private Long doDispatchPendingAuto(Long subTaskId, AgentRole role, boolean countAttempt) {
        // 依赖 ready 守卫必须在熔断计数之前 —— 未就绪的 PENDING 子任务
        // 会被定时兜底任务反复扫描，若先累加 reassign_attempt_count 会被误推入死信
        SubTask readyCheck = subTaskService.getById(subTaskId);
        if (readyCheck != null && readyCheck.getStatus() == SubTaskStatus.PENDING
                && !subTaskService.isReady(readyCheck)) {
            log.debug("子任务依赖未就绪，跳过分发（保持 PENDING）: subTaskId={}, dependsOn={}",
                    subTaskId, readyCheck.dependsOnIdList());
            return null;
        }
        // 重分配闸门 —— 封堵定时兜底任务（PendingOrphan / recoverPendingUnassigned /
        // HealthCheck 二次选人）经本入口无限改派的旁路；退避窗口内同样在此拦截
        if (isReassignBlockedOrEscalate(subTaskId)) {
            return null;
        }
        SubTask subTask = subTaskService.getById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        if (subTask.getStatus() != SubTaskStatus.PENDING) {
            throw new BizException("只有 PENDING 状态的子任务才能自动分配: subTaskId=" + subTaskId + ", status=" + subTask.getStatus());
        }

        // `GT-14-C` 工作区串行闸门：所有派发入口（确认后自动分发 / 补偿 / 孤儿重派）共用。
        // QUEUED 任务不派发；IN_PROGRESS 的项目任务在派发前确认租约仍在手（重启 / 过期 /
        // 人工释放后重新抢占），抢不到就排队——执行权只认租约，不让位（D2）。
        Task ownerTask = loadTask(subTask);
        if (ownerTask != null) {
            if (ownerTask.getStatus() == TaskStatus.QUEUED) {
                log.debug("所属任务在排队（等待同工作区租约释放），跳过分发: subTaskId={}, taskId={}",
                        subTaskId, ownerTask.getId());
                return null;
            }
            if (ownerTask.getStatus() == TaskStatus.IN_PROGRESS
                    && ownerTask.getWorkspaceId() != null
                    && !workspaceLeaseService.acquire(ownerTask.getWorkspaceId(), ownerTask.getId())) {
                // CAS：只有「此刻仍是 IN_PROGRESS」才回队列。并发取消 / 终态时 0 行，
                // 不能无条件写——那会把已停任务复活成 QUEUED 并留下假事件（判据 32）。
                if (taskService.casStatus(ownerTask.getId(), TaskStatus.IN_PROGRESS, TaskStatus.QUEUED)) {
                    taskTimelineService.recordEvent(ownerTask.getId(), subTaskId,
                            TimelineEventCode.TASK_WORKSPACE_QUEUED.code(), AgentRole.SYSTEM, null,
                            Map.of("workspaceId", ownerTask.getWorkspaceId(), "trigger", "dispatch_gate"));
                    log.info("工作区租约获取失败，任务回到排队: taskId={}, subTaskId={}, workspaceId={}",
                            ownerTask.getId(), subTaskId, ownerTask.getWorkspaceId());
                } else {
                    log.info("派发闸门未回队列（任务状态已被并发改变，本次不派发）: taskId={}, subTaskId={}",
                            ownerTask.getId(), subTaskId);
                }
                return null;
            }
        }

        // 任务级选人约束（executorAgentIds 白名单 + required_skills 技能 AND 匹配）
        DispatchConstraints constraints = resolveConstraints(subTask);
        AgentSelector.Selection selection =
                agentSelector.pickPreferredWithSnapshot(role, toSelectorConstraints(constraints));
        var preferred = selection.agent();
        if (preferred == null) {
            // 无候选属可自愈等待态：抛专用异常且**不消耗**重派预算（见方法 javadoc）
            // ★ G-015 收口：无候选此前只有 log + 时间线事件，无告警出口；
            // 接入运行告警（异步 webhook，不阻塞本线程），让运维感知「长时间无 Agent 可接活」。
            alertService.onNoEligibleAgent(subTaskId, subTask.getTaskId(),
                    role != null ? role.name() : "null",
                    "无在线候选满足角色与技能约束");
            throw new NoCandidateAgentException("无可用候选 Agent: role=" + role);
        }

        // ★ GT-4：git 任务在派发前必须先把执行者分支建好、把四项载荷写进 sub_task.context。
        // 放在计数之前——前置不满足属「未派出」，不该消耗重派预算（与上方 P1-1 同一条口径）；
        // 放在选人之后——选不出人时不必 clone（那是 6.5s 的网络动作）
        prepareGitDispatch(subTask, ownerTask, preferred);

        // ★ P1-1 修复：只有真正选出执行者、进入派发，才消耗一次重派预算。
        // 「无候选」「状态非 PENDING」等**未派出**的失败不再累加 attempt_total、
        // 不再推进退避时钟 last_attempt_time ⇒ 不会把等待态误烧成熔断死信。
        if (countAttempt) {
            accumulateReassignAttempt(subTaskId);
        }

        taskTimelineService.recordEvent(
                subTask.getTaskId(),
                subTask.getId(),
                TimelineEventCode.SUB_TASK_DISPATCH_PREPARE.code(),
                AgentRole.SYSTEM,
                preferred.getId(),
                Map.of(
                        "trigger", "auto_assign",
                        "preferredAgentId", preferred.getId(),
                        "role", role != null ? role.name() : "null"));

        taskDispatchPort.assignNext(preferred.getId(), subTaskId, constraints);
        // MA-2：派单成功之后留快照（attempt 由 recordDispatchSnapshot 读库回填）
        recordDispatchSnapshot(subTaskId, selection.snapshot());
        log.info("子任务自动分配进入调度链: subTaskId={}, preferredAgentId={}, role={}",
                subTaskId, preferred.getId(), role);
        return preferred.getId();
    }

    @Override
    public void redispatchDeadLetter(Long subTaskId, Long agentId) {
        SubTask subTask = subTaskService.getById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        if (subTask.getStatus() != SubTaskStatus.DEAD_LETTER) {
            throw new BizException("只有 DEAD_LETTER 状态的子任务才能人工兜底指派: subTaskId="
                    + subTaskId + ", status=" + subTask.getStatus());
        }
        if (agentId == null) {
            throw new BizException("人工兜底指派必须指定目标 Agent: subTaskId=" + subTaskId);
        }
        AgentProfileSnapshot agent = agentService.getProfileById(agentId);
        if (agent == null) {
            throw new BizException("Agent 不存在: " + agentId);
        }
        // 人工兜底指派语义 = 选执行者；PLANNER/REVIEWER 不参与执行（与改派候选接口同口径）
        if (agent.role() != AgentRole.EXECUTOR) {
            throw new BizException("死信重派只支持执行者（EXECUTOR）Agent，实际角色: " + agent.role());
        }

        // 清零共享重试预算（attempt_total），重新投入调度链后从头计数
        subTaskMapper.resetAttemptTotal(subTaskId, OffsetDateTime.now());

        // §6.57 语义对齐：人工死信重派 = 用户拍板开启新一轮，与人工驳回（reworkFresh）
        // 一致地重置核验返工计数并清除人工介入标记；否则新执行者提交后仍命中
        // skip_max_rework 跳过自动核验再次入死信（实测：c3gs-r4 重派 inner 新 agent 后
        // reworkCount=3 仍被跳核验，DEAD_LETTER 死循环）。
        // `G-054`：清零前先把当前轮抬进 round_base，使轮次在重派后仍单调递增而非退回 1
        // （与 reworkFresh 成对，判据 13：只清一个会让两个计数器的换算当场脱节）。
        subTask.setRoundBase(SubTaskRound.baseAfterReset(subTask.getRoundBase(), subTask.getReworkCount()));
        subTask.setReworkCount(0);
        Map<String, Object> ctx = new HashMap<>(subTask.getContext() != null
                ? subTask.getContext() : Map.of());
        // G-015 B3.1：清除上一轮死信的残留信号——否则死信重派成功后，
        // getSubTaskDetail / 前端仍会读到过期的 dead_letter_reason（如 reassign_attempt_exceeded），
        // 让执行者误判「这个任务又被判死了」。三个键与 attempt_total 是同批写入的快照，一并清理。
        boolean ctxChanged = ctx.remove("manualIntervention") != null;
        ctxChanged |= ctx.remove("dead_letter_reason") != null;
        ctxChanged |= ctx.remove("attempt_total") != null;
        ctxChanged |= ctx.remove("max_reassign_attempts") != null;
        // ★GT-11 / GT-4 剩余动作③：死信重派 = 人拍板换人重做，起点取 FRESH（从任务基线重来）。
        // 依据：进到 DEAD_LETTER 意味着这版实现已被反复判不合格（返工预算 / 重派预算耗尽），
        // 接着在它上面改只会继承同一批问题；换人重做要的是一个干净起点。
        // ★不写这一行的后果是必然死锁：下次派发 attempt>=2 读不到 startFrom ⇒
        // START_POINT_UNDECIDED ⇒ BLOCKED(precheck) ⇒ 自动重派巡检永久跳过。
        // 用返回的副本统一收口，避免「改了 ctx、落库的却是原 context」。
        Map<String, Object> withStart = StartFromRecorder.record(ctx, StartTrigger.MANUAL_REDISPATCH, StartFrom.FRESH);
        if (withStart != null) {
            ctx = withStart;
            ctxChanged = true;
        }
        if (ctxChanged) {
            subTask.setContext(ctx);
        }
        subTaskService.updateById(subTask);

        // 直接指派（DEAD_LETTER → ASSIGNED，状态机已允许）
        subTaskService.changeStatus(subTaskId, SubTaskStatus.ASSIGNED, agentId);

        taskTimelineService.recordEvent(
                subTask.getTaskId(),
                subTask.getId(),
                TimelineEventCode.SUB_TASK_DEAD_LETTER_MANUAL_ASSIGN.code(),
                AgentRole.SYSTEM,
                agentId,
                Map.of(
                        "trigger", "manual_dead_letter_redispatch",
                        "assignedAgentId", agentId,
                        "agentName", agent.name() != null ? agent.name() : "unknown",
                        "reworkCountReset", true));
        log.info("死信子任务人工兜底指派完成: subTaskId={}, agentId={}", subTaskId, agentId);
    }

    @Override
    public Long redispatchForFallback(Long subTaskId, Long failedAgentId, String reason) {
        // 重分配熔断检查
        if (checkReassignCircuitBreaker(subTaskId)) {
            return null;
        }
        SubTask subTask = subTaskService.resetToPendingForDispatch(
                subTaskId, Set.of(SubTaskStatus.ASSIGNED, SubTaskStatus.IN_PROGRESS,
                        SubTaskStatus.BLOCKED, SubTaskStatus.REWORK));
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }

        // 角色从失败 Agent 推导：SubTask 本身不存角色，失败 Agent 的 role 决定了
        // 我们要选哪个 role 的 API_KEY_LLM Agent 接替；取不到时回退 EXECUTOR。
        AgentProfileSnapshot failedAgent = failedAgentId != null ? agentService.getProfileById(failedAgentId) : null;
        final AgentRole role = (failedAgent != null && failedAgent.role() != null)
                ? failedAgent.role() : AgentRole.EXECUTOR;

        // （§6.58 P1）：任务级回退策略约束——fallbackPolicy=NONE 或 difficulty=HIGH
        // 时禁止 N11 自动回退，改打人工介入标记等人工处置，避免高风险任务被静默换人。
        Map<String, Object> agentPolicy = loadAgentPolicy(subTask);
        if (TaskAgentPolicy.isFallbackForbidden(agentPolicy)) {
            if (SubTaskDispatchService.isManualInterventionMarked(subTask)) {
                log.debug("人工介入标记已存在，跳过重复回退: subTaskId={}", subTaskId);
                return null;
            }
            taskTimelineService.recordEvent(subTask.getTaskId(), subTask.getId(),
                    TimelineEventCode.SUB_TASK_FALLBACK_SKIP_POLICY.code(), AgentRole.SYSTEM, failedAgentId,
                    Map.of("reason", "fallback_policy_forbidden",
                            "fallbackPolicy", TaskAgentPolicy.fallbackPolicy(agentPolicy).name(),
                            "difficulty", TaskAgentPolicy.difficulty(agentPolicy).name(),
                            "previousAgentId", failedAgentId));
            subTaskService.markManualIntervention(subTaskId, TimelineEventCode.FALLBACK_SKIP_POLICY.code(),
                    Map.of("failedAgentId", failedAgentId == null ? "" : failedAgentId,
                            "fallbackPolicy", TaskAgentPolicy.fallbackPolicy(agentPolicy).name(),
                            "difficulty", TaskAgentPolicy.difficulty(agentPolicy).name()));
            log.warn("N11 回退跳过：任务级策略禁止自动回退, subTaskId={}, fallbackPolicy={}, difficulty={}",
                    subTaskId, TaskAgentPolicy.fallbackPolicy(agentPolicy),
                    TaskAgentPolicy.difficulty(agentPolicy));
            return null;
        }
        FallbackPick fallbackPick = pickApiKeyLlmAgent(role);
        AgentProfileSnapshot fallbackAgent = fallbackPick.agent();

        if (fallbackAgent == null) {
            String msg = String.format(
                    "N11 阈值回退失败：未找到同角色(role=%s) 的 API_KEY_LLM Agent，subTaskId=%d",
                    role, subTaskId);
            log.error(msg);
            throw new BizException(msg);
        }

        // RESTRICTED 回退——仅允许回退到 executorAgentIds 内的 API_KEY_LLM Agent；
        // 集合为空或回退目标不在集合内时等同 NONE，打人工介入标记。
        if (TaskAgentPolicy.fallbackPolicy(agentPolicy) == TaskAgentPolicy.FallbackPolicy.RESTRICTED) {
            List<Long> allowed = TaskAgentPolicy.executorAgentIds(agentPolicy);
            if (allowed.isEmpty() || !allowed.contains(fallbackAgent.id())) {
                taskTimelineService.recordEvent(subTask.getTaskId(), subTask.getId(),
                        TimelineEventCode.SUB_TASK_FALLBACK_SKIP_POLICY.code(), AgentRole.SYSTEM, fallbackAgent.id(),
                        Map.of("reason", "fallback_policy_restricted_not_in_whitelist",
                                "fallbackAgentId", fallbackAgent.id(),
                                "previousAgentId", failedAgentId));
                subTaskService.markManualIntervention(subTaskId, TimelineEventCode.FALLBACK_SKIP_POLICY_RESTRICTED.code(),
                        Map.of("failedAgentId", failedAgentId == null ? "" : failedAgentId,
                                "fallbackAgentId", fallbackAgent.id()));
                log.warn("N11 回退跳过：RESTRICTED 策略下回退目标不在执行者白名单, subTaskId={}, fallbackAgentId={}",
                        subTaskId, fallbackAgent.id());
                return null;
            }
        }

        // §6.52 能力预检：执行密集任务（需本机 shell/文件/服务操作）不自动回退给无本机能力的
        // API_KEY_LLM，避免"无能力执行 → 交付物不达标 → 返工循环 → 卡死审核"。改停留原状态
        // 并标记人工介入：外部 agent 回线后可由既有重调度/claim 路径接回，或用户在前端人工改派。
        if (agentDispatchProperties.isFallbackSkipExecutionDense() && SubTaskDispatchService.isExecutionDense(subTask)) {
            if (SubTaskDispatchService.isManualInterventionMarked(subTask)) {
                log.debug("人工介入标记已存在，跳过重复回退: subTaskId={}", subTaskId);
                return null;
            }
            if (!isLocalExecutionCapable(fallbackAgent)) {
                taskTimelineService.recordEvent(subTask.getTaskId(), subTask.getId(),
                        TimelineEventCode.SUB_TASK_FALLBACK_SKIP_NEED_HUMAN.code(), AgentRole.SYSTEM, fallbackAgent.id(),
                        Map.of("reason", "execution_dense_no_local_capability",
                                "fallbackAgentId", fallbackAgent.id(),
                                "previousAgentId", failedAgentId));
                subTaskService.markManualIntervention(subTaskId, TimelineEventCode.FALLBACK_SKIP_EXECUTION_DENSE.code(),
                        Map.of("failedAgentId", failedAgentId == null ? "" : failedAgentId,
                                "fallbackAgentId", fallbackAgent.id()));
                log.warn("N11 回退跳过：执行密集任务不可回退给无本机能力 Agent, subTaskId={}, fallbackAgentId={}",
                        subTaskId, fallbackAgent.id());
                return null;
            }
        }

        // `LOG-20261011-007` A 能力闸：需读原始附件的任务同 §6.52 处理——不自动回退给
        // 无结构化附件解析能力的 API_KEY_LLM（其 internal_read_attachment 只服务文本族，
        // 二进制 xlsx/docx/pdf 解不出结构化列 ⇒ 注定返工至死信）。与上一条同族、同处置。
        if (agentDispatchProperties.isAttachmentReadSkipEnabled()
                && SubTaskDispatchService.isAttachmentReadDense(subTask)) {
            if (SubTaskDispatchService.isManualInterventionMarked(subTask)) {
                log.debug("人工介入标记已存在，跳过重复回退: subTaskId={}", subTaskId);
                return null;
            }
            // 快照未单列「结构化附件解析能力」字段：其取值口径与 localExecutionCapable 同为
            // AgentCapability.hasLocalExecutionCapability（见 AgentProfileSnapshot 类 javadoc
            // 「字段范围刻意最小」纪律）⇒ 在此复用该派生布尔，避免两个永不相异的字段。
            // 判据单源仍是 AgentCapability.hasStructuredAttachmentReadCapability。
            if (!fallbackAgent.localExecutionCapable()) {
                taskTimelineService.recordEvent(subTask.getTaskId(), subTask.getId(),
                        TimelineEventCode.SUB_TASK_FALLBACK_SKIP_NEED_HUMAN.code(), AgentRole.SYSTEM, fallbackAgent.id(),
                        Map.of("reason", "attachment_read_no_structured_capability",
                                "fallbackAgentId", fallbackAgent.id(),
                                "previousAgentId", failedAgentId));
                subTaskService.markManualIntervention(subTaskId, TimelineEventCode.FALLBACK_SKIP_EXECUTION_DENSE.code(),
                        Map.of("failedAgentId", failedAgentId == null ? "" : failedAgentId,
                                "fallbackAgentId", fallbackAgent.id(),
                                "reason", "attachment_read_no_structured_capability"));
                log.warn("N11 回退跳过：需读原始附件任务不可回退给无结构化解析能力 Agent, subTaskId={}, fallbackAgentId={}",
                        subTaskId, fallbackAgent.id());
                return null;
            }
        }

        taskTimelineService.recordEvent(
                subTask.getTaskId(),
                subTask.getId(),
                TimelineEventCode.SUB_TASK_DISPATCH_PREPARE.code(),
                AgentRole.SYSTEM,
                fallbackAgent.id(),
                Map.of(
                        "trigger", "external_fallback",
                        "preferredAgentId", fallbackAgent.id(),
                        "previousAgentId", failedAgentId,
                        "reason", reason != null ? reason : ""));

        taskDispatchPort.assignNext(fallbackAgent.id(), subTaskId);
        // MA-2：N11 回退也留快照（path=fallback，排名字段为 null——单维 max(score) 没有排名）
        recordDispatchSnapshot(subTaskId, fallbackPick.snapshot());
        log.info("N11 阈值回退已重新进入调度链: subTaskId={}, failedAgentId={}, fallbackAgentId={}",
                subTaskId, failedAgentId, fallbackAgent.id());
        return fallbackAgent.id();
    }

    /**
     * 同角色 {@code API_KEY_LLM} 候选按 {@code score} 降序取最高（N11 回退）。
     *
     * <p>简单实现：基于 {@code AgentService.listActiveProfiles} + stream filter。
     * 不复用 {@link AgentSelector} 是为了彻底屏蔽"preferExternal"在回退路径上的影响，
     * 即使配置被误改也保证回退方向。</p>
     *
     * <p><b>`MA-2` 起同时返回决策快照</b>：本路径的「候选池」= 过滤后的完整列表
     * （它没有质量/成本/在飞中间量，也没有分档，故 {@code qualityRank} / {@code costRank} /
     * {@code tier} 一律 {@code null}——编造 0 会让人误读成「排第一」）。</p>
     *
     * @param inputRole 目标角色；{@code null} ⇒ {@code EXECUTOR}
     * @return 中选者 + 快照；无候选时两者都为 {@code null}
     */
    private FallbackPick pickApiKeyLlmAgent(AgentRole inputRole) {
        final AgentRole role = (inputRole != null) ? inputRole : AgentRole.EXECUTOR;
        List<AgentProfileSnapshot> pool = agentService.listActiveProfiles().stream()
                .filter(a -> a.accessType() == AgentAccessType.API_KEY_LLM)
                .filter(a -> a.status() == AgentStatus.ACTIVE)
                .filter(a -> role.equals(a.role()))
                .filter(a -> a.onlineStatus() == null
                        || a.onlineStatus().name().equals("ONLINE")
                        || a.onlineStatus().name().equals("IDLE"))
                .toList();
        if (pool.isEmpty()) {
            return new FallbackPick(null, null);
        }
        AgentProfileSnapshot best = pool.stream().max(SCORE_DESC).orElse(null);
        List<DispatchDecisionSnapshot.Candidate> ranked = pool.stream()
                .sorted(SCORE_DESC.reversed())
                .map(a -> new DispatchDecisionSnapshot.Candidate(
                        a.id(), a.name(), a.role() != null ? a.role().name() : null,
                        a.score(), null, null, null, null,
                        best != null && a.id() != null && a.id().equals(best.id())))
                .toList();
        return new FallbackPick(best, DispatchDecisionSnapshot.fallback(ranked));
    }

    /** N11 回退的选人结果：中选者 + 决策快照（`MA-2`）。 */
    private record FallbackPick(AgentProfileSnapshot agent, DispatchDecisionSnapshot snapshot) {
    }

    @Override
    public void redispatchAssignedTimeout(Long subTaskId, Long originalAgentId, AgentRole role) {
        // 重分配熔断检查
        if (checkReassignCircuitBreaker(subTaskId)) {
            return;
        }
        SubTask subTask = subTaskService.resetToPendingForDispatch(
                subTaskId, Set.of(SubTaskStatus.ASSIGNED));
        // 关键调度节点：超时未领取改派（用户可观测）——独立于通用 dispatch_prepare，
        // 让用户在时间线上直观看到“分配后无人领取 → 自动改派”的调度决策
        taskTimelineService.recordEvent(
                subTask.getTaskId(),
                subTask.getId(),
                TimelineEventCode.SUB_TASK_UNCLAIMED_TIMEOUT_REASSIGN.code(),
                AgentRole.SYSTEM,
                originalAgentId,
                Map.of(
                        "previousAgentId", originalAgentId,
                        "role", role != null ? role.name() : AgentRole.EXECUTOR.name()));
        taskTimelineService.recordEvent(
                subTask.getTaskId(),
                subTask.getId(),
                TimelineEventCode.SUB_TASK_DISPATCH_PREPARE.code(),
                AgentRole.SYSTEM,
                originalAgentId,
                Map.of(
                        "trigger", "assigned_timeout",
                        "previousAgentId", originalAgentId));

        // 必须排除 originalAgentId：原 Agent 可能仍在线但静默丢弃，
        // 重分回它只是原地打转。使用 pickAlternative(excludeAgentId, role)
        // 走 AgentSelector 已有的"同角色排除指定 Agent"选人逻辑。
        // 任务级约束（executorAgentIds / required_skills）同样作用于重分配。
        DispatchConstraints constraints = resolveConstraints(subTask);
        AgentSelector.Selection selection = agentSelector.pickAlternativeWithSnapshot(
                originalAgentId, role, toSelectorConstraints(constraints));
        var preferred = selection.agent();
        if (preferred == null) {
            log.warn("ASSIGNED超时回收：无可用候选 Agent: subTaskId={}, role={}, excludeAgentId={}",
                    subTaskId, role != null ? role : "null", originalAgentId);
            return;
        }

        taskDispatchPort.assignNext(preferred.getId(), subTaskId, constraints);
        // MA-2：换人成功之后留快照（path=primary；候选池已排除原 Agent）
        recordDispatchSnapshot(subTaskId, selection.snapshot());
        log.info("ASSIGNED超时已回收: subTaskId={}, originalAgentId={}, newPreferredAgentId={}",
                subTaskId, originalAgentId, preferred.getId());
    }

    /**
     * `GT-4`：派发前的 git 前置——建执行者分支、把四项载荷写进 {@code sub_task.context}。
     *
     * <p><b>为什么单点在这里</b>：{@link #dispatchPendingSubTaskAuto} 与
     * {@link #dispatchPendingSubTaskCompensating} 是<b>所有自动派发</b>（planner 首次派发、
     * 下游完成连锁、孤儿扫描、健康检查补偿）的公共入口。若各入口各拼一遍，早晚漏一个，
     * 而漏掉的症状是「外部 agent 自己起一条分支、平台找不到产出」——<b>派发却是成功的</b>。</p>
     *
     * <p><b>为什么载荷写在 task 域</b>：{@code sub_task.context} 属本域，前置计算在
     * {@code agent} 域（{@code runtime.git}）。跨域直写是「直捅」（CODE_STYLE §7.1），
     * 与 {@link #recordDispatchSnapshot} 的切分同源：<b>算在 agent 域，写回在 task 域</b>。</p>
     *
     * <p><b>为什么失败要抛而不是先派出去</b>：对已声明 {@code repoUrl} 的任务，没有分支就没有
     * 可比对的基线、没有可核的留痕，agent 照样能跑完并「成功」。这类失败不会自己浮出来，
     * 只能在这里拦住。</p>
     *
     * <p><b>★为什么分成「落 BLOCKED」与「抛异常」两种</b>（`GT-5`）：判据是
     * <b>「重派一次会不会得到不同结果」</b>——</p>
     * <ul>
     *   <li>{@code ENV_UNSUPPORTED}（配置禁忌）/ {@code START_POINT_UNDECIDED}（未声明起点）：
     *       配置不改、声明不补，重派一万次结果恒定 ⇒ 落 {@code BLOCKED} 并带可读原因，
     *       且标 {@code blockedSource=precheck} 让自动重派巡检跳过它。落在 PENDING 会让孤儿巡检
     *       每 5 分钟撞一次同一条错（2026-11-27 实测 32 次）。</li>
     *   <li>{@code FAILED}（clone 失败 / 网络 / 序号算不出）：可能是瞬时故障 ⇒ 保持抛异常、
     *       留在 PENDING 由兜底重试。这类恰好<b>应该</b>被重试。</li>
     * </ul>
     */
    private void prepareGitDispatch(SubTask subTask, Task task, com.helloai.core.agent.entity.Agent executor) {
        // 外部执行者按载荷自行 clone，远端任务分支是硬前提；内部 LLM 不跑 git，不必需。
        // 这个声明必须传给前置：失败计数耗尽时，只有必需方会被判 BLOCKED（precheck），
        // 非必需方仍按 PREPARED 放行——否则「远端不可达」会把内部任务一起挡住。
        boolean remoteBranchRequired = executor != null
                && executor.getAccessType() == AgentAccessType.CLI_CLIENT;
        GitDispatchPreparer.Result prep = gitDispatchPreparer.prepare(
                subTask.getTaskId(),
                subTask.getId(),
                task == null ? null : task.getContext(),
                // 起点声明的来源是**子任务**上下文，不是任务上下文（`GT-5`）：同一任务下的
                // 不同子任务可以一个返工（continue）、一个重做（fresh）。传 subTask.context
                // 而非从 task.context 读 startFrom——后者会让「返工 A」把 B 也带成 continue。
                subTask.getContext(),
                readGitDispatch(subTask),
                // 无显式覆盖：起点一律按 sub_task.context.startFrom 读（读不出即未声明）
                null,
                remoteBranchRequired);
        if (prep.status() == GitDispatchPreparer.Status.NOT_GIT_TASK) {
            return;
        }
        // ★GT-7：远端任务分支未就绪时，**只拦住外部执行者**。
        //   外部 agent 按载荷里的 repoUrl/branchName 自行 clone，远端没有那条分支时它只能
        //   自建——落在别的起点上，于是分叉，而派发与执行都会「成功」。
        //   内部 LLM 在沙箱里不跑 git（GT-3 收窄），产出由平台代 commit 到执行者分支，
        //   远端任务分支对它完全不必需 ⇒ 拿这条去拦内部任务等于把两件无关的事绑在一起。
        if (prep.ok() && !prep.remoteBranchReady()
                && remoteBranchRequired) {
            // 缓一轮（不是永久失败）：意图还在，job 下一轮可能就建好了。
            // 直接抛异常会让兜底巡检每轮撞同一条；置 BLOCKED 又把瞬态当成了配置类。
            throw new BizException(400, "远端任务分支尚未就绪，暂不派发外部执行者（等异步建分支 job）: "
                    + "subTaskId=" + subTask.getId() + ", taskId=" + subTask.getTaskId());
        }
        if (!prep.ok()) {
            if (isPrecheckFailure(prep.status())) {
                // 等人工：配置 / 声明不改就永不会成功。
                // ★来源必须**显式声明**为 precheck，不能靠 block() 从 reporterAgentId==null 推导：
                // 人工经 API 标记阻塞、超时任务也都传 null，推导会把它们一并标成 precheck
                // ⇒ 自动重派巡检对它们永久跳过（真机实证：1 个夹具因此恒被跳过）。
                subTaskStateMachineService.block(subTask.getId(),
                        "git 派发前置未满足（" + prep.status() + "）: " + prep.message(), null,
                        ManualInterventionReasons.BLOCKED_SOURCE_PRECHECK);
                log.warn("git 派发前置未满足，子任务已置 BLOCKED 等人工处置: subTaskId={}, status={}, reason={}",
                        subTask.getId(), prep.status(), prep.message());
                // 抛出以中止本轮派发（调用方据此不继续走选人）；BLOCKED 已落库，故异常只作控制流
                throw new BizException(400, "git 派发前置未满足，子任务已置 BLOCKED 等人工处置（"
                        + prep.status() + "）: subTaskId=" + subTask.getId() + ", " + prep.message());
            }
            throw new BizException(400, "git 派发前置未满足，暂不派发（" + prep.status()
                    + "）: subTaskId=" + subTask.getId() + ", " + prep.message());
        }
        subTaskService.updateContextInNewTx(subTask.getId(),
                Map.of(GitDispatchPayload.KEY, prep.payload().toMap()));
        if (readGitDispatch(subTaskService.getById(subTask.getId())) == null) {
            throw new BizException(400, "git 派发载荷未能写入 sub_task.context.gitDispatch，"
                    + "不派发（否则外部 agent 拿不到分支全名与基线）: subTaskId=" + subTask.getId());
        }
        log.debug("git 派发载荷已写入: subTaskId={}, branch={}, reused={}",
                subTask.getId(), prep.payload().branchName(), prep.reusedBranch());
    }

    /**
     * 该前置失败是否属「等人工」（配置 / 声明不改就永不会成功）。
     *
     * <p>只挑三种：{@link GitDispatchPreparer.Status#ENV_UNSUPPORTED}（沙箱配置禁忌）、
     * {@link GitDispatchPreparer.Status#START_POINT_UNDECIDED}（未声明起点）与
     * {@link GitDispatchPreparer.Status#REMOTE_BRANCH_UNAVAILABLE}（远端任务分支连试达阈值）。
     * {@code REJECTED}（地址不在白名单）虽然也是配置问题，但它可经「改任务声明白名单」修复，
     * 而改声明就是重派时会重新读的东西——先按可重试处理，避免把人逼到改库。
     * {@code FAILED}（网络 / 序号）明确可重试。</p>
     *
     * <p><b>可测性</b>：包内可见而非 private——这条判据决定「落 BLOCKED 还是留 PENDING」，
     * 是 GT-7 真机暴露过的缺口（耗尽后仍反复重派），值得一个不依赖整条派发链的单测。</p>
     */
    static boolean isPrecheckFailure(GitDispatchPreparer.Status status) {
        return status == GitDispatchPreparer.Status.ENV_UNSUPPORTED
                || status == GitDispatchPreparer.Status.START_POINT_UNDECIDED
                || status == GitDispatchPreparer.Status.REMOTE_BRANCH_UNAVAILABLE;
    }

    /** 读该子任务上一次派发写下的载荷；没有 / 结构不符 ⇒ {@code null}。 */
    private static GitDispatchPayload readGitDispatch(SubTask subTask) {
        if (subTask == null || subTask.getContext() == null) {
            return null;
        }
        return GitDispatchPayload.from(subTask.getContext().get(GitDispatchPayload.KEY));
    }

    /**
     * 落派单决策快照（`MA-2`，四条选人路径的唯一写点）。
     *
     * <p><b>为什么在这里而不是选人器</b>：{@code sub_task.context} 属 {@code task} 域，
     * 选人器在 {@code agent} 域，跨域直写是「直捅」（CODE_STYLE §7.1）。</p>
     *
     * <p><b>为什么用 {@code updateContextInNewTx}</b>：它是<b>按键合并 + 独立事务</b>——
     * 整段覆写（{@code updateContext}）会清掉 {@code gateFindings} / {@code plannerAgentId}
     * 等其它写方的键；而快照属观测数据，不该与派单事务同生共死。</p>
     *
     * <p><b>best-effort</b>：任何异常只 {@code log.warn}。快照写失败绝不能让已经成功的派单回滚——
     * 那不是「记录不全」，是「记录把业务弄坏了」。</p>
     *
     * <p><b>attempt 回填</b>：{@code attempt_total} 由 {@code incrementAttemptTotal} 原子写入，
     * 调用方手里的 {@code subTask} 是自增前的快照。这里重读一行取真实值，
     * 而不是在内存里 {@code +1}（那等于给同一事实造第二个来源）。</p>
     *
     * @param subTaskId 子任务 ID
     * @param snapshot  选人器产出的快照；{@code null}（无候选 / 未走选人）⇒ 不写
     */
    private void recordDispatchSnapshot(Long subTaskId, DispatchDecisionSnapshot snapshot) {
        if (subTaskId == null || snapshot == null) {
            return;
        }
        try {
            SubTask latest = subTaskService.getById(subTaskId);
            Integer attemptTotal = latest != null ? latest.getAttemptTotal() : null;
            subTaskService.updateContextInNewTx(subTaskId, Map.of(
                    SubTaskContextKeys.DISPATCH_SNAPSHOT, snapshot.withAttempt(attemptTotal)));
        } catch (Exception e) {
            log.warn("派单决策快照写入失败（不影响派单结果）: subTaskId={}, err={}",
                    subTaskId, e.getMessage());
        }
    }

    @Override
    public RedispatchResult redispatchInProgress(Long subTaskId, Long preferredAgentId) {
        SubTask subTask = subTaskService.getById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        // 状态校验前置（保持既有语义：非人工可处置状态直接报错，不产生任何副作用）
        // ASSIGNED 亦为人工处置窗口：子任务已被指派但尚未开工（外部 Agent 不在线 /
        // 首个分配不当时），此前三个改派入口（reassignById 仅 BLOCKED、
        // redispatchInProgressById 仅 IN_PROGRESS/PAUSED、redispatchDeadLetterById 仅 DEAD_LETTER）
        // 均不收 ASSIGNED ⇒ 人工无法介入，只能干等 dispatch.assigned-timeout-minutes（默认 10 分钟）
        // 自动回收。block() 早已允许 ASSIGNED（SubTaskServiceImpl#block），状态机亦允许
        // ASSIGNED→BLOCKED，故此处放开不涉及状态机改动。
        // 闸门（熔断 + 退避）仍统一约束，但**人工入口按 MANUAL 用途判定**：
        // 退避豁免（它是给自动巡检降噪的时间冷却，且不消耗预算），熔断保留但不再顺手转死信。
        if (subTask.getStatus() != SubTaskStatus.ASSIGNED
                && subTask.getStatus() != SubTaskStatus.IN_PROGRESS
                && subTask.getStatus() != SubTaskStatus.PAUSED) {
            throw new BizException("只有 ASSIGNED / IN_PROGRESS / PAUSED 状态的子任务才能改派，当前状态: " + subTask.getStatus());
        }

        // 闸门判定提到 block()/resume() 之前（2026-10-05 修 804 修法 4）：
        // block()/resume() 均经 updateById 写 update_time，历史上闸门读 update_time 会被自身
        // 刷新（nextAllowed = now + 600s 必然拦截「换人」）。退避时钟现已改绑 last_attempt_time
        // （updateById 不写），此处仍显式前置判定——一旦被拦：不改动任务状态、不 block，
        // 落 sub_task_redispatch_skipped 并回传明确语义（消除静默 return）。
        ReassignGateDecision gate = evaluateReassignGate(subTaskId, GatePurpose.MANUAL);
        if (gate.blocked()) {
            recordRedispatchSkipped(subTaskId, gate);
            log.info("执行停滞改派被闸门拦截，未改动子任务: subTaskId={}, reason={}, nextAllowed={}",
                    subTaskId, gate.reason(), gate.nextAllowed());
            return RedispatchResult.ofSkipped(gate.reason(), gate.nextAllowed());
        }

        if (subTask.getStatus() == SubTaskStatus.PAUSED) {
            // 暂停后换人：先恢复执行权（PAUSED 到 IN_PROGRESS 是状态机允许的转移），
            // 再统一走下方 block + 重调度链。
            subTaskService.resume(subTaskId);
        }
        // 人工判定执行停滞：先报告阻塞（带原因落 timeline + BLOCKED 收件箱通知），
        // 再走既有 BLOCKED 重调度链（熔断计数/选人/fallback 全部复用，语义一致）。
        // 两步各自事务：block 先落库，重派失败时任务停在 BLOCKED 可再人工重试。
        subTaskService.block(subTaskId, "人工判定执行停滞，改派新执行者", null);
        RedispatchResult result = dispatchBlockedSubTask(subTaskId, preferredAgentId, GatePurpose.MANUAL);
        log.info("执行停滞改派: subTaskId={}, preferredAgentId={}, applied={}",
                subTaskId, preferredAgentId, result.applied());
        return result;
    }

    // ══════════════════════════════════════════════════════════════
    //  （§6.58 P1）：任务级选人约束解析
    // ══════════════════════════════════════════════════════════════

    /**
     * 从子任务所在 Task 构建任务级选人约束（executorAgentIds 白名单 + required_skills 技能）。
     *
     * <p>两者均未声明时返回 null（与旧行为一致，不约束选人）。</p>
     */
    private DispatchConstraints resolveConstraints(SubTask subTask) {
        Task task = loadTask(subTask);
        if (task == null) {
            return null;
        }
        List<Long> executorAgentIds = TaskAgentPolicy.executorAgentIds(task.getAgentPolicy());
        // G-010：选人技能约束用并集装箱（子任务级 ∪ 任务级）——子任务级指派的技能
        // 同样要求执行者具备；与执行/审查装箱同源（mergeSkills）
        List<String> requiredSkills = subTaskService.mergeSkills(subTask);
        return DispatchConstraints.of(executorAgentIds, requiredSkills);
    }

    /**
     * 端口约束（纯数据）→ AgentSelector 内部约束（含 Agent 实体判定能力）。
     *
     * <p>端口契约 {@link TaskDispatchPort.DispatchConstraints} 不引用 agent 域类型，
     * 而 {@code AgentSelector.pickPreferred/pickAlternative} 需要
     * {@link AgentSelectionConstraints}（allows(Agent) 判定），本方法在 task 域
     * 做一次性适配转换，转换语义与阶段五改造前的构造完全一致。</p>
     */
    private AgentSelectionConstraints toSelectorConstraints(DispatchConstraints constraints) {
        return constraints == null ? null
                : AgentSelectionConstraints.of(constraints.allowedAgentIds(), constraints.requiredSkills());
    }

    /** 加载子任务所属 Task 的 agent_policy；Task 不存在返回 null（防御式，与旧行为一致）。 */
    private Map<String, Object> loadAgentPolicy(SubTask subTask) {
        Task task = loadTask(subTask);
        return task != null ? task.getAgentPolicy() : null;
    }

    private Task loadTask(SubTask subTask) {
        if (subTask == null || subTask.getTaskId() == null) {
            return null;
        }
        try {
            return taskService.getById(subTask.getTaskId());
        } catch (Exception e) {
            log.debug("加载 Task 失败（按无约束处理）: taskId={}, err={}", subTask.getTaskId(), e.getMessage());
            return null;
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  重分配熔断 —— 防止无限重分配死循环
    // ══════════════════════════════════════════════════════════════

    /**
     * 检查子任务重分配是否已达熔断阈值。
     *
     * <p>每个重分配入口（{@link #redispatchOfflineSubTask}、
     * {@link #redispatchAssignedTimeout}、{@link #redispatchForFallback}、
     * {@link #dispatchBlockedSubTask}、{@link #dispatchPendingSubTaskAuto}）
     * 在执行前调用本方法。</p>
     *
     * <p>逻辑：
     * <ol>
     *   <li>{@code max-reassign-attempts <= 0} → 熔断禁用，返回 false</li>
     *   <li>子任务不存在或已是终态/死信（DONE/CANCELLED/DEAD_LETTER）→ 返回 true（跳过）</li>
     *   <li>{@code attempt_total >= max-reassign-attempts}（共享预算，
     *       判定语义见 {@code RetryPolicy.exceedsMax}）
     *       → 标记子任务为 DEAD_LETTER（池，待人工兜底）+ 记录 timeline → 返回 true（熔断）</li>
     *   <li>否则 → 原子累加 {@code attempt_total} → 返回 false（放行）</li>
     * </ol>
     * </p>
     *
     * <p>熔断后的状态由 CANCELLED 改为 DEAD_LETTER，区分"人工主动取消"与
     * "系统熔断待人工"；死信由 {@link #redispatchDeadLetter} 人工恢复。</p>
     *
     * <p><b>804</b>：本入口由周期巡检驱动，拦截时仅对一次性的
     * {@code circuit_open} 落 {@code sub_task_redispatch_skipped} 时间线
     * （backoff 每 tick 命中故不落，避免刷屏）；人工入口另在各自方法内对 backoff 也留痕。</p>
     *
     * @param subTaskId 待检查的子任务 ID
     * @return true = 跳过本次重分配（已达熔断阈值 / 处于退避窗口 / 已终态死信）；false = 继续重分配
     */
    private boolean checkReassignCircuitBreaker(Long subTaskId) {
        ReassignGateDecision gate = evaluateReassignGate(subTaskId, GatePurpose.AUTO);
        if (gate.blocked()) {
            // 可观测性（804）：闸门拦截不再静默。但这几个入口由周期巡检驱动
            // （离线巡检 / 超时回收 / N11 回退），退避窗口内的 backoff 每 tick 都会命中——
            // 若逐次落事件会刷屏 timeline，故系统入口只对**一次性**的 circuit_open 留痕
            // （熔断转死信后子任务即变终态，不重复）。人工入口（redispatchInProgress /
            // dispatchBlockedSubTask）另在各自方法内对 backoff 也留痕。
            if (!"backoff".equals(gate.reason())) {
                recordRedispatchSkipped(subTaskId, gate);
            }
            return true;
        }
        accumulateReassignAttempt(subTaskId);
        return false;
    }

    /**
     * 重派闸门判定（**只判定、不累加预算**）的布尔投影 —— 供周期扫描的自动补偿路径
     * （{@link #dispatchPendingSubTaskAuto}）复用：只需"是否拦截"、不需要拦截原因，
     * 且**不落 skip 时间线**（避免逐 tick 刷屏）。
     *
     * <p>完整判定语义见 {@link #evaluateReassignGate(Long, GatePurpose)}。</p>
     *
     * @param subTaskId 待检查的子任务 ID
     * @return true = 跳过本次重分配（已达熔断阈值 / 处于退避窗口 / 已终态死信）
     */
    private boolean isReassignBlockedOrEscalate(Long subTaskId) {
        return evaluateReassignGate(subTaskId, GatePurpose.AUTO).blocked();
    }

    /**
     * 闸门用途 —— 区分「谁在发起重派」（由 7443 事故引入）。
     *
     * <p>两类发起方的诉求根本不同，混用一道闸门必然互相伤害：</p>
     * <ul>
     *   <li><b>自动</b>：周期巡检无条件高频探测，需要<b>时间维度</b>降噪（退避）+
     *       预算耗尽后自动转入死信池兜底（熔断带副作用）；</li>
     *   <li><b>人工</b>：用户看日志后显式下达的指令，天然稀疏，需要的是<b>预算维度</b>保护。
     *       退避对它无意义（豁免且零副作用），熔断仍生效但<b>只拒绝、不改状态</b>。</li>
     * </ul>
     */
    private enum GatePurpose {
        /** 系统自动路径：周期巡检 / 超时回收 / N11 回退 / BLOCKED 自动重派。 */
        AUTO,
        /** 人工显式指令：前端「换人」「重新调度」。 */
        MANUAL
    }

    /**
     * 重派闸门决策 —— 判定结果连同「拦截原因 / 退避结束时刻」一并返回，
     * 供调用方落 {@code sub_task_redispatch_skipped} 时间线与回传接口明确语义（804）。
     *
     * @param blocked     true = 拦截本次重派
     * @param reason      拦截原因：{@code terminal}（终态/死信）/ {@code circuit_open}（预算耗尽转死信）
     *                    / {@code backoff}（退避窗口未过）；未拦截时为 null
     * @param nextAllowed 退避窗口结束时刻（仅 {@code reason=backoff} 时非 null）
     * @param taskId      所属主任务 ID（用于落时间线；取不到时为 null）
     */
    private record ReassignGateDecision(boolean blocked, String reason,
                                        OffsetDateTime nextAllowed, Long taskId) {

        static ReassignGateDecision pass(Long taskId) {
            return new ReassignGateDecision(false, null, null, taskId);
        }

        static ReassignGateDecision terminal(Long taskId) {
            return new ReassignGateDecision(true, "terminal", null, taskId);
        }

        static ReassignGateDecision circuitOpen(Long taskId) {
            return new ReassignGateDecision(true, "circuit_open", null, taskId);
        }

        static ReassignGateDecision backoff(Long taskId, OffsetDateTime nextAllowed) {
            return new ReassignGateDecision(true, "backoff", nextAllowed, taskId);
        }
    }

    /**
     * 重派闸门判定（**只判定、不累加预算**）：G-015 B2 起同时承载"熔断"与"退避"两道判断。
     *
     * <p>判定顺序：</p>
     * <ol>
     *   <li>{@code max-reassign-attempts <= 0} → 熔断禁用（逃生口），放行；</li>
     *   <li>子任务不存在 → 放行（交由调用方后续校验）；</li>
     *   <li>已是终态/死信（DONE/CANCELLED/DEAD_LETTER）→ 拦截；</li>
     *   <li>{@code attempt_total >= max-reassign-attempts} → 拦截。
     *       {@code AUTO}：同时标记 DEAD_LETTER + timeline；{@code MANUAL}：<b>只拒绝、不改状态</b>
     *       （判定函数不带副作用，否则「换人」会变成「打进死信」）；</li>
     *   <li><b>退避窗口未过</b>（距上次尝试不足 {@link #REASSIGN_BACKOFF_SECONDS} 对应时长）→ 拦截，
     *       <b>仅 {@code AUTO}</b>。与"熔断"的区别：退避**不改变子任务状态**、不消耗预算，只是本轮不重派，
     *       窗口过后自然恢复。人工指令豁免——它不消耗预算，而自动路径点着的冷却不该锁死人工自救权；</li>
     *   <li>否则放行（调用方随后应调用 {@link #accumulateReassignAttempt}）。</li>
     * </ol>
     *
     * <p>之所以把"判定"与"累加"拆开：离线重派的补偿路径
     * （{@link #dispatchPendingSubTaskCompensating}）需要复用同一套拦截判定
     * **但不重复计数**，避免同一轮对同一子任务累加两次、把 {@code attempt_total} 快速打满推向死信。</p>
     *
     * <p><b>退避时钟 = {@code sub_task.last_attempt_time}（V102）</b>——只由 {@code incrementAttemptTotal}
     * 写入，与尝试严格同源；不再读 {@code update_time}（会被 block/resume/changeStatus 刷新，
     * 导致「换人」被自身刷新的时钟拦截）。</p>
     *
     * @param subTaskId 待检查的子任务 ID
     * @param purpose   闸门用途（人工显式指令 / 系统自动路径），决定退避与熔断副作用的适用性
     * @return 闸门决策（含拦截原因与退避结束时刻）
     */
    private ReassignGateDecision evaluateReassignGate(Long subTaskId, GatePurpose purpose) {
        int maxAttempts = agentDispatchProperties.getMaxReassignAttempts();
        if (maxAttempts <= 0) {
            // 熔断禁用（逃生口，不推荐生产使用）
            return ReassignGateDecision.pass(null);
        }

        SubTask subTask = subTaskService.getById(subTaskId);
        if (subTask == null) {
            return ReassignGateDecision.pass(null);
        }
        Long taskId = subTask.getTaskId();

        // 终态/死信不再重分配（只能走 redispatchDeadLetter 人工入口）
        SubTaskStatus currentStatus = subTask.getStatus();
        if (currentStatus == SubTaskStatus.DONE || currentStatus == SubTaskStatus.CANCELLED
                || currentStatus == SubTaskStatus.DEAD_LETTER) {
            log.debug("子任务已终态或死信，跳过重分配: subTaskId={}, status={}", subTaskId, currentStatus);
            return ReassignGateDecision.terminal(taskId);
        }

        int currentCount = subTask.getAttemptTotal() != null
                ? subTask.getAttemptTotal() : 0;

        if (RetryPolicy.exceedsMax(currentCount, maxAttempts)) {
            // ★人工入口不转死信：判定函数不该有副作用——
            // 否则用户点「换人」实际触发的是「打进死信池」，与按钮语义完全相反
            // （前端文案也自相矛盾：一边说重派被拦，一边说已转死信）。
            if (purpose == GatePurpose.AUTO) {
                log.warn("子任务重分配熔断触发: subTaskId={}, attemptTotal={}, maxReassignAttempts={}, 将子任务转入 DEAD_LETTER 死信池待人工兜底",
                        subTaskId, currentCount, maxAttempts);
                try {
                    subTaskService.changeStatus(subTaskId, SubTaskStatus.DEAD_LETTER, null,
                            Map.of("dead_letter_reason", "reassign_attempt_exceeded",
                                    "attempt_total", String.valueOf(currentCount),
                                    "max_reassign_attempts", String.valueOf(maxAttempts)));
                    taskTimelineService.recordEvent(
                            subTask.getTaskId(),
                            subTask.getId(),
                            TimelineEventCode.SUB_TASK_DEAD_LETTER.code(),
                            AgentRole.SYSTEM,
                            null,
                            Map.of(
                                    "reason", "reassign_attempt_exceeded",
                                    "attempt_total", currentCount,
                                    "max_reassign_attempts", maxAttempts));
                } catch (Exception e) {
                    log.error("子任务重分配熔断-转死信失败: subTaskId={}", subTaskId, e);
                }
            } else {
                log.warn("人工重派命中重派预算熔断（不转死信，交人工决定下一步）: subTaskId={}, attemptTotal={}, maxReassignAttempts={}",
                        subTaskId, currentCount, maxAttempts);
            }
            return ReassignGateDecision.circuitOpen(taskId);
        }

        // G-015 B2.2 退避窗口：距上次尝试（incrementAttemptTotal 写入的 last_attempt_time）不足本档
        // 退避时长则跳过本轮重派，且不消耗预算。只推迟不终止，窗口过后自然恢复。
        // ★仅约束自动路径：退避是「防机器空转」的时间冷却，人工点击天然稀疏且不消耗预算，
        // 豁免它对熔断零副作用；反之让自动路径的冷却锁死人工自救权（LOG-20261025-006）。
        if (purpose == GatePurpose.AUTO && currentCount > 0 && subTask.getLastAttemptTime() != null) {
            int backoffSeconds = REASSIGN_BACKOFF_SECONDS[
                    Math.min(currentCount - 1, REASSIGN_BACKOFF_SECONDS.length - 1)];
            OffsetDateTime nextAllowed = subTask.getLastAttemptTime().plusSeconds(backoffSeconds);
            if (OffsetDateTime.now().isBefore(nextAllowed)) {
                log.debug("子任务处于重派退避窗口，跳过本轮重派: subTaskId={}, attemptTotal={}, backoffSeconds={}, nextAllowed={}",
                        subTaskId, currentCount, backoffSeconds, nextAllowed);
                return ReassignGateDecision.backoff(taskId, nextAllowed);
            }
        }
        return ReassignGateDecision.pass(taskId);
    }

    /**
     * 落 {@code sub_task_redispatch_skipped} 时间线（804 可观测性）。
     *
     * <p>仅对**非终态**的闸门拦截留痕（{@code backoff} / {@code circuit_open}）——
     * 终态 / 死信拦截属正常流转不记。</p>
     *
     * <p><b>调用点与频控</b>：</p>
     * <ul>
     *   <li>人工入口 {@link #redispatchInProgress}、{@link #dispatchBlockedSubTask}：
     *       backoff 与 circuit_open 均留痕（用户点一次落一条，正是要消除的「静默」）；</li>
     *   <li>系统入口（经 {@link #checkReassignCircuitBreaker} 的离线巡检 / 超时回收 / N11 回退）：
     *       只对一次性的 circuit_open 留痕；backoff 由周期巡检反复命中，若逐次落事件会刷屏 timeline；</li>
     *   <li>周期自动补偿 {@link #dispatchPendingSubTaskAuto}：完全不落（只读布尔判定）。</li>
     * </ul>
     */
    private void recordRedispatchSkipped(Long subTaskId, ReassignGateDecision gate) {
        String reason = gate.reason();
        if (reason == null || "terminal".equals(reason) || gate.taskId() == null) {
            return;
        }
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("reason", reason);
            payload.put("subTaskId", subTaskId);
            if (gate.nextAllowed() != null) {
                payload.put("nextAllowed", gate.nextAllowed().toString());
            }
            taskTimelineService.recordEvent(
                    gate.taskId(),
                    subTaskId,
                    TimelineEventCode.SUB_TASK_REDISPATCH_SKIPPED.code(),
                    AgentRole.SYSTEM,
                    null,
                    payload);
        } catch (Exception e) {
            log.warn("重派拦截 timeline 写入失败（不影响主链路）: subTaskId={}, err={}", subTaskId, e.getMessage());
        }
    }

    /**
     * 原子累加共享重试预算（{@code attempt_total} 替代 {@code reassign_attempt_count}）。
     *
     * <p>与 {@link #isReassignBlockedOrEscalate} 分离，供"复用判定但不重复计数"的补偿路径
     * （{@link #dispatchPendingSubTaskCompensating}）选择调用。</p>
     */
    private void accumulateReassignAttempt(Long subTaskId) {
        subTaskMapper.incrementAttemptTotal(subTaskId, OffsetDateTime.now());
        log.debug("子任务重分配计数累加: subTaskId={}", subTaskId);
    }
}
