package com.helloai.core.agent.session.service.impl;

import com.helloai.common.constant.SessionStatus;
import com.helloai.core.agent.runtime.loop.LoopCheckpoint;
import com.helloai.core.agent.session.entity.AgentSession;
import com.helloai.core.agent.session.mapper.AgentSessionMapper;
import com.helloai.core.agent.session.service.AgentSessionService.InterruptedSession;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Agent 执行会话服务单元测试：
 * start 幂等（同 turn 复用 / 异 turn append）/ advance / saveLoopCheckpoint（merge snapshot.loop）/
 * complete / fail / interrupt（ABORT + 返回中断摘要）。纯 Mockito 测试 mapper 层。
 *
 * <p>注意：MyBatis-Plus 3.5.9 BaseMapper 新增 {@code insert(Collection)} /
 * {@code updateById(Collection)} 重载，对 insert/updateById 的 verify 必须用
 * 类型化 matcher（{@code any(AgentSession.class)}），裸 {@code any()} 会歧义。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AgentSessionServiceImpl")
class AgentSessionServiceImplTest {

    @Mock
    private AgentSessionMapper agentSessionMapper;

    @InjectMocks
    private AgentSessionServiceImpl agentSessionService;

    @Test
    @DisplayName("start：无 ACTIVE 会话时插入新会话（ACTIVE/step=2/snapshot/runId）")
    void shouldInsertWhenNoActiveSession() {
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(null);

        agentSessionService.start(33L, 22L, 11L, 1, 2, Map.of("skills", List.of("eng"), "depCount", 1));

        ArgumentCaptor<AgentSession> cap = ArgumentCaptor.forClass(AgentSession.class);
        verify(agentSessionMapper).insert(cap.capture());
        AgentSession s = cap.getValue();
        assertThat(s.getSubTaskId()).isEqualTo(22L);
        assertThat(s.getTaskId()).isEqualTo(33L);
        assertThat(s.getAgentId()).isEqualTo(11L);
        assertThat(s.getTurn()).isEqualTo(1);
        assertThat(s.getStep()).isEqualTo(2);
        assertThat(s.getStatus()).isEqualTo(SessionStatus.ACTIVE.name());
        assertThat(s.getRunId()).isEqualTo("run-33-1");
        assertThat(s.getSnapshot()).containsEntry("skills", List.of("eng")).containsEntry("depCount", 1);
    }

    @Test
    @DisplayName("start：同 turn 已存在 ACTIVE → 刷新快照/step（重入复用，不建新行）")
    void shouldUpdateWhenActiveSameTurn() {
        AgentSession existing = new AgentSession();
        existing.setId(9L);
        existing.setSubTaskId(22L);
        existing.setTurn(1);
        existing.setStatus(SessionStatus.ACTIVE.name());
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(existing);

        agentSessionService.start(33L, 22L, 11L, 1, 2, Map.of("depCount", 2));

        ArgumentCaptor<Map<String, Object>> cap = ArgumentCaptor.forClass(Map.class);
        verify(agentSessionMapper).updateActiveSnapshot(org.mockito.ArgumentMatchers.eq(9L),
                org.mockito.ArgumentMatchers.eq(22L), org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.eq(2), cap.capture());
        assertThat(cap.getValue()).containsEntry("depCount", 2);
        verify(agentSessionMapper, never()).updateById(any(AgentSession.class));
        verify(agentSessionMapper, never()).insert(any(AgentSession.class));
    }

    @Test
    @DisplayName("start：不同 turn 的 ACTIVE（计数器复位场景）→ 插入新行（append 语义）")
    void shouldInsertWhenActiveDifferentTurn() {
        AgentSession existing = new AgentSession();
        existing.setId(9L);
        existing.setSubTaskId(22L);
        existing.setTurn(2);
        existing.setStatus(SessionStatus.ACTIVE.name());
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(existing);

        agentSessionService.start(33L, 22L, 11L, 1, 2, Map.of());

        verify(agentSessionMapper).insert(any(AgentSession.class));
        verify(agentSessionMapper, never()).updateById(any(AgentSession.class));
    }

