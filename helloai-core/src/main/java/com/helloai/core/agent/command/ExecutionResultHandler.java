package com.helloai.core.agent.command;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentEventType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.ExecutionStatus;
import com.helloai.common.constant.SensitiveScanPoint;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.entity.AgentExecutionRecord;
import com.helloai.core.agent.event.AgentEventContextResolver;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.output.ExecutionOutputParser;
import com.helloai.core.agent.output.ParsedOutput;
import com.helloai.core.agent.port.SubTaskCommandPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.port.TaskRunningSpecPort;
import com.helloai.core.agent.quality.ExecutorDoneIssuesBackfiller;
import com.helloai.core.agent.session.service.AgentSessionService;
import com.helloai.core.shared.event.SubTaskSubmittedForReviewEvent;
import com.helloai.core.shared.util.AttachmentContentPolicy;
import com.helloai.core.shared.util.TextTruncator;
import com.helloai.core.agent.service.ExecutionArtifactService;
import com.helloai.core.agent.service.AgentExecutionRecordService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ConversationService;
import com.helloai.core.agent.observability.ExternalAgentFailureTracker;
import com.helloai.core.agent.observability.FailureCategory;
import com.helloai.core.agent.observability.SensitiveScanRecorder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.helloai.core.agent.port.TaskTimelinePort;

