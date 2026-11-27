-- V160: `G-039` —— 存量 context_summary 收窄为「仅进度」
--
-- 背景（差距表 `G-039`）：
--   task_running_spec.context_summary 由 compileSummaryFromRecords 编译为
--   「已完成 N 个子任务：标题 + 产出摘要 + 下游须知」的自由文本，经
--   TaskRunningSpecPromptRenderer.render 注入同任务下【每一个】后续子任务的 prompt
--   （AgentRuntimeContextAssembler.buildUserPrompt 无条件前置）。
--   ⇒ 依赖图【没有边】的子任务也能读到彼此结论。
--
--   实测后果（本轮查库确认，非推测）：task 2125442013455835137 的 context_summary 里
--   完整保存着「从随任务内联图片中读出 6 位数字 728920」——任何后续子任务都能直接抄答案，
--   绕过「模型自己去读图」。对照实验因此得出过假结论。
--
-- 为什么代码改了还要迁移：
--   本次改的是【写侧】（compileSummaryFromRecords 不再拼 summary / downstreamNotes）。
--   但 context_summary 是持久化列（TEXT），存量行不会因代码改动而重算——
--   只要任务还有后续子任务要执行，旧文本就会继续被注入。
--   ⇒ 必须在数据面重建，否则修复只对「此后新产生的记录」有效。
--
-- 重建口径（与 Java 侧 compileSummaryFromRecords 逐字同源）：
--   「已完成 N 个子任务（仅进度，不含产出内容）：」+ 逐行「序号. 标题」
--   标题为空时回落 "#<sub_task_id>"；顺序按 create_time ASC, id ASC
--   （与 TaskExecutionRecordMapper.selectByTaskId 的 ORDER BY create_time ASC 一致）。
--
-- 为什么可以安全重建而不是只清空：
--   ① 进度信息（谁做完了）是有价值的全局事实，且不泄露产出内容 ⇒ 保留；
--   ② 产出正文与 downstream_notes 仍完整保存在 task_execution_record，
--      由 buildDependencySection 按 dependsOn 逐条取用 ⇒ 不丢数据；
--   ③ 只清空会让模型失去「我在整体中的位置」，属于过度修复。
--
-- 幂等：只处理「旧格式」行（旧格式必带 "**标题**" 粗体，新格式不带）。
--       重跑时已是新格式的行不再命中；无执行记录的任务不处理
--       （Java 侧 records 为空亦返回空串，语义一致）。

UPDATE task_running_spec s
SET context_summary = rebuilt.txt,
    update_time     = CURRENT_TIMESTAMP
FROM (
    SELECT numbered.task_id,
           '已完成 ' || count(*) || ' 个子任务（仅进度，不含产出内容）：' || chr(10)
           || string_agg(numbered.line, chr(10) ORDER BY numbered.rn) AS txt
    FROM (
        -- 先编号再聚合：row_number() 是窗口函数，不能直接作为 string_agg 的参数
        -- 同时又在该聚合里用 ORDER BY（PostgreSQL 报「窗口函数不允许嵌套在聚合中」）。
        SELECT r.task_id,
               ROW_NUMBER() OVER (PARTITION BY r.task_id ORDER BY r.create_time ASC, r.id ASC) AS rn,
               ROW_NUMBER() OVER (PARTITION BY r.task_id ORDER BY r.create_time ASC, r.id ASC)::text
                   || '. ' || COALESCE(NULLIF(r.title, ''), '#' || r.sub_task_id) AS line
        FROM task_execution_record r
        WHERE r.deleted = 0
    ) numbered
    GROUP BY numbered.task_id
) rebuilt
WHERE s.task_id = rebuilt.task_id
  AND s.deleted = 0
  AND s.context_summary LIKE '%**%';