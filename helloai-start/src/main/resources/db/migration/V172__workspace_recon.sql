-- V172: `RT-4` 仓库证据包缓存（Recon v1）
--
-- 口径（plan/HelloAI 需求转任务实施计划（2026-12-16）.md RT-4）：
--   1. 按 (workspace_id, base_sha) 缓存；同一 base 不重扫，base 前进自然生成新行；
--   2. 旧行保留，不因 base 前进删除；
--   3. evidence_json 存结构化事实（含每条事实的 commit/path/line 引用）；missing_json 存缺失项；
--   4. 只缓存证据，不缓存模型输出 / 不建向量索引；不改变 workspace_lease。

CREATE TABLE IF NOT EXISTS workspace_recon (
    id            BIGINT PRIMARY KEY,
    workspace_id  BIGINT NOT NULL,
    base_sha      VARCHAR(64) NOT NULL,
    status        VARCHAR(16) NOT NULL,
    evidence_json JSONB NOT NULL,
    missing_json  JSONB NOT NULL DEFAULT '[]'::jsonb,
    deleted       SMALLINT NOT NULL DEFAULT 0,
    create_by     VARCHAR(64) NOT NULL DEFAULT '',
    update_by     VARCHAR(64) NOT NULL DEFAULT '',
    create_time   TIMESTAMPTZ NOT NULL DEFAULT now(),
    update_time   TIMESTAMPTZ NOT NULL DEFAULT now(),
    remark        VARCHAR(512)
);

COMMENT ON TABLE workspace_recon IS 'RT-4 工作区仓库证据包缓存（按 workspace_id + base_sha 唯一；旧 base 行保留）';
COMMENT ON COLUMN workspace_recon.status IS 'READY / PARTIAL：有缺失项时为 PARTIAL';
COMMENT ON COLUMN workspace_recon.evidence_json IS '结构化 EvidencePack（模块 / 表结构 / 接口 / 测试 / 文档等，事实带 evidenceRef）';
COMMENT ON COLUMN workspace_recon.missing_json IS '未发现的证据类别（用于 PARTIAL 说明）';

CREATE UNIQUE INDEX IF NOT EXISTS uk_workspace_recon_workspace_base
    ON workspace_recon (workspace_id, base_sha)
    WHERE deleted = 0;

CREATE INDEX IF NOT EXISTS idx_workspace_recon_workspace
    ON workspace_recon (workspace_id)
    WHERE deleted = 0;

-- 回滚（未发布前如需撤回）：
-- DROP TABLE IF EXISTS workspace_recon;
