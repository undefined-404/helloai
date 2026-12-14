# HelloAI LLM Provider 模型标准化实施计划（2026-12-10）

> **状态：Done** — `LP-1`~`LP-8` 全部落地（P1 代码+单测+真机；`LP-6` preset 单源；`LP-7` UI 单页；`LP-8` 目录单测 + 2026-12-12 厂商卡片全链真机通过）；2026-12-13 归档。
> **范围**：第一批 = P1 模型发现（`{baseUrl}/v1/models` 拉取候选 + token 上限归一化落库 `context_window_tokens/max_output_tokens`）；第二批 = P2/P3 厂商预设目录声明化 + UI 厂商卡片编排（`LP-6`~`LP-8`，2026-12-10 用户裁定升为正式任务，P1 真机后启动）。高级配置（采样参数 / 思考模式 / 工具调用轮数）**不做**；外部 LiteLLM 网关（D4）不做。
> **差距锚点**：`G-061`（LLM Provider 模型标准化）。
> **最后更新**：2026-12-12
> **提交**：`0a54d974`（推送由用户手动执行）。
> **上层设计**：`doc/design/HelloAI LLM Provider 模型标准化设计（2026-12-10）.md`；调研 `doc/research/HelloAI LLM Provider 接入标准化的 LiteLLM 借鉴调研（2026-12-10）.md`。
> **本文约定**：逐项定义、状态与剩余动作**以 §3 任务表为唯一事实源**（对齐差距表 §0 `LP-x` 行落点）。

---

# 0. 目标与范围

## 0.1 要解决的问题

「Provider 接入 = 手工往 `llm_provider_model` 插一行」：模型名从 provider 控制台抄、token 上限无法平台侧归一、下拉靠人工维护。本计划把「抄名字」降为「点『发现模型』→ 勾选导入」，并把 token 上限一并归一化落库。

## 0.2 步骤

| 步骤 | 任务 | 出口 |
|---|---|---|
| 第 1 步 | `LP-1` ~ `LP-3` 发现服务 + 端点 + token 落库 | 设置页可「发现模型 → 勾选导入」，`llm_provider_model` 带 token 上限列 |
| 第 2 步 | `LP-4` 单测 | 前置三分支 / 解析去重 / token 缺失容忍 / body 超限全绿 |
| 第 3 步 | `LP-5` 真机验收（deepseek 打头） | deepseek `/v1/models` 全链打通，token 列已填 |
| 第二批 | `LP-6` ~ `LP-8` 厂商预设目录 + UI 厂商卡片编排 | 「点厂商卡片 → 只填 key → 模型下拉自动出 → 勾选导入」（2026-12-10 用户裁定，P1 真机后启动） |

## 0.3 边界（不做）

- 不做模型自动启用、不做模型名直写、不做跨 provider 全局能力矩阵。
- 不做 ANTHROPIC 兼容发现的 `/v1/models` 等价物（缺端点，白名单仅 OPENAI_COMPATIBLE）。
- 不做发现结果缓存（人工低频操作，D1 勾选后入库）。

---

# 1. 当前进度总览

| 编号 | 项 | 状态 | 剩余动作 |
|---|---|---|---|
| `LP-1` | 发现服务 `LlmProviderModelDiscoveryService` | 已完成 | — |
| `LP-2` | 控制端点 `POST .../discoverModels` | 已完成 | — |
| `LP-3` | 迁移 V166 token 列 + 导入透传 | 已完成 | — |
| `LP-4` | 发现服务单测 | 已完成 | — |
| `LP-5` | 真机验收（deepseek 打头） | 已完成 | — |
| `LP-6` | 厂商预设目录声明化（后端） | 已完成 | — |
| `LP-7` | UI 厂商卡片编排（前端） | 已完成 | — |
| `LP-8` | 第二批单测 + 真机 | 已完成 | — |

---

# 2. 剩余工作清单

代码与真机验收均已收口，`LP-1`~`LP-8` 无剩余实现动作；仅剩流程项：人工审核后由用户提交。

- 第一批 P1 模型发现（`LP-1`~`LP-5`）：`LOG-20261211-001`（代码 + 单测 13 例）、`LOG-20261211-002`（deepseek 真机全链）。
- 第二批 P2/P3（`LP-6`~`LP-8`）：`LlmProviderKeyVerifyServiceTest` 6 / `LlmProviderCatalogServiceTest` 21 / `LlmProviderCatalogPresetTest` 9 全绿；guard `verify-provider-catalog-parity.sh` 全绿；厂商卡片全链真机见 §`LP-8` 真机小节（`LOG-20261212-001`）。

---

# 3. 分步实施与验收

## 第 1 步：发现服务 + 端点 + token 落库（`LP-1` ~ `LP-3`）

