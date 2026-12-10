# HelloAI LLM Provider 接入标准化的 LiteLLM 借鉴调研（2026-12-10）

> **状态：Analysis**
> 最后更新：2026-12-10
> 关键词：provider 接入、模型发现、声明式目录、API Key、OpenAI/Anthropic 兼容、per-key 额度统计
> 参考源码：`E:/workspace/litellm-main`（已下载，Python，2026-12-10 时点阅读）
> 目的：为「按标准 OpenAI/Anthropic 两种协议对接任意 provider，而非固定 N 个」提供基于真实源码的借鉴对照；并**据同一参考源码**为「per-key 额度统计」（用户 2026-12-10 追加要求）提供借鉴。

## 1. 背景与目标

HelloAI 目前 provider 接入并非「硬编码 4 个」——运行期已按 `protocol_type` 分发
（`LlmProviderChatClientFactoryRegistry` 只留 OPENAI_COMPATIBLE / ANTHROPIC_COMPATIBLE 两个工厂，
deepseek 也走 OpenAI 兼容路径）。真正的问题是三个**目录/验证/发现**层面的缺口：

- **G1 无 `/v1/models` 模型发现**：模型必须手工录入 `llm_provider_model`，否则 agent 下拉不可选。
- **G2 目录驱动式硬编码**：前端 `providerCatalog.ts` 与 Java `FALLBACK_MODELS`、`application.yml`
  四处互相关联，需「四方一致」守卫，任一漏改即 404。
- **G3 仅 chat-completion 验证**：`LlmProviderKeyVerifyServiceImpl` 用 `max_tokens=1` + "ping"
  探测，不校验模型清单、不预取可用模型。

LiteLLM 的 `openai_like/` 目录正是解决「任意 OpenAI/Anthropic 兼容 provider 可开箱即用」的
成熟实现，本文抽取其可移植的设计/代码思路。

## 2. LiteLLM 关键可借鉴点（path:line 证据）

### 2.1 声明式目录 providers.json + 单例加载器（对治 G2）

`litellm/llms/openai_like/providers.json`：纯 JSON 描述每个"类 OpenAI" provider。
条目字段（`providers.json` 通篇结构）：
- `base_url`：默认端点（`providers.json:3` 等）。
- `api_key_env` / `api_base_env`：密钥 / 端点的环境变量名，可复数（`providers.json:295-297`）。
- `base_class`：`openai_gpt` 或省略（`providers.json:6`）。
- `param_mappings`：请求参名映射，如 `max_completion_tokens → max_tokens`（`providers.json:7-9`）。
- `constraints`：参数约束，如 `temperature_max: 1.99`（`providers.json:251`）。
- `supported_endpoints`：能力矩阵，如 `["/v1/chat/completions","/v1/responses"]`（`providers.json:212`）。
- `special_handling` / `model_special_handling` / `provider_info`：协议特判与能力声明
  （`providers.json:290-341`）。

加载器 `json_loader.py`：
- `JSONProviderRegistry` 进程内**只加载一次**（`json_loader.py:152-230`，`_loaded` 标志 `json_loader.py:156-160`）。
- 每条目用 pydantic `SimpleProviderConfig` 校验并归一化（`json_loader.py:50-141`）。
- 对外查询：`get(slug)`、`exists(slug)`、`get_by_base_url`、`list_providers`、
  `supports_responses_api`、`serves_endpoint`（`json_loader.py:183-226`）。

> 借鉴口径：把「provider 的默认端点 + 协议 + 能力 + 别名」抽到一处声明式数据 + 单例注册表，
> 消费方只 `get(slug)` 查，不再各自维护硬编码表。这与 HelloAI 现有 `llm_provider` 表的
> 「新增 provider 仅需插一行」（`LlmProviderCatalogServiceImpl` 注释）方向一致，但 LiteLLM 把
> **能力矩阵**也归进目录，值得吸收。

### 2.2 动态生成 config 类（对治「每 provider 写一个 Java 工厂」的心智负担）

`dynamic_config.py:205` `create_config_class(provider)`：从条目选择基类
（`OpenAIGPTConfig` vs `OpenAILikeChatConfig`），在闭包里**动态生成**该 provider 的转换类，
按 `param_mappings` / `constraints` / `unsupported_params` 定制参数行为
（`dynamic_config.py:362-421`）；Responses 类按 slug 缓存（`dynamic_config.py:449-456,458`）。

