package com.helloai.core.agent.session.service.impl;

import com.helloai.common.constant.SessionStatus;
import com.helloai.core.agent.event.AgentEventContextResolver;
import com.helloai.core.agent.runtime.loop.LoopCheckpoint;
import com.helloai.core.agent.session.entity.AgentSession;
import com.helloai.core.agent.session.mapper.AgentSessionMapper;
import com.helloai.core.agent.session.service.AgentSessionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link AgentSessionService} 实现。
 *
 * <p>写入纪律：全部 best-effort——方法内部 try/catch + 日志含定位字段
 * （subTaskId/turn，§27），失败不阻断执行主链路；start/interrupt 为
 * 读 + 写需原子性，标注事务；advance/complete/fail 为单语句定点更新。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentSessionServiceImpl implements AgentSessionService {

    /** error 截断长度（与 agent_execution_record.error_msg 截断口径一致）。 */
    private static final int ERROR_MAX_CHARS = 500;

    private final AgentSessionMapper agentSessionMapper;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void start(Long taskId, Long subTaskId, Long agentId, int turn, int step,
                      Map<String, Object> snapshot) {
        try {
            AgentSession existing = agentSessionMapper.selectLatestActiveBySubTaskId(subTaskId);
            if (existing != null && existing.getTurn() != null && existing.getTurn() == turn) {
                // 同 turn 重入：刷新快照与 step，不重复建行。
                // HRD-8：条件写（仅仍 ACTIVE + turn 匹配），被并发回收则旧写入被拒，不复活旧会话。
                // 同 turn 重入的 snapshot 是本次装配事实（原实现覆写，不保留上次诊断字段）；
                // 同时沿用原键集合，避免「snapshot 为空 Map」与 Jackson 序列化差异引入行为变化。
                Map<String, Object> merged = snapshot != null
                        ? new LinkedHashMap<>(snapshot) : new LinkedHashMap<>();
                int updated = agentSessionMapper.updateActiveSnapshot(
                        existing.getId(), subTaskId, turn, step, merged);
                if (updated == 0) {
                    log.info("AgentSession.start 条件写未命中（会话已被回收 / turn 已变化），旧写入丢弃: "
                            + "subTaskId={}, turn={}", subTaskId, turn);
                }
                return;
            }
            AgentSession session = new AgentSession();
            session.setRunId(AgentEventContextResolver.resolveRunId(taskId));
            session.setTaskId(taskId);
            session.setSubTaskId(subTaskId);
            session.setAgentId(agentId);
            session.setTurn(turn);
            session.setStep(step);
            session.setStatus(SessionStatus.ACTIVE.name());
            session.setSnapshot(snapshot != null ? snapshot : Map.of());
            agentSessionMapper.insert(session);
        } catch (Exception e) {
            log.warn("AgentSession.start 写入失败（best-effort 不阻断执行链）: subTaskId={}, turn={}, err={}",
                    subTaskId, turn, e.getMessage());
        }
    }

    @Override
    public void advance(Long subTaskId, Long agentId, int turn, int step) {
        try {
            int updated = agentSessionMapper.advanceStep(subTaskId, turn, step);
            if (updated == 0) {
                log.debug("AgentSession.advance 无匹配 ACTIVE 会话，跳过: subTaskId={}, turn={}", subTaskId, turn);
            }
        } catch (Exception e) {
            log.warn("AgentSession.advance 写入失败（best-effort 不阻断执行链）: subTaskId={}, turn={}, err={}",
                    subTaskId, turn, e.getMessage());
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void saveLoopCheckpoint(Long subTaskId, int turn, LoopCheckpoint checkpoint) {
        if (checkpoint == null) {
            return;
        }
        try {
            AgentSession active = agentSessionMapper.selectLatestActiveBySubTaskId(subTaskId);
            if (active == null || active.getTurn() == null || active.getTurn() != turn) {
                // 无匹配 ACTIVE 会话（已终态/重入竞态）：跳过，不新建行——checkpoint 是进度增量
                log.debug("AgentSession.saveLoopCheckpoint 无匹配 ACTIVE 会话，跳过: subTaskId={}, turn={}",
                        subTaskId, turn);
                return;
            }
            // 读-改-写 merge：替换 snapshot.loop 子键，其余装配事实原样保留（仿 start 同 turn 重入模式）
            Map<String, Object> snapshot = active.getSnapshot() != null
                    ? new LinkedHashMap<>(active.getSnapshot()) : new LinkedHashMap<>();
            snapshot.put("loop", loopStateMap(checkpoint));
            // HRD-8：条件写（仅仍 ACTIVE + turn 匹配）；0 行表示已被回收，旧检查点不得写回
            int updated = agentSessionMapper.updateActiveLoopCheckpoint(
                    active.getId(), subTaskId, turn, snapshot);
            if (updated == 0) {
                log.info("AgentSession.saveLoopCheckpoint 条件写未命中（会话已被回收 / turn 已变化），"
                        + "旧检查点丢弃: subTaskId={}, turn={}", subTaskId, turn);
            }
        } catch (Exception e) {
            log.warn("AgentSession.saveLoopCheckpoint 写入失败（best-effort 不阻断执行链）: subTaskId={}, turn={}, err={}",
                    subTaskId, turn, e.getMessage());
        }
    }

    /** 循环进度转 snapshot 子对象（键名与装配器恢复段渲染口径一致）。 */
    private static Map<String, Object> loopStateMap(LoopCheckpoint checkpoint) {
        Map<String, Object> loop = new LinkedHashMap<>();
        loop.put("iteration", checkpoint.iteration());
        loop.put("toolCallCount", checkpoint.toolCallCount());
        loop.put("messageCount", checkpoint.messageCount());
        loop.put("executedTools", checkpoint.executedToolNames());
        return loop;
    }

    @Override
    public void complete(Long subTaskId, Long agentId, int turn) {
        try {
            agentSessionMapper.completeBySubTaskAndTurn(subTaskId, turn);
        } catch (Exception e) {
            log.warn("AgentSession.complete 写入失败（best-effort 不阻断执行链）: subTaskId={}, turn={}, err={}",
                    subTaskId, turn, e.getMessage());
        }
    }

    @Override
    public void fail(Long subTaskId, Long agentId, int turn, String error) {
        try {
            String truncated = error != null && error.length() > ERROR_MAX_CHARS
                    ? error.substring(0, ERROR_MAX_CHARS) : error;
            agentSessionMapper.failBySubTaskAndTurn(subTaskId, turn, truncated);
        } catch (Exception e) {
            log.warn("AgentSession.fail 写入失败（best-effort 不阻断执行链）: subTaskId={}, turn={}, err={}",
                    subTaskId, turn, e.getMessage());
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public InterruptedSession interrupt(Long subTaskId) {
        try {
            AgentSession active = agentSessionMapper.selectLatestActiveBySubTaskId(subTaskId);
            if (active == null) {
                return null;
            }
            int aborted = agentSessionMapper.abortActiveBySubTaskId(subTaskId);
            log.info("AgentSession 回收中断: subTaskId={}, sessionId={}, turn={}, step={}, aborted={}",
                    subTaskId, active.getId(), active.getTurn(), active.getStep(), aborted);
            return new InterruptedSession(active.getId(), active.getAgentId(),
                    active.getTurn() != null ? active.getTurn() : 0,
                    active.getStep() != null ? active.getStep() : 0,
                    active.getStatus(), active.getError(),
                    active.getSnapshot());
        } catch (Exception e) {
            log.warn("AgentSession.interrupt 失败（best-effort）: subTaskId={}, err={}", subTaskId, e.getMessage());
            return null;
        }
    }

    @Override
    public InterruptedSession findLatestInterrupted(Long subTaskId) {
        try {
            AgentSession latest = agentSessionMapper.selectLatestBySubTaskId(subTaskId);
            if (latest == null || latest.getStatus() == null) {
                return null;
            }
            // 仅 ABORTED（租约回收中断）/ FAILED（执行失败）视为「被中断尝试」；
            // ACTIVE 说明本次执行已启动（重入），COMPLETED 走 reviewHistory 返工注入，均零注入
            if (SessionStatus.ABORTED.name().equals(latest.getStatus())
                    || SessionStatus.FAILED.name().equals(latest.getStatus())) {
                return new InterruptedSession(latest.getId(), latest.getAgentId(),
                        latest.getTurn() != null ? latest.getTurn() : 0,
                        latest.getStep() != null ? latest.getStep() : 0,
                        latest.getStatus(), latest.getError(),
                        latest.getSnapshot());
            }
            return null;
        } catch (Exception e) {
            log.warn("AgentSession.findLatestInterrupted 读取失败（best-effort 零注入）: subTaskId={}, err={}",
                    subTaskId, e.getMessage());
            return null;
        }
    }
}