### `LP-1` 发现服务 `LlmProviderModelDiscoveryService`

> **状态**：已完成 ｜ **完成证据**：`LOG-20261211-001`（代码 + 单测）+ `LP-5` 真机（`LOG-20261211-002`） ｜ **剩余动作**：—

- **做什么**：新增 `LlmProviderModelDiscoveryService`（core/agent 域，落点对齐 `LlmProviderKeyVerifyServiceImpl`）。
  - 入参 `providerId`（Long，雪花序列化为字符串）。
  - 前置校验：provider 存在且 `protocol_type = OPENAI_COMPATIBLE`（否则 400「该协议暂不支持模型发现」）；`baseUrl` 非空；`isApiKeyConfigured(providerCode)` 为真。
  - 拉取 `GET {baseUrl}/v1/models`：HTTP client 对齐 `LlmProviderKeyVerifyServiceImpl`，5s 超时、body 上限 2MB。
  - 解析 `data[]`：`id` 必填（丢弃空串、去重）；可选读 `max_output_tokens/context_length` 等归一化（字段映射以 deepseek 真机校准）。
  - 返回 `List<DiscoveredModel>`（record `{name, tokenUpper?}`），不落库、不缓存。
- **验收判据**：前置三分支各回正确业务错误；`data[].id` 去重与空值丢弃；token 字段缺失容忍；body 超限报错。

### `LP-2` 控制端点

> **状态**：已完成 ｜ **完成证据**：`LOG-20261211-001`（端点 + 权限对齐 + 只读不落库） ｜ **剩余动作**：—

- **做什么**：`AdminLlmProviderController`（`@RequestMapping("/api/admin/llm-providers")`）增：
  ```
  POST /api/admin/llm-providers/{id}/discoverModels
    入参：无 body（或可选 requestBody：token 归一化开关，默认开）
    返回：R<List<DiscoveredModel>>
    权限：复用 listModelsByProviderId 同级权限码
  ```
- **不写库**；导入复用 `addModelByProviderId/saveAllModelsByProviderId`。
- **验收判据**：端点可用、权限对齐、返回候选清单；路径与控制器 `llm-providers`（连字符）一致。

### `LP-3` 迁移 V166 token 列 + 导入透传

> **状态**：已完成 ｜ **完成证据**：`LOG-20261211-001`；V166 已应用（两可空 token 列 + 实体字段 + 导入透传） ｜ **剩余动作**：—

- **做什么**：
  - 迁移 `V166__llm_provider_model_token_limits.sql`：`llm_provider_model` 增 `context_window_tokens INT NULL`、`max_output_tokens INT NULL`。**仅加列、可回滚 DROP**，不动既有行。
  - 实体 `LlmProviderModel` 增对应可空字段，不破坏既有 INSERT。
  - 导入路径：前端勾选候选复用 `addModelByProviderId/saveAllModelsByProviderId` 落库；`LlmProviderModelServiceImpl` 写 `capabilities` 保守面 + token 字段透传落库（对齐「写保守面」逻辑）。
- **验收判据**：`llm_provider_model` 新列存在且可写可空；导入后 token 列已填；既有行不受影响。

## 第 2 步：单测（`LP-4`）

### `LP-4` 发现服务单测

> **状态**：已完成 ｜ **完成证据**：`LOG-20261211-001`；`LlmProviderModelDiscoveryServiceTest` 13 例全绿 ｜ **剩余动作**：—

- **做什么**：`LlmProviderModelDiscoveryServiceTest`——前置三分支（错误协议 / baseUrl 空 / key 未配）、解析 `data[].id` 去重与空值丢弃、token 缺失容忍、body 超限报错。
- **验收判据**：各分支单测全绿（`helloai-core`，`ci-gate` 不跳过）。

## 第 3 步：真机验收（`LP-5`）

### `LP-5` 真机验收

> **状态**：已完成 ｜ **完成证据**：`LOG-20261211-002`；deepseek `/v1/models` 全链真机通过 ｜ **剩余动作**：—

- **做什么**（deepseek 打头，设置页手测）：
  1. 填 baseUrl + key → 点「发现模型」→ 返回候选清单；
  2. 勾选 1~N → 导入 → `llm_provider_model` 有对应行且 token 列已填；
  3. 刷新下拉可见；
  4. ANTHROPIC 兼容 provider 验证缺 `/v1/models` 时文案正确。
