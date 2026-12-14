# HelloAI LLM Provider 模型标准化设计（2026-12-10）

> **状态：`Implemented`**（`LP-1`~`LP-8` 全部落地，2026-12-12 厂商卡片全链真机通过；实施记录见 `archive/implemented/HelloAI LLM Provider 模型标准化实施计划（2026-12-10）.md` `LP-x`，2026-12-13 归档）
>
> **Scope**：把「Provider 接入 = 手工往 `llm_provider_model` 插一行」升级为「选厂商卡片 → 填 API Key → 模型下拉自动出（发现）→ 勾选导入 → 选默认模型」的标准化登记流程（对齐主流 IDE 厂商添加形态，2026-12-10 用户以截图口径确认）。分两批：**第一批 = P1 模型发现**（`{baseUrl}/v1/models` 拉取候选 + token 上限归一化落库）；**第二批 = P2/P3 目录声明化 + UI 厂商卡片编排**（2026-12-10 用户裁定升为正式任务，P1 真机后启动，计划 `LP-6`~`LP-8`）。**不含**：外部 LiteLLM 网关接入（D4）、额度记账（独立设计 `HelloAI 平台 API Key 额度记账设计（2026-12-10）.md`）、高级配置（采样参数 / 思考模式 / 工具调用轮数，登记不做，见 §1.4）。
>
> **差距锚点**：`G-061`（LLM Provider 模型标准化，登记于 `doc/HelloAI 实现差距表.md`，状态以差距表为准）。本级承接 `research/HelloAI LLM Provider 接入标准化的 LiteLLM 借鉴调研（2026-12-10）.md` P1~P3 与技术边界。
>
> 最后更新：2026-12-10

## §0 设计输入

### 0.1 问题与动机

当前接入一个新 LLM Provider / 模型 = 管理员在 `llm_provider_model` 手工录一行（`modelName` + 勾选默认）。模型名得从 provider 官网控制台抄；token 上限、能力可支持范围无法从平台侧归一；「模型下拉选项干净」靠人工维护。LiteLLM 提供的 `/v1/models` 发现 + token 归一化（`research/*.md` §2.3）可直接搬，把「抄名字」降为「点一下发现 → 勾选导入」。

用户已确认 D1~D4：发现结果**勾选后才入库**；token 上限**一并归一化落库**；目录声明化（P2/P3）**不并入第一批、分步走**（先 P1 真机，再做）；外部网关 **不做**。2026-12-10 用户以主流 IDE「添加模型」截图追加口径：**P2（厂商预设目录 + 厂商卡片编排）升为正式任务**——最终形态 = 「点厂商卡片 → 只填 key → 模型下拉自动出」，截图高级配置面板（采样参数 / 思考模式 / 工具调用轮数）**不做**，留待后期。

### 0.2 现状与代码事实（2026-12-10 核对）