    @Test
    @DisplayName("start：写入异常 → best-effort 不抛出")
    void shouldNotThrowWhenInsertFails() {
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(null);
        doThrow(new RuntimeException("db down")).when(agentSessionMapper).insert(any(AgentSession.class));

        agentSessionService.start(33L, 22L, 11L, 1, 2, Map.of());
        // 不抛异常即通过（best-effort）
    }

    @Test
    @DisplayName("complete：ACTIVE → COMPLETED（定点更新 status）")
    void shouldMarkCompleted() {
        agentSessionService.complete(22L, 11L, 1);

        verify(agentSessionMapper).completeBySubTaskAndTurn(22L, 1);
    }

    @Test
    @DisplayName("fail：ACTIVE → FAILED + error（定点更新 status + error）")
    void shouldMarkFailedWithError() {
        agentSessionService.fail(22L, 11L, 1, "boom");

        verify(agentSessionMapper).failBySubTaskAndTurn(22L, 1, "boom");
    }

    @Test
    @DisplayName("advance：ACTIVE 会话推进 step（定点更新 step）")
    void shouldAdvanceStep() {
        agentSessionService.advance(22L, 11L, 1, 4);

        verify(agentSessionMapper).advanceStep(22L, 1, 4);
    }

    @Test
    @DisplayName("saveLoopCheckpoint：ACTIVE 会话 merge snapshot.loop（其余装配事实保留）")
    void shouldMergeLoopCheckpointIntoSnapshot() {
        AgentSession active = new AgentSession();
        active.setId(9L);
        active.setSubTaskId(22L);
        active.setTurn(1);
        active.setStatus(SessionStatus.ACTIVE.name());
        active.setSnapshot(Map.of("skills", List.of("eng")));
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(active);

        agentSessionService.saveLoopCheckpoint(22L, 1,
                new LoopCheckpoint(2, 3, 6, List.of("pullTasks", "submitResult")));

        ArgumentCaptor<Map<String, Object>> cap = ArgumentCaptor.forClass(Map.class);
        verify(agentSessionMapper).updateActiveLoopCheckpoint(org.mockito.ArgumentMatchers.eq(9L),
                org.mockito.ArgumentMatchers.eq(22L), org.mockito.ArgumentMatchers.eq(1), cap.capture());
        Map<String, Object> snapshot = cap.getValue();
        assertThat(snapshot).containsEntry("skills", List.of("eng"));
        @SuppressWarnings("unchecked")
        Map<String, Object> loop = (Map<String, Object>) snapshot.get("loop");
        assertThat(loop)
                .containsEntry("iteration", 2)
                .containsEntry("toolCallCount", 3)
                .containsEntry("messageCount", 6)
                .containsEntry("executedTools", List.of("pullTasks", "submitResult"));
    }

    @Test
    @DisplayName("saveLoopCheckpoint：无 ACTIVE 会话 → 跳过不新建行")
    void shouldSkipLoopCheckpointWhenNoActiveSession() {
        agentSessionService.saveLoopCheckpoint(22L, 1, new LoopCheckpoint(1, 1, 4, List.of("echo")));

        verify(agentSessionMapper, never()).updateById(any(AgentSession.class));
        verify(agentSessionMapper, never()).insert(any(AgentSession.class));
    }

    @Test
    @DisplayName("saveLoopCheckpoint：ACTIVE 但 turn 不匹配 → 跳过")
    void shouldSkipLoopCheckpointWhenTurnMismatch() {
        AgentSession active = new AgentSession();
        active.setId(9L);
        active.setTurn(2);
        active.setStatus(SessionStatus.ACTIVE.name());
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(active);

        agentSessionService.saveLoopCheckpoint(22L, 1, new LoopCheckpoint(1, 1, 4, List.of("echo")));

        verify(agentSessionMapper, never()).updateById(any(AgentSession.class));
    }

    @Test
    @DisplayName("saveLoopCheckpoint：checkpoint 为 null → 不触达 mapper")
    void shouldSkipLoopCheckpointWhenCheckpointNull() {
        agentSessionService.saveLoopCheckpoint(22L, 1, null);

        verify(agentSessionMapper, never()).selectLatestActiveBySubTaskId(any());
        verify(agentSessionMapper, never()).updateById(any(AgentSession.class));
    }

