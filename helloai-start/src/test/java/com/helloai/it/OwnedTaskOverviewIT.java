package com.helloai.it;

import com.helloai.core.task.service.SubTaskQueryService;
import com.helloai.core.task.service.SubTaskQueryService.TaskOverview;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 个人工作台任务概况计数真实库集成测试（GT-16a）。
 *
 * <p><b>为什么必须真实 PG</b>：{@code SubTaskMapper.selectOwnedOverview} 的
 * {@code pending_dispatch} 依赖 PostgreSQL 的 {@code COUNT(*) FILTER (WHERE ...)}
 * 与 BOOLEAN 组合条件；H2 无等价 FILTER 语义，mock 单测只会返回预制行，无法验证
 * 「QUEUED 父任务的 PENDING 子任务被排除、非 QUEUED 父任务照常计入」。</p>
 */
@DisplayName("工作台任务概况排队计数与 pendingDispatch 排除真实库集成验证")
class OwnedTaskOverviewIT extends AbstractItTestBase {

    // 主键固定 9901+ 段 + it- 前缀，与其它 IT 的 9xxx 段错开
    private static final long OWNER_ID = 99001L;
    private static final long TASK_QUEUED = 9901L;
    private static final long TASK_RUNNING = 9902L;
    private static final long SUB_QUEUED_A = 9911L;
    private static final long SUB_QUEUED_B = 9912L;
    private static final long SUB_RUNNING = 9921L;

    @Autowired
    private SubTaskQueryService subTaskQueryService;

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM sub_task WHERE task_id IN (?, ?)", TASK_QUEUED, TASK_RUNNING);
        jdbcTemplate.update("DELETE FROM task WHERE id IN (?, ?)", TASK_QUEUED, TASK_RUNNING);
    }

    private void seedTask(long taskId, String status) {
        jdbcTemplate.update("""
                INSERT INTO task (id, title, status, owner_id, create_by, update_by)
                VALUES (?, ?, ?, ?, 'it', 'it')
                """, taskId, "it-overview-" + taskId, status, OWNER_ID);
    }

    private void seedSubTask(long subTaskId, long taskId, String status) {
        jdbcTemplate.update("""
                INSERT INTO sub_task (id, task_id, title, status, create_by, update_by)
                VALUES (?, ?, ?, ?, 'it', 'it')
                """, subTaskId, taskId, "it-overview-sub-" + subTaskId, status);
    }

    @Test
    @DisplayName("QUEUED 任务的 PENDING 子任务不计入 pendingDispatch，queuedTasks 独立计数")
    void queuedTaskPendingsExcludedFromPendingDispatch() {
        TaskOverview baseline = subTaskQueryService.overviewForOwner(OWNER_ID);

        seedTask(TASK_QUEUED, "QUEUED");
        seedSubTask(SUB_QUEUED_A, TASK_QUEUED, "PENDING");
        seedSubTask(SUB_QUEUED_B, TASK_QUEUED, "PENDING");
        seedTask(TASK_RUNNING, "IN_PROGRESS");
        seedSubTask(SUB_RUNNING, TASK_RUNNING, "PENDING");

        TaskOverview overview = subTaskQueryService.overviewForOwner(OWNER_ID);

        assertEquals(baseline.queuedTasks() + 1, overview.queuedTasks(), "应有 1 个 QUEUED 任务");
        assertEquals(baseline.pendingDispatch() + 1, overview.pendingDispatch(),
                "QUEUED 任务的 2 个 PENDING 子任务应被排除，仅 IN_PROGRESS 任务的 1 个 PENDING 计入");
    }

    @Test
    @DisplayName("无 QUEUED 任务时 queuedTasks=0，pendingDispatch 与改前口径一致")
    void noQueuedTaskKeepsPendingDispatchUnchanged() {
        TaskOverview baseline = subTaskQueryService.overviewForOwner(OWNER_ID);

        seedTask(TASK_RUNNING, "IN_PROGRESS");
        seedSubTask(SUB_RUNNING, TASK_RUNNING, "PENDING");

        TaskOverview overview = subTaskQueryService.overviewForOwner(OWNER_ID);

        assertEquals(baseline.queuedTasks(), overview.queuedTasks(), "无 QUEUED 任务时 queuedTasks 应为 0");
        assertEquals(baseline.pendingDispatch() + 1, overview.pendingDispatch(),
                "非 QUEUED 任务的 PENDING 子任务仍应计入 pendingDispatch");
    }
}