> 借鉴口径：Java 侧不必为每个 provider 新建专用 Factory 类——现有 `LlmProviderChatClientFactoryRegistry`
> 已按协议两分。LiteLLM 的启示是把「参数特判」从工厂代码下沉到**目录条目数据**，工厂只按
> `protocol_type` 取目录配置即可。

### 2.3 `/v1/models` 模型发现 + token 归一化（对治 G1——本项目最主要缺口的直接参考）

`model_info.py` 是 HelloAI 最缺 P1 的**唯一直接参照实现**：

- **发现范围白名单**：只有 `{"hosted_vllm","openai","text-completion-openai","openai_like"}`
  参与发现（`model_info.py:19`）。→ HelloAI 应对应「仅 OPENAI_COMPATIBLE 协议做 `/v1/models`；
  ANTHROPIC_COMPATIBLE 无此端点，维持目录/手工」。
- **端点拼装**：`add_path_to_api_base(api_base, "/v1/models")`（`model_info.py:154`）。
- **响应解析 + token 上限归一化**：`_ModelCard`（`model_info.py:34-41`）读取
  `id / max_model_len / context_length / max_input_tokens / max_output_tokens`；
  `token_limits()`（`model_info.py:43-57`）归一到 `{max_tokens, max_input_tokens, max_output_tokens}`
  ——并用 `min(input_limit, context)` 夹紧防越界（`model_info.py:52-53`）。
  列表 `_ModelList` 仅收 `data` 数组（`model_info.py:60-63`）。
- **缓存 + 并发去重**：`MODEL_INFO_REFRESH_SECONDS=300`（5 分钟 TTL，`model_info.py:17`）；
  并发经 per-`(loop,key)` 锁 + 缓存双重检查（`model_info.py:88-89,136-142`）；缓存 key 是
  `url + 排序后 headers` 的 sha256（`model_info.py:130-132`）。
- **超时与失败语义**：`_DISCOVERY_TIMEOUT = 5.0s`（`model_info.py:21`）；
  `max_response_bytes = 2MB`（`model_info.py:108`）；解析/网络失败**降级不中断**
  ——`"optional upstream metadata must not interrupt proxy refresh"`（`model_info.py:112`），
  缓存置 null 60s 短 TTL 后重试（`model_info.py:114`）。
- **入口**：`get_openai_compatible_model_info(model, api_base, headers, client, cache)`
  （`model_info.py:145-160`），返回该 model 的 token 上限映射。

> 借鉴口径（P1 最小闭环可直接复刻）：GET `{baseUrl}/v1/models` → 读 `data[].id` → 归一化 token
> 上限 → 300s 缓存 → 失败降级（不阻塞设置页）→ 落 `llm_provider_model`。超时 5s / body 上限 2MB
> 均照搬。

## 2.4 Per-Key 额度统计（本次用户要求的第二部分；同样来自 LiteLLM 源码）

> 用户口径：**「如果这个参考的项目代码中，也含有 api-key 的额度统计功能，也参考借鉴一下，完善平台的额度统计的代码」**。
> LiteLLM 恰好有——它的核心产品就是这个「虚拟 Key 的用量/额度/预算」体系。下面据实读 `E:/workspace/litellm-main` 源码。

**先厘清一个关键区别（否则会做错方向）**：

| | 现状 `G-026` 的 `llm_balance_snapshot` | LiteLLM 的虚拟 Key spend |
|---|---|---|
| 统计对象 | **外部供应商账户余额**（DeepSeek 剩多少钱 / MiniMax 剩多少%） | **平台内部每个 API Key 花了多少钱** |
| 数据来源 | 主动抓供应商 `/balance` 接口 | 每次调用返回的 usage × 单价，在**调用侧累加** |
| 回答的问题 | 「我充给 DeepSeek 的钱还剩多少」 | 「我这个 key / 我这个 Agent 已花了多少、还差多少到预算」 |

