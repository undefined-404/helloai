# HelloAI 平台 API Key 额度记账设计（2026-12-10）

> **状态：`Planned`**（设计定稿待用户拍板；任务拆解与排期由 `plan/HelloAI 平台 API Key 额度记账实施计划（2026-12-10）.md` `AC-x` 决定）
>
> **Scope**：回答「每个平台 api-key 这个月/这周花了多少钱」——按**平台 api-key（或 yml 兜底 provider）× 模型**日维度记账与展示。范围含：记账户对象定义（D5）、明细落点扩展 `agent_execution_record` + `agent_completed` payload 补 `model`（D8）、单价来源 `input_price/output_price`（D6）。**不含**：按 Agent 聚合、单次调用请求级明细物化、预算/限流硬拦截（D7）、外部 LiteLLM 网关（D4）。
>
> **差距锚点**：`G-062`（平台 API Key 额度记账，登记于 `doc/HelloAI 实现差距表.md`）。与 `G-061`（LLM Provider 模型标准化，`doc/design/HelloAI LLM Provider 模型标准化设计（2026-12-10）.md`）解耦：本设计不编排 `llm_provider_model` 的 token 上限列，只消费其单价的 `input_price/output_price` 列。
>
> 最后更新：2026-12-10

## §0 设计输入

### 0.1 问题与动机

`G-026`（LLM 额度与用量监控，**已完成**）只解决「**余额还有多少**」，且是**只读悬浮控件**抓取第三方控制台。管理员仍回答不了「**这个 deepseek key（共 3 把）这个月各自花了多少**」——平台自己的执行用量（`agent_completed` 的 `usage` 字段**0 条落库**、token 单值无 model 维度）和第三方账单没法对上。要回答它，平台必须先在自己的执行事实源上记一笔「本次执行用了**哪把 key、哪个模型、多少 token、花多少钱」**，再按日聚合。账目不引第三方账单接口，就用平台侧 `agent_execution_record` 这个既有事实源扩展。

用户已确认 D5~D8（记账粒度 / 单价来源 / 是否拦截 / 明细落点），见 0.3。

### 0.2 现状与代码事实（2026-12-10 核对）