| 事实 | 证据 | 设计含义 |
|---|---|---|
| Provider 模型只有手工录入，**无发现端点** | `AdminLlmProviderController.java` 499 行，端点仅 list/getById/create/updateById/deleteById/toggleById/`saveApiKeyById`/`saveApiKeysById`/`listApiKeysByProviderId`/`activateApiKeyByProviderIdAndCredentialId`/`verifyApiKeyById`/`listModelsByProviderId`/`addModelByProviderId`/`saveAllModelsByProviderId`/`deleteModelByProviderIdAndName`/`toggleModelByProviderIdAndName`/`setDefaultModelByProviderIdAndName`/`getSkillOptionsByModelType` | **无 discover 端点**；需新增（P1 核心） |
| `llm_provider_model` 无 token 上限列 | `LlmProviderModel.java:23-55`：providerId/providerCode/modelName/isDefault/enabled/sortOrder/capabilities(JSONB) | D2 需加 token 上限列；capabilities 已有但未承载 token 上限 |
| 模型几点钟已有，由 `addModelByProviderId` / `saveAllModelsByProviderId` 落库 | `AdminLlmProviderController.java:351/368`（raw Map body） | P1 勾选导入**复用**落库路径，不新造 |
| 平台级密钥解析只返回明文，不暴露使用了哪把 credential | `AgentLlmCredentialResolver.resolveApiKey:50-65`；`PlatformProviderConfigServiceImpl.getApiKey:71-88`（优先 vault PLATFORM 级 → yml） | P1 发现请求需**显式带 key** 才能访问 `{baseUrl}/v1/models`；发现不写主链，不依赖 resolver |
| 密钥可用性判定已有（`isApiKeyConfigured`） | `PlatformProviderConfigService` 接口；`platformProviderConfigServiceImpl.isApiKeyConfigured()` | P1 发现端点前置校验 provider 已配 key，否则 409/文案引导 |
| `protocol_type` 两分（OPENAI_COMPATIBLE / ANTHROPIC）已具备 | 差距表 §0 / research §3 结论「协议两分已到位」 | 发现端点白名单：**仅 OPENAI_COMPATIBLE**（ANTHROPIC 无 `/v1/models` 兼容，D2 全量范围外的已知边界）|
| 模型能力谓词写死在 INSERT，`capabilities` **无 DB 默认**（V112 摘默认） | `LlmProviderModel.java:43-54`（结构性 fail-fast） | 发现回填 `capabilities.input` 等时须**显式构造保守面**，走既有 `LlmProviderModelServiceImpl` 写保守面逻辑 |
| 4 家现存 provider：deepseek / moonshot / minimax / dashscope；博查 web-search 另管 | 差距表 `G-026` 行：190 | P1 真机以 deepseek（OPENAI_COMPATIBLE）打头，验证 `/v1/models` 响应各字段差异 |
| 模型发现缓存/降级可借鉴 LiteLLM 300s TTL + fail 降级 | research §2.3 / §4 P1 | 5s 超时、body 上限 2MB、失败不阻塞设置页 |
| 最高迁移 V165；next = V166 | `helloai-start/.../db/migration/`（`V165__assistant_conversation_search_index.sql`） | D2 token 列落 `V166`（单一职责，独立于额度记账） |

### 0.3 约束与既定口径（对齐 research §5 D1~D4）

1. **D1 ✅ 勾选后入库**：发现到的候选模型**仅展示**，用户勾选后才落 `llm_provider_model`；未选全量不入库。
2. **D2 ✅ token 上限归一化一并做**：除 `data[].id` 外，同时读 provider 返回的上下文/输出上限，归一化落 `llm_provider_model` **新增列**。字段来源与缺失时的兜底见 §2。
3. **D3 ✅ 目录声明化不并入第一批、分步走**：先完成 P1 模型发现并经真机验证后，再做 P2/P3（目录声明化 + UI 厂商卡片编排）。**2026-12-10 用户裁定：P2/P3 升为正式任务**（`LP-6`~`LP-8`，见 §1.4），P1 真机后启动。
4. **D4 ✅ 外部网关不做**：LiteLLM Python 网关仅作为跨 provider 聚合诉求的旁路注入，当前不介入主链路、不实现。
5. **协议白名单**：发现仅对 `OPENAI_COMPATIBLE`；ANTHROPIC 兼容暂不发现（缺 `/v1/models` 等价物），降级为现状手工录入。
6. **非阻塞降级**：发现请求 5s 超时、body 上限 2MB、失败返回错误并置灰按钮，**不阻塞设置页**其它操作。
7. **与额度记账解耦**：本设计不触碰 `agent_execution_record` / 单价列；`llm_provider_model` 的 token 上限列与额度记账要加的 `input_price/output_price` 分属两个迁移，避免一迁移多职责。
8. **Non-goals**：不做模型自动启用；不做模型名直写（防误配）；不做跨 provider 的全局能力矩阵（`model_prices_and_context_window.json` 等价物，P1 暂不做，见 research §6）；不在本设计内统一全局 `BizException` 状态码口径。**高级配置不做**（2026-12-10 截图口径裁定）：采样参数（Temperature / Top P / Top K）、思考模式、工具调用轮数均不纳入本期范围，登记为后期可选。