`llm_balance_snapshot`（`V129`）回答的是前者，**不回答后者**。用户要「完善额度统计」，核心是补上后者：**谁（哪个 key / 哪个 Agent）花了多少钱**。这与 LiteLLM `LiteLLM_VerificationToken.spend` 体系是同一件事，可整体借鉴。

### 2.4.1 LiteLLM 的三层 spend 架构（path:line 证据）

**① 权威累计字段在 per-key 行上（DB 为准）** — `litellm/models/verification_token.py`：

- `spend: float = 0.0` / `total_spend: float = 0.0`（`verification_token.py:21-22`）——本周期花费 / 累计总花费。
- `max_budget: float | None`（`verification_token.py:23`）——该 key 的额度上限（超了就拒）。
- `budget_duration` / `budget_reset_at`（`verification_token.py:37-38`）——**滚动预算窗口**（如 `1d` / `7d`）与下次重置时刻，实现「日/周/月额度」而非仅累计。
- `model_spend: dict` / `model_max_budget: dict`（`verification_token.py:44-45`）——**按模型拆**的消耗与预算（「这个 key 在 gpt-4o 上花了多少」）。
- `tpm_limit` / `rpm_limit` / `tpd_limit`（`verification_token.py:33-35`）——tokens-per-min / 请求-per-min / tokens-per-day 限流（不是金额，是另一个正交维度，HelloAI 可不做）。

**② Redis/memory 计数器做跨实例原子累加 + 鉴权时快读** — `litellm/proxy/proxy_server.py`：

- `increment_spend_counters(token, team_id, user_id, response_cost, ...)`（`proxy_server.py:3949-4028`）：在**每次调用完成后**把 `response_cost` 原子累加到 `spend_counter_store`（有 Redis 用 Redis 跨 pod，否则落本 worker 内存）——**在 cost 回调里 `await`（非 `create_task`），保证下一次请求的鉴权读到的计数已包含上一次的花费**（`proxy_server.py:3976-3979` 注释）。
- `get_current_spend(...)`（`proxy_server.py:3684-3774`）：鉴权/预算检查时**先读 Redis** 的跨 pod 计数，找不到再逐级回落：Redis → 内存 → **从 DB 的 per-key `spend` 重新播种** → 调用方兜底 (`proxy_server.py:3684-3774`)。
- `_repair_stale_spend_counter`（`proxy_server.py:3777-3803`）：对**过期计数器做单调修复**——取 DB spend 与内存计数的最大值，防止「计数落后于真实花费」导致超额放行。

**③ detail 明细表做可重放的事实源** — `litellm/models/spend_logs.py` `LiteLLM_SpendLogs`（`spend_logs.py:16-38`）：每次调用一条 append 记录——`request_id / api_key / model / api_base / call_type / spend / total_tokens / prompt_tokens / completion_tokens / startTime / endTime / user / cache_hit / metadata`。这是「谁花钱花了多少」的**可重放明细**，per-key 的 `spend` 是它的聚合。

**④ 成本计算 = usage × 单价** — `litellm/cost/entry.py` `get_response_cost_from_hidden_params` 与 `litellm/cost/` 的 `calculator.py` / `finalization.py`：按 model + usage 查单价算开销，LiteLLM 的单价表在 `model_prices_and_context_window.json`。

> **架构要点（可迁移的最小模型）**：per-key 行存权威 `spend`（+ 可选的滚动窗口）；运行时用 Redis 计数器做跨实例原子累加、鉴权快读；`detail 明细表` 做事实源；「成本」由 usage 与单价在写入点算一次，之后只累加不重算。

### 2.4.2 借鉴口径（对照 HelloAI 现状）

| LiteLLM | HelloAI 现状（改前） | 缺口 |
|---|---|---|
| per-key `spend/total_spend/max_budget` | `credential_vault` 只有凭据，无累计花费；`agent_execution_record.token_usage` 只有 token 总数 | 无「谁花了多少钱」 |
| `budget_duration/budget_reset_at` 滚动窗口 | 无预算概念 | 无日/周/月额度 |
| `model_spend` 按模型拆 | `agent_execution_record` **无 model 列**、`agent_completed` payload 也无 `model` | 无法按模型拆 |
| Redis `spend_counter_store` 原子累加 + 快读 | 无 | 跨实例累加需 Redisson |
| `LiteLLM_SpendLogs` detail 表 | 只有 `agent_event.agent_completed` 的 usage payload（带 `inputTokens/outputTokens/cacheRead/cacheWrite/reasoning/latency` 五分量，`RuntimeTurnExecutor` 已落，见 §REF-8.8） | 无独立 spend 明细、无单价、无 model |
| 成本=usage×单价 + 全局价格表 | `llm_provider_model` **无 input/output 单价列** | 无价格来源 |

