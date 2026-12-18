package com.helloai.core.agent.event.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.helloai.common.constant.AgentEventType;
import com.helloai.core.agent.entity.AgentEvent;
import com.helloai.core.agent.event.AgentEventContextResolver;
import com.helloai.core.agent.event.AgentEventQueryService;
import com.helloai.core.agent.event.AgentEventTraceItem;
import com.helloai.core.agent.event.RecoveryPoint;
import com.helloai.core.agent.mapper.AgentEventMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Agent 事件流读侧查询实现。
 *
 * <p>纯读服务：{@link #traceBySubTaskId} / {@link #traceByRunId} / {@link #traceByTaskId} /
 * {@link #pageAuditByTaskId} 将 {@code agent_event}（mapper 已按对应时序返回）
 * 投影为不可变 {@link AgentEventTraceItem}；{@link #projectRecoveryPoint} 在同一轨迹上做
 * 一次结构判定，投影出恢复点（Recovery 消费面）。四个方法均不落库、不写状态、不反向修正业务状态。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AgentEventQueryServiceImpl implements AgentEventQueryService {

    /**
     * Audit 时间参数支持两种形态（与前端 {@code el-date-picker} 输出对齐）：
     * <ol>
     *   <li>{@code yyyy-MM-dd HH:mm:ss}（前端显式 {@code value-format}，无时区）</li>
     *   <li>{@code yyyy-MM-dd'T'HH:mm:ss[.SSS][XXX]}（前端默认 ISO 形态，带时区偏移）</li>
     * </ol>
     * 前者按系统默认时区（与 MetaObjectHandler 写入 {@code OffsetDateTime.now()} 一致）装配为 OffsetDateTime，
     * 后者直接由 {@link OffsetDateTime#parse} 解析（带显式时区偏移或 ISO_INSTANT 兜底）。
     */
    private static final DateTimeFormatter AUDIT_LOCAL_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final AgentEventMapper agentEventMapper;

    @Override
    public List<AgentEventTraceItem> traceBySubTaskId(Long subTaskId) {
        if (subTaskId == null) {
            return Collections.emptyList();
        }
        return agentEventMapper.selectBySubTaskIdOrdered(subTaskId).stream()
                .map(this::toItem)
                .toList();
    }

    @Override
    public List<AgentEventTraceItem> traceByRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            return Collections.emptyList();
        }
        return agentEventMapper.selectByRunIdOrdered(runId).stream()
                .map(this::toItem)
                .toList();
    }

    @Override
    public List<AgentEventTraceItem> traceByTaskId(Long taskId) {
        if (taskId == null) {
            return Collections.emptyList();
        }
        return traceByRunId(AgentEventContextResolver.resolveRunId(taskId));
    }

    @Override
    public IPage<AgentEventTraceItem> pageAuditByTaskId(Long taskId, String eventType,
                                                         String timeStart, String timeEnd,
                                                         long pageNum, long pageSize) {
        if (taskId == null) {
            return new Page<>(pageNum, pageSize);
        }
        OffsetDateTime parsedStart = parseAuditTime(timeStart, "timeStart");
        OffsetDateTime parsedEnd = parseAuditTime(timeEnd, "timeEnd");
        Page<AgentEvent> page = new Page<>(pageNum, pageSize);
        IPage<AgentEvent> result = agentEventMapper.selectPageAuditByTaskId(page, taskId, eventType, parsedStart, parsedEnd);
        return result.convert(this::toItem);
    }

    @Override
    public RecoveryPoint projectRecoveryPoint(Long subTaskId) {
        if (subTaskId == null) {
            return RecoveryPoint.none();
        }
        List<AgentEventTraceItem> trace = traceBySubTaskId(subTaskId);
        if (trace.isEmpty()) {
            return RecoveryPoint.none();
        }

        String agentStarted = AgentEventType.AGENT_STARTED.code();
        String agentCompleted = AgentEventType.AGENT_COMPLETED.code();
        String agentResultSubmitted = AgentEventType.AGENT_RESULT_SUBMITTED.code();
        String toolStarted = AgentEventType.TOOL_CALL_STARTED.code();
        String toolCompleted = AgentEventType.TOOL_CALL_COMPLETED.code();

        // 一遍扫描：AGENT_STARTED 置开、AGENT_COMPLETED 置闭 ⇒ 结束时仍开即「未闭合轮次」。
        // 事件层无失败终态事件（ADR-001 §5.3）⇒ 「其后无 AGENT_COMPLETED」是唯一可用的未终结信号。
        Integer openTurn = null;
        boolean terminalEventSeen = false;
        for (AgentEventTraceItem item : trace) {
            String type = item.getEventType();
            if (agentStarted.equals(type)) {
                openTurn = item.getTurn();
            } else if (agentCompleted.equals(type) || agentResultSubmitted.equals(type)) {
                openTurn = null;
                terminalEventSeen = true;
            } else if (AgentEventType.RUN_COMPLETED.code().equals(type)) {
                terminalEventSeen = true;
            }
        }

        String danglingTool = null;
        List<String> completedTools = List.of();
        List<String> failedTools = List.of();
        Map<String, String> toolErrors = Map.of();
        if (openTurn != null) {
            // 只统计未闭合轮次内的工具事实（更早轮次的已完成工具不属于本次恢复范围）
            // HRD-8：按 callId 配对（不是按工具名）；保留 success / errorMessage 语义。
            // 同一工具多次调用（一次成功一次失败、或后一次仍悬挂）不再互相覆盖。
            Map<String, ToolCallFact> byCallId = new LinkedHashMap<>();
            for (AgentEventTraceItem item : trace) {
                if (!Objects.equals(item.getTurn(), openTurn)) {
                    continue;
                }
                String type = item.getEventType();
                if (!toolStarted.equals(type) && !toolCompleted.equals(type)) {
                    continue;
                }
                String tool = toolName(item);
                if (tool == null) {
                    continue;
                }
                String callId = payloadString(item, "callId");
                String key = (callId != null && !callId.isBlank()) ? callId : null;
                if (toolStarted.equals(type)) {
                    if (key == null) {
                        // 历史事件没有 callId：用事件自身主键作独立键，避免同名跨调用误配
                        key = "event:" + item.getId();
                    }
                    byCallId.putIfAbsent(key, new ToolCallFact(tool, key, false, false, null));
                } else {
                    ToolCallFact prev = key != null ? byCallId.get(key) : null;
                    if (key == null) {
                        // 历史事件缺 callId：按工具名取最早的未完成 START（FIFO）配对；
                        // 找不到则视为独立的完成事实（仍可为成功/失败，不要求必须见到 START）。
                        String pendingKey = byCallId.entrySet().stream()
                                .filter(e -> !e.getValue().completed() && e.getValue().tool().equals(tool))
                                .map(Map.Entry::getKey).findFirst().orElse(null);
                        key = pendingKey != null ? pendingKey : "event:" + item.getId();
                        prev = byCallId.get(key);
                    }
                    String name = prev != null ? prev.tool() : tool;
                    boolean success = !payloadBooleanFalse(item, "success");
                    String error = payloadString(item, "errorMessage");
                    byCallId.put(key, new ToolCallFact(name, key, true, success, error));
                }
            }
            // 只有「成功完成」的工具进 completedTools（接续者无需重复副作用）；
            // 「已完成但失败」进 failedTools（可能值得重试）；「有 started 无任何 completed」才是悬挂。
            java.util.LinkedHashSet<String> succeededNames = new java.util.LinkedHashSet<>();
            java.util.LinkedHashSet<String> failedToolNames = new java.util.LinkedHashSet<>();
            Map<String, String> finalErrors = new LinkedHashMap<>();
            for (ToolCallFact fact : byCallId.values()) {
                if (fact.completed() && fact.success()) {
                    succeededNames.add(fact.tool());
                } else if (fact.completed()) {
                    failedToolNames.add(fact.tool());
                    finalErrors.put(fact.callId(), fact.errorMessage() != null ? fact.errorMessage() : "");
                }
            }
            completedTools = List.copyOf(succeededNames);
            failedTools = List.copyOf(failedToolNames);
            toolErrors = finalErrors;
            danglingTool = byCallId.values().stream()
                    .filter(f -> !f.completed())
                    .map(ToolCallFact::tool)
                    .findFirst()
                    .orElse(null);
        }

        AgentEventTraceItem last = trace.get(trace.size() - 1);
        return RecoveryPoint.builder()
                .unfinished(openTurn != null)
                .unfinishedTurn(openTurn)
                .danglingTool(danglingTool)
                .completedTools(completedTools)
                .failedTools(failedTools)
                .toolErrors(toolErrors)
                .lastEventType(last.getEventType())
                .lastEventSequence(last.getId())
                .lastEventAt(last.getCreateTime())
                .terminalEventSeen(terminalEventSeen)
                .build();
    }

    /** 取工具事件 payload 的工具名（埋点键 {@code tool}，见 ChatModelToolLoop）；缺失返回 null。 */
    private String toolName(AgentEventTraceItem item) {
        Map<String, Object> payload = item.getPayload();
        if (payload == null) {
            return null;
        }
        Object tool = payload.get("tool");
        return tool instanceof String toolStr && !toolStr.isBlank() ? toolStr : null;
    }

    /** 取 payload 的字符串字段（缺失 / 非字符串返回 null）。 */
    private static String payloadString(AgentEventTraceItem item, String key) {
        Map<String, Object> payload = item.getPayload();
        if (payload == null) {
            return null;
        }
        Object value = payload.get(key);
        return value instanceof String str && !str.isBlank() ? str : null;
    }

    /** payload 中显式 success=false 才算失败；缺省（旧事件无 success 字段）视为成功（兼容旧口径）。 */
    private static boolean payloadBooleanFalse(AgentEventTraceItem item, String key) {
        Map<String, Object> payload = item.getPayload();
        return payload != null && Boolean.FALSE.equals(payload.get(key));
    }

    /** 单次工具调用的配对事实（callId 维）。 */
    private record ToolCallFact(String tool, String callId, boolean completed, boolean success,
                                String errorMessage) {
    }

    /**
     * 解析 Audit 时间筛选参数。
     *
     * @return 解析后的 {@link OffsetDateTime}；输入为 {@code null}/空白时返回 {@code null}（不限）；
     *         解析失败时记 warn 并返回 {@code null}（退化不过滤，不阻塞审计查询）。
     */
    private OffsetDateTime parseAuditTime(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return OffsetDateTime.parse(trimmed);
        } catch (DateTimeParseException ignoreIso) {
            // 不是 ISO 形态，尝试「yyyy-MM-dd HH:mm:ss」形态（前端 el-date-picker
            // value-format 形态 / 数据库写入的本地形态）；按系统默认时区装配 OffsetDateTime，
            // 与 MetaObjectHandler 用 OffsetDateTime.now() 写入的时区一致。
            try {
                return OffsetDateTime.of(java.time.LocalDateTime.parse(trimmed, AUDIT_LOCAL_FORMATTER),
                        OffsetDateTime.now().getOffset());
            } catch (DateTimeParseException ex) {
                log.warn("Audit 时间参数 {}={} 无法解析（既非 ISO 也非 yyyy-MM-dd HH:mm:ss），按【不设限】降级", fieldName, trimmed);
                return null;
            }
        }
    }

    private AgentEventTraceItem toItem(AgentEvent e) {
        return AgentEventTraceItem.builder()
                .id(e.getId())
                .eventId(e.getEventId())
                .runId(e.getRunId())
                .taskId(e.getTaskId())
                .subTaskId(e.getSubTaskId())
                .turn(e.getTurn())
                .step(e.getStep())
                .eventType(e.getEventType())
                .agentId(e.getAgentId())
                .payload(e.getPayload())
                .createTime(e.getCreateTime())
                .build();
    }
}