| 事实 | 证据 | 设计含义 |
|---|---|---|
| `agent_execution_record` 已有 token 单值 `tokenUsage`，但**无 model/provider/cost/credentialId** 列 | `AgentExecutionRecord.java:31`（tokenUsage）、:60（accessType）、:72（lastProgressAt）；全 83 行无 model/provider/cost 字段 | D8 需在既有执行事实源上加列，不新建 spend 明细表 |
| `agent_completed` payload 有完整 usage 分量（iterations/toolCalls/tokens/finishReason/inputTokens/outputTokens/cacheReadTokens/cacheWriteTokens/reasoningTokens/latencyMs），**但无 model** | `RuntimeTurnExecutor.java:207-217`：`safeMap(...)` AGENT_COMPLETED 事件 | D8 需在此 `safeMap` 补 `model`；token 输入/输出分量已就位，成本计算有分子 |
| `agent_execution_record` 关闭路径统一为 `markSuccess`/`markFailed`/`markTimeout`（CAS `eq(status,RUNNING)`） | `AgentExecutionRecordServiceImpl.java:84/111/392-397`（`closeExternalAttempt` 三派发） | 记账写入点收敛在这三个 close 方法，不新增旁路 |
| 平台级密钥按 credential 分多行（deepseek 3 / moonshot 3 / minimax 2 / dashscope 2，共 10 行），**执行实际用的是哪把，平台侧无法反查** | `G-026` 行：190（credential_vault PLATFORM 级 10 条凭据）；`AgentLlmCredentialResolver.resolveApiKey:50-65` 只返回明文、不暴露 credentialId | D5 要求「可反查用哪把 key」；需在模型构建点把 credentialId 采出来随执行流水 |
| 平台级密钥解析入口（平台级优先 → Agent 级兜底 → yml） | `AgentLlmCredentialResolver.resolveApiKey:50-65`；`PlatformProviderConfigServiceImpl.getApiKey:71-88` | 记账**只记平台级**（D5 记账对象=平台 api-key）；Agent 级兜底/yml 兜底降级为 provider 粒度 |
| `PlatformApiKeyPort`（system 域端口）只返回 `Optional<String>`，无 credentialId | `system/port/PlatformApiKeyPort.java`：`Optional<String> resolveApiKey(String providerKey)` | 要采 credentialId，需扩展端口/解析器返回 `{apiKey, credentialId}`（port 在 system、实现在 agent，方向不破） |
| `CredentialVaultService.getActivePlatformApiKey` 返回 `CredentialVault` 实体（**含 id**）；`getActivePlatformApiKeySecret` 的快照**丢 id** | `CredentialVaultService.java:33/48` | 采 credentialId 需走**实体路径**，不能走只读快照路径 |
| `llm_provider_model` 无单价列；能力/上限列模型标准化在 `V166` 加 | `LlmProviderModel.java:23-55`；`design/HelloAI LLM Provider 模型标准化设计（2026-12-10）.md` §1.3 | D6 在本设计的迁移加 `input_price/output_price`；与 V166 解耦（见 §1.4 迁移批次口径） |
| 模型名在执行事实源上**无字符串可用**；装配层有 `Agent` 实体 + 解析出的 `ChatModel` | `AgentContext.java:77`（`ChatModel chatModel`，非 name String）；`Agent.java:62`（`modelType` 为 `provider:model` 复合，如 `moonshot:kimi-k3`）；`AgentChatModelResolver.resolve:39-52`（provider 解析 + apiKey 解析后 buildChatModel） | 记模型名需在**装配层/close 层解析 `agent.modelType` 的 `:model` 段**或回落 `llm_provider_model.modelName`；执行层（`RuntimeTurnExecutor`）只有 `ctx`，模型名需穿进记账户 |
| 最高迁移 V165；本批后续号 V166 起 | `helloai-start/.../db/migration/`（`V165__assistant_conversation_search_index.sql`） | 额度记账迁移号**取届时系统实际最大号+1**（原拟 `V168`：`V167` 归 `GT-14`、2026-12-13 定号；**2026-12-14 GT-14 复核占 `V167`+`V168` 连续号，`V168` 释放给额度记账的号作废；同日用户裁定「按实际号取、不预留」，原 `≥V169` 表述作废**；与模型标准化 token 列 V166 分属两批，见 §1.4） |
| 「迁移号按变更批次分配、并入当前未发布 V 号、禁『改字段就开新号』」铁律 | `V153__execution_progress_and_attachment_scan.sql`（同批次两处 schema 并入一 V 的先例） | §1.4 明确本批合并口径，与 V153 对齐 |

### 0.3 约束与既定口径（D5~D8）

1. **D5 ✅ 记账对象 = 平台 api-key**：按**平台级 credential** 记账（不按 Agent、不引入虚拟 Key）。`agent_execution_record` 必须能反查「本次执行用的是哪把平台 key/credential」。**yml 兜底（无 credential 行）** 降级为 **provider 粒度**记账。
2. **D6 ✅ 单价来源 = 仅在 `llm_provider_model` 加 `input_price/output_price`**（每百万 token 元），手工填写；**不引入全局价格表**。
3. **D7 ✅ 预算/限流语义 = 仅记账与展示**：无硬拦截，对齐 `G-026`「只读不改派单」。
4. **D8 ✅ 明细落点 = 扩展既有事实源**：`agent_execution_record` 增 `model/provider/cost/credential_id` 列；`agent_completed` payload 补 `model`。**聚合只按「平台 api-key（或 provider）× 模型」日维度**（不做按 Agent 聚合、不做单次调用请求明细物化）。
5. **Non-goals**：不做请求级明细表；不做自动价目同步；不做预算告警/熔断；不在记账链路里统一全局 `BizException` 状态码口径；复用 `G-026` 的展示入口而非新造管理菜单（见 §1.5，展示形态另议）。

## §1 总体方案

