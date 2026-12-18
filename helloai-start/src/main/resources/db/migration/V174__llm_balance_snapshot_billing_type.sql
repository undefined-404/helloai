-- ============================================================
-- V174：llm_balance_snapshot 增加 billing_type（按计费模式隔离快照）
--
-- 背景：同一供应商可能存在多种计费模式（API_KEY / TOKEN_PLAN / CODING_PLAN），
--   额度口径不同（钱包金额 vs 套餐剩余百分比）。余额缓存与最近快照必须按
--   provider_key + billing_type 隔离，否则切换模式后会读到旧模式的值。
--
-- 历史行：旧逻辑没有 billing_type，MiniMax 曾把按量付费 Key 查到套餐百分比；
--   这些历史 MiniMax 行无法可靠归属到某一计费模式，标记为 LEGACY，
--   不再参与新口径的最近快照读取（历史记录保留）。
-- 幂等：ADD COLUMN IF NOT EXISTS；回填只命中仍为默认值的旧行。
-- 回滚：ALTER TABLE llm_balance_snapshot DROP COLUMN IF EXISTS billing_type;
-- ============================================================

ALTER TABLE llm_balance_snapshot
    ADD COLUMN IF NOT EXISTS billing_type VARCHAR(32) NOT NULL DEFAULT 'API_KEY';

COMMENT ON COLUMN llm_balance_snapshot.billing_type IS
    '抓取时计费类型：API_KEY / TOKEN_PLAN / CODING_PLAN；LEGACY=旧口径历史值';

UPDATE llm_balance_snapshot
SET billing_type = 'LEGACY'
WHERE provider_key = 'minimax'
  AND billing_type = 'API_KEY'
  AND raw_payload IS NOT NULL;