    @Test
    @DisplayName("saveLoopCheckpoint：写入异常 → best-effort 不抛出")
    void shouldNotThrowWhenLoopCheckpointWriteFails() {
        AgentSession active = new AgentSession();
        active.setId(9L);
        active.setTurn(1);
        active.setStatus(SessionStatus.ACTIVE.name());
        active.setSnapshot(Map.of());
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(active);
        doThrow(new RuntimeException("db down")).when(agentSessionMapper).updateActiveLoopCheckpoint(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyInt(), any());

        agentSessionService.saveLoopCheckpoint(22L, 1, new LoopCheckpoint(1, 1, 4, List.of("echo")));
        // 不抛异常即通过（best-effort）
    }

    @Test
    @DisplayName("interrupt：有 ACTIVE 会话 → ABORT 并返回中断摘要（中断点 turn/step）")
    void shouldAbortAndReturnInterrupted() {
        AgentSession active = new AgentSession();
        active.setId(7L);
        active.setSubTaskId(22L);
        active.setAgentId(11L);
        active.setTurn(3);
        active.setStep(2);
        active.setStatus(SessionStatus.ACTIVE.name());
        active.setSnapshot(Map.of("depCount", 1));
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(active);
        when(agentSessionMapper.abortActiveBySubTaskId(22L)).thenReturn(1);

        InterruptedSession interrupted = agentSessionService.interrupt(22L);

        verify(agentSessionMapper).abortActiveBySubTaskId(22L);
        assertThat(interrupted).isNotNull();
        assertThat(interrupted.sessionId()).isEqualTo(7L);
        assertThat(interrupted.agentId()).isEqualTo(11L);
        assertThat(interrupted.turn()).isEqualTo(3);
        assertThat(interrupted.step()).isEqualTo(2);
        assertThat(interrupted.snapshot()).containsEntry("depCount", 1);
    }

    @Test
    @DisplayName("interrupt：无 ACTIVE 会话 → 返回 null 且不触发 ABORT")
    void shouldReturnNullWhenNoActive() {
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(null);

        assertThat(agentSessionService.interrupt(22L)).isNull();
        verify(agentSessionMapper, never()).abortActiveBySubTaskId(any());
    }

    @Test
    @DisplayName("findLatestInterrupted：最新会话 ABORTED → 返回中断摘要（status/error/snapshot 全量）")
    void shouldReturnInterruptedWhenLatestAborted() {
        AgentSession aborted = new AgentSession();
        aborted.setId(8L);
        aborted.setSubTaskId(22L);
        aborted.setAgentId(11L);
        aborted.setTurn(2);
        aborted.setStep(2);
        aborted.setStatus(SessionStatus.ABORTED.name());
        aborted.setError(null);
        aborted.setSnapshot(Map.of("skills", List.of("eng"), "depCount", 1));
        when(agentSessionMapper.selectLatestBySubTaskId(22L)).thenReturn(aborted);

        InterruptedSession recovery = agentSessionService.findLatestInterrupted(22L);

        assertThat(recovery).isNotNull();
        assertThat(recovery.sessionId()).isEqualTo(8L);
        assertThat(recovery.agentId()).isEqualTo(11L);
        assertThat(recovery.turn()).isEqualTo(2);
        assertThat(recovery.step()).isEqualTo(2);
        assertThat(recovery.status()).isEqualTo("ABORTED");
        assertThat(recovery.error()).isNull();
        assertThat(recovery.snapshot()).containsEntry("skills", List.of("eng"));
    }

    @Test
    @DisplayName("findLatestInterrupted：最新会话 FAILED → 返回中断摘要（含 error）")
    void shouldReturnInterruptedWhenLatestFailed() {
        AgentSession failed = new AgentSession();
        failed.setId(9L);
        failed.setSubTaskId(22L);
        failed.setAgentId(11L);
        failed.setTurn(2);
        failed.setStep(4);
        failed.setStatus(SessionStatus.FAILED.name());
        failed.setError("llm down");
        failed.setSnapshot(Map.of());
        when(agentSessionMapper.selectLatestBySubTaskId(22L)).thenReturn(failed);

        InterruptedSession recovery = agentSessionService.findLatestInterrupted(22L);

        assertThat(recovery).isNotNull();
        assertThat(recovery.status()).isEqualTo("FAILED");
        assertThat(recovery.error()).isEqualTo("llm down");
        assertThat(recovery.step()).isEqualTo(4);
    }

