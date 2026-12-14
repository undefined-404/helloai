# HelloAI 平台 API Key 额度记账实施计划（2026-12-10）

> **状态**：Active
> **范围**：按「平台 api-key（或 yml 兜底 provider）× 模型」日维度记账与展示。明细落点 = 扩展 `agent_execution_record` 四列 + `agent_completed` payload 补 `model`；单价来源 = `llm_provider_model` 的 `input_price/output_price`；仅记账展示、无硬拦截（D7）。
> **差距锚点**：`G-062`（平台 API Key 额度记账）。
> **最后更新**：2026-12-13
> **上层设计**：`doc/design/HelloAI 平台 API Key 额度记账设计（2026-12-10）.md`。
> **本文约定**：逐项定义、状态与剩余动作**以 §3 任务表为唯一事实源**（对齐差距表 §0 `AC-x` 行落点）。与 `LP-x`（模型标准化）解耦，本计划只消费 `llm_provider_model.input_price/output_price`。

---

# 0. 定位与边界（★先读）

## 0.1 要解决的问题

管理员回答不了「这个 deepseek key 这个月花了多少」。`G-026` 只抓第三方余额（只读悬浮），平台自身执行用量（`agent_completed.usage` 0 条落库、token 单值无 model）与第三方账单对不上。本计划扩展既有事实源，让每次执行在终态落一笔「哪把 key、哪个模型、多少 token、花多少钱」，再按日聚合。

## 0.2 号段与出口

| 号段 | 内容 | 出口 |
|---|---|---|
| `AC-1` ~ `AC-2` | 凭证台账 + 模型名溯源 | 记账户能采集 credentialId + model |
| `AC-3` | 迁移（迁移号取届时系统实际最大号+1，**不写死**；单价列 + 台账四列） | schema 两处变更并入一号落地 |
| `AC-4` | payload 补 model | `agent_completed` 带 model |
| `AC-5` | close 记账写入 | `agent_execution_record` 终态落 cost |
| `AC-6` | 日聚合读面 | 按 credential/provider × model 日聚合 |
| `AC-7` | 单测 + 真机 | 成本口径 + 聚合 + deepseek 真机全绿 |

## 0.3 边界（不做）

- 不做请求级明细物化、不做按 Agent 聚合、不做预算告警/熔断、不做自动价目同步。
- 不统一全局 `BizException` 状态码口径；不新建「账单管理」菜单（展示挂 `G-026` 入口，形态另议）。

---

# 1. 编号建号声明（防撞号）

| 项 | 值 |
|---|---|
| 号段 | `AC-x`，`x` 取 1~7（2026-12-10 建号） |
| 逐项事实源 | 本文件 §3 各 `### AC-x` 标题下的 `**状态**` / `**剩余动作**` 行 |
| 差距项 | `G-062`（平台 API Key 额度记账） |
| 与相邻号段分工 | `LP-x`（`G-061`，Provider 模型标准化）同批推进但**迁移分号**：本计划 `AC-3` 迁移号取届时系统实际最大号+1、`LP-3` = V166，互不占用；本计划只消费 `llm_provider_model.input_price/output_price`，不改其登记流程 |
| 迁移号让位与改置（2026-12-13 让位 / 2026-12-14 改置） | 原定 `V167` 归 `GT-14`（项目级工作区三表，下一批先落），本计划 `AC-3` 曾改 `V168`；**2026-12-14 GT-14 复核后占连续号 `V167`+`V168`（V168 = task_status 收口），原拟给本计划的 `V168` 释放**。依据＝`db/migration/` 实测、`validate-on-migrate: false` 且无 `out-of-order` ⇒ 未落小号会被**静默忽略**。故本计划**迁移号不写死、也不预留**（原写「即 `≥V169`」，2026-12-14 用户裁定「按实际号取、`V169` 让出」后作废），落地时取 `db/migration/` 当时最大号+1，并同步核对全仓无占号 |
| 全仓撞号核查 | 2026-12-10 建号时核 `doc/**` 无第二处 `AC-` 号段 |

---

# 2. 现状

