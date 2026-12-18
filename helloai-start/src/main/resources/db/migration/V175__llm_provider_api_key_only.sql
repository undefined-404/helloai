-- ============================================================
-- V175：LLM 接入/计费类型收敛为仅 API_KEY（按量付费）
--
-- 背景：产品口径改为只支持 API Key；历史数据中 TOKEN_PLAN / CODING_PLAN
--   不再作为可选模式，统一归一到 API_KEY，余额查询按量付费钱包。
-- 注意：余额快照 billing_type 列由 V174 增加；本迁移只归一供应商配置，
--   不删除历史快照（旧快照不再按非 API_KEY 类型读取）。
-- 幂等：仅更新不等于 API_KEY 的行。
-- 回滚：无法恢复原计费类型（无业务依据保留已下线模式）；如需回退版本，
--   由版本回滚脚本另行处理，不建议重新启用套餐模式。
-- ============================================================

UPDATE llm_provider
SET billing_type = 'API_KEY'
WHERE billing_type IS DISTINCT FROM 'API_KEY';

COMMENT ON COLUMN llm_provider.billing_type IS
    '接入/计费类型：当前仅支持 API_KEY（按量付费）；历史其他值由 V175 归一';
