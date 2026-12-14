-- V169: `GT-15` / `B4-1` 交付状态轴 —— task.delivery_state 一列
--
-- 口径（计划《工作区与串行交付实施计划》GT-15 施工单）：
--   1. 交付状态与 task.status 正交，九值枚举；DELIVERY_BLOCKED 绝不写进 task.status。
--   2. 存量回填：context.gitPublished 存在时按 ok 值映射（true → READY_FOR_HUMAN，
--      false → DELIVERY_BLOCKED），其余保持默认 NOT_REQUIRED（占位，不代表该任务无需交付）。
--   3. 不加索引：当前无按 delivery_state 过滤的查询入口（候选集成后按需另评估）。
--   4. 幂等：ADD COLUMN IF NOT EXISTS / DROP CONSTRAINT IF EXISTS；回填只改仍为默认值的行。
--
-- 设计：GT-15 / 计划《工作区与串行交付实施计划》
-- 计划：B4-1（C-1）

ALTER TABLE task
    ADD COLUMN IF NOT EXISTS delivery_state VARCHAR(32) NOT NULL DEFAULT 'NOT_REQUIRED';

ALTER TABLE task
    DROP CONSTRAINT IF EXISTS chk_task_delivery_state;

ALTER TABLE task
    ADD CONSTRAINT chk_task_delivery_state CHECK (delivery_state IN (
        'NOT_REQUIRED', 'PREPARING', 'EXECUTING', 'VERIFYING', 'REVIEWING',
        'INTEGRATING', 'READY_FOR_HUMAN', 'HUMAN_ACCEPTED', 'DELIVERY_BLOCKED'
    ));

COMMENT ON COLUMN task.delivery_state IS
    'GT-15 交付状态轴（与 task.status 正交；九值）；存量未命中 gitPublished 的 NOT_REQUIRED 为占位，不代表该任务无需交付';

UPDATE task
SET delivery_state = 'READY_FOR_HUMAN'
WHERE delivery_state = 'NOT_REQUIRED'
  AND context ->> 'gitPublished' IS NOT NULL
  AND (context -> 'gitPublished' ->> 'ok') = 'true';

UPDATE task
SET delivery_state = 'DELIVERY_BLOCKED'
WHERE delivery_state = 'NOT_REQUIRED'
  AND context ->> 'gitPublished' IS NOT NULL
  AND (context -> 'gitPublished' ->> 'ok') = 'false';