**HelloAI 缺的是一个「调用点能同时拿到 usage + model + provider」的记账口子**。运行时 `RuntimeTurnExecutor` 已在 `AGENT_COMPLETED` 落五分量 usage（`RuntimeTurnExecutor` §8，REF-8.8），但：`agent_execution_record` 无 `model`/`provider` 列、`agent_completed` payload 也无 `model` ⇒ 即便想按 key 记账，也没法把一次消费归到「哪家 provider 的哪个模型」。

---

## 3. HelloAI 现状与缺口逐一对照

| 维度 | LiteLLM | HelloAI 现状 | 缺口 |
|---|---|---|---|
| provider 能力描述 | `providers.json`（端点/协议/能力矩阵/别名） | `llm_provider` 表 + `providerCatalog.ts`（缺能力矩阵字段） | G2 |
| 模型发现 | `/v1/models` + 300s 缓存 + token 归一化 | 只有 `llm_provider_model` 手工录入；无发现 | **G1（核心）** |
| 密钥验证 | chat-completion +（可带 `/models` 预检） | 仅 `max_tokens=1` + "ping" | G3 |
| 参数特判 | 目录条目 `param_mappings`/`constraints`，动态生成 config | 工厂分协议，deepseek 特判 | G2 |
| 新 provider 接入 | 目录加一行，无需写代码 | `llm_provider` 插一行即可用（协议两分已具备） | 基础已好 |
| per-key spend/budget | `LiteLLM_VerificationToken.spend/total_spend/max_budget` + 滚动窗口 | `llm_balance_snapshot` 只有**外部账户余额**；`agent_execution_record.token_usage` 只有 token | **G4（无 per-key/按 Agent 花费记账）** |
| 花费明细 | `LiteLLM_SpendLogs`（request/model/call_type/spend/tokens） | `agent_completed` 已落五分量 usage，但**无 model/provider、无单价** | **G5（明细不可按 key/model 归账、无成本）** |
| 跨实例原子累加 | Redis `spend_counter_store` + `get_current_spend` / `_repair_stale_spend_counter` | 无（Redisson 已有，未用于计数） | G6 |

**结论**：HelloAI 的「协议两分 + DB 表驱动」骨架已经到位，症结集中在**模型发现缺失**（G1）
和**目录多份硬编码未收敛**（G2）。G1 有 LiteLLM `model_info.py` 直接可搬；G2 有
`json_loader.py` 的「声明式单例注册表」可对齐。
**本次追加的**：用户要求完善「额度统计」，对应 **G4/G5，乃至 G6**——即把「外部账户余额」这一层，
补上「平台内部按 key / 按 Agent 的实际花费记账」。G4（per-key 花费口径 + 记账点）是主体，
G5（明细带 model/单价）是它的数据底座，G6（跨实例计数）在 HelloAI 多实例部署下才需要。

## 4. 借鉴落地映射（建议先后顺序 P1→P2→P3）

> 以下三档是**基于技术依赖的粗粒度能力先后建议**，非承诺性排期、非分期标签、不附逐项状态或完成度。
> 正式任务拆解、编号、验收与排期由后续 `plan/` 决定；技术边界由 `design/` 收敛；D1–D8 待用户确认后再立项。

### P1 模型发现（直接复刻 `model_info.py`）
- 新增 `LlmProviderModelDiscoveryService`（core/agent 域）：
  - `GET {baseUrl}/v1/models`（仅 OPENAI_COMPATIBLE，白名单对齐 `model_info.py:19`）。
  - 解析 `data[].id`，可选把 `max_output_tokens / context_length` 归一化落库。
  - 300s 内存/缓存 TTL + 失败降级（不阻塞设置页），超时 5s、body 上限 2MB。