    @Test
    @DisplayName("findLatestInterrupted：最新会话 COMPLETED（返工场景）→ null 零注入（不回退更早中断会话）")
    void shouldReturnNullWhenLatestCompleted() {
        AgentSession completed = new AgentSession();
        completed.setId(10L);
        completed.setSubTaskId(22L);
        completed.setStatus(SessionStatus.COMPLETED.name());
        when(agentSessionMapper.selectLatestBySubTaskId(22L)).thenReturn(completed);

        assertThat(agentSessionService.findLatestInterrupted(22L)).isNull();
    }

    @Test
    @DisplayName("findLatestInterrupted：无会话 → null")
    void shouldReturnNullWhenNoSession() {
        when(agentSessionMapper.selectLatestBySubTaskId(22L)).thenReturn(null);

        assertThat(agentSessionService.findLatestInterrupted(22L)).isNull();
    }

    @Test
    @DisplayName("findLatestInterrupted：查询异常 → best-effort 返回 null")
    void shouldReturnNullWhenQueryFails() {
        when(agentSessionMapper.selectLatestBySubTaskId(22L)).thenThrow(new RuntimeException("db down"));

        assertThat(agentSessionService.findLatestInterrupted(22L)).isNull();
    }

    // ────────────── HRD-8：条件写（旧循环租约回收后被拒） ──────────────

    @Test
    @DisplayName("★ HRD-8 start 条件写未命中（已被回收 / 状态不再 ACTIVE）⇒ 旧写入被拒，不复活会话")
    void shouldRejectStaleStartWriteWhenConditionMisses() {
        AgentSession existing = new AgentSession();
        existing.setId(9L);
        existing.setSubTaskId(22L);
        existing.setTurn(1);
        existing.setStatus(SessionStatus.ACTIVE.name());
        existing.setSnapshot(Map.of("skills", List.of("eng")));
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(existing);
        // SQL 的 WHERE status='ACTIVE' 在并发回收后命中 0 行
        when(agentSessionMapper.updateActiveSnapshot(
                org.mockito.ArgumentMatchers.eq(9L), org.mockito.ArgumentMatchers.eq(22L),
                org.mockito.ArgumentMatchers.eq(1), org.mockito.ArgumentMatchers.eq(2), any()))
                .thenReturn(0);

        agentSessionService.start(33L, 22L, 11L, 1, 2, Map.of("depCount", 2));

        // 旧实现无条件 updateById（会把已回收的行写回 / 覆盖），现在只允许带状态条件的点更新
        verify(agentSessionMapper, never()).updateById(any(AgentSession.class));
        verify(agentSessionMapper).updateActiveSnapshot(
                org.mockito.ArgumentMatchers.eq(9L), org.mockito.ArgumentMatchers.eq(22L),
                org.mockito.ArgumentMatchers.eq(1), org.mockito.ArgumentMatchers.eq(2), any());
    }

    @Test
    @DisplayName("★ HRD-8 saveLoopCheckpoint 条件写未命中（0 行）⇒ 流水不报错、不覆盖已回收会话")
    void shouldIgnoreStaleLoopCheckpointWrite() {
        AgentSession active = new AgentSession();
        active.setId(9L);
        active.setTurn(1);
        active.setStatus(SessionStatus.ACTIVE.name());
        active.setSnapshot(Map.of("skills", List.of("eng")));
        when(agentSessionMapper.selectLatestActiveBySubTaskId(22L)).thenReturn(active);
        when(agentSessionMapper.updateActiveLoopCheckpoint(
                org.mockito.ArgumentMatchers.eq(9L), org.mockito.ArgumentMatchers.eq(22L),
                org.mockito.ArgumentMatchers.eq(1), any()))
                .thenReturn(0);

        agentSessionService.saveLoopCheckpoint(22L, 1, new LoopCheckpoint(2, 3, 6, List.of("echo")));

        verify(agentSessionMapper, never()).updateById(any(AgentSession.class));
        verify(agentSessionMapper).updateActiveLoopCheckpoint(
                org.mockito.ArgumentMatchers.eq(9L), org.mockito.ArgumentMatchers.eq(22L),
                org.mockito.ArgumentMatchers.eq(1), any());
    }
}
