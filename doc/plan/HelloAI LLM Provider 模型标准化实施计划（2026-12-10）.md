# HelloAI LLM Provider 模型标准化实施计划（2026-12-10）

> **状态**：Active
> **范围**：第一批 = P1 模型发现（`{baseUrl}/v1/models` 拉取候选 + token 上限归一化落库 `context_window_tokens/max_output_tokens`）；第二批 = P2/P3 厂商预设目录声明化 + UI 厂商卡片编排（`LP-6`~`LP-8`，2026-12-10 用户裁定升为正式任务，P1 真机后启动）。高级配置（采样参数 / 思考模式 / 工具调用轮数）**不做**；外部 LiteLLM 网关（D4）不做。
> **差距锚点**：`G-061`（LLM Provider 模型标准化）。
> **最后更新**：2026-12-10
> **当前进度**：0 项已完成，全部 `待开始`。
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
| `LP-1` | 发现服务 `LlmProviderModelDiscoveryService` | 待开始 | 新增服务 + 前置三分支 + `data[].id` 解析去重 |
| `LP-2` | 控制端点 `POST .../discoverModels` | 待开始 | 新增控制端点 + 权限对齐 + 不落库 |
| `LP-3` | 迁移 V166 token 列 + 导入透传 | 待开始 | 迁移 V166 + 实体字段 + 导入透传落库 |
| `LP-4` | 发现服务单测 | 待开始 | 补 `LlmProviderModelDiscoveryServiceTest` |
| `LP-5` | 真机验收（deepseek 打头） | 待开始 | deepseek `/v1/models` 全链真机 |
| `LP-6` | 厂商预设目录声明化（后端） | 待开始 | `provider-preset.json` + 预设目录端点 + 删 FALLBACK_MODELS |
| `LP-7` | UI 厂商卡片编排（前端） | 待开始 | 三段式添加弹窗：九宫格 → 填 key → 发现下拉 |
| `LP-8` | 第二批单测 + 真机 | 待开始 | 目录端点单测 + 厂商卡片全链真机 |

---

# 2. 剩余工作清单

- `LP-1`~`LP-5`（第一批 P1 模型发现）全部待开始；无本机前置冲突（发现为只读 GET，不与既有 provider 管理写端点冲突；导入复用 `addModelByProviderId/saveAllModelsByProviderId` 落库路径）。
- `LP-6`~`LP-8`（第二批 P2/P3 厂商预设目录 + UI 厂商卡片编排）待开始，**依赖 P1 真机通过后启动**（`LP-5` 打完再动）。

---

# 3. 分步实施与验收

## 第 1 步：发现服务 + 端点 + token 落库（`LP-1` ~ `LP-3`）

### `LP-1` 发现服务 `LlmProviderModelDiscoveryService`

> **状态**：待开始 ｜ **剩余动作**：新增服务 + 前置三分支 + `data[].id` 解析去重

- **做什么**：新增 `LlmProviderModelDiscoveryService`（core/agent 域，落点对齐 `LlmProviderKeyVerifyServiceImpl`）。
  - 入参 `providerId`（Long，雪花序列化为字符串）。
  - 前置校验：provider 存在且 `protocol_type = OPENAI_COMPATIBLE`（否则 400「该协议暂不支持模型发现」）；`baseUrl` 非空；`isApiKeyConfigured(providerCode)` 为真。
  - 拉取 `GET {baseUrl}/v1/models`：HTTP client 对齐 `LlmProviderKeyVerifyServiceImpl`，5s 超时、body 上限 2MB。
  - 解析 `data[]`：`id` 必填（丢弃空串、去重）；可选读 `max_output_tokens/context_length` 等归一化（字段映射以 deepseek 真机校准）。
  - 返回 `List<DiscoveredModel>`（record `{name, tokenUpper?}`），不落库、不缓存。
- **验收判据**：前置三分支各回正确业务错误；`data[].id` 去重与空值丢弃；token 字段缺失容忍；body 超限报错。
- **剩余动作**：新增服务 + 前置三分支 + `data[].id` 解析去重

### `LP-2` 控制端点

> **状态**：待开始 ｜ **剩余动作**：新增控制端点 + 权限对齐 + 不落库

- **做什么**：`AdminLlmProviderController`（`@RequestMapping("/api/admin/llm-providers")`）增：
  ```
  POST /api/admin/llm-providers/{id}/discoverModels
    入参：无 body（或可选 requestBody：token 归一化开关，默认开）
    返回：R<List<DiscoveredModel>>
    权限：复用 listModelsByProviderId 同级权限码
  ```
- **不写库**；导入复用 `addModelByProviderId/saveAllModelsByProviderId`。
- **验收判据**：端点可用、权限对齐、返回候选清单；路径与控制器 `llm-providers`（连字符）一致。
- **剩余动作**：新增控制端点 + 权限对齐 + 不落库

### `LP-3` 迁移 V166 token 列 + 导入透传

> **状态**：待开始 ｜ **剩余动作**：迁移 V166 + 实体字段 + 导入透传落库

- **做什么**：
  - 迁移 `V166__llm_provider_model_token_limits.sql`：`llm_provider_model` 增 `context_window_tokens INT NULL`、`max_output_tokens INT NULL`。**仅加列、可回滚 DROP**，不动既有行。
  - 实体 `LlmProviderModel` 增对应可空字段，不破坏既有 INSERT。
  - 导入路径：前端勾选候选复用 `addModelByProviderId/saveAllModelsByProviderId` 落库；`LlmProviderModelServiceImpl` 写 `capabilities` 保守面 + token 字段透传落库（对齐「写保守面」逻辑）。
