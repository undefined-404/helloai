-- V168: `GT-14-C` 收口 —— task.status 的 CHECK 约束缺 `QUEUED`
--
-- 目的：`TaskStatus` 已扩为七态并写入 `QUEUED`，但 `chk_task_status` 仍是六值（V167 只加表/列，
--       未改约束）⇒ 任何排队写入都会 `23514 violates check constraint "chk_task_status"`，
--       串行队列在库里不可达（确认草案即 500 / 事务回滚）。
-- 口径：V167 已 apply 冻结，不改历史迁移。本号原拟 `V169`，2026-12-14 复核改置 `V168`——
--       GT-14 两迁移占连续号 V167+V168；原拟归 AC-3（额度记账）的 `V168` 释放，额度记账
--       改用届时系统实际最大号+1（即 `≥V169`），本文不写死其号。
-- 设计：doc/design/HelloAI 项目级工作区与 Git 交付闭环方案确认书（2026-12-13）.md §3 / §10 `D2`
-- 计划：doc/plan/HelloAI 项目级工作区与串行交付实施计划（2026-12-13）.md §3 `GT-14-C` 收口修复
--
-- 幂等：DROP IF EXISTS + ADD；存量行只可能是原六值，ADD 时全量校验必然通过。

ALTER TABLE task DROP CONSTRAINT IF EXISTS chk_task_status;

ALTER TABLE task
    ADD CONSTRAINT chk_task_status CHECK (
        status IN ('PENDING', 'PLANNING', 'AWAITING_PLAN_CONFIRM', 'QUEUED',
                   'IN_PROGRESS', 'DONE', 'CANCELLED')
        );