## §1 总体方案

```text
设置页 Provider 详情（协议已选 OPENAI_COMPATIBLE + baseUrl + key 已配）
  └─> [发现模型] 按钮
        └─> POST /api/admin/llm-providers/{id}/discoverModels
              ├─ 前置：provider 存在 + baseUrl 非空 + key 已配置（isApiKeyConfigured）
              ├─ GET {baseUrl}/v1/models   （5s 超时 / 2MB 上限 / 失败→错误返回+置灰）
              ├─ 解析 data[].id → 候选清单
              ├─ token 归一化（data 里可取的 max_output_tokens / context_length 等）
              └─ 返回候选 [{id, name, tokenUpper?}]（仅内存态，不落库）
        └─ 前端勾选 → 复用 addModelByProviderId 导入（D1 勾选后入库）
              └─ LlmProviderModelServiceImpl 保守面写 capabilities + token 列（D2）
```

### 1.1 发现服务（新增，core/agent 域）

新增 `LlmProviderModelDiscoveryService`（新类，`com.helloai.core.agent.service` 或对齐既有 `LlmProviderKeyVerifyServiceImpl` 落点）：

- **入参**：`providerId`（Long，雪花序列化为字符串）。
- **前置校验**（任一不满足 → 业务错误，文案引导）：
  1. provider 存在且 `protocol_type = OPENAI_COMPATIBLE`（非则 400「该协议暂不支持模型发现」）；
  2. `baseUrl` 非空；3. `isApiKeyConfigured(providerCode)` 为真（否则「请先在该 Provider 配置 API Key」）。
- **拉取**：`GET {baseUrl}/v1/models`，HTTP 客户端（对齐 `LlmProviderKeyVerifyServiceImpl` 现有 client 装配方式），5s 超时、响应 body 上限 2MB。
- **解析（白名单字段，缺失容忍）**：取 `data[]` 数组，逐项读 `id`（必填，丢弃空串，去重）；**可选**读 `max_output_tokens` / `context_length` / 等效字段归一化（字段在各真实 provider 的差异见 research §6，P1 以 deepseek 真机校准后再定映射）。
- **返回**：`List<DiscoveredModel>`（不落库），record：`{ name, tokenUpper? }`。
- **不做缓存**（D1 勾选后入库、发现是低频人工操作；LiteLLM 300s 缓存对其全量代理场景必要，HelloAI 人工点按场景非必要——research §4 P1 的 300s 缓存列为「可选」，此处取不缓存，减少状态面）。

### 1.2 控制端点（新增）

`AdminLlmProviderController` 增：

```
POST /api/admin/llm-providers/{id}/discoverModels
  入参：无 body（或可选 requestBody：token 归一化开关，默认开）
  返回：R<List<DiscoveredModel>>
  权限：复用现有 provider 管理权限码（与 listModelsByProviderId 同级）
```

**不写库**；导入复用既有的 `addModelByProviderId / saveAllModelsByProviderId`。

### 1.3 落库（D1 勾选后入库 + D2 token 列）

- **迁移 `V166`**：`llm_provider_model` 增 token 上限列。命名对齐「xxx_time / xxx_id / xxx_count」规范化：`context_window_tokens INT NULL`、`max_output_tokens INT NULL`（可空，未知缺省 NULL 不兜错）。**仅加列、可回滚 DROP**，不动既有行。
- **实体** `LlmProviderModel` 增对应字段（可空，不破坏既有 INSERT）。
- **导入路径**：前端勾选的候选通过既有 `addModelByProviderId` / `saveAllModelsByProviderId` 落库；`LlmProviderModelServiceImpl` 写入时**显式**构造保守面 `capabilities`（对齐既定「写保守面」逻辑），并把 token 上限字段透传落库。
- **候选侧不建表**：发现结果仅内存态，勾选天然保证「未选不入库」。
- 说明：模型下一步缓存/能力的非模型属性暂不做（Non-goal ①）。