- **验收判据**：`llm_provider_model` 新列存在且可写可空；导入后 token 列已填；既有行不受影响。
- **剩余动作**：迁移 V166 + 实体字段 + 导入透传落库

## 第 2 步：单测（`LP-4`）

### `LP-4` 发现服务单测

> **状态**：待开始 ｜ **剩余动作**：补 `LlmProviderModelDiscoveryServiceTest`

- **做什么**：`LlmProviderModelDiscoveryServiceTest`——前置三分支（错误协议 / baseUrl 空 / key 未配）、解析 `data[].id` 去重与空值丢弃、token 缺失容忍、body 超限报错。
- **验收判据**：各分支单测全绿（`helloai-core`，`ci-gate` 不跳过）。
- **剩余动作**：补 `LlmProviderModelDiscoveryServiceTest`

## 第 3 步：真机验收（`LP-5`）

### `LP-5` 真机验收

> **状态**：待开始 ｜ **剩余动作**：deepseek `/v1/models` 全链真机

- **做什么**（deepseek 打头，设置页手测）：
  1. 填 baseUrl + key → 点「发现模型」→ 返回候选清单；
  2. 勾选 1~N → 导入 → `llm_provider_model` 有对应行且 token 列已填；
  3. 刷新下拉可见；
  4. ANTHROPIC 兼容 provider 验证缺 `/v1/models` 时文案正确。
- **验收判据**：全链打通、token 列有值、非 OPENAI_COMPATIBLE 文案正确。
- **剩余动作**：deepseek `/v1/models` 全链真机

## 第 4 步：第二批 P2/P3 厂商预设目录 + UI 厂商卡片编排（`LP-6` ~ `LP-8`）

> 依赖：P1（`LP-1`~`LP-5`）真机通过后启动。2026-12-10 用户以主流 IDE「添加模型」截图确认最终形态 = 厂商九宫格 → 点卡片只填 key → 模型下拉自动出 → 勾选导入 → 选默认。详细方案见设计 §1.4。

### `LP-6` 厂商预设目录声明化（后端）

> **状态**：待开始 ｜ **剩余动作**：`provider-preset.json` + 预设目录端点 + 删 FALLBACK_MODELS

- **做什么**：
  - 新增 `provider-preset.json` 声明厂商目录（对齐 LiteLLM `providers.json` / 截图九宫格：DeepSeek / Kimi CN-Global / 火山引擎 / MiniMax / 阿里云 / Bigmodel / OpenRouter / 硅基流动 等）。每家声明：`providerCode / displayName / protocolType / 默认 baseUrl / 图标 / 是否支持发现（OPENAI_COMPATIBLE 才有）`。
  - 新增只读端点 `GET /api/admin/llm-providers/presets` 返回目录。
  - 初始化 `llm_provider` 行时从预设取 baseUrl/protocol；删 Java `FALLBACK_MODELS`（`LlmProviderKeyVerifyServiceImpl.java:54`）与 deepseek 特判（`LlmProviderCatalogServiceImpl.java:197`），目录单源。
- **验收判据**：目录端点返回预设清单；`FALLBACK_MODELS` 与 deepseek 特判移除后初始化仍正确。
- **剩余动作**：`provider-preset.json` + 预设目录端点 + 删 FALLBACK_MODELS

### `LP-7` UI 厂商卡片编排（前端）

> **状态**：待开始 ｜ **剩余动作**：三段式添加弹窗：九宫格 → 填 key → 发现下拉

- **做什么**：「添加模型」弹窗改三段式（对齐截图前三个面板）：
  1. **厂商九宫格**（预设目录，含「自定义模型」入口 = 现状手工 baseUrl 回退）；
  2. 选卡片后**仅填 API Key**（+ 可选模型展示名）；
  3. **模型下拉** = 调 `discoverModels` 自动出 → 勾选导入 → 选默认。
  - token 上下文/输出上限进「高级配置」折叠区（可空，留空用最佳默认）。
- **验收判据**：九宫格 → 填 key → 发现下拉 → 勾选导入 → 默认模型生效链路可点通。
- **剩余动作**：三段式添加弹窗：九宫格 → 填 key → 发现下拉

### `LP-8` 第二批单测 + 真机

> **状态**：待开始 ｜ **剩余动作**：目录端点单测 + 厂商卡片全链真机

- **做什么**：目录端点单测；真机 = 点 DeepSeek 卡片 → 填 key → 发现下拉出候选 → 勾选导入 → 默认模型生效；自定义模型（无预设）走手工 baseUrl 回退路径仍可用。
- **验收判据**：目录端点单测全绿；厂商卡片全链真机通过；自定义模型回退路径不回归。
- **剩余动作**：目录端点单测 + 厂商卡片全链真机

---

# 5. 验收判据总览

- 发现端点三分支前置正确；候选返回不落库；勾选导入后 `llm_provider_model` token 列已填；下拉可见；deepseek 真机通过；单测全绿（`helloai-core`）。
- 第二批（LP-6~LP-8）：预设目录端点可用、FALLBACK_MODELS/deepseek 特判已删；UI 厂商卡片全链（九宫格 → key → 发现 → 勾选 → 默认）真机通过；自定义模型回退路径不回归。