```text
装配层 buildChatModel（AgentChatModelResolver.resolve）
  └─ 解析 provider + apiKey + credentialId                          ← D5：采「哪把 key」
       ├─ 平台级 credential 命中 → credentialId 记录
       └─ yml 兜底 / Agent 级兜底  → credentialId = null（按 provider 记账）
  └─ 模型名（agent.modelType 的 :model 段 或 llm_provider_model.modelName）   ← D8：记 model
        │
执行层 RuntimeTurnExecutor
  └─ AGENT_COMPLETED safeMap 补 model（:207-217）                    ← D8：payload 补 model
  └─ close（markSuccess/markFailed/markTimeout，:84/111/392-397）
       └─ 单价 input_price/output_price ← llm_provider_model（D6）
       └─ cost = f(input/output tokens, price)                       ← 写入 agent_execution_record
              （输入侧债 cacheWrite、输出侧债 reasoning；cacheRead 先不计，见 §1.2）
        │
日维度聚合视图
  └─ GROUP BY (provider / credential_id, model) + 日段
       输入 token / 输出 token / 成本 三聚合                          ← D8 聚合口径
```

### 1.1 记账户载体：`agent_execution_record` 加四列（D5+D8）

迁移 `V{n}`（`n` = 届时 `db/migration/` 最大号+1；原拟 `V168`，2026-12-14 让给 `GT-14` 收口；`≥V169` 的预留同日作废，取号一律按落地时实测）给 `agent_execution_record` 加四列（命名对齐「xxx_id / xxx_time」规范）：

| 列 | 类型 | 说明 |
|---|---|---|
| `model` | `VARCHAR(128) NULL` | 本次执行用的模型名（`llm_provider_model.modelName`；`agent.modelType` 的 `:model` 段兜底）；NULL = 未知模型的 yml 兜底 |
| `provider` | `VARCHAR(64) NULL` | provider code（deepseek/moonshot/Minimax/dashscope…） |
| `credential_id` | `BIGINT NULL` | **平台级 credential 行的 id**（D5 反查载体）；NULL = yml 兜底 / Agent 级兜底 ⇒ 聚合按 provider |
| `cost` | `NUMERIC(16,6) NULL` | 本次执行成本（元，`NUMERIC` 防浮点误差）；NULL = 单价未配置或无法计算 |

- **只加列、可回滚 DROP**，不动既有行；历史行的四列全 NULL（「单价路径启用前的执行不追溯」）。
- 实体 `AgentExecutionRecord` 加对应可空字段，不破坏既有 INSERT（对齐 V112 后 capabilities 的 fail-fast 哲学，加列须显式写，不依赖 DB 默认）。
- 每日聚合：管理端读 `agent_execution_record` 当日 `(provider, credential_id, model)` 分组，聚合 `cost`/输入/输出 token；**不新建物化表**（D8「不做单次明细物化」，当日量级直接查）。

### 1.2 成本口径（D6 + D8 分子就位）

`agent_completed` payload 已有 `inputTokens/outputTokens/cacheReadTokens/cacheWriteTokens/reasoningTokens`（`RuntimeTurnExecutor` :207-217），分子齐备。最简口径（P1 不引入缓存折扣，价目来源 `input_price/output_price`）：

```
cost = (inputTokens + cacheWriteTokens) / 1_000_000 × input_price
     + (outputTokens + reasoningTokens) / 1_000_000 × output_price
```

- **cacheWriteTokens 计入输入侧**（缓存写入按输入价）、**reasoningTokens 计入输出侧**（思维链按输出价）。
- **cacheReadTokens（缓存命中）P1 不计**——命中价目占比低、避免为它另立折扣列（Non-goal ③）；若后续发现占比显著，再于 `llm_provider_model` 加 `cache_read_price` 折扣列，不预置。
- **cost 计算摆在 close 方法（`markSuccess/markFailed/markTimeout`）**：此时 `agent_completed` 的 usage 分量已产出，单价按 `model` 查 `llm_provider_model`（一条 `input_price/output_price`）；单价为 NULL/0 或 model 无法归类 ⇒ `cost` 写 NULL，不拦截执行。
- **单测锚点**：`AgentExecutionRecordCostProfileTest`（既有成本画像测试，spy + `ReflectionTestUtils` 模式，`averageRecentSuccessTokens` NULL-on-no-sample）——AC 聚合测试复刻该模式。

### 1.3 写点落位（两处，D8）

