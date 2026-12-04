-- V165__assistant_conversation_search_index.sql
-- 目的：PA-18 工作台历史对话检索——为「严格 owner + kind=ASSISTANT + deleted=0
--       按 update_time DESC, id DESC」的最近列表与游标分页提供复合索引。
-- 设计：doc/design/HelloAI 工作台历史对话检索与删除设计（2026-12-04）.md §8.1
--
-- 为什么是部分索引（WHERE deleted = 0）：
--   逻辑删除后的行不再出现在列表/检索中，把它们排除在索引外可减小索引体积；
--   UPDATE deleted=1 的行不会留下索引项。
-- 为什么包含 id：
--   游标条件是 (update_time, id) 复合比较，id 进索引可让同一 update_time 上的
--   分页继续走索引扫描而不是回表排序。
-- 正文 ILIKE 继续依赖 V135 已建的 trigram GIN；本迁移不重复建。
--
-- 回滚：DROP INDEX IF EXISTS idx_req_conv_owner_kind_update;

CREATE INDEX IF NOT EXISTS idx_req_conv_owner_kind_update
    ON requirement_conversation (owner_id, kind, update_time DESC, id DESC)
    WHERE deleted = 0;