- 新增端点 `POST /api/admin/llm/provider/{id}/discoverModels`（前端「发现模型」按钮）。
- 复用已有 `AdminLlmProviderController.addModelByProviderId/{id}` 落库。

### P2 目录声明化（对齐 `json_loader.py` + `providers.json`）
- 后端维护一份声明式目录（`helloai-start/src/main/resources/provider-preset.json`），
  字段对齐 LiteLLM：`base_url / default_model / protocol_type / api_key_url / catalog_id`。
- `ProviderPickerDialog.vue` 改由后端 `/api/admin/llm/provider/preset` 提供，删除前端
  `providerCatalog.ts`；删 Java `FALLBACK_MODELS` 与 `deepseek` 特判（目录条目承载默认模型）。

### P3 UI 协议优先
- 选择协议（OPENAI/ANTHROPIC）→ 填 baseUrl + key → 点「发现模型」走 P1 → 勾选导入 → 选默认。
- LiteLLM「勾选导入」无直接对应（它是全量代理）；HelloAI 由用户勾选更贴合「agent 下拉选项干净」。

## 5. 决策点（D1–D8 已由用户 2026-12-10 确认，记入此处以备 design/plan 引用）

**接入标准化部分**：

- **D1 ✅ 模型发现落库口径：勾选后再入库**（未选全量入库）。发现到的候选模型仅展示，用户勾选后才落 `llm_provider_model`。
- **D2 ✅ 模型发现范围：token 上限归一化一并带进来**。除 `data[].id` 外，同时读 `max_output_tokens / context_length` 等归一化落库（`llm_provider_model` 增 token 上限列），方便后续扩展。
- **D3 ✅ 目录声明化是否并入：不并入、分步走**。先完成模型发现（P1）并经真机验证后，再做目录声明化（P2/P3）。
- **D4 ✅ 外部网关：不做、不介入主链路**。LiteLLM Python 网关仅保留为跨 provider 聚合诉求的旁路注入，当前不实现。

**额度统计部分（本次用户要求的第二部分）**：

- **D5 ✅ 记账对象口径：按平台 api-key 记账**（不按 Agent，也不引入 LiteLLM 虚拟 Key 概念）。HelloAI 平台级凭证按 provider 存于 `credential_vault`，执行链经 `AgentLlmCredentialResolver` 解析（`AgentLlmCredentialResolver.java:50-65`），一次调用总能归到「provider + 平台 key」。记账/聚合维度定为**平台 api-key**，把用到的 provider 作为归因字段带上。`agent_execution_record` 需要能反查到「本次用的是哪把平台 key/credential」。
- **D6 ✅ 单价来源：选 a**——仅在 `llm_provider_model` 加 `input_price/output_price`（每百万 token 元），手工填写，与新 provider 注册同一表单，不引入全局价格表（对齐「模型自定义注册、价格随模型录入」）。
- **D7 ✅ 预算/限流语义：仅记账与展示**（无硬拦截）。对齐现状 G-026「只读不改派单」，超预算拒绝调用（硬闸门）另立项。
- **D8 ✅ 明细落点：扩展既有事实源**，不新建 spend 明细表。`agent_execution_record` 增 `model/provider/cost` 列 + `agent_completed` payload 补 model，**聚合只按「平台 api-key（或 provider）× 模型」日维度**——用户明确**不做按 Agent 聚合、不做单次调用请求明细**（不对齐 `LiteLLM_SpendLogs` 逐请求明细表）。

## 6. 未验证 / 待真机项

- `/v1/models` 响应字段在各真实 provider（尤其 ANTHROPIC）的差异未实测——P1 落地后需逐个 provider
  真机联调。
- LiteLLM `model_prices_and_context_window.json` / `provider_endpoints_support.json` 是全局能力矩阵，
  HelloAI 是否需要等价物权衡后再定（可能过度设计，P1 暂不做）。
- **额度统计侧**：`AgentChatClientServiceImpl.buildChatModel` → 各 Factory → `RuntimeTurnExecutor` 的
  usage 全链是否在每个 provider（尤其 ANTHROPIC 兼容）都可靠返回 `totalTokens` 未逐家实测——若某家
  usage 缺失或 model 解析不到，账会记不上，需在 P1 落地时结合真机一起验。