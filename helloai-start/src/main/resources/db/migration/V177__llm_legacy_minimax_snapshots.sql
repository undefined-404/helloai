-- ============================================================
-- V177：历史 MiniMax 余额快照全部归入 LEGACY（不参与 API_KEY 钱包最近值）
--
-- 背景：V174 已应用，原脚本只把 raw_payload 非空的历史 MiniMax API_KEY 行
--   标为 LEGACY。若历史行没有 raw_payload（空/缺列值），新版按 API_KEY 读取
--   最近快照时仍可能读到旧套餐百分比；历史行也无法可靠归属计费模式。
--   因此用后续迁移补齐数据修正，不改已应用的 V174（避免 checksum 变更）。
-- 幂等：仅更新仍为 API_KEY 的 MiniMax 行；历史记录不删除。
-- 回滚：本迁移不保存原 billing_type 分布；如需回退口径，按业务备份恢复，勿反向改写历史快照。
-- ============================================================

UPDATE llm_balance_snapshot
SET billing_type = 'LEGACY'
WHERE provider_key = 'minimax'
  AND billing_type = 'API_KEY';
