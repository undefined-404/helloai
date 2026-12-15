-- V170: `B4-2` / `B-3` 任务级交付锁（跨实例数据库租约）
--
-- 口径（计划《HelloAI 候选集成施工单草案（2026-12-14）》§4.3）：
--   1. 一个任务一行；抢锁走原子 INSERT ... ON CONFLICT DO UPDATE（仅租约过期时可抢占）。
--   2. TTL 到期可被抢占，实例崩溃不死锁；巡检按 holder 续期，释放按 holder 删除。
--   3. 只此一张表；不预留下一个迁移号。

CREATE TABLE IF NOT EXISTS git_task_lock (
    task_id      BIGINT PRIMARY KEY,
    holder       VARCHAR(128) NOT NULL,
    acquired_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at   TIMESTAMPTZ NOT NULL
);

COMMENT ON TABLE git_task_lock IS 'B4-2 任务级交付锁（合并→验收→发布全程串行；租约过期可被抢占，实例崩溃不死锁）';
