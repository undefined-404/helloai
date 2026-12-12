-- V166__llm_provider_model_token_limits.sql
-- 目的：G-061/LP-3 模型标准化 P1 —— llm_provider_model 增 token 上限列，
--       承载「发现模型」best-effort 归一化的上下文/输出上限。
-- 设计：doc/design/HelloAI LLM Provider 模型标准化设计（2026-12-10）.md §1.3
--
-- 语义：
--   context_window_tokens  上下文窗口上限（含输入；未知/未公开时 NULL，不兜错）
--   max_output_tokens      单次输出上限（未知/未公开时 NULL，不兜错）
-- 命名对齐规范化规则「xxx_time / xxx_id / xxx_count」。
-- 仅加列、可回滚 DROP；不动既有行。

ALTER TABLE llm_provider_model
    ADD COLUMN context_window_tokens INT NULL,
    ADD COLUMN max_output_tokens INT NULL;

-- 回滚：
-- ALTER TABLE llm_provider_model
--     DROP COLUMN IF EXISTS context_window_tokens,
--     DROP COLUMN IF EXISTS max_output_tokens;