七项均未开工（逐项状态与剩余动作以 §3 为唯一事实源，本节不复述）。`AC-3`（迁移）需 `helloai-start` 重启后端才生效；`AC-1` 不得破依赖方向守则（port 定义在 system 域、实现在 agent 域）。

---

# 3. 分步实施与验收

## 凭证台账 + 模型名溯源（`AC-1` ~ `AC-2`）

### `AC-1` 凭证台账：`{apiKey, credentialId}` 解析

> **状态**：待开始 ｜ **剩余动作**：扩展端口/解析器返回 credentialId 变体

- **做什么**（D5）：记账户要采「执行用的是哪把平台 key」。现状 `PlatformApiKeyPort.resolveApiKey` 只返 `Optional<String>`，无 credentialId；`CredentialVaultService.getActivePlatformApiKey` 返回 `CredentialVault` 实体（含 id），而 `getActivePlatformApiKeySecret` 快照丢 id。
  - 扩展端口/解析器契约：`PlatformApiKeyResolver` / `BalanceCredentialResolver` 增返回 `{apiKey, credentialId}` 的变体（port 定义在 system 域、实现在 agent，依赖方向不破）。
  - 平台级 credential 命中 → 带 `credentialId`；yml 兜底 → `credentialId=null`（聚合按 provider）。
  - 集成到 `AgentChatModelResolver.resolve`（:39-52）：buildChatModel 时同步解析 credentialId 随执行流水。**执行层不重复查库**。
- **验收判据**：解析返回含 credentialId；yml 兜底为 null；依赖方向守则未破（守卫校验通过）。
- **剩余动作**：扩展端口/解析器返回 credentialId 变体

### `AC-2` 模型名溯源 `AgentContext` 字段

> **状态**：待开始 ｜ **剩余动作**：`AgentContext` 加 model + 装配层填充

- **做什么**（D8）：执行层无模型名字符串（`AgentContext.chatModel` 是 spring-ai 对象、无 name）。模型名在装配层解析：`agent.modelType` 的 `:model` 段（`Agent.java:62`，如 `moonshot:kimi-k3`）或回落 `llm_provider_model.modelName`。
  - `AgentContext` 加可空 `@Builder.Default String model` 字段（与 `chatModel` 同源，禁止默认值溢出）。
  - 装配层 `AgentRuntimeContextAssembler.buildChatModel` 处填充，带动穿过 `AgentContext`。
- **验收判据**：`AgentContext.model` 装配正确；缺 model 时 null 不抛错。
- **剩余动作**：`AgentContext` 加 model + 装配层填充

## 迁移 `V{届时最大号+1}`（`AC-3`）

### `AC-3` 迁移 `V{n=f(届时 max)+1}`

> **状态**：待开始 ｜ **剩余动作**：迁移 + 实体字段（号取届时系统实际最大号+1，**不写死**）

- **做什么**（D6+D8）：`helloai-start/.../db/migration/V{n}__cost_accounting.sql`（`n` = `db/migration/` 当时最大版本 +1，落地时以实测为准；2026-12-14 实测最大 `V168` ⇒ 下一号 `V169`，**不预留**），**同批两处 schema 并入一号**（对齐 V153「同批次并入当前未发布 V 号」铁律，与 token 列 V166 分属两批）：
  1. `llm_provider_model` 增 `input_price NUMERIC(14,6) NULL`、`output_price NUMERIC(14,6) NULL`（每百万 token 元，D6）；
  2. `agent_execution_record` 增 `model VARCHAR(128) NULL`、`provider VARCHAR(64) NULL`、`credential_id BIGINT NULL`、`cost NUMERIC(16,6) NULL`（D8）。
  - 全部 `NULL` 可回滚 DROP；历史行四列 NULL，不追溯。
  - 迁移头注释写明批次归属与功能职责。
- **验收判据**：两表新列存在且可空；既有行不受影响；一个迁移号承载两处同批变更（开 `flyway` validate 通过）。
- **剩余动作**：迁移 + 实体字段

## payload 补 model（`AC-4`）

### `AC-4` `agent_completed` payload 补 model