/**
 * 执行结果处理器。
 *
 * <p>负责把执行成功/失败结果回写到子任务状态机与时间线，
 * 让消费侧编排（{@code LocalExecutionCommandConsumer}）更聚焦“执行本身”，
 * 后续也便于把结果处理独立挂接到 MQ/轮询消费端。</p>
 *
 * <p><b>跨域访问（W10）</b>：一律经 {@code agent.port} 端口避免 {@code agent → task} 反向依赖（CODE_STYLE §6）——
 * 读走 {@link SubTaskQueryPort}（返回 {@link SubTaskSnapshot} 快照，非实体）、写走 {@link SubTaskCommandPort}
 * （{@code submit/block/updateContext} 原子命令）、执行记录回填走 {@link TaskRunningSpecPort}（解析 + fallback 整体落 task 域）。
 * 端口归属见 §7.2：消费方 agent 低于提供方 task ⇒ 契约落消费方、适配器落提供方。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExecutionResultHandler {

    /** 外部 Agent 提交源标记（与 {@code McpAgentReportServiceImpl} 写点逐字一致）。 */
    private static final String REPORT_SOURCE_EXTERNAL = "EXTERNAL";

    /** 子任务只读快照端口（原 {@code SubTaskService#getById}）。 */
    private final SubTaskQueryPort subTaskQueryPort;
    /** 子任务命令端口（原 {@code SubTaskService#submit/block/updateById}）。 */
    private final SubTaskCommandPort subTaskCommandPort;
    private final TaskTimelinePort taskTimelinePort;
    private final ExternalAgentFailureTracker failureTracker;
    private final AgentService agentService;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final ConversationService conversationService;
    private final ExecutionArtifactService executionArtifactService;
    /** 执行记录端口（原 {@code TaskRunningSpecService}；含 EXECUTION_RECORD 解析与 fallback）。 */
    private final TaskRunningSpecPort taskRunningSpecPort;
    private final ExecutionOutputParser executionOutputParser;
    private final ExecutorDoneIssuesBackfiller executorDoneIssuesBackfiller;
    /**
     * 事件记录器（AGENT_RESULT_SUBMITTED 结果回写埋点；HRD-8 起不与 turn 终态 AGENT_COMPLETED 重复）。
     *
     * <p><b>★事务语义</b>：{@code record} 与<b>本类事务合并</b>
     * （{@code @Transactional(REQUIRED)}），任一遍写失败会把共享事务标记 rollback-only
     * ⇒ 本方法整体回滚。故调用点<b>不得</b>用 try-catch 假装「降级不阻断」——
     * 那只挡得住异常冒泡、挡不住回滚，且会让后续工作在注定回滚的事务里空转。
     * 详见 {@link AgentEventRecorder#record} 的契约说明。</p>
     */
    private final AgentEventRecorder agentEventRecorder;
    /** 执行会话服务（终态 COMPLETED/FAILED；best-effort 不阻断回写）。 */
    private final AgentSessionService agentSessionService;
    /** 执行记录服务（804 归属校验：失败回写前确认本消费仍持有该 RUNNING 记录）。 */
    private final AgentExecutionRecordService agentExecutionRecordService;
    /** 交付物登记闸判据组件（`MA-4` 第一段：只观察、不改行为）。 */
    private final DeliveryEvidenceEvaluator deliveryEvidenceEvaluator;
    /** 敏感内容扫描挂点（`MA-8` 第一段：只记不拦）。 */
    private final SensitiveScanRecorder sensitiveScanRecorder;

    @Transactional(rollbackFor = Exception.class)
    public void handleSuccess(Long subTaskId, Long agentId, AgentResult result) {
        doHandleSuccess(subTaskId, agentId, result, null);
    }

    /**
     * 成功回写主体（`G4`，抽出以便携带幂等键）。
     *
     * <p>{@code handleReport} 的幂等分支要求 {@code idempotencyKey} 非空才生效；此前内部执行链恒传
     * {@code null} ⇒ 该分支是死码，唯一防护退化为「读 {@code subTask.status()} 再动作」的 TOCTOU 检查。</p>
     *
     * @param idempotencyKey 幂等键；{@code null} ⇒ 保持原语义（仅状态守卫）
     */
    private void doHandleSuccess(Long subTaskId, Long agentId, AgentResult result, String idempotencyKey) {
        ExecutionResultReport report = new ExecutionResultReport();
        report.setSubTaskId(subTaskId);
        report.setAgentId(agentId);
        report.setSource("INTERNAL");
        report.setIdempotencyKey(idempotencyKey);
        report.setSuccess(result.isSuccess());
        report.setExecutorName(result.getExecutorName());
        report.setFinishReason(result.getFinishReason());
        report.setTokenUsage(result.getTokenUsage());
        report.setOutput(result.getOutput());
        report.setThinking(result.getThinking());
        report.setError(null);
        handleReport(report);
    }

    /**
     * 内部执行链的幂等键口径（`G4`）。
     *
     * <p>取 {@code record:<recordId>}——{@code recordId}（{@code agent_execution_record.id}）
     * <b>每次执行唯一</b>且已随命令透传到调用现场，无需改动
     * {@code ExecutionCommand} / {@code AgentTask} 契约。语义正好：
     * 同一 record 重放 ⇒ 同键 ⇒ 命中既有幂等分支返回 {@code idempotent_duplicate}；
     * 新一次执行 ⇒ 新 record ⇒ 新键 ⇒ 不误判为重复。</p>
     *
     * @param recordId 执行记录 ID；{@code null} ⇒ 无键（保持原语义）
     */
    private static String idempotencyKeyOf(Long recordId) {
        return recordId == null ? null : "record:" + recordId;
    }

    /**
     * <b>原子化「执行记录终态化 + 结果回写」</b>（`HIGH-2`）。
     *
     * <p><b>为什么必须同事务</b>：若分两个独立事务（先记录终态、后结果回写），两者提交间崩溃会留下
     * <b>记录 SUCCESS 但子任务仍 IN_PROGRESS</b> 的僵尸态，两条恢复链都扫不到（{@code ExecutionCompensationTask}
     * 只扫 PENDING/RUNNING 超时、{@code ExecutionCommandPoller} 只扫 PENDING，记录已终态故 {@code markRunning} CAS 也拒重入）
     * ⇒ 成功产出静默丢弃。收进<b>同一事务</b>后任一步失败整体回滚 ⇒ 记录退回 RUNNING、子任务留 IN_PROGRESS
     * ⇒ {@code ExecutionCompensationTask}（`running-timeout-minutes` 默认 10）判超时落
     * {@code sub_task_execution_timeout_reassign} + 转 BLOCKED，失败变为可见且可由既有改派链恢复。
     * 判据：宁可显式可恢复的失败，不要静默的成功丢失。</p>
     *
     * <p><b>为什么不「先回写后终态化」</b>：窗口挪到另一侧——崩溃得到「子任务 DONE 但记录 RUNNING」，
     * 超时补偿对已 DONE 子任务因 {@code status==IN_PROGRESS} 守卫不动它，记录停 RUNNING 无人认领，同样僵尸态。
     * 事务化是唯一不需新增恢复链的解法。</p>
     *
     * @param recordId  执行记录 ID（null ⇒ 跳过记录终态化，仅做结果回写，保持原语义）
     * @param subTaskId 子任务 ID
     * @param agentId   执行 Agent ID
     * @param result    执行结果（{@code success=false} ⇒ 走失败回写，错误文案取 {@code output}）
     */
    @Transactional(rollbackFor = Exception.class)
    public void applyResultAtomically(Long recordId, Long subTaskId, Long agentId, AgentResult result) {
        if (result == null) {
            return;
        }
        SubTaskSnapshot current = null;
        if (recordId != null) {
            // 记录仍 RUNNING 但子任务已不在 IN_PROGRESS（人工介入/重派等）时，
            // 不能先 markSuccess 再被 handleReport 丢弃，否则会留下 SUCCESS 记录 + 未应用结果的僵尸态。
            current = subTaskQueryPort.findById(subTaskId);
            if (current == null || current.status() != SubTaskStatus.IN_PROGRESS) {
                boolean marked = agentExecutionRecordService.markFailed(recordId,
                        "result discarded: subtask_status_not_in_progress");
                log.warn("执行结果丢弃：子任务已不在 IN_PROGRESS，recordId={}, subTaskId={}, status={}, markFailed={}",
                        recordId, subTaskId, current == null ? null : current.status(), marked);
                if (current != null) {
                    recordResultDiscarded(current, recordId, agentId, result, "subtask_status_not_in_progress");
                }
                return;
            }
        }
        // 1) 执行记录 CAS：终态覆盖（成功 → markSuccess；失败 → markFailed）
        if (recordId != null) {
            boolean marked = result.isSuccess()
                    ? agentExecutionRecordService.markSuccess(recordId, result.getTokenUsage())
                    : agentExecutionRecordService.markFailed(recordId, result.getOutput(), result.getTokenUsage());
            if (!marked) {
                // 记录已被超时补偿/其他路径终态化：本次结果不得再应用。
                // 否则旧 attempt 的迟到成功结果会在新 attempt IN_PROGRESS 时覆盖当前交付。
                log.warn("执行记录终态写入被拒绝，结果丢弃: recordId={}, subTaskId={}, success={}",
                        recordId, subTaskId, result.isSuccess());
                if (current != null) {
                    recordResultDiscarded(current, recordId, agentId, result, "record_not_running");
                }
                return;
            }
        }
        // 2) 结果回写（同事务；失败则第 1 步一并回滚，不再产生「记录终态但子任务未应用」的僵尸态）
        if (result.isSuccess()) {
            // `G4`：携带 recordId 派生的幂等键，使 handleReport 的
            // idempotent_duplicate 分支对内部执行**不再死码**（原恒传 null ⇒ 只有状态 TOCTOU 守卫）。
            doHandleSuccess(subTaskId, agentId, result, idempotencyKeyOf(recordId));
        } else {
            String errMsg = result.getOutput() != null
                    ? result.getOutput()
                    : (result.getErrorMessage() != null ? result.getErrorMessage() : "agent_runtime_failed");
            // 记录已由本事务 markFailed；失败回写不再依赖 804 的 RUNNING 归属校验（该状态已终端），
            // 但仍由上面的 precheck + CAS 保证只有当前持有者能把本次失败推进为 BLOCKED。
            handleFailure(subTaskId, agentId, result.getThinking(), new BizException(errMsg));
        }
    }

    private void recordResultDiscarded(SubTaskSnapshot subTask, Long recordId, Long agentId,
                                       AgentResult result, String reason) {
        taskTimelinePort.recordEvent(
                subTask.taskId(),
                subTask.id(),
                TimelineEventCode.SUB_TASK_EXECUTE_RESULT_DISCARDED.code(),
                AgentRole.EXECUTOR,
                agentId,
                safeMap(
                        "reason", reason,
                        "recordId", recordId,
                        "currentStatus", subTask.status() == null ? null : subTask.status().name(),
                        "source", "INTERNAL",
                        "success", result.isSuccess()));
    }

    /**
     * 失败回写（无归属信息；保留既有语义 —— 状态为 {@code IN_PROGRESS} 即推进 {@code BLOCKED}）。
     *
     * <p>补偿任务（超时判定后主动报失败）等调用方使用；执行记录已由调用方终结，故不做归属校验。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void handleFailure(Long subTaskId, Long agentId, Exception e) {
        applyFailure(subTaskId, agentId, null, null, e);
    }

    /**
     * 失败回写（含<b>归属校验</b>）。
     *
     * <p><b>804 双消费假阻塞</b>：MQ 主路径与 DB Poller 兜底路径可能同时消费同一
     * 执行命令（同一 {@code recordId}）。输家在 {@code startIfNeeded} 的
     * {@code ASSIGNED→IN_PROGRESS} 乐观锁 CAS 上抛「并发修改，请重试」后进本入口——
     * 若不加校验会直接把<b>已被赢家接管</b>的子任务误打成 {@code BLOCKED}（产出被丢弃）。</p>
     *
     * <p>校验口径：仅当 {@code recordId} 对应记录仍为 {@code RUNNING}（即本轮上报方确实持有
     * 这次执行）时才推进 {@code BLOCKED}；记录非 {@code RUNNING}（他路已终结 / 从未启动）则
     * 判定为「并发修改 / 重复消费」的输家 —— 不 block，只落
     * {@code sub_task_report_blocked_skipped} 时间线，终态由接管方决定。</p>
     *
     * @param recordId 上报方持有的执行记录 ID；{@code null} 时退化为无归属校验（等同三参重载）
     */
    @Transactional(rollbackFor = Exception.class)
    public void handleFailure(Long subTaskId, Long agentId, Long recordId, Exception e) {
        applyFailure(subTaskId, agentId, recordId, null, e);
    }

    /**
     * 失败回写（携带 thinking；归属校验同三参重载 —— {@code recordId} 恒 {@code null}）。
     *
     * <p><b>方案 B 配套</b>：空产出被 A 判为 {@code FAILED} 后，模型思维链
     * （DeepSeek {@code reasoningContent}）仍需可见。本入口与三参重载同链（同 {@code handleReport}），
     * 仅额外透传 {@code thinking}，由 {@code handleReport} 落 conversation_message
     * （toolName={@code sub_task_execute_thinking}，**同一通道**）——<b>不改变失败语义</b>（仍 block）。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void handleFailure(Long subTaskId, Long agentId, String thinking, Exception e) {
        applyFailure(subTaskId, agentId, null, thinking, e);
    }

    /**
     * 失败上报装配（private 核心）：三/四参重载与 thinking 重载统一收敛到此，避免构造重复。
     */
    private void applyFailure(Long subTaskId, Long agentId, Long recordId, String thinking, Exception e) {
        ExecutionResultReport report = new ExecutionResultReport();
        report.setSubTaskId(subTaskId);
        report.setAgentId(agentId);
        report.setRecordId(recordId);
        report.setSource("INTERNAL");
        report.setIdempotencyKey(null);
        report.setSuccess(false);
        report.setExecutorName(null);
        report.setFinishReason(null);
        report.setTokenUsage(null);
        report.setOutput(null);
        report.setThinking(thinking);
        report.setError(e != null ? e.getMessage() : "unknown_error");
        handleReport(report);
    }

    @Transactional(rollbackFor = Exception.class)
    public ExecutionResultApplyResult handleReport(ExecutionResultReport report) {
        if (report == null || report.getSubTaskId() == null) {
            ExecutionResultApplyResult r = new ExecutionResultApplyResult();
            r.setApplied(false);
            r.setStatus("invalid_report");
            return r;
        }

        SubTaskSnapshot subTask = subTaskQueryPort.findById(report.getSubTaskId());
        if (subTask == null) {
            ExecutionResultApplyResult r = new ExecutionResultApplyResult();
            r.setApplied(false);
            r.setStatus("subtask_not_found");
            return r;
        }

        Map<String, Object> ctx = new HashMap<>(subTask.context() != null ? subTask.context() : Map.of());
        Object lastExecutionObj = ctx.get("lastExecution");
        if (report.getIdempotencyKey() != null
                && !report.getIdempotencyKey().isBlank()
                && lastExecutionObj instanceof Map<?, ?> lastExecutionMap) {
            Object lastKey = lastExecutionMap.get("idempotencyKey");
            if (report.getIdempotencyKey().equals(lastKey)) {
                ExecutionResultApplyResult r = new ExecutionResultApplyResult();
                r.setApplied(true);
                r.setIdempotent(true);
                r.setStatus("idempotent_duplicate");
                return r;
            }
        }

        if (subTask.status() != SubTaskStatus.IN_PROGRESS) {
            taskTimelinePort.recordEvent(
                    subTask.taskId(),
                    report.getSubTaskId(),
                    TimelineEventCode.SUB_TASK_EXECUTE_RESULT_DISCARDED.code(),
                    AgentRole.EXECUTOR,
                    report.getAgentId(),
                    safeMap(
                            "reason", "subtask_status_not_in_progress",
                            "currentStatus", subTask.status().name(),
                            "source", report.getSource(),
                            "idempotencyKey", report.getIdempotencyKey(),
                            "success", report.isSuccess()));
            ExecutionResultApplyResult r = new ExecutionResultApplyResult();
            r.setApplied(false);
            r.setStatus("discarded_subtask_status_not_in_progress");
            return r;
        }

        Map<String, Object> last = new HashMap<>();
        last.put("at", OffsetDateTime.now().toString());
        last.put("agentId", report.getAgentId());
        last.put("success", report.isSuccess());
        last.put("source", report.getSource());
        last.put("idempotencyKey", report.getIdempotencyKey());
        last.put("executor", report.getExecutorName());
        last.put("finishReason", report.getFinishReason());
        last.put("tokens", report.getTokenUsage());
        // A-2（ADR-009 §8.6）：parts 存在时 output 退化为其纯文本投影；无 parts 走旧路径。
        // ★单写点：投影与截断只在本处做一次——在 McpAgentReportServiceImpl 再写一份会制造第二事实源。
        String projectedParts = ExecutionPart.projectToText(report.getParts());
        boolean hasParts = projectedParts != null;
        String baseOutput = hasParts ? projectedParts : report.getOutput();
        // 方案3 displayText：物化开启时 output/对话流写摘要+文件概览+尾部（EXECUTION_RECORD 保留），
        // 避免 manifest JSON 全文刷屏；物化关闭/降级时保持原文，与现状一致
        ParsedOutput parsedOutput = executionOutputParser.parse(subTask.title(), baseOutput);
        String outputText = baseOutput;
        if (!parsedOutput.isEmpty() && parsedOutput.displayText() != null
                && executionArtifactService.isEnabled()) {
            outputText = parsedOutput.displayText();
        }
        // JSONB 体积预算（复用注入侧同一常量，不造第二常量）：头尾双向保留——
        // 只保头会切掉方案3 刻意留在尾部的 EXECUTION_RECORD 块（见 TextTruncator#truncateHeadTail）
        outputText = TextTruncator.truncateHeadTail(outputText, AttachmentContentPolicy.OUTPUT_SUMMARY_LIMIT);
        last.put("output", outputText);
        if (hasParts) {
            last.put("parts", report.getParts());
        }
        // 外部失败回执可能只给 finishReason（如 blocked）而不带 error：
        // 对话流与 context 统一用兜底文本，避免前端只剩 unknown_error 占位
        String failureReason = failureReason(report);
        last.put("error", report.isSuccess() ? report.getError() : failureReason);
        ctx.put("lastExecution", last);

        // Task Running Spec 回填：从 executor 输出解析 EXECUTION_RECORD 块。
        // 解析 / fallback（前 200 字符）/ 落库整体在 task 域（TaskRunningSpecPort）完成——
        // ExecutionRecord(Parser) 是 task 协议类型，留在消费方会重新引入反向依赖。
        try {
            taskRunningSpecPort.parseAndAppendExecutionRecord(
                    subTask.taskId(), subTask.id(), subTask.title(), report.getAgentId(), baseOutput);
        } catch (Exception e) {
            log.warn("Task Running Spec 回填失败（不阻断主链路）: subTaskId={}, err={}",
                    subTask.id(), e.getMessage());
        }

        // 读改写回写整体收为不透明命令：消费方只给目标 context，提供方自取最新行整体覆写
        subTaskCommandPort.updateContext(subTask.id(), ctx);

        // 对话流增量副本：执行产出/失败原因写入 conversation_message，
        // INTERNAL/EXTERNAL 上报共用本入口；REQUIRES_NEW 独立事务 + try/catch，失败不阻断主链路
        try {
            // B：思考过程与成功/失败无关 —— 只要模型产出了思考过程就落库
            // （同通道 sub_task_execute_thinking）。空产出被 A 判 FAILED 时，思维链仍应可见，
            // 供前端「看到模型到底思考了什么」；仅可观测，不参与成功/失败判定。
            if (report.getThinking() != null && !report.getThinking().isBlank()) {
                conversationService.addMessage(report.getSubTaskId(), report.getAgentId(),
                        "assistant", "agent",
                        report.getThinking(),
                        TimelineEventCode.SUB_TASK_EXECUTE_THINKING.code());
            }
            if (report.isSuccess()) {
                conversationService.addMessage(report.getSubTaskId(), report.getAgentId(),
                        "assistant", "agent",
                        outputText,
                        TimelineEventCode.SUB_TASK_EXECUTE.code());
            } else {
                conversationService.addMessage(report.getSubTaskId(), report.getAgentId(),
                        "assistant", "agent",
                        failureReason,
                        TimelineEventCode.SUB_TASK_EXECUTE_FAILED.code());
            }
        } catch (Exception e) {
            log.warn("执行对话流写入失败（不阻断主链路）: subTaskId={}, err={}",
                    report.getSubTaskId(), e.getMessage());
        }

        if (report.isSuccess()) {
            // MA-8 挂点②：子任务产物落库前扫描（log-only，不阻断、不改状态、不影响附件物化）。
            // 扫 output 而非 parts 全文：parts 可能有多个大文件正文，逐份全扫会拖慢提交主链；
            // output 是「交付正文」，模型自己生成的密钥/凭证最可能出现在这里。
            sensitiveScanRecorder.scanAndRecord(
                    SensitiveScanPoint.ARTIFACT, report.getOutput(), "output",
                    subTask.taskId(), report.getSubTaskId(), AgentRole.EXECUTOR, report.getAgentId());
            // MA-4 第一段：交付物登记闸（只观察、不改行为）。
            // 仅对 source=EXTERNAL 的成功提交评估判据：不通过 → log.warn + 时间线事件
            // delivery_gate_miss，不阻断、不改状态、不写 gateFindings（观察期后再议第二段）。
            // 内部链（source=INTERNAL，产物由 ExecutionArtifactService 物化）与失败路径零改动。
            if (REPORT_SOURCE_EXTERNAL.equals(report.getSource())) {
                DeliveryEvidenceEvaluator.DeliveryEvidenceDetail deliveryDetail =
                        deliveryEvidenceEvaluator.evaluate(
                                report.getSubTaskId(), report.getParts(), report.getOutput(), ctx);
                if (deliveryDetail != null && !deliveryDetail.hasDeliverable()) {
                    log.warn("交付物缺失登记（warn-only，不阻断）: subTaskId={}, agentId={}, "
                                    + "partsHit={}, attachmentHit={}, outputHit={}, outputLength={}, "
                                    + "exempted={}, exemptReason={}",
                            report.getSubTaskId(), report.getAgentId(),
                            deliveryDetail.partsHit(), deliveryDetail.attachmentHit(), deliveryDetail.outputHit(),
                            deliveryDetail.outputLength(), deliveryDetail.exempted(), deliveryDetail.exemptReason());
                    taskTimelinePort.recordEvent(
                            subTask.taskId(),
                            report.getSubTaskId(),
                            TimelineEventCode.DELIVERY_GATE_MISS.code(),
                            AgentRole.EXECUTOR,
                            report.getAgentId(),
                            safeMap(
                                    "source", report.getSource(),
                                    "partsHit", deliveryDetail.partsHit(),
                                    "attachmentHit", deliveryDetail.attachmentHit(),
                                    "outputHit", deliveryDetail.outputHit(),
                                    "outputLength", deliveryDetail.outputLength(),
                                    "exempted", deliveryDetail.exempted(),
                                    "exemptReason", deliveryDetail.exemptReason()));
                }
            }
            subTaskCommandPort.submit(report.getSubTaskId());
            // 执行会话终态 COMPLETED（best-effort 不阻断回写）
            agentSessionService.complete(report.getSubTaskId(), report.getAgentId(),
                    AgentEventContextResolver.resolveTurn(subTask.reworkCount(), subTask.attemptTotal()));
            taskTimelinePort.recordEvent(
                    subTask.taskId(),
                    report.getSubTaskId(),
                    TimelineEventCode.SUB_TASK_EXECUTE_SUBMIT.code(),
                    AgentRole.EXECUTOR,
                    report.getAgentId(),
                    safeMap(
                            "success", true,
                            "source", report.getSource(),
                            "executor", report.getExecutorName(),
                            "tokens", report.getTokenUsage(),
                            "idempotencyKey", report.getIdempotencyKey()));
            // AGENT_RESULT_SUBMITTED（结果回写事实；HRD-8 起不再重复写 AGENT_COMPLETED——
            // 后者是 RuntimeTurnExecutor 的 turn 终态完成语义，唯一写点在那里）。
            // ★HIGH-3：不捕获。record 与本事务合并（REQUIRED），insert 失败即标记 rollback-only，
            //   try-catch 挡不住回滚——若包成「write-only 降级不阻断」，catch 后仍会 publish/推进子任务
            //   状态（全是注定回滚的空转），最终在 commit 处抛 UnexpectedRollbackException，离根因
            //   （事件表写失败）很远。直接调用让失败在写点现场暴露；事务结果不变（同样整体回滚）。
            agentEventRecorder.record(
                    AgentEventContextResolver.resolveRunId(subTask.taskId()),
                    subTask.taskId(), report.getSubTaskId(),
                    AgentEventContextResolver.resolveTurn(subTask.reworkCount(), subTask.attemptTotal()), 0,
                    AgentEventType.AGENT_RESULT_SUBMITTED, report.getAgentId(),
                    safeMap("success", report.isSuccess(),
                            "source", report.getSource(),
                            "executor", report.getExecutorName(),
                            "finishReason", report.getFinishReason(),
                            "tokens", report.getTokenUsage()));
            // 核验门控：事务提交后异步触发 LLM 自动核验（AFTER_COMMIT 监听），
            // 核验 LLM 调用不阻塞结果回报事务；是否启用由监听侧按配置判定
            applicationEventPublisher.publishEvent(
                    new SubTaskSubmittedForReviewEvent(report.getSubTaskId(), report.getAgentId()));
            // 方案2 产出物化：仿 failureTracker 的 afterCommit 范式挂主事务提交后执行——
            // 物化内部会调 attachmentService.register（独立事务）与本地磁盘 IO，
            // 留在主事务内既拉长事务又有锁风险；best-effort，失败不影响 REVIEW 推进
            final Long materializeSubTaskId = report.getSubTaskId();
            final Long materializeAgentId = report.getAgentId();
            final ParsedOutput materializeParsed = parsedOutput;
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        executionArtifactService.materialize(materializeSubTaskId, materializeAgentId, materializeParsed);
                    }
                });
            } else {
                executionArtifactService.materialize(materializeSubTaskId, materializeAgentId, materializeParsed);
            }

            // 反馈回路第 1 层：executorDoneIssues LLM 语义对比回填（异步 best-effort）。
            // 轻量预检（reviewHistory 最后一轮有空 executorDoneIssues 且有 issues）通过才
            // 注册 afterCommit 触发；完整校验与防覆盖在 ExecutorDoneIssuesBackfiller 内完成。
            if (baseOutput != null && !baseOutput.isBlank()
                    && hasUnresolvedLastRound(ctx)) {
                final Long backfillSubTaskId = report.getSubTaskId();
                final String backfillOutput = baseOutput;
                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            executorDoneIssuesBackfiller.backfill(backfillSubTaskId, backfillOutput);
                        }
                    });
                } else {
                    executorDoneIssuesBackfiller.backfill(backfillSubTaskId, backfillOutput);
                }
            }
        } else {
            // 归属校验（804 假 BLOCKED）：仅当本消费确实持有该 sub_task 的
            // RUNNING 执行记录时才推进 BLOCKED。否则（记录非 RUNNING，说明本轮是双消费的
            // 输家：他路已接管/已终结，或该记录从未由本轮启动）不 block，只留痕，
            // 避免把赢家正在执行的子任务误判为失败。
            if (report.getRecordId() != null && !isRecordRunning(report.getRecordId())) {
                taskTimelinePort.recordEvent(
                        subTask.taskId(),
                        report.getSubTaskId(),
                        TimelineEventCode.SUB_TASK_REPORT_BLOCKED_SKIPPED.code(),
                        AgentRole.EXECUTOR,
                        report.getAgentId(),
                        safeMap(
                                "reason", "record_not_running_owned_by_other",
                                "recordId", report.getRecordId(),
                                "error", report.getError(),
                                "source", report.getSource()));
                log.warn("失败回写跳过 BLOCKED（记录非本轮持有, 判为双消费输家）: subTaskId={}, recordId={}, err={}",
                        report.getSubTaskId(), report.getRecordId(), report.getError());
            } else {
                // LOG-20261104-015：失败原因统一兜底文本——外部 agent 报 blocked 且未带 error 时，
                // timeline 的 sub_task_report_blocked（reason）与 sub_task_execute_failed（error）也须有线索，不留空值。
                subTaskCommandPort.block(report.getSubTaskId(), failureReason, report.getAgentId());
            }
            // 执行会话终态 FAILED（error 摘要；best-effort 不阻断回写）
            agentSessionService.fail(report.getSubTaskId(), report.getAgentId(),
                    AgentEventContextResolver.resolveTurn(subTask.reworkCount(), subTask.attemptTotal()), report.getError());
            taskTimelinePort.recordEvent(
                    subTask.taskId(),
                    report.getSubTaskId(),
                    TimelineEventCode.SUB_TASK_EXECUTE_FAILED.code(),
                    AgentRole.EXECUTOR,
                    report.getAgentId(),
                    safeMap(
                            "success", false,
                            "source", report.getSource(),
                            "error", failureReason,
                            "idempotencyKey", report.getIdempotencyKey()));
        }

        // N11 阈值回退计数：仅对 CLI_CLIENT Agent 累加/重置（SQL 已限定 access_type=CLI_CLIENT，
        // 误调 API_KEY_LLM 不写库；tracker 内部 try/catch + REQUIRES_NEW）。
        //
        // ★自死锁防护（§4.1，afterCommit 模式不可豁免）：failureTracker 以 REQUIRES_NEW 独立事务
        // 更新同一 agent 行，而本事务成功路径已通过 submit() → changeStatus(REVIEW) → active()
        // 锁定该行（active() 复用 seen() → updateById 同样锁行）；留在事务内会形成「外层持锁 +
        // 内层新事务改同一行」的自死锁。故挪到主事务提交后（afterCommit）执行——行锁已释放，
        // REQUIRES_NEW 独立语义仍保留。本段逻辑必须保留。
        Agent targetAgent = report.getAgentId() != null ? agentService.getById(report.getAgentId()) : null;
        if (targetAgent != null && targetAgent.getAccessType() == AgentAccessType.CLI_CLIENT) {
            final Long trackAgentId = report.getAgentId();
            final boolean trackSuccess = report.isSuccess();
            // Paperclip 阶段一·4（三配额分离）：失败现场按 output 是否空白归因 ——
            // 空回复（EMPTY_REPLY）归 continuation（可容忍），其余真失败归 recovery。
            // ★EMPTY_REPLY 须「产出非 null 且空白」：handleFailure 等异常路径的 output 恒 null
            // （无产出，是异常现场而非执行者空回复）⇒ recovery；只有执行者显式回空串（output=""）才是 continuation。
            // 用 baseOutput 而非 report.getOutput()：走 parts 时原始 output 可能为空，产出在投影里。
            final boolean emptyReply = !trackSuccess
                    && baseOutput != null && baseOutput.isBlank();
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        applyFailureTracking(trackAgentId, trackSuccess, emptyReply);
                    }
                });
            } else {
                applyFailureTracking(trackAgentId, trackSuccess, emptyReply);
            }
        }

        ExecutionResultApplyResult r = new ExecutionResultApplyResult();
        r.setApplied(true);
        r.setStatus("applied");
        return r;
    }

    @Data
    public static class ExecutionResultApplyResult {
        private boolean applied;
        private boolean idempotent;
        private String status;
    }

    /**
     * 归属校验辅助：该执行记录当前是否为 {@code RUNNING}（即本轮上报方仍持有这次执行）。
     *
     * <p>见 {@link #handleFailure(Long, Long, Long, Exception)}；任何异常都降级为
     * {@code false}（宁可不 block，也不误阻塞赢家）。</p>
     */
    private boolean isRecordRunning(Long recordId) {
        try {
            AgentExecutionRecord record = agentExecutionRecordService.getById(recordId);
            return record != null && record.getStatus() == ExecutionStatus.RUNNING;
        } catch (Exception e) {
            log.warn("执行记录归属校验异常（按未持有处理，不 block）: recordId={}, err={}",
                    recordId, e.getMessage());
            return false;
        }
    }

    /**
     * executorDoneIssues 回填预检（轻量，仅看结构不落库）：
     * reviewHistory 最后一轮 executorDoneIssues 为空且 issues 非空 → 需要语义对比。
     * 完整校验（round 比对 / 防覆盖）由 {@link ExecutorDoneIssuesBackfiller} 在异步链路完成。
     */
    private boolean hasUnresolvedLastRound(Map<String, Object> ctx) {
        if (ctx == null) {
            return false;
        }
        Object historyObj = ctx.get("reviewHistory");
        if (!(historyObj instanceof List<?> history) || history.isEmpty()) {
            return false;
        }
        Object last = history.get(history.size() - 1);
        if (!(last instanceof Map<?, ?> m)) {
            return false;
        }
        Object done = m.get("executorDoneIssues");
        if (done instanceof List<?> doneList && !doneList.isEmpty()) {
            return false;
        }
        Object issues = m.get("issues");
        return (issues instanceof List<?> issueList && !issueList.isEmpty())
                || (issues instanceof String issueStr && !issueStr.isBlank());
    }

    /**
     * N11 计数写入（成功重置 / 失败累加）。由主事务 afterCommit 回调触发，
     * 确保执行时 agent 行锁已释放，避免与主链路事务自死锁。
     *
     * <p><b>§4.1 afterCommit 不可豁免</b>：{@code HeartbeatService.active()} 复用 seen() 双写，
     * 内部走 {@code agentMapper.updateById(agent)} 锁 agent 行；本方法若留在主事务内（而非 afterCommit）
     * 会与外层事务持有的 agent 行锁形成自死锁。本类的 afterCommit 注册不可删除。</p>
     */
    private void applyFailureTracking(Long agentId, boolean success, boolean emptyReply) {
        if (success) {
            failureTracker.recordSuccess(agentId);
        } else {
            // Paperclip 阶段一·4：空回复（EMPTY_REPLY）归 continuation（可容忍），
            // 其余真失败归 recovery（严格配额，参与阈值回退）
            failureTracker.recordFailure(agentId,
                    emptyReply ? FailureCategory.CONTINUATION : FailureCategory.RECOVERY);
        }
    }

    /**
     * 失败回执的可读原因：优先原始 error，缺失时用 finishReason 兜底。
     *
     * <p>外部 CLI 上报 blocked 时可能只给 {@code success=false + finishReason=blocked}
     * 而不带 error；此前对话流会写入 {@code unknown_error}，运维看不到任何线索。</p>
     */
    private static String failureReason(ExecutionResultReport report) {
        String error = report.getError();
        if (error != null && !error.isBlank()) {
            return error;
        }
        String finish = report.getFinishReason();
        return finish == null || finish.isBlank()
                ? "未提交执行结果（原因未知）"
                : "未提交执行结果（" + finish + "）";
    }

    private static Map<String, Object> safeMap(Object... keyValues) {
        Map<String, Object> result = new HashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            Object key = keyValues[i];
            if (key instanceof String keyString) {
                result.put(keyString, keyValues[i + 1]);
            }
        }
        return result;
    }
}
