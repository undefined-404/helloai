-- V159：退役 WEB_BROWSER 接入类型（接入类型收敛为「内部 LLM / 外部 CLI」两类）
--
-- 背景：`WEB_BROWSER`（C 类：网页版 AI 经 Playwright 桥接）已由用户裁定放弃。
-- 平台此后只有两类接入：内部 `API_KEY_LLM`（平台代调模型）与外部 `CLI_CLIENT`
-- （Agent 自带模型与运行环境，MCP-over-SSE 拉单）。
--
-- 为什么必须先 UPDATE 再收紧 CHECK（而不是直接改约束）：
--   本类型**不是「从未上线的规划」**，而是「先用后弃」。`LOG-20261022-002` 有真实数据证据——
--   当时的 `trae-executor` 就是 `WEB_BROWSER`，并真实认领、执行、提交、核验通过、
--   质量画像 +1（见 `doc/log/2026-10.md`）。本机库已确认 0 行，但**其他环境很可能仍有残留**。
--   直接收紧 CHECK 会让那些环境的迁移在 `AccessExclusiveLock` 校验阶段整体失败，
--   把一次收口变成一次停服事故。故先归并数据、再收约束。
--
-- 为什么残留行转 `CLI_CLIENT` 而不是删行：
--   `WEB_BROWSER` 与 `CLI_CLIENT` 的执行形态本就同类——都是外部 Agent 在自己环境跑、
--   平台只派单与收产物（`RemoteAgentEnvironment.supports` 当时就把两者归到同一个环境，
--   见退役前的实现）。转成 `CLI_CLIENT` 保留 Agent 身份、api_key、执行记录与质量画像；
--   删行会连带 `physicalDeleteByAgentId` 把历史执行记录一起物理清掉（不可逆）。
--   `capabilities` 一并按新类型默认值补齐：原 WEB_BROWSER 默认
--   `maxConcurrentTasks=1` / `isSlow=true`，若原样留着，这些 Agent 会继续被当成
--   「慢且只能跑一个」——语义已经不对了。
--
-- 为什么 DROP TABLE browser_session：
--   该表是 WEB_BROWSER 会话登记表，但**只有读方、没有写方**——`beginSession` /
--   `markActive` / `closeSession` / `markFailed` 在生产代码里零调用（只有单测在调），
--   唯一消费方是 `BrowserSessionController` 的两个只读端点。即那张「Browser 会话」页面
--   **永远是空表**（本机库实测 0 行）。既然类型退役、写方本就不存在，留着只会让人以为
--   平台有浏览器会话能力。表内无外键（`V71` 明文「不设引用约束」），删除不影响其他表。

-- ── 1) 数据归并：残留 WEB_BROWSER → CLI_CLIENT ────────────────────────────
--
-- capabilities 用 jsonb 合并而非整体覆盖：保留 Agent 侧显式声明的能力（如
-- `supportsImageUnderstanding`、`skills` 相关键、自定义覆盖），只把 WEB_BROWSER
-- 特有的两个默认值纠正成 CLI_CLIENT 口径。
--
-- 判据来源：`AgentAccessType.defaultCapabilities()` 的 CLI_CLIENT 分支
-- （supportsPull / supportsSSE / supportsMCP / supportsArtifactUpload 均为真，
-- maxConcurrentTasks=3，isSlow=false）。此处刻意**写死字面量**而非引用 Java 枚举——
-- 迁移是历史快照，不能被未来代码改动改写（Flyway 铁律：已 apply 不可变）。
UPDATE agent
SET access_type  = 'CLI_CLIENT',
    capabilities = COALESCE(capabilities, '{}'::jsonb) || jsonb_build_object(
        'supportsPull', true,
        'supportsSSE', true,
        'supportsMCP', true,
        'supportsArtifactUpload', true,
        'maxConcurrentTasks', 3,
        'isSlow', false
    ),
    update_time  = CURRENT_TIMESTAMP
WHERE access_type = 'WEB_BROWSER';

-- ── 2) 收紧 CHECK 约束为两值 ──────────────────────────────────────────────
-- 用 DROP + ADD 而非 ALTER CONSTRAINT：PG 不支持直接改 CHECK 表达式。
-- 此刻表中已无 WEB_BROWSER 行（第 1 步已归并），ADD 校验必然通过。
ALTER TABLE agent DROP CONSTRAINT IF EXISTS chk_agent_access_type;
ALTER TABLE agent ADD CONSTRAINT chk_agent_access_type
    CHECK (access_type IN ('CLI_CLIENT', 'API_KEY_LLM'));

COMMENT ON COLUMN agent.access_type IS
    '接入类型：API_KEY_LLM（内部 LLM，平台代调模型）/ CLI_CLIENT（外部 CLI Agent，自带模型与环境）。WEB_BROWSER 已于 V159 退役。';

-- ── 3) 删除浏览器会话登记表 ───────────────────────────────────────────────
-- 先删索引再删表不是必需（DROP TABLE 会级联删索引），此处保留 DROP TABLE 单一动作，
-- 避免「显式删索引」在表已被手工删过时报错。
DROP TABLE IF EXISTS browser_session;