> **状态**：待开始 ｜ **剩余动作**：`safeMap` 事件补 model 字段

- **做什么**（D8）：`RuntimeTurnExecutor.java:207-217` 的 `safeMap(...)` AGENT_COMPLETED 事件补 `"model", ctx.model()`。执行层只读 `AgentContext`，不回填、不查库。
- **验收判据**：`agent_completed` payload 带 model；对既有事件字段零破坏。
- **剩余动作**：`safeMap` 事件补 model 字段

## close 记账写入（`AC-5`）

### `AC-5` close 记账写入 cost

> **状态**：待开始 ｜ **剩余动作**：终态三方法接 model/单价算 cost

- **做什么**（D6+D8）：`AgentExecutionRecordServiceImpl.markSuccess/markFailed/markTimeout`（:84/111，`closeExternalAttempt` :392-397 三派发）加 `model/provider/credentialId/cost` 参数，CAS `eq(status,RUNNING)` 不变。
  - cost 口径（P1）：`(inputTokens+cacheWriteTokens)/1e6×input_price + (outputTokens+reasoningTokens)/1e6×output_price`；cacheReadTokens P1 不计。
  - 单价按 model 查 `llm_provider_model`；单价 NULL/0 或 model 无法归类 ⇒ `cost` 写 null，不拦截执行。
  - 记账在终态事务内，失败随整体回滚（不产生「执行成功记账缺半」）。
- **验收判据**：终态行四列已填；cost 归位正确；CAS 不变量保持。
- **剩余动作**：终态三方法接 model/单价算 cost

## 日聚合读面（`AC-6`）

### `AC-6` 日聚合读面

> **状态**：待开始 ｜ **剩余动作**：管理端日聚合 + 挂 G-026 入口

- **做什么**（D8）：管理端读 `agent_execution_record` 当日 `(provider, credential_id, model)` 分组，聚合 `cost`/输入/输出 token；**不新建物化表**。挂 `G-026`「LLM 额度」入口（形态另议，按用户视角 vs 日志视角取舍）。NULL `credential_id` 按 provider 聚合。
- **验收判据**：日聚合键 = 平台 api-key（或 provider）× 模型；无单次请求明细物化。
- **剩余动作**：管理端日聚合 + 挂 G-026 入口

## 单测 + 真机（`AC-7`）

### `AC-7` 单测 + 真机

> **状态**：待开始 ｜ **剩余动作**：cost 单测 + deepseek 真机清单

- **单测**：成本口径（输入/输出/cacheWrite/reasoning 归位、cacheRead 不计）、cost NULL 分支、聚合（按 credential_id / yml 按 provider 分组）、CAS 不变量。复刻 `AgentExecutionRecordCostProfileTest` 模式（spy + `ReflectionTestUtils.setField`）。
- **真机**（deepseek 打头）：两把平台 key + 单价 → 触发执行 → 台账四列已填 → 日聚合归对 key×模型 → 切启用 key 后新执行归新 key；yml 兜底按 provider。
- **验收判据**：单测全绿（`helloai-core`，`ci-gate` 不跳过）；真机清单逐项通过。
- **剩余动作**：cost 单测 + deepseek 真机清单

---

# 4. 验收判据总览

- 记账户能反查 credential；`agent_completed` 带 model；终态台账四列已填；成本口径归位；日聚合按 api-key/provider × model；deepseek 真机通过；单测全绿。

---

# 5. 引用材料

- **设计**：`doc/design/HelloAI 平台 API Key 额度记账设计（2026-12-10）.md`（D7 只记账不拦截 / D8 扩展既有事实源、不新建 spend 表）。
- **差距表**：`doc/HelloAI 实现差距表.md` §1 `G-062`（状态事实源）、§0 `AC-x` 行（号段 → 落点反查）。
- **同批关联**：`doc/archive/implemented/HelloAI LLM Provider 模型标准化实施计划（2026-12-10）.md`（`LP-x`，`G-061`，同批推进但迁移分号；2026-12-13 归档）。
- **展示挂点**：`G-026`（第三方余额只读悬浮），本计划日聚合读面挂在其入口下。