### 1.4 第二批：目录声明化 + UI 厂商卡片编排（`LP-6`~`LP-8`，正式任务）

2026-12-10 用户以主流 IDE「添加模型」截图确认最终形态：**厂商九宫格卡片 → 点卡片只填 API Key → 模型下拉自动出 → 勾选导入**。P1 端点就绪后本批主要工作是声明化 JSON + 前端编排，成本低，故升为正式任务（原 D3「暂缓不拆任务」口径作废）。

- **`LP-6` 厂商预设目录声明化（后端）**：`provider-preset.json` 声明厂商目录（对齐 LiteLLM `providers.json` / 截图九宫格：DeepSeek / Kimi CN-Global / 火山引擎 / MiniMax / 阿里云 / Bigmodel / OpenRouter / 硅基流动 等）——每家声明 `providerCode / displayName / protocolType / 默认 baseUrl / 图标 / 是否支持发现（OPENAI_COMPATIBLE 才有）`；新增只读端点（如 `GET /api/admin/llm-providers/presets`）返回目录；初始化 `llm_provider` 行时从预设取 baseUrl/protocol，删 Java `FALLBACK_MODELS`（`LlmProviderKeyVerifyServiceImpl.java:54`）与 deepseek 特判（`LlmProviderCatalogServiceImpl.java:197`）改为目录单源。
- **`LP-7` UI 厂商卡片编排（前端）**：「添加模型」弹窗改三段式（对齐截图前三个面板）：① 厂商九宫格（预设目录，含「自定义模型」入口=现状手工 baseUrl）；② 选卡片后仅填 API Key（+ 可选模型展示名）；③ 模型下拉 = 调 `discoverModels` 自动出 → 勾选导入 → 选默认。token 上下文/输出上限进「高级配置」折叠区（可空，留空用最佳默认）。
- **`LP-8` 单测 + 真机（第二批）**：目录端点单测；真机 = 点 DeepSeek 卡片 → 填 key → 发现下拉出候选 → 勾选导入 → 默认模型生效；自定义模型（无预设）走手工 baseUrl 回退路径仍可用。
- **依赖与次序**：`LP-6`~`LP-8` 依赖 P1（`LP-1`~`LP-5`）真机通过后启动；任务表见 plan §3 第二批。

### 1.5 测试与验收要点

- **单测**：`LlmProviderModelDiscoveryServiceTest` —— 前置失败三分支（错误协议 / baseUrl 空 / key 未配）、解析 `data[].id` 去重与空值丢弃、token 字段缺失容忍、body 超限报错。
- **真机清单**（deepseek 打头）：设置页填 baseUrl + key → 点「发现模型」→ 返回候选清单 → 勾选 1~N → 导入 → `llm_provider_model` 有对应行且 token 列已填 → 刷新下拉可见（比对 `helloai-linear` 前端只要展示）。**ANTHROPIC 兼容 provider 验证缺 `/v1/models` 时文案正确**。第二批真机见 §1.4 `LP-8`。
- **并发/一致性**：发现为只读 GET，不与既有 provider 管理写端点冲突；导入仍走既有落库事务。

## §2 现状与代码事实（补充锚点）

- 差距表 `G-026` 行 / `G-061`（本节登记）：`doc/HelloAI 实现差距表.md:190`、`:225`。
- 研究依据：`research/HelloAI LLM Provider 接入标准化的 LiteLLM 借鉴调研（2026-12-10）.md` §2.3（模型发现）、§4 P1、§5 D1~D4、§6（未验证项）。

## §3 引用材料

- `research/HelloAI LLM Provider 接入标准化的 LiteLLM 借鉴调研（2026-12-10）.md`
- `doc/HelloAI 实现差距表.md`（`G-061`）
- 「文档体系分类与治理规则」`doc/文档体系分类与治理规则.md`