package com.helloai.it;

import com.helloai.core.agent.runtime.loop.LoopCheckpoint;
import com.helloai.core.agent.session.mapper.AgentSessionMapper;
import com.helloai.core.agent.session.service.AgentSessionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HRD-8：{@code agent_session} 条件写 + JSONB 绑定的真实 PostgreSQL 集成验证。
 *
 * <p>单测把 Mapper 全部 mock，无法证明 {@code @Update} 多行 SQL 中
 * {@code #{snapshot,typeHandler=PgJsonbTypeHandler}} 能被 MyBatis 正确绑定到 jsonb 列，
 * 也看不到并发回收下「0 行更新」是否真的把旧写入挡住。本类在 Testcontainers PG 上
 * 直跑真实 Mapper / Service：</p>
 * <ul>
 *   <li>ACTIVE + turn 匹配时，updateActiveSnapshot 返回 1，snapshot 列确为 JSONB 可查询；</li>
 *   <li>updateActiveLoopCheckpoint 在 ACTIVE 时写入成功并保留原装配字段；</li>
 *   <li>状态被置 ABORTED 后两条件写都返回 0，且 snapshot 不被改写（不复活旧会话）；</li>
 *   <li>turn 不匹配 / subTaskId 不匹配 / deleted=1 同样返回 0；</li>
 *   <li>并发一拍：条件写与 abort 同时执行，最终状态必为 ABORTED，且之后写入恒为 0。</li>
 * </ul>
 */
@DisplayName("HRD-8: agent_session 条件写 + JSONB（真实 PG）")
class AgentSessionConditionalWriteIT extends AbstractItTestBase {

    private static final long TASK_ID = 8850L;
    private static final long AGENT_ID = 8850L;
    private static final long SUB_TASK_ID = 8850L;
    private static final long SESSION_ID = 8851L;

    @Autowired
    private AgentSessionMapper agentSessionMapper;
    @Autowired
    private AgentSessionService agentSessionService;

    @AfterEach
    void cleanUp() {
        // start() 用雪花 id 自动生成（不在 8850 段），按 sub_task_id 清理才能清干净
        jdbcTemplate.update("DELETE FROM agent_session WHERE sub_task_id BETWEEN ? AND ?", 8850L, 9200L);
        jdbcTemplate.update("DELETE FROM agent_session WHERE id BETWEEN ? AND ?", 8850L, 8900L);
    }

    private void seedActive(long id, long subTaskId, int turn, String snapshotJson) {
        jdbcTemplate.update("""
                INSERT INTO agent_session (id, run_id, task_id, sub_task_id, agent_id, turn, step, status,
                                          snapshot, create_by, update_by)
                VALUES (?, ?, ?, ?, ?, ?, 2, 'ACTIVE', ?::jsonb, 'it', 'it')
                """, id, "run-it-" + id, TASK_ID, subTaskId, AGENT_ID, turn, snapshotJson);
    }

    /** PostgreSQL jsonb::text 会插入空格（{"a": true}），断言前统一压缩空白。 */
    private String snapshotText(long id) {
        String raw = jdbcTemplate.queryForObject(
                "SELECT snapshot::text FROM agent_session WHERE id = ?", String.class, id);
        return raw == null ? null : raw.replaceAll("\\s+", "");
    }

    private String status(long id) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM agent_session WHERE id = ?", String.class, id);
    }

    private int step(long id) {
        Integer v = jdbcTemplate.queryForObject(
                "SELECT step FROM agent_session WHERE id = ?", Integer.class, id);
        return v == null ? -1 : v;
    }

    // ==================== 1. JSONB 参数绑定 ====================

    @Test
    @DisplayName("★ updateActiveSnapshot 把 Map 经 PgJsonbTypeHandler 写入 jsonb 列（ACTIVE + turn 匹配 → 1 行）")
    void updateActiveSnapshotBindsJsonb() {
        seedActive(SESSION_ID, SUB_TASK_ID, 1, "{\"old\":true}");
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("skills", List.of("skill-a", "skill-b"));
        snapshot.put("tools", List.of("read_file"));
        snapshot.put("nested", Map.of("k", "v"));
        snapshot.put("depCount", 0);

        int updated = agentSessionMapper.updateActiveSnapshot(
                SESSION_ID, SUB_TASK_ID, 1, 4, snapshot);

        assertEquals(1, updated, "ACTIVE + turn 匹配应更新 1 行");
        assertEquals(4, step(SESSION_ID), "step 应被更新为 4");
        String json = snapshotText(SESSION_ID);
        assertTrue(json.contains("\"skills\""), "jsonb 应含 skills: " + json);
        assertTrue(json.contains("skill-a"), "jsonb 应含 skills 值: " + json);
        assertTrue(json.contains("\"nested\""), "jsonb 应含嵌套对象: " + json);
        assertFalse(json.contains("old"), "本次 snapshot 是替换而非与旧值合并: " + json);
    }

    @Test
    @DisplayName("★ updateActiveLoopCheckpoint 写入 jsonb；service saveLoopCheckpoint 保留其它装配字段并追加 loop")
    void saveLoopCheckpointMergesLoopIntoJsonb() {
        agentSessionService.start(TASK_ID, SUB_TASK_ID, AGENT_ID, 1, 2,
                new LinkedHashMap<>(Map.of("skills", List.of("skill-a"), "depCount", 2)));
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM agent_session WHERE sub_task_id = ? AND deleted = 0", Long.class, SUB_TASK_ID);
        assertTrue(id != null, "start 应新建 session 行");

        agentSessionService.saveLoopCheckpoint(SUB_TASK_ID, 1,
                new LoopCheckpoint(3, 5, 9, List.of("read_file", "write_file")));

        String json = snapshotText(id);
        assertTrue(json.contains("\"skills\""), "其它装配字段应保留: " + json);
        assertTrue(json.contains("\"loop\""), "loop 子对象应写入: " + json);
        assertTrue(json.contains("\"iteration\"") && json.contains("3"), "loop.iteration 应为 3: " + json);
        assertTrue(json.contains("\"toolCallCount\"") && json.contains("5"), "loop.toolCallCount 应为 5: " + json);
        assertTrue(json.contains("write_file"), "loop.executedTools 应包含已执行工具: " + json);
    }

    // ==================== 2. 状态守卫 ====================

    @Test
    @DisplayName("★ 会话被回收为 ABORTED 后：updateActiveSnapshot / updateActiveLoopCheckpoint 都返回 0，snapshot 不被改写")
    void abortedSessionRejectsBothConditionalWrites() {
        seedActive(SESSION_ID, SUB_TASK_ID, 1, "{\"original\":true}");
        jdbcTemplate.update("UPDATE agent_session SET status = 'ABORTED' WHERE id = ?", SESSION_ID);

        int updated = agentSessionMapper.updateActiveSnapshot(
                SESSION_ID, SUB_TASK_ID, 1, 9, Map.of("late", "snapshot"));
        int checkpoint = agentSessionMapper.updateActiveLoopCheckpoint(
                SESSION_ID, SUB_TASK_ID, 1, Map.of("loop", Map.of("iteration", 99)));

        assertEquals(0, updated, "ABORTED 后 updateActiveSnapshot 必须返回 0");
        assertEquals(0, checkpoint, "ABORTED 后 updateActiveLoopCheckpoint 必须返回 0");
        assertEquals("ABORTED", status(SESSION_ID), "状态不得被写回 ACTIVE");
        assertEquals("{\"original\":true}", snapshotText(SESSION_ID),
                "snapshot 不得被旧写入覆盖");
        assertEquals(2, step(SESSION_ID), "step 也不得被更新");
    }

    @Test
    @DisplayName("service.saveLoopCheckpoint 在会话已 ABORTED 后不改写 snapshot（端到端走真实 Mapper）")
    void serviceSaveLoopCheckpointAfterAbortIsDiscarded() {
        seedActive(SESSION_ID, SUB_TASK_ID, 1, "{\"original\":true}");
        jdbcTemplate.update("UPDATE agent_session SET status = 'ABORTED' WHERE id = ?", SESSION_ID);

        agentSessionService.saveLoopCheckpoint(SUB_TASK_ID, 1,
                new LoopCheckpoint(1, 1, 2, List.of("t")));

        assertEquals("{\"original\":true}", snapshotText(SESSION_ID),
                "ABORTED 会话的旧 checkpoint 不得写回");
    }

    @Test
    @DisplayName("条件写覆盖四个谓词：turn 不匹配 / subTaskId 不匹配 / deleted=1 / id 不存在 → 均返回 0")
    void conditionalWriteRequiresAllPredicates() {
        seedActive(SESSION_ID, SUB_TASK_ID, 2, "{\"original\":true}");
        seedActive(SESSION_ID + 1, SUB_TASK_ID, 1, "{\"deleted\":true}");
        jdbcTemplate.update("UPDATE agent_session SET deleted = 1 WHERE id = ?", SESSION_ID + 1);

        assertEquals(0, agentSessionMapper.updateActiveSnapshot(
                SESSION_ID, SUB_TASK_ID, 1, 9, Map.of("x", "1")), "turn 不匹配应返回 0");
        assertEquals(0, agentSessionMapper.updateActiveSnapshot(
                SESSION_ID, SUB_TASK_ID + 1, 2, 9, Map.of("x", "1")), "subTaskId 不匹配应返回 0");
        assertEquals(0, agentSessionMapper.updateActiveSnapshot(
                SESSION_ID + 1, SUB_TASK_ID, 1, 9, Map.of("x", "1")), "deleted=1 应返回 0");
        assertEquals(0, agentSessionMapper.updateActiveLoopCheckpoint(
                SESSION_ID + 100, SUB_TASK_ID, 2, Map.of("x", "1")), "不存在 id 应返回 0");
        assertEquals("{\"original\":true}", snapshotText(SESSION_ID),
                "未命中时原 snapshot 保持不变");
    }

    // ==================== 3. 并发一拍：条件写 vs 回收 ====================

    @Test
    @DisplayName("★ 并发：条件写与 abort 同时执行，最终状态必为 ABORTED，且之后旧写入恒被拒（返回 0）")
    void concurrentConditionalWriteAndAbortLeaveAborted() throws Exception {
        for (int round = 0; round < 10; round++) {
            long id = SESSION_ID + 2 + round;
            // 每轮独立 subTask：abortActiveBySubTaskId 按 subTask 批量置 ABORTED
            long roundSubTask = SUB_TASK_ID + 100 + round;
            seedActive(id, roundSubTask, 1, "{\"round\":" + round + "}");
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<Integer> writer = pool.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return agentSessionMapper.updateActiveLoopCheckpoint(
                            id, roundSubTask, 1, Map.of("loop", Map.of("iteration", 1)));
                });
                Future<Integer> aborter = pool.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return agentSessionMapper.abortActiveBySubTaskId(roundSubTask);
                });
                assertTrue(ready.await(10, TimeUnit.SECONDS), "两线程应就位");
                start.countDown();
                int written = writer.get(15, TimeUnit.SECONDS);
                int aborted = aborter.get(15, TimeUnit.SECONDS);

                assertTrue(written == 0 || written == 1, "条件写只能返回 0 或 1");
                assertEquals(1, aborted, "abort 应命中该 ACTIVE 行（round=" + round + "）");
                assertEquals("ABORTED", status(id), "最终状态必须为 ABORTED");
                // 回收完成后旧循环再写：必为 0，snapshot 不再变化
                String settled = snapshotText(id);
                assertEquals(0, agentSessionMapper.updateActiveLoopCheckpoint(
                                id, roundSubTask, 1, Map.of("late", "write")),
                        "ABORTED 后的 late checkpoint 必须被拒");
                assertEquals(settled, snapshotText(id), "late checkpoint 不得改写 snapshot");
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
