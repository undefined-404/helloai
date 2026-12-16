-- V171: `RT-3` 拆解前工作区同步状态
--
-- 口径（plan/HelloAI 需求转任务实施计划（2026-12-16）.md RT-3）：
--   1. 同步只读写 workspace 行，不占 workspace_lease，不 checkout 任务分支；
--   2. sync_status = IDLE / SYNCING / READY / FAILED；SYNCING 超过 stale-minutes 可被重新认领；
--   3. 失败写分类码 + 人可读错误，不吞异常；sync_head_sha 保留最近一次成功 head。
--   4. sync_attempted_at 同时作为认领时的乐观栅栏：Reclaim 后旧 syncer 的完成写不会覆盖新结果。

ALTER TABLE workspace
    ADD COLUMN IF NOT EXISTS sync_status VARCHAR(16) NOT NULL DEFAULT 'IDLE',
    ADD COLUMN IF NOT EXISTS sync_head_sha VARCHAR(64),
    ADD COLUMN IF NOT EXISTS sync_error_code VARCHAR(64),
    ADD COLUMN IF NOT EXISTS sync_error VARCHAR(1024),
    ADD COLUMN IF NOT EXISTS sync_attempted_at TIMESTAMPTZ;

COMMENT ON COLUMN workspace.sync_status IS 'RT-3 工作区仓库同步状态：IDLE / SYNCING / READY / FAILED';
COMMENT ON COLUMN workspace.sync_head_sha IS 'RT-3 最近一次成功同步的 base 分支 head（commit sha）';
COMMENT ON COLUMN workspace.sync_error_code IS 'RT-3 最近一次同步失败分类码（例如 FETCH_FAILED / BRANCH_NOT_FOUND / DIVERGED）';
COMMENT ON COLUMN workspace.sync_error IS 'RT-3 最近一次同步失败的人可读原因（不含凭据明文）';
COMMENT ON COLUMN workspace.sync_attempted_at IS 'RT-3 本次同步认领时间；同时作为 CAS fencing 值';

-- 回滚（未发布前如需撤回）：
-- ALTER TABLE workspace
--     DROP COLUMN IF EXISTS sync_attempted_at,
--     DROP COLUMN IF EXISTS sync_error,
--     DROP COLUMN IF EXISTS sync_error_code,
--     DROP COLUMN IF EXISTS sync_head_sha,
--     DROP COLUMN IF EXISTS sync_status;