1. **`agent_completed` payload**（事件侧）：`RuntimeTurnExecutor.java:207-217` 的 `safeMap` 补 `"model", resolveModelName(ctx)`。为不破坏执行层「只执行、不查业务数据」纪律，模型名在**装配层解析**后随上下文携带（字段加到 `AgentContext`，与 `chatModel` 同源），此处只读不回填。
2. **`agent_execution_record` 关闭**（台账侧）：`AgentExecutionRecordServiceImpl.markSuccess/markFailed/markTimeout`（:84/111，`closeExternalAttempt` :392-397 三派发）加 `model/provider/credentialId/cost` 参数，CAS `eq(status,RUNNING)` 不变。**语义：明细随执行终态一并落库**，不存在单独的对账表。

### 1.4 迁移批次口径（对齐铁律，与 V153 先例一致）

- **模型标准化**（token 上限 `context_window_tokens/max_output_tokens`）→ **V166**（该功能自己的迁移，§`model 标准化设计` §1.3）。
- **额度记账**（`input_price/output_price` + `agent_execution_record` 四列）→ **迁移号取届时系统实际最大号+1**（原拟 `V168`，2026-12-14 释放给 `GT-14` task_status 收口；`≥V169` 预留同日作废；落地时以 `db/migration/` 实测最大号为准），同批两处 schema **并入一个迁移**（对齐 `V153__...`「同批次并入当前未发布 V 号」前例），**不开两个号**。
- 模型标准化/额度记账分属两批 ⇒ V166 与额度记账号两号；同批内不再拆号。这在每个迁移头注释写明批次归属。**`V167`+`V168` 归 `GT-14`**（`V167` = `project` / `workspace` / `workspace_lease` 三表；`V168` = task_status 收口，2026-12-14 复核改置）：Flyway `out-of-order` 默认 `false` 且本仓 `validate-on-migrate: false`，若先落更大号再补小号会被静默忽略——故额度记账号必须取当时最大号+1，绝不写死。

### 1.5 展示（复用 `G-026` 入口，形态另议）

- 记账户**读面**挂 `G-026` 已建的「LLM 额度」悬浮入口（只读控件）或管理端 Provider 详情页：日粒度 `(provider/api-key, model)` 表 + 单日/近 30 天成本柱。
- **不做**单独的「账单管理」菜单；页面形态（是否在新页面还是详情页内嵌）为次要口径，`AC-x` 落计划时按「user 视角 vs 日志视角」（既有 `b2b` 监控设计原则）取舍。

### 1.6 测试与验收要点

- **单测**：成本口径（输入/输出/cacheWrite/reasoning 归位、cacheRead 不计）、cost NULL 分支（单价缺失 / model 无法归类）、聚合（按 credential_id 分组 / yml 兜底按 provider 分组）、CAS 不变量保持。
- **真机清单**（deepseek 打头）：配置 deepseek 两把平台 key + 模型 `input_price/output_price` → 触发一次执行 → `agent_execution_record` 该行 `model/provider/cost/credential_id` 已填 → 日聚合正确归到该 key×模型 → 切换启用 key 后新执行归到新 key；yml 兜底（无 credential 行）按 provider 聚合。
- **并发/一致性**：close 阶段 CAS `eq(status,RUNNING)` 保持；记账写在执行终态事务内，失败随整体回滚（不产生「执行成功、记账缺半」）。

## §2 现状与代码事实（补充锚点）

- 差距表 `G-026` / `G-062` 行：`doc/HelloAI 实现差距表.md:190`、`G-062`。
- 单价列归属：`design/HelloAI LLM Provider 模型标准化设计（2026-12-10）.md`（token 列 V166，本设计消费 `input_price/output_price`）。
- 凭证实体路径：`CredentialVaultService.getActivePlatformApiKey`（:33，返回实体含 id）；`AgentLlmCredentialResolver.resolveApiKey`（:50-65，平台级→Agent 级→null）。

## §3 引用材料

- `design/HelloAI LLM Provider 模型标准化设计（2026-12-10）.md`
- `doc/HelloAI 实现差距表.md`（`G-026` / `G-062`）
- 「文档体系分类与治理规则」`doc/文档体系分类与治理规则.md`