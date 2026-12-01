-- V161: `G-059` —— 工作台转任务的消息级选择持久化
--
-- 背景：工作台「转为任务」现在支持消息多选（微信式勾选）。选中消息此前只被拼进
-- 新需求会话的首条种子文本，没有结构化记录 ⇒ 无法审计「这次任务到底带了哪几条」，
-- 也无法在终稿时把选择写回 task.context.sourceMessageIds。
--
-- 决定（2026-12-01 用户拍板）：给需求会话加一列 jsonb（而非塞进 seed payload）：
--   1) 查询/审计方便，语义清楚（这是新会话的「来源消息集」）；
--   2) 终稿建任务时直接搬运到 task.context.sourceMessageIds，避免二次勾选。
--
-- 兼容：默认空数组；老会话无该键语义 =「未做消息级选择」（等同全选）。

ALTER TABLE requirement_conversation
    ADD COLUMN IF NOT EXISTS forked_message_ids JSONB NOT NULL DEFAULT '[]'::jsonb;

COMMENT ON COLUMN requirement_conversation.forked_message_ids IS
    'G-059 工作台转任务时勾选的来源消息 id 集合（指向父助理会话的消息；空数组=未做选择）';