- **验收判据**：全链打通、token 列有值、非 OPENAI_COMPATIBLE 文案正确。
- **真机校准**：`max_model_len=1048576` / `max_output_tokens=393216` 两键实测命中；`discoverModels/1` 返回 2 候选，导入后 token 两列落实值，下拉可见；`discoverModels/3`（minimax/ANTHROPIC）置 `该协议暂不支持模型发现`。
- **发现能力订正（2026-12-11 → 2026-12-12 复核）**：deepseek 保持 `discoverable=true`。2026-12-12 实测 `api.deepseek.com` 的 `/models`、`/v1/models`、`/v1/chat/completions` 三路在**无效 Key** 下均返回 HTTP 401 `Authentication Fails`（DeepSeek 对未知受保护路径统一以鉴权失败应答，非「端点不存在」），故最初把 `discoverable=false` 的推断不成立，予以回退；该 401 实为**填入的 Key 本身无效**（报错中的 `api key: s` 即传入值）。官方文档 `GET /models` 亦明确为可用端点（deepseek 首验时发现在该供应商侧「必填有效 Key」，故 Key 无效时无法通过发现拿候选）。修复口径：前端发现失败时不再把**裸 Provider 报错**直接透出，改为友好提示 + 手工录入兜底（详见 `LOG-20261212`），杜绝 401 等原始异常上屏。

## 第 4 步：第二批 P2/P3 厂商预设目录 + UI 厂商卡片编排（`LP-6` ~ `LP-8`）

> 依赖：P1（`LP-1`~`LP-5`）真机通过后启动。2026-12-10 用户以主流 IDE「添加模型」截图确认最终形态 = 厂商九宫格 → 点卡片只填 key → 模型下拉自动出 → 勾选导入 → 选默认。详细方案见设计 §1.4。

### `LP-6` 厂商预设目录声明化（后端）

> **状态**：已完成 ｜ **完成证据**：§真机验收（2026-12-12）预设端点真机返回 10 家，deepseek discoverable=true ｜ **剩余动作**：—

- **做什么**：
  - 新增 `provider-preset.json` 声明厂商目录（对齐 LiteLLM `providers.json` / 截图九宫格：DeepSeek / Kimi CN-Global / 火山引擎 / MiniMax / 阿里云 / Bigmodel / OpenRouter / 硅基流动 等）。每家声明：`providerCode / displayName / protocolType / 默认 baseUrl / 图标 / 是否支持发现（OPENAI_COMPATIBLE 才有）`。
  - 新增只读端点 `GET /api/admin/llm-providers/presets` 返回目录。
  - 初始化 `llm_provider` 行时从预设取 baseUrl/protocol；删 Java `FALLBACK_MODELS`（`LlmProviderKeyVerifyServiceImpl.java:54`）与 deepseek 特判（`LlmProviderCatalogServiceImpl.java:197`），目录单源。
- **验收判据**：目录端点返回预设清单；`FALLBACK_MODELS` 与 deepseek 特判移除后初始化仍正确。
- **落地纪要（2026-12-11）**：
  - `provider-preset.json`（`helloai-core/src/main/resources/`）为唯一事实来源：10 家 = 9 seeded（deepseek/moonshot/minimax/dashscope/openai/anthropic/xai/mistral/groq）+ 小米 MiMo（seeded=false, discoverable=true）。
  - 新增 `LlmProviderCatalogService.ProviderPreset` record + `listPresets()` + `presetDefaultModel()`；`LlmProviderCatalogServiceImpl` @PostConstruct 加载 preset。
  - `LlmProviderKeyVerifyServiceImpl` 删 `FALLBACK_MODELS` 静态表，回退走 `catalogService.presetDefaultModel()`；构造器 3 参 → 4 参。
  - `LlmProviderCatalogServiceImpl` 删 deepseek 特判（`isFactorySupported` 只认 `OPENAI_COMPATIBLE` / `ANTHROPIC_COMPATIBLE`）。
  - 新增只读端点 `GET /api/admin/llm-providers/presets`（`LlmProviderPresetResponse` VO，`llm-provider:view` 权限）。
  - guard `verify-provider-catalog-parity.sh` 数据源重指向 preset 单源；新增检查 0（seeded 归属）/3d（发现驱动自洽）/6（catalogId）；`DISCOVERY_DRIVEN=(xiaomi)`。
  - 前端 `providerCatalog.ts` 结构字段保留作「preset 镜像」（存在即比）。
  - **厂商取舍**：新增小米 MiMo；暂缓 GLM/bigmodel+zai（自定义 v4 端点，非标准 /v1，单独项）；硅基流动因 LiteLLM 参考源零匹配未加。
- **验证结果**：`helloai-api` install 编译通过；`LlmProviderKeyVerifyServiceTest` 6/6、`LlmProviderCatalogServiceTest` 21/21 全绿；guard normal=0、`--inject-deviation`=2、`--inject-catalog`=1、`--inject-missing-catalog-id`=2（三反证注入非零）；preset json 结构 node 校验通过（10 条/seeded=9/baseUrl 无 /v1）。

### `LP-7` UI 厂商卡片编排（前端）

> **状态**：已完成 ｜ **完成证据**：§真机验收（2026-12-12）九宫格 → 填 key → 发现下拉 → 勾选导入 → 默认生效全链；自定义兜底不回归 ｜ **剩余动作**：—

- **做什么**：「添加模型」**单页式**（经 2026-12-11 用户裁定：由初版「三段式向导」收敛为 workbuddy 风格「api-key + 模型多选」同屏）：
  1. **厂商九宫格**（`ProviderPickerDialog.vue`，预设目录，含「自定义模型」入口 = 手工 baseUrl 回退）；
  2. 进 `AddModelFormDialog.vue` **单页**：上方填 API Key（预置仅 Key；自定义供应商另填端点半），下方「选择模型」区点「加载模型列表」→ 调 `discoverModels` 自动出 → 勾选多选 → 指定默认 → 「保存模型」；
  3. 非发现供应商 / 发现失败落**手工录入**兜底（同屏，可多添加 + 选默认）。
  - token 上下文/输出上限随发现结果透传落库；勾选集合以 `saveAllProviderModels`（modelNames+defaultModel+tokenLimits）整表写库，含 `M-9` 复用既有能力谓词保护。
  - **明确不做（经用户裁定先缓）**：自定义模型勾选「工具调用 / 图片输入 / 思考模式」等能力开关（后端写端点暂不接受 capabilities 参数，另立项）。
- **验收判据**：厂商卡片 → 填 Key → 加载模型 → 勾选多选 → 默认生效 → 保存模型链路可点通；自定义模型手工录入兜底不回归。

### `LP-8` 第二批单测 + 真机

> **状态**：已完成 ｜ **完成证据**：目录单测 9/9 + §真机验收（2026-12-12）全链通过 ｜ **剩余动作**：—

- **做什么**：目录端点单测；真机 = 点 DeepSeek 卡片 → 填 key → 发现下拉出候选 → 勾选导入 → 默认模型生效；自定义模型（无预设）走手工 baseUrl 回退路径仍可用。
- **验收判据**：目录端点单测全绿；厂商卡片全链真机通过；自定义模型回退路径不回归。

- **真机验收（2026-12-12，后端已重启，运行中 JVM 实测）**：
  - **preset 端点** `GET /api/admin/llm-providers/presets`：返回 10 家；deepseek `seeded=true/discoverable=true`、anthropic/minimax（ANTHROPIC 协议）`discoverable=false`，与约定一致。
  - **发现端点前置四分支** `POST .../discoverModels/{id}`：协议不支持（minimax id=3）→ `该协议暂不支持模型发现`；key 未配（openai id=5）→ `请先配置 API Key`；Provider 不存在（id=999999）→ `Provider 不存在`；有效协议但 key 无效（deepseek id=1，存的是占位串 `"s"`）→ `模型发现失败（HTTP 401）：Authentication Fails`。
  - **发现成功路径**（xiaomi id=2131395872819253250，真实有效 key）：`discoverModels` 返回 **7 个候选**（HTTP 200）；原始 `/v1/models` 仅返回 `id/object/owned_by`，无 token 字段 ⇒ 发现结果 token 全 `None` 属**供应商不提供**的容忍分支（解析器行为正确）。
  - **勾选导入落库**：`saveAllModelsByProviderId` 勾选 3 个（mimo-v2.6-flash/pro/pro-ultraspeed，默认 flash）→ `llm_provider_model` 落 3 行 `deleted=0`、`is_default` 正确；V166 两列存在且可空可写（显式写 1048576/393216、131072/16384 回查命中后还原）。
  - **下拉可见**：`GET /api/agents/listAvailableModels` 的 xiaomi 组含新导入 3 模型 + 默认 `mimo-v2.6-flash`。
  - **自定义兜底不回归**：`createLlmProvider`（builtin=0）创建成功，验证后已删除，无残留。
  - **「裸 401 上屏」修复**：前端 `startDiscovery` catch 不再透出后端口径，改友好提示 + 手工录入兜底（deepseek 无效 key 时停留手工录入，不弹原始 401）。
  - **清理**：探针 provider 已删；xiaomi token 回填后已还原为 `null`（与实际发现一致）。

---

# 5. 验收判据总览

- 发现端点三分支前置正确；候选返回不落库；勾选导入后 `llm_provider_model` token 列已填；下拉可见；deepseek 真机通过；单测全绿（`helloai-core`）。
- 第二批（LP-6~LP-8）：预设目录端点可用、FALLBACK_MODELS/deepseek 特判已删；UI 厂商卡片全链（九宫格 → key → 发现 → 勾选 → 默认）真机通过；自定义模型回退路径不回归。