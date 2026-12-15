# HelloAI 代码开发规范

> 适用项目：HelloAI（AI Agent 协作调度平台）\
> 生效范围：后端单体服务 + 前端管理后台\
> 当前架构：Spring Boot 单体 + DDD 业务域 + RabbitMQ + PostgreSQL + Redis + Vue 3\
> 文档定位：**当前有效的代码与架构工程规范**\
> 版本：V2.1\
> 最后更新：2026-11-14（§5.1 登记 `agent/runtime/sandbox` 沙箱执行能力包——`SL-1` 任务级作用域）
>
> **重要：本文件只描述“当前有效规则”，不记录历史迭代过程。**
>
> 历史变更请记录在：
>
> `doc/log/` 按月归档（当前 `2026-10.md`；历史见 `2026-09.md`）

***

# 0. 使用方式

## 0.1 本文件解决什么问题

本规范用于约束：

1. 新增代码应该放在哪里；
2. 不同业务域之间如何依赖；
3. Controller / Service / Mapper 如何分工；
4. 数据库、事务、MQ、Outbox、分布式锁如何使用；
5. Agent / Planner / Task / Review 如何保持职责边界；
6. AI Coding Agent 修改代码时必须遵守什么原则；
7. 哪些问题属于架构红线，哪些只是代码风格建议。

***

## 0.2 修改代码前的阅读顺序

涉及已有代码修改时，推荐：

```text
1. 当前任务 / 用户需求
        ↓
2. 本文件
        ↓
3. 当前代码实现
        ↓
4. 相关调用方 / 接口 / 配置 / 数据库
        ↓
5. 相关设计文档
        ↓
6. 实施修改
        ↓
7. 编译 / 测试 / 校验脚本
```

如果文档与代码存在冲突：

```text
当前代码事实
    +
实际运行行为
    +
数据库结构
    ↓
优先判断真实情况
    ↓
再修正文档
```

**禁止仅依据旧文档猜测代码结构。**

***

# 1. 规则优先级

当多个规范发生冲突时，按以下优先级处理：

| 等级 | 类型                        | 说明      |
| -- | ------------------------- | ------- |
| P0 | 安全 / 数据完整性 / 架构红线         | 必须遵守    |
| P1 | 并发 / 事务 / MQ / 状态机 / 跨域边界 | 原则上必须遵守 |
| P2 | 项目统一开发规范                  | 新代码必须遵守 |
| P3 | 代码风格 / 可读性建议              | 推荐遵守    |

例如：

```text
P0 架构安全要求
    >
P1 数据一致性要求
    >
P2 项目编码规范
    >
P3 代码风格
```

如果为了满足 P3 而破坏 P0/P1，必须优先保证 P0/P1。

***

# 2. 总体原则

## 2.1 核心原则

HelloAI 遵循以下原则：

```text
简单优先
明确边界
最小改动
复用优先
避免重复抽象
数据一致性优先
可测试
可观测
AI 可理解
```

***

## 2.2 禁止无意义重构

一个功能需求只允许修改实现该需求所必需的代码。

禁止：

```text
修改一个 Controller
    ↓
顺便重构整个 Service
    ↓
顺便修改 Entity
    ↓
顺便调整整个包结构
```

除非现有结构已经直接阻碍需求实现。

***

## 2.3 新增抽象前必须回答

新增：

- Service

- Manager

- Helper

- Handler

- Strategy

- Adapter

- Port

- Factory

- Registry

之前，必须先确认：

```text
现有代码是否已经存在相同能力？
        ↓
能否直接复用？
        ↓
能否扩展已有抽象？
        ↓
只有确实无法复用时才新增。
```

**禁止为了“看起来更符合设计模式”而新增抽象。**

***

# 3. 技术栈

当前主线技术以仓库实际 `pom.xml` / 配置为准。

| 组件           | 当前约束          |
| ------------ | ------------- |
| Java         | 17            |
| Spring Boot  | 3.x           |
| Spring AI    | 以父 POM 当前版本为准 |
| MyBatis-Plus | 3.x           |
| PostgreSQL   | 16            |
| Redis        | 7.x           |
| RabbitMQ     | 3.x           |
| Flyway       | 10.x          |
| Vue          | Vue 3         |
| UI           | Element Plus  |

依赖版本：

```text
统一由父 POM dependencyManagement 管理。
```

子模块：

```text
禁止自行指定已有依赖的版本号。
```

如果确需新增版本：

```text
先确认父 POM 是否已经存在统一版本。
```

***

# 4. Maven 模块边界

当前项目保持单体架构，不因为业务增长提前拆微服务。

```text
helloai/
├── helloai-common
├── helloai-mq
├── helloai-job
├── helloai-core
├── helloai-api
└── helloai-start
```

## 4.1 helloai-common

职责：

```text
基础实体
统一返回
业务异常
公共枚举
基础工具
公共常量
```

允许：

```text
被其他模块依赖
```

禁止：

```text
依赖 core / api / job
```

***

## 4.2 helloai-mq

职责：

```text
RabbitMQ 配置
消息发布
消费者基础设施
幂等消费基础能力
```

原则：

```text
MQ 基础设施属于 mq 模块。
业务消费者属于对应业务域。
```

***

## 4.3 helloai-job

职责：

```text
定时任务
补偿任务
超时巡检
健康检查
周期性后台任务
```

业务逻辑：

```text
尽量调用 core Service。
```

禁止：

```text
在 job 中直接操作业务 Mapper。
```

***

## 4.4 helloai-core

核心业务域（自上而下 = §6 依赖方向，上层依赖下层）：

```text
planner
review
task
knowledge
agent
system
event
dlx
shared
```

其中 knowledge / event / dlx 于 **2026-10-23 补登记**：此前三者已存在于 `core/` 但既未写入本文、也未纳入 `check-arch-freeze.sh` 的域链，属「规则存在但不覆盖」的守卫盲区（与 2026-10-02 前的 api/job/mq/start 同类）。

***

## 4.5 helloai-api

职责：

```text
Controller
请求 DTO
响应 DTO
认证
授权
Web 拦截器
全局异常处理
```

Controller：

```text
禁止承载复杂业务逻辑。
```

***

## 4.6 helloai-start

职责：

```text
Spring Boot 启动入口
application.yml
Flyway
启动配置
基础设施装配
```

***

# 5. Core 业务域结构

当前 core 采用：

> **业务域分包 + 域内技术分层**

禁止重新建立：

```text
core/entity
core/mapper
core/service
```

这种全局平铺结构。

> **「典型结构」= 示例，不是完整性清单。** 各域子包随能力演进按需扩展，新增子包的合规判定只看两条：**① 归属本域职责；② 不违反 §6 依赖方向**。

结构完整性**不作为校验基线**——CI 校验的是**依赖方向与跨域泄漏**（`scripts/ci/check-arch-freeze.sh` 的「反向依赖 / 跨域 Mapper / 跨域实体泄漏」三组红线），不是「子包数量是否与本文一致」。

> **子域（三级结构）是允许的既定形态。** 当一组能力自带 entity/mapper/service 且需要独立成块时，允许在域内建子域包（现状 4 例：`agent/session`、`agent/quality`、`task/workflow`、`planner/memory`）。子域的 mapper 需显式登记在 `HelloAIApplication` 的 `@MapperScan`（不随父域通配）。

***

## 5.1 agent 域

职责：

```text
Agent 注册
Agent 生命周期
Agent 调度
Agent 执行
Agent Chat
Agent MCP
Agent 凭据
Agent Skill
Agent 可观测
Agent Execution
```

典型结构（现状实际子包）：

```text
agent/
├── entity            # 技术分层底座
├── mapper
├── service
├── service.impl
├── browser           # 浏览器执行通道
├── chat              # Chat / LLM 会话
├── command           # 执行命令下发与回执
├── dispatcher        # 任务派发
├── domain            # 域模型与领域规则
├── doorbell          # 唤醒 / 通知
├── dto
├── event             # Agent 事件（agent_event）
├── executor          # 执行器实现
├── mcp               # MCP 接入
├── mqconsumer        # 执行命令 MQ 消费
├── observability     # 可观测（审计 / 轨迹）
├── output            # 产出物
├── port              # §7 端口（跨域只读契约）
├── projection        # 只读投影（AgentProfileSnapshot 等）
├── quality           # 子域：quality_report / gate / service
├── runtime           # 运行时（RuntimeTurnExecutor / AgentLoop / sandbox 沙箱执行：SandboxScopes 作用域解析 · OpenSandboxRuntime · SandboxWorkspaceRegistry · SandboxFactory · 槽池 · 台账 · SandboxTaskTerminalListener 任务终态回收）
├── session           # 子域：会话锚点 entity / mapper / service
├── skill             # 技能包
├── tool              # 工具注册与回调
└── validator         # 校验器
```

`session` / `quality` 为**子域**（自带 entity/mapper/service，mapper 需在 `@MapperScan` 单独登记）；其余为能力包。

***

## 5.2 task 域

职责：

```text
Task
SubTask
状态机
评分
时间线
任务策略
任务事件
任务执行生命周期
```

典型结构（现状实际子包）：

```text
task/
├── entity            # 技术分层底座
├── mapper
├── service
├── service.impl
├── adapter           # 跨域端口提供方适配器
├── listener          # 事件监听（子任务完成 / 契约回填）
├── member            # 任务成员
├── observability
├── policy            # 任务策略
├── port              # §7 端口（跨域只读契约）
├── projection        # 只读投影
├── score             # 评分
├── spec              # 运行规格（TaskRunningSpec）
├── statemachine      # 子任务状态机
├── support           # 支撑组件
├── util
└── workflow          # 子域：aggregator / domain / entity / mapper / service / support / validator
```

`workflow` 为**子域**（mapper 需在 `@MapperScan` 单独登记）；`statemachine` / `spec` / `score` / `policy` 是任务生命周期的核心能力包。

***

## 5.3 planner 域

职责：

```text
需求理解
需求澄清
任务规划
自动拆解
搜索
Planner Agent 选择
Prompt 输入增强
```

典型结构（现状实际子包）：

```text
planner/
├── entity            # 技术分层底座（含 ChatAttachment 实体）
├── mapper
├── service
├── service.impl
├── adapter           # §7.2 端口实现（ChatAttachmentReferencePortAdapter，供 system 域存储对账）
├── attachment        # 附件解析实现（DocumentParser 族 / 编码探测 / Prompt 渲染）——纯能力包，无 entity/service
├── clarify           # 需求澄清（追问决策 / 确认卡协议 / 搜索补位 / 相对时间归一）
├── memory            # 子域：长期记忆 entity / mapper / service / ConversationMemorySummarizer
├── picker            # Planner Agent 选择
├── policy            # 规划粒度与需求包（Granularity / RequirementPackage）
├── prompt
├── search
├── support           # 跨入口共用的同步段基础设施（2026-10-30：对话轮次互斥锁 ConversationRoundLock / Locker）
└── tool              # WebSearch 工具回调
```

两点容易误读，明确如下：

```text
attachment 子包 = 附件「解析实现」，不含数据模型；
附件实体/服务在 planner 根下的 entity/ChatAttachment、mapper/ChatAttachmentMapper、service/ChatAttachmentService。
```

```text
附件在平台有两套模型，语义不同，均为本域职责：
planner.ChatAttachment  = 对话/澄清阶段用户上传的附件
task.Attachment         = 任务附件与交付物
```

> **`adapter` 不得并入 `task/adapter`。** 存储对账需要同时读两张附件表，`attachment` 由 `task/adapter/ArtifactReferencePortAdapter` 提供、`chat_attachment` 由本域提供。把后者也挪到 task 域会让 `task → planner` 成为**反向依赖**（§6 禁止，守卫直接拦截）；端口定义留在消费方 `system`，两个提供方各自实现，是这里唯一合规的形态。

`memory` 为**子域**（mapper 需在 `@MapperScan` 单独登记）。

关于 `prompt` 子包：用于 Planner 相关的 Prompt 能力。

例如：

```text
PromptEnhancer
```

只负责：

```text
用户当前输入
    ↓
LLM
    ↓
优化后的输入
```

禁止：

```text
PromptEnhancer
    ↓
MCP
```

或：

```text
PromptEnhancer
    ↓
数据库查询
```

或：

```text
PromptEnhancer
    ↓
任务执行
```

Prompt Enhancement 是 Planner 的**辅助能力**，不是新的 Planner 状态。

***

## 5.4 review 域

职责：

```text
评审
核验
ReviewRecord
ReviewRecheckLog
自动审查
双审
返工
质量统计
Review MQ Consumer
```

评审产生的业务产物归 review 域。

典型结构（现状实际子包）：

```text
review/
├── entity            # 技术分层底座
├── mapper
├── service
├── service.impl
├── adapter           # 跨域端口提供方适配器
├── dto
├── mqconsumer        # 核验 MQ 消费
├── picker            # Reviewer 选择
├── quality           # 质量统计
└── support           # 核验执行引擎 / 审查通道
```

***

## 5.5 system 域

职责：

```text
用户
系统配置
规则
凭据
对象存储
LLM Provider
系统级能力
```

system 是平台支撑域。

禁止将具体业务流程塞入 system。

典型结构（现状实际子包）：

```text
system/
├── entity            # 技术分层底座
├── mapper
├── service
├── service.impl
├── announcement      # 置顶公告（MSG-6：版本已读 / 发布快照 / 平台开关）
├── auth              # 认证 / 会话
├── backup            # 备份与恢复闸门
├── crypto            # 凭据加解密（CredentialCryptoService）
├── notification      # 人侧站内消息（G-035：owner 归属 / 幂等键 / 降级不阻断业务）
├── port              # §7 端口
├── projection        # 只读投影
├── quota             # LLM 额度与用量监控（余额快照 / 外部抓取 / 缓存与熔断）
└── storage           # 对象存储（MinIO）
```

***

## 5.6 shared 域

职责：

```text
跨域基础设施
Domain Event
Doorbell
公共 Handler
真正跨域复用的 Util
```

典型结构（现状实际子包）：

```text
shared/
├── event             # Domain Event 基础设施
├── handler           # 公共 Handler（JSONB 类型处理器等）
└── util              # 真正跨域复用的工具
```

禁止：

```text
把业务 Service 放进 shared。
```

禁止：

```text
为了绕过跨域依赖，
把任意业务对象放进 shared。
```

***

## 5.7 knowledge 域

职责：

```text
知识库管理
文档向量化（Embedding）
语义检索
检索工具回调
```

典型结构（现状实际文件，扁平无子包）：

```text
knowledge/
├── KnowledgeBaseService          # 知识库增删改查
├── KnowledgeEmbedder             # 文本向量化
├── KnowledgeRepository           # 检索持久化
├── KnowledgeHit                  # 单条检索命中（值对象）
├── KnowledgeSearchResult         # 检索结果集（值对象）
├── KbCharBudget                  # 拼装上下文时的字符预算裁剪
└── SearchKnowledgeToolCallback   # 暴露给 LLM 的检索工具
```

依赖（实测）：

```text
knowledge → agent.service   PlatformProviderConfigService（取 embedding 模型配置）
knowledge → agent.tool      ToolCallbackContributor / ToolContext（检索工具注册）
knowledge → shared.util     TextTruncator
```

`core` 内**没有任何域依赖 knowledge**，它只被 api 层 `KnowledgeBaseController` 直接使用。

> 因此在 §6 依赖链中 knowledge 位于 agent **之上**——`knowledge → agent` 是合法的顺向依赖。若将来出现 agent → knowledge 的反向依赖，`check-arch-freeze.sh` 会拦截。

***

## 5.8 event 域

职责：

```text
事件码目录（TimelineEventCode 编目）
工具名目录（ToolDisplayName 编目）
只读查询
```

典型结构（现状实际文件）：

```text
event/
├── EventCatalogService   + EventCatalogItem
└── ToolCatalogService    + ToolCatalogItem
```

依赖：**仅 `common.constant`，零 core 域依赖**；不持久化、不参与业务流程。

定位：给前端与文档提供「系统支持哪些事件码 / 哪些工具、各自中文名是什么」的**只读编目**，避免这类展示口径散落在各页面前端硬编码。

> 与 `shared/event`（Domain Event 基础设施）**不是同一概念**，勿混用：`shared/event` 是事件**发布/订阅机制**，`core/event` 是事件**名目清单**。

***

## 5.9 dlx 域

职责：

```text
死信消息归档
死信消息恢复重投
死信告警消费
```

典型结构（现状实际文件）：

```text
dlx/
├── DeadLetterRecoveryService
├── impl/DeadLetterRecoveryServiceImpl
├── DlxAlertConsumer              # 死信告警 MQ 消费者
└── MqDeadLetterArchiveRow        # 归档行（record）
```

依赖：`common.base` + **`helloai-mq` 的 `RabbitMQConfig`**（跨模块，不属于 core 域）；零 core 域依赖。被 api 层 `AdminMqRecoveryController` 使用。

> **已知观察项**：`core → helloai-mq` 是「业务域依赖基础设施模块」。`check-arch-freeze.sh` 的组 2b/3c 只覆盖**反方向**（非 core 模块 → core 的 mapper/entity），因此**这条当前不在规则集内**。若后续要治理，需单列规则并走评审，**不要假设它已被守卫覆盖**。

***

# 6. Core 域依赖方向

当前核心依赖方向：

```text
planner
   ↓
review
   ↓
task
   ↓
knowledge
   ↓
agent
   ↓
system
   ↓
event
   ↓
dlx
   ↓
shared
```

线性图表示的是**偏序**：任一域可以依赖它下方的任一域，**相邻不等于必有直接依赖**（`event` / `dlx` 目前对 core 域零依赖，挂在低位只是表示「它们不在上层，不得依赖上层」）。

实测的直接依赖关系：

```text
planner   → task
review    → task
task      → agent
knowledge → agent      （PlatformProviderConfigService / ToolCallbackContributor）
knowledge → shared     （TextTruncator）
agent     → system
event     → （无 core 域依赖，仅 common.constant）
dlx       → （无 core 域依赖，仅 common.base 与 helloai-mq）
*         → shared
```

> 这张图的**唯一事实源是 `scripts/ci/check-arch-freeze.sh` 的 `DOMAINS` 数组**；本文与之必须一致。改域链时两处同改，并跑 `--update-baseline` 重锁基线。

并且：

```text
禁止反向依赖。
```

例如：

```text
task → planner      ❌
task → review       ❌
agent → task        ❌
system → agent      ❌
system → task       ❌
```

### 6.1 补充说明（2026-09-04，agent → task 存量标债）

`agent → task` 反向依赖为【已知技术债】：现存约 66 处 import（service 36 / entity 25 /
port·spec 5；盘点口径：helloai-core agent 域主代码 import task 域，2026-09-04）。

约束：

```text
禁止新增；
新增 agent → task 依赖必须在 code review 显式豁免并记录理由。
```

回收方向：随 AgentRuntime 改造逐步回收（Port 反转 / 职责上移）。本注记仅标记债务与
禁增边界，不构成对既有先例的合规背书——§7.1「跨域走 Service 不直捅 Mapper」只约束
依赖方式，不豁免本节的依赖方向。

***

# 7. 跨域依赖

## 7.1 禁止跨域直捅 Mapper

例如：

```java
// ❌
private final AgentMapper agentMapper;
```

如果代码属于 task：

```text
task → agent.mapper
```

禁止。

正确方式：

```text
task
 ↓
AgentService
```

或者：

```text
task
 ↓
TaskDispatchPort
 ↓
agent 实现
```

***

## 7.2 Port 反转

当：

```text
A 需要 B 的能力
```

但直接依赖会造成：

```text
A → B
B → A
```

优先使用：

```text
A
 ↓
A 自己定义 Port
 ↓
B 实现 Port
```

例如：

```text
task.port.ReviewPort
        ↑
        │
review.ReviewPortAdapter
```

原则：

> **Port 应该定义在能力需求方，而不是能力提供方。**

**⚠️ 归属判据的完整表述（2026-10-01 修正）**：上式是**基本式**，但必须叠加项目特有的第二条约束 —— **实现侧依赖必须顺向**（沿 §6 依赖链 `planner > review > task > knowledge > agent > system > event > dlx > shared` 向下依赖）。两条可能冲突，**冲突时以「顺向」为准**。原因：若把端口放消费方会强迫提供方依赖消费者，当提供方低于消费者时即产生**反向依赖**（§6 禁止），端口就沦为「用抽象掩盖违规」，反而更难回收。

因此分三种情形：

```text
① 消费方【低于】提供方 —— 教科书式反转，端口放消费方
   system(=消费方) 需要 task 的附件数据
   system.port.ArtifactReferencePort          ← 端口放消费方 system
   task.service.impl.ArtifactReferencePortAdapter   ← 提供方 task 实现
   实现侧依赖：task → system = 顺向 ✅

② 消费方【高于】提供方 —— 端口必须放【提供方】域（反教科书，见下）
   task(=消费方) 需要 agent 的派发能力
   agent.port.XxxPort                         ← 端口放提供方 agent
   task 依赖 agent.port
   消费方依赖：task → agent = 顺向 ✅
   ❌ 反例：若放 task.port.XxxPort 由 agent 实现 → agent → task = 反向（存量债的主要来源）

③ 多方消费（≥2 个域都要同一能力，且方向不可调和）
   → 才考虑把【纯数据契约】放 shared（叶子域）；shared 不得 import 任何业务域
```

**判据一句话**：**让「消费方 → 提供方」或「提供方 → 消费方」的依赖落在顺向那一侧；端口就放在顺向依赖的「被依赖方」。** 不要机械套用「端口恒在消费方」。

已落地先例与反例：

| 先例 | 消费方 | 提供方 | 端口位置 | 实现/消费侧依赖 | 判定 |
|---|---|---|---|---|---|
| `system.port.ArtifactReferencePort` | system（低） | task（高） | 消费方 | `task → system` | ✅ 顺向 |
| `task.port.ReviewPort` | task（低） | review（高） | 消费方 | `review → task` | ✅ 顺向 |
| `task.port.TaskPlannerPickerPort` | task（低） | planner（高） | 消费方 | `planner → task` | ✅ 顺向 |
| `agent.port.TaskDispatchPort` | task（**高**） | agent（**低**） | **提供方**（2026-10-01 W8 归位） | `task → agent` | ✅ 顺向 |

> **反例已回收（2026-10-01 W8）**：`TaskDispatchPort` 原先按教科书放在**消费方** `task`，但消费方 `task` **高于**提供方 `agent` → 强迫 `agent` 反向依赖 `task`（正是存量 `agent->task` 的一笔）。已按完整判据归位到**提供方** `agent.port.TaskDispatchPort`（由 `ResilientDispatcher` 自身实现），消费方 `task` 依赖它属顺向合法。**教训：通用范式（Clean Architecture「端口恒在消费方」）必须叠加项目分层约束后重新验算依赖方向，不能照搬。**

**禁止默认把 Port 放 `shared`**：`shared` 是**叶子域**（任何域都可依赖它）；把只服务单一消费方的窄接口放进去，会让契约归属与使用方分离，并诱发后续无谓扩散。仅当**多个域都是消费方**（端口确实多方共用）时才考虑。

**「判定留消费方 / 搬提供方」的划界（2026-10-01 W7 固化）**：端口化一个跨域写动作时，判据**不是「有没有判定」，而是「判定产出的是什么」**：

```text
产出【状态变更决策】（该不该推进、推进到哪）
    → 属提供方领域规则 → 搬进提供方适配器（不透明命令端口）
    例：SubTaskCommandPort.startIfNeeded —— 状态白名单裁决整体在 task 侧

产出【对外响应契约】（MCP reason 码 / HTTP 语义 / 协议分支）
    → 属【消费方协议适配层】→ 留在消费方
    例：McpToolServiceImpl 的 subtask_not_found / not_task_owner /
        invalid_status:XXX / dependency_not_ready / race_condition_or_invalid_status
```

> **理由**：把协议码搬进领域，会让领域被各调用方的响应格式污染——MCP 要 `reason` 码、REST 要 HTTP 状态、内部调用要异常，同一条领域规则无法同时产出三种形态。故此类端口只提供**原子命令**（`start` / `claimAtomic` / `block`），前置校验与响应分支留在消费方。

**端口「扩方法」优先于「新建端口」**（2026-10-01 W5 立、W7 复用）：同一语义族（读 / 写）应落在同一端口。新建端口必然新增一个适配器文件 ⇒ 提供方多 1 条「提供方 → 消费方端口」的 import（前向计数 +1）。仅当**语义族真正不同**（如「只读查询」vs「带判定的状态推进」）才拆端口。

**跨域接口形参优先取 ID 而非实体**（2026-10-01 W6 立）：当跨域接口的形参是实体、而消费方短期迁不动（依赖实体可变性做读改写）时，把契约降为 `Long id`、由**提供方实现侧自读快照**。代价是 +1 次主键读，收益是消费方**零类型改动**、轮次不耦合。

**「读改写回写」必须整体收为不透明命令，契约不得携带乐观锁字段**（2026-10-01 W10 固化）：消费方需要改一个**自己不拥有**的实体的某个字段时，有两条歧路，都不可取：

```text
❌ 歧路一：把实体交给消费方改
   → 消费方 import 提供方实体 = 反向依赖，计数不降（§6）

❌ 歧路二：把快照交给消费方改，再「快照 + version」写回
   → 契约被迫暴露 @Version 乐观锁字段，消费方要复现底层 CAS 语义
   → 那是【提供方存储实现细节】外泄；换 ORM / 换锁策略都要改消费方

✅ 正解：updateXxx(Long id, <目标值>)
   → 消费方只交「目标值」，提供方自行 getById(最新行) → set → updateById
   → 读改写回写整体不透明；提供方取【最新行】而非消费方快照，既保留
     同行互斥（提供方事务内 CAS 仍生效），又避免消费方携带的陈旧 version
     让写入【静默丢失】（MyBatis-Plus updateById 版本不符时返回 false 而非抛错）
     例：SubTaskCommandPort.updateContext(subTaskId, context)
```

> **判据**：**凡是要写回去的，就不要把「可变的行内状态」交给消费方**。读走快照（只读投影）、写走命令（目标值），二者形状不同是正常的——快照是**读**的投影，命令是**写**的意图，不必对称。

**同一语义的入参可为 `null` 时，直接复用既有方法，不要为「少传两个 null」新增重载**（2026-10-01 W10）：执行失败回写原先调 `SubTaskService#block(Long)`，端口已有 `block(Long, String, Long)`——**`block(id, null, null)` 与 `block(id)` 逐字等价**（提供方仅记 `blockedAt`）。此时应**复用 + 在契约 javadoc 写明 null 语义**，而不是新增一个 `block(Long)` 重载：端口每多一个方法就多一处需要维护的契约面，而换来的只是调用点少写两个 `null`。

**「提供方派生字段」优先于「消费方复制常量或比字符串」（2026-10-01 W11 固化）**：当消费方需要一个**由提供方领域常量决定**的布尔/派生值时，三种做法里只有一种对：

```text
❌ 消费方 import 提供方常量再比较
   → 反向依赖（§6），计数不降；且端口化为快照后常量根本拿不到
❌ 消费方硬编码字面量（如 kind.equals("ASSUMPTION")）
   → 提供方常量值一改就【静默失效】——编译不报错、测试可能仍绿
✅ 由【提供方映射器】在产出快照时顺带算好，作为快照字段透传
   → 判定责任留提供方、常量单源、消费方零判定
     例：AttachmentRef.contentLoadable（W7）
         UncertaintySnapshot.assumption（W11：= Uncertainty.KIND_ASSUMPTION.equals(kind)）
```

> **判据**：**「判断依据属于谁，判定就由谁做」**——这与「能力判定按归属域二分」（W8）同源，只是发生在**数据契约**而非**行为契约**上。
> **为什么不能做成独立查询**（如 `isContentLoadable(id)` / `isAssumption(id)`）：那会让提供方**每条都回查一次实体**（+N 次 DB 往返、随条数线性增长）；顺带算进快照则是**零额外往返**。
> **代价**：投影器多一处派生逻辑 ⇒ 必须在投影器 javadoc 逐条登记「本层有哪些派生字段、依据什么」，否则后人会以为它「只做纯投影」。当前 `SubTaskSnapshotProjection`（`task.projection`）登记了两处（`dependsOn` 归一化、`assumption` 等值判定）。
>
> **★命名与落点（2026-10-17，`LOG-20261017-002`）**：这类「提供方侧纯内存投影」**不放 `{domain}.service.impl`**（该包**只**容纳 `{接口名}ServiceImpl`，见 §8.1），也**不得**占用 `*Mapper` 后缀（§17 保留给 MyBatis）—— 统一置入 `{domain}.projection` 包并以 `XxxProjection` 命名。

***

## 7.3 Adapter

Adapter 用于：

```text
跨域接口适配
外部协议适配
旧接口兼容
第三方能力适配
```

禁止为了简单调用新增 Adapter。

只有存在：

```text
协议差异
依赖方向问题
职责隔离
兼容要求
```

时才使用。

***

## 7.4 异步执行器（@Async 与线程池）

### 7.4.1 `@Async` 必须显式命名执行器

```java
// ❌ 禁止
@Async
public void onSomething(SomeEvent event) { ... }

// ✅ 要求
@Async("appEventExecutor")
public void onSomething(SomeEvent event) { ... }
```

**理由**：无参 `@Async` 的落点是**运行期**注入的，取决于「容器里恰好有几个 `TaskExecutor`」——这个数字会随别人新增线程池而变，编译器、静态检查、代码评审全都看不出来，而且不报错。

真实事故（详见 `LOG-20261023-007`）：容器里出现第二个 `ThreadPoolTaskExecutor` 后，两件事同时发生——按类型注入报「required a single bean, but 2 were found」；7 处无参 `@Async` 的落点从 `SimpleAsyncTaskExecutor`（无池、无上限、每次新建线程）悄悄变成 `chatStreamExecutor`（core=4 的对话池），后台派发 / 评审 / 报告生成开始抢占对话线程，线程名还显示成 `chat-stream-N`，排查时看不出真实来源。

### 7.4.2 池的 `@Bean` 返回类型写接口 `Executor`

```java
// ✅ 项目惯例（helloai-start/config/*ExecutorConfig.java 全部一致）
@Bean("appEventExecutor")
public Executor appEventExecutor() {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    ...
    return executor;
}
```

声明为具体类 `ThreadPoolTaskExecutor` 会让该池**额外成为 `TaskExecutor` 候选**，参与「默认执行器」的争夺，进而影响所有无参 `@Async` 与按 `TaskExecutor` / `ThreadPoolTaskExecutor` 类型的注入。只要池是按名 `@Async("xxx")` 使用，不暴露具体类型没有任何损失。

### 7.4.3 注入执行器时 `@Qualifier` 必须写在构造参数上

项目**没有** `lombok.config`（未配置 `lombok.copyableAnnotations`），因此字段上的 `@Qualifier` 不会出现在 `@RequiredArgsConstructor` 生成的构造参数里：

```java
// ❌ 退化为纯类型注入
@RequiredArgsConstructor
public class XxxController {
    private final @Qualifier("chatStreamExecutor") ThreadPoolTaskExecutor exec;
}

// ✅ 手写构造器，@Qualifier 落在参数上
public XxxController(@Qualifier("chatStreamExecutor") ThreadPoolTaskExecutor exec) {
    this.exec = exec;
}
```

### 7.4.4 池按「阻塞形态」隔离，不按「模块」隔离

判据是**这个任务会不会长时间阻塞、丢了会怎样**，而不是它属于哪个域：

| 池 | 承载 | 拒绝策略取向 |
|---|---|---|
| `chatStreamExecutor` | 对话流式订阅（用户直接等待） | 任务不丢 |
| `appEventExecutor` | 后台事件（用户不直接等待） | 任务不丢（丢则流程停在中间态） |
| `chatAttachmentParseExecutor` | 附件解析（CPU + IO，大文件） | 任务不丢 |
| `doorbellExecutor` | 响铃（第三方慢消费） | 可丢（有轮询兜底） |

现状档位见 `helloai-start/config/*ExecutorConfig.java` 与 `helloai-api/config/ChatStreamConfig.java`，本表只给取向、不复述参数。

***

# 8. Service 规范

## 8.1 当前 Service 结构

当前项目业务 Service 统一采用：

```text
{domain}.service
    XxxService

{domain}.service.impl
    XxxServiceImpl
```

Controller 和跨域调用：

```text
只依赖 XxxService
```

不得依赖：

```text
XxxServiceImpl
```

> **★`{domain}.service.impl` 的收容口径（2026-10-17 明确，`LOG-20261017-002`）**：该包**只容纳** `XxxServiceImpl` —— 包内**任何**非 `XxxServiceImpl` 命名的 Java 文件均为违规，按下列方式归位：
>
> | 形态 | 处置 |
> |---|---|
> | **无接口**的实现类（含事务边界 Bean、`Impl` 语义要求「实现某接口」） | **补接口**（接口置 `{domain}.service`）+ 实现改名 `XxxServiceImpl`；消费方改为**经接口注入** |
> | **纯内存投影 / 映射助手**（零 DB、零状态） | 迁出到 `{domain}.projection`，以 `XxxProjection` 命名（**不得**占用 `*Mapper`——§17 保留给 MyBatis） |
> | 跨域适配器 | 迁出到 `{domain}.adapter`（§7.3） |
> | 具名 `record` / `interface` | 若因父包即接口等技术原因必须留在该包，须**显式豁免登记** |
>
> 自查：`find . -path "*/main/java/*service/impl/*" -name '*.java' ! -name '*ServiceImpl.java'` 应**为空**。

***

## 8.2 Service 职责

Service 负责：

```text
业务规则
事务边界
数据查询
业务状态变化
跨 Service 编排
一致性控制
```

Service 不负责：

```text
HTTP 协议细节
前端页面逻辑
MQ 基础设施配置
复杂 UI 数据格式
```

***

## 8.3 ServiceImpl 不要变成“万能类”

如果一个 Service 同时包含：

```text
解析
LLM 调用
数据库编排
协议构造
状态机
MQ
文件处理
统计
```

应评估拆分。

拆分优先按照：

```text
业务职责
```

而不是：

```text
方法数量
```

***

# 9. 类规模治理

类规模不是绝对规则，而是复杂度预警。

建议：

| 规模         | 处理方式         |
| ---------- | ------------ |
| < 400 行    | 正常           |
| 400\~600 行 | 关注           |
| 600\~800 行 | 新增功能前评估职责    |
| > 800 行    | 原则上不得继续无脑堆功能 |
| > 1000 行   | 必须进行拆分评估     |

同时关注：

```text
构造器依赖数量
方法数量
职责数量
分支复杂度
外部依赖数量
```

***

## 9.1 什么时候应该拆

满足以下任意情况时优先考虑拆分：

```text
一个类存在明显的两个以上业务职责
```

例如：

```text
RequirementClarifyService
    ├── 意图识别
    ├── Web Search 编排
    ├── Reply Parser
    └── Confirm Card Protocol
```

这种情况适合按职责拆分。

***

## 9.2 什么时候不要拆

以下情况不要为了“行数”机械拆：

```text
一个强内聚状态机
一个简单 CRUD Service
一个非常稳定的领域对象
一个生命周期完整的小型业务闭环
```

不要出现：

```text
FooService
FooManager
FooHelper
FooUtil
FooProcessor
FooHandler
```

每个只有十几个方法、相互转发的情况。

***

# 10. Controller 规范

Controller 只负责：

```text
1. 接收请求
2. 参数校验 / 转换
3. 调用 Service
4. 返回结果
```

禁止：

```text
Controller → Mapper
Controller → QueryWrapper
Controller → SQL
Controller → @Transactional
Controller → 复杂业务判断
Controller → MQ 业务编排
```

***

## 10.1 返回值

统一：

```java
R<T>
```

例如：

```java
return R.ok(data);
```

失败：

```java
return R.fail("message");
```

业务异常：

```java
throw new BizException("message");
```

由：

```text
GlobalExceptionHandler
```

统一处理。

***

# 11. DTO / Entity

## 11.1 Entity

业务实体通常：

```java
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("xxx")
public class Xxx extends BaseEntity {
}
```

Entity 只描述数据库持久化模型。

***

## 11.2 禁止 Entity 重复定义 BaseEntity 字段

如果 BaseEntity 已包含：

```text
id
deleted
createBy
updateBy
createTime
updateTime
remark
```

业务 Entity 不得重复定义。

***

## 11.3 DTO

API 层：

```text
Request DTO
Response DTO
```

放在：

```text
helloai-api
```

Controller：

```text
DTO → Service
Service → DTO / VO
```

原则：

> API 层不要直接暴露数据库 Entity。

### 11.3.1 计数口径（2026-10-07 固化，可执行）

**违规判定**：`helloai-api/**/controller/*Controller.java` 中，**带 `@RequestMapping` /
`@GetMapping` / `@PostMapping` / `@PutMapping` / `@DeleteMapping` / `@PatchMapping`
注解的 public 方法**（即 HTTP 端点），其**方法签名**（返回类型或入参）出现
`com.helloai.core.<domain>.entity.*` 类型，即记 1 处违规。

计入：

```text
返回类型   R<Entity> / R<List<Entity>> / R<IPage<Entity>> / ResponseEntity<Entity>
入参       @RequestBody Entity / 裸 Entity 形参
```

不计入：

```text
private 方法            内部映射器（如 private XxxResponse toResponse(Entity e)）
                        实体不越 API 边界，属正确写法，不误伤
port record / VO / DTO  TaskView / SubTaskView / *Response / *Request 等非 Entity 类型
局部变量                Task t = taskService.getById(id);
```

**计数单位 = 方法**（每个违规端点计 1，与签名是否换行无关）。

**冻结基线（2026-10-07）**：**19 处 / 8 控制器**。

```text
响应侧（返回类型含 Entity）        17 处 / 7 控制器
请求侧（返回为 VO，仅入参为实体）   2 处 / 1 控制器  —— AdminPromptController.create / .updateById
```

> 历史口径并存说明（本次法证还原）：
> `13/5` = 仅单实体返回 + 请求侧；`17/7` = 返回侧全量（含 List/IPage）；
> `19/8` = 返回侧全量 + 请求侧。三者互不矛盾，当前**以 19/8 为准**。

**校验**：`scripts/powershell/verify-code-style-p0-layer.ps1 -StaticOnly`
（红线：违规数不得 > 19；下降提示刷新基线）。

> 本口径只冻结、不要求本次清偿。清掉这 19 处会改动 API 响应契约，须与 `helloai-ui` 联动，
> 单独立项。

***

# 12. ID 与状态

## 12.1 ID

业务主键：

```text
Long
ASSIGN_ID
```

禁止新业务主键使用：

```text
String UUID
```

除非存在明确的外部协议需求。

***

## 12.2 状态

禁止：

```java
if (status == 3)
```

使用：

```java
SubTaskStatus.REVIEW
```

状态机必须明确合法状态转换。

***

# 13. 状态机

复杂业务状态必须集中定义状态流转。

例如：

```text
PENDING
  ↓
ASSIGNED
  ↓
IN_PROGRESS
  ↓
REVIEW
  ├── DONE
  └── REWORK
```

禁止：

```text
在多个 Service 方法中散落状态转移规则。
```

对外状态操作：

```text
claim
start
submit
complete
rework
block
```

等方法必须：

```text
先校验合法状态
再修改状态
```

***

# 14. 事务规范

## 14.1 默认规则

业务写操作默认：

```java
@Transactional(rollbackFor = Exception.class)
```

事务边界优先放在：

```text
Service
```

***

## 14.2 哪些操作必须考虑事务

以下场景必须使用事务：

```text
多表写入
状态变化 + 业务记录
业务写入 + Outbox
多实体一致性更新
跨 Service 的同一业务事务
```

***

## 14.3 单语句写操作

如果是：

```text
单实体
单条 UPDATE / DELETE
不存在跨实体一致性要求
```

可以根据实际情况不增加事务。

但必须确保：

```text
不存在依赖当前事务边界的后续操作。
```

如果该方法要求：

```text
必须在调用方事务内执行
```

必须在接口 / Javadoc 明确说明。

***

## 14.4 不允许滥用事务

不要：

```text
@Transactional
public void querySomething() {
}
```

只读查询默认不增加事务。

***

## 14.5 独立事务（REQUIRES_NEW）的唯一正当用途：旁路写入

```java
@Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
```

**只允许**用于「**观测 / 旁路数据**」—— 写失败不应影响主业务结果的那类写入
（活动日志、审计快照、埋点、指标投递）。

**理由（2026-10-21 实测）**：`REQUIRED`（默认）传播下，旁路写入的失败会让
PostgreSQL 把整个事务标记为 aborted；外层即便 `catch` 掉异常并打印「不影响主流程」，
提交时仍抛：

```text
UnexpectedRollbackException: Transaction rolled back because it has been marked as rollback-only
```

即 **「best-effort 旁路」在 `REQUIRED` 下是假象**。

**禁止**把业务日志改成 `REQUIRES_NEW`（如注册 / 状态变更的审计）—— 那会出现
「业务已回滚、日志却说成功」的假记录。这类日志必须与业务同事务。

**落地约束**：

1. 调用点若在**同类内部**（`private` 方法），`@Transactional` **不生效**（Spring AOP 代理边界）
   ⇒ 抽成独立 Bean（范例：`SubmissionActivityRecorder`），**不要**用 self-injection。
2. 该 Bean 的 Javadoc 必须写明「为何不直接改被调用服务的传播行为」（CODE_STYLE §2.3）。
3. **已登记例外（`B4-2` / `B-3`，2026-12-15）：跨实例协调状态**——`GitTaskLockService` 的任务锁租约行
   （`git_task_lock`）的 acquire / renew / release 使用 `REQUIRES_NEW`。锁行是跨实例协调状态而非业务数据：
   外层事务未提交时其他实例必须立刻看见取得 / 续期 / 释放；若并入外层事务，同一连接上的行列锁会阻塞
   他实例抢锁直到外层提交（自锁），且续期在另一连接命中 0 行会被误判为被抢占。除「旁路数据」与本条
   同类协调状态外不得扩大适用范围。

***

# 15. 乐观锁

使用：

```java
@Version
```

更新优先：

```java
updateById(entity)
```

禁止手动：

```sql
version = version + 1
```

禁止绕过 MyBatis-Plus 乐观锁机制。

***

# 16. 数据库规范

数据库：

```text
PostgreSQL
```

时间字段优先：

```text
timestamptz
```

Java：

```text
OffsetDateTime
```

***

## 16.1 Flyway

数据库结构变更必须使用：

```text
Flyway migration
```

禁止直接修改已经执行过的历史 migration。

正确方式：

```text
V23__xxx.sql
V24__new_change.sql
```

版本号必须递增。

***

## 16.2 数据库命名

推荐：

```text
snake_case
```

例如：

```text
sub_task
execution_record
review_record
```

***

## 16.3 JSONB

JSONB 映射**必须**使用项目自带的 `PgJsonbTypeHandler`：

```java
@TableField(typeHandler = PgJsonbTypeHandler.class)
private Map<String, Object> context;
```

或者：

```java
@TableField(typeHandler = PgJsonbTypeHandler.class)
private XxxContext context;
```

**禁止使用 MyBatis-Plus 内置的 `JacksonTypeHandler`**（2026-10-21 实测修订）：

`JacksonTypeHandler` 写侧调用 `PreparedStatement#setString`，参数以 `varchar` 发出，
PostgreSQL **拒绝**将 varchar 隐式转为 jsonb：

```text
ERROR: column "detail" is of type jsonb but expression is of type character varying
```

`PgJsonbTypeHandler`（`helloai-core/.../shared/handler/`）继承前者、仅覆写写侧的
`setNonNullParameter`，用 `PGobject(type="jsonb")` 包装，读侧行为完全一致。
它同时兼顾「避免 `stringtype=unspecified` 连接串参数」——那是绕过手段，不得进生产。

> **★显式声明优先于全局注册**：`MyBatisPlusConfig` 已把 `Map` / `HashMap` / `List` / `ArrayList`
> 全局注册为 `PgJsonbTypeHandler`，但 `@TableField(typeHandler = ...)` 的显式声明会覆盖它。
> **改一处不够，必须逐个实体核对**（实测漏改 17 处显式声明，见 `LOG-20261021-001`）。
>
> **例外**：列类型实为 `text` 的字段（如 `task_iteration.depends_on` / `rejection_history`）
> 保持 `JacksonTypeHandler`——写 `PGobject(jsonb)` 到 text 列会引入类型不匹配。
> 判定口径：以 `information_schema.columns` 的 `data_type='jsonb'` 为准，**不以注释为准**。

优先使用：

```text
类型安全对象
```

而不是全部使用：

```text
String
```

***

# 17. MyBatis / Mapper

Mapper 只负责：

```text
数据库访问
SQL
持久化映射
```

业务逻辑放：

```text
Service
```

禁止：

```text
Mapper 中编排业务流程
```

禁止：

```text
跨域 Service 直接调用其他域 Mapper
```

***

# 18. 查询规范

查询必须考虑：

```text
数据量
索引
分页
N+1
批量查询
```

尤其禁止：

```java
for (...) {
xxxMapper.select...
        }
```

如果数据量可能较大：

```text
优先批量查询
```

例如：

```text
提取唯一 ID
    ↓
IN 查询
    ↓
Map 分组
    ↓
回填结果
```

***

# 19. N+1 查询

以下模式必须警惕：

```text
查询 100 条主记录
        ↓
循环查询 100 次子表
```

优先：

```text
主表查询
    ↓
提取 ID
    ↓
批量查询子表
    ↓
Map 分组
    ↓
组装
```

如果确实只能逐条查询：

```text
必须有明确理由。
```

***

# 20. Redis

Redis 用于：

```text
缓存
上下文
去重
临时状态
分布式锁底层存储
```

禁止把 Redis 当成：

```text
关系数据库
```

***

## 20.1 Key

统一使用：

```text
helloai:{domain}:{resource}:{id}
```

示例：

```text
helloai:context:subtask:123
```

***

## 20.2 TTL

临时数据必须设置 TTL。

禁止新增：

```text
永不过期临时 Key
```

除非有明确设计。

***

# 21. 分布式锁

当前只允许两类实现：

```text
定时任务单例锁 → ShedLock
业务互斥锁     → Redisson RLock
```

禁止新增：

```text
RedisTemplate.setIfAbsent
```

手写分布式锁。

***

## 21.1 ShedLock

用于：

```text
@Scheduled
```

防止多实例重复执行。

示例：

```java
@Scheduled(fixedRate = 30_000)
@SchedulerLock(
        name = "subTaskTimeout",
        lockAtMostFor = "PT60S"
)
public void scan() {
}
```

规则：

```text
name 使用稳定任务名
lockAtMostFor 必须合理
不要自行实现 token + unlock
```

***

## 21.2 Redisson

用于：

```text
业务级互斥
请求级互斥
动态 key
```

示例：

```java
RLock lock = redissonClient.getLock("review:lock:" + subTaskId);

if (!lock.tryLock(0, 120, TimeUnit.SECONDS)) {
        return;
        }

        try {
        // business
        } finally {
        if (lock.isHeldByCurrentThread()) {
        lock.unlock();
    }
            }
```

原则：

```text
显式 leaseTime
```

禁止无明确理由使用：

```java
lock.lock();
```

***

# 22. 定时任务

定时任务统一放：

```text
helloai-job
```

规则：

```text
@Scheduled
+
ShedLock（除非属于明确豁免任务）
+
幂等
+
可观测日志
```

已登记豁免（每实例固有、必须各副本独立执行，登记于此以免每次评审重复讨论）：

```text
NotificationEventHub    # 站内消息 SSE 心跳（25s；连接表在进程内，按实例广播，跨副本重复执行无副作用）
WorkbenchEventHub       # 工作台 SSE 心跳（25s；同上，先于 notification 存在，同类豁免）
GitTaskLockService#renewHeldLocks   # 任务交付锁租约续期（60s；B4-2/B-3，heldTasks 为进程内集合，每实例只续自己持有的租约；ShedLock 单实例执行会让其他实例断租）
```

除上列外新增 `@Scheduled` 必须进 `helloai-job` 并带 `@SchedulerLock`；如确需新豁免，在本清单登记理由。

定时任务不得：

```text
直接操作业务 Mapper
```

应该：

```text
Job
 ↓
Service
```

***

# 23. RabbitMQ

MQ 用于：

```text
异步解耦
跨域事件
Agent 调度
执行结果
补偿
通知
```

***

## 23.1 Producer

消息发送必须考虑：

```text
消息 ID
Publisher Confirm
Mandatory
失败处理
幂等
```

***

## 23.2 Consumer

Consumer 必须考虑：

```text
幂等
ACK
异常
重试
DLX
```

当前消费者统一使用：

```text
AbstractIdempotentConsumer
```

或项目已有等价基础能力。

***

## 23.3 ACK

核心原则：

> **消息不能在业务状态无法恢复之前被 ACK。**

当前执行链必须保持：

```text
持久化必要的执行记录
        ↓
ACK
        ↓
异步执行
        ↓
更新 execution_record
```

禁止：

```text
先 ACK
    ↓
再持久化唯一业务记录
```

否则 JVM 在中间崩溃可能导致：

```text
消息丢失
且无法追踪
```

***

# 24. Outbox

涉及：

```text
数据库业务变更
+
MQ 事件
```

必须优先考虑 Outbox。

正确模式：

```text
业务变更
   +
Outbox Event
   ↓
同一数据库事务
   ↓
提交
   ↓
异步 Relay
   ↓
RabbitMQ
```

***

## 24.1 禁止

禁止：

```text
业务事务提交
    ↓
再直接发送 MQ
```

如果 MQ 发送失败：

```text
数据库已经成功
消息却丢失
```

***

# 25. Outbox 状态

推荐：

```text
PENDING
   ↓
SUCCESS
```

失败：

```text
PENDING
   ↓
FAILED
   ↓
重试
   ↓
人工介入
```

Outbox 补偿任务必须：

```text
幂等
可重复执行
可观测
```

***

# 26. 异常处理

业务异常：

```java
throw new BizException("xxx");
```

统一由：

```text
GlobalExceptionHandler
```

处理。

Controller 不应：

```java
try {
        ...
        } catch (BizException e) {
        }
```

除非存在明确的协议转换需求。

***

# 27. 日志

日志必须包含能够定位业务上下文的字段。

例如：

```text
subTaskId
taskId
agentId
executionId
eventId
traceId
```

推荐：

```java
log.info(
    "任务状态变更: subTaskId={}, from={}, to={}, agentId={}",
    subTaskId,
    oldStatus,
    newStatus,
    agentId
    );
```

禁止只有：

```text
任务完成
发送失败
执行失败
```

这种无法定位上下文的日志。

***

# 28. 日志级别

```text
INFO
正常业务生命周期

WARN
可恢复异常 / 降级 / 重试 / 数据异常

ERROR
真正需要关注的失败
```

禁止：

```text
正常重试
正常 fallback
正常用户输入错误
```

全部使用 ERROR。

***

# 29. TraceId

请求链路使用：

```text
traceId
```

并通过：

```text
MDC
```

进入日志。

异步任务 / MQ / Agent 执行链路必须尽量保持：

```text
traceId
+
业务 ID
```

可追踪。

***

# 30. Agent 架构

Agent 层是 HelloAI 的核心能力之一。

基本链路：

```text
Planner
   ↓
Task / SubTask
   ↓
Agent Dispatcher
   ↓
Agent Executor
   ↓
AI Model / MCP / Tool
   ↓
Execution Record
   ↓
Callback
   ↓
Task State
   ↓
Review
```

***

## 30.1 AgentExecutor

负责：

```text
执行 AgentTask
调用具体 Agent 能力
返回 AgentResult
```

不负责：

```text
Task 状态机
Review 业务逻辑
Planner 决策
```

***

## 30.2 AgentRouter

负责：

```text
根据角色 / 能力选择 Agent
```

不要把：

```text
业务状态判断
```

全部塞进 Router。

***

## 30.3 AgentTask

用于描述：

```text
subTaskId
role
prompt
context
workingDir
```

原则：

> AgentTask 是执行输入，不承担业务状态。

***

## 30.4 AgentResult

用于描述：

```text
output
tokenUsage
errorMsg
finishReason
```

执行结果和业务状态更新分离。

***

# 31. Planner

Planner 负责：

```text
需求理解
需求澄清
任务规划
任务拆解
Agent 选择
搜索
```

Planner 不负责：

```text
真正执行代码
直接修改任务执行结果
Review
```

***

# 32. Planner Chat

Planner Chat 的职责：

```text
用户
 ↓
对话
 ↓
需求理解
 ↓
必要时澄清
 ↓
形成可执行需求
```

如果增加输入优化能力：

```text
用户当前输入
      ↓
PromptEnhancer
      ↓
优化结果
      ↓
用户确认
      ↓
Planner Chat
```

***

## 32.1 PromptEnhancer

PromptEnhancer 只做：

> **当前用户输入的语义增强和结构化表达。**

输入：

```text
当前用户输入
```

输出：

```text
优化后的用户输入
```

第一阶段：

```text
不读取完整 Conversation
不调用 MCP
不查询数据库
不执行代码
不执行 Planner
不创建 Task
```

***

## 32.2 PromptEnhancer 的语义保护

优化过程中：

```text
不能改变用户明确表达的业务含义。
```

禁止：

```text
用户：最低底价

优化后：
qualityStatus
```

禁止擅自创造：

```text
数据库表
字段
接口
路径
业务规则
```

允许：

```text
结构化
补充表达
整理业务逻辑
整理边界条件
提出待确认事项
```

***

# 33. Reviewer

Reviewer 负责：

```text
结果核验
代码审查
质量判断
返工建议
Review Record
```

Reviewer 不负责：

```text
Planner 任务拆解
Agent 执行
用户输入优化
```

***

# 34. MCP

MCP 是：

```text
外部工具 / 外部能力接入协议
```

MCP 的使用必须由业务 Agent / Planner / Executor 根据任务需要决定。

禁止：

```text
PromptEnhancer
    ↓
直接执行 MCP
```

Prompt 中可以表达：

```text
可以使用 postgres_oa MCP 查询数据库校验。
```

但：

```text
“描述需要使用工具”
```

与：

```text
“实际执行工具”
```

必须严格区分。

***

# 35. Skill

Skill 用于：

```text
角色能力说明
Prompt 约束
领域知识
操作规范
```

Skill 不等同于：

```text
Java Service
```

也不应该把大量业务逻辑直接写入 Skill。

如果逻辑需要：

```text
事务
数据库
状态机
权限
一致性
```

应该落到代码中。

## 35.1 平台能力接线规则

平台能力接线按能力类型区分：

```text
LLM 可调用能力（对话、检索、搜索等生成性能力）→ 技能包（SkillPackage）+ 契约层注入（AgentTask.skills）
程序化能力（确定性逻辑、第三方 API、DB 操作等）→ ToolRegistry / 工具回调（ToolCallbackContributor）
```

禁止：

```text
域内 Service 直给 LLM（绕过技能包与统一注入挂点）
```

例外（双轨边界）：

```text
子任务执行链继续走 ExecutionCommand.requiredSkills（既有链路，与契约层注入并行）
```

契约层统一注入挂点（同步 LLM 调用在 checkCapability 之后、调执行器之前统一获得技能解析注入）：

```text
PlatformAgentExecutionService.execute / executeStream
AgentTask.skills（空不注入，行为零变化）
```

新增能力接线检查：LLM 可调用能力必须登记技能包 + 至少一个 AgentTask.skills 挂点；程序化能力必须经工具注册端口（ToolCallbackContributor / 工具回调），不得给 LLM 直插域内 Service。

***

# 36. LLM Provider

LLM Provider 属于：

```text
system
```

负责：

```text
模型配置
Provider 信息
模型信息
平台级 LLM 配置
```

具体 Agent 使用什么模型：

```text
由 Agent / Router / 配置策略决定
```

禁止在业务代码中大量硬编码：

```text
model = "xxx"
```

***

# 37. LLM 调用规范

LLM 调用必须考虑：

```text
timeout
异常
重试
token
模型
traceId
上下文
```

AI 调用失败不能导致：

```text
业务线程永久阻塞
```

必须有：

```text
合理 timeout
```

***

# 38. Prompt 规范

Prompt 分为：

```text
System Prompt
User Prompt
Context
Tool Description
```

原则：

```text
职责单一
变量明确
避免隐式上下文
不要把业务规则散落在 Java 字符串中
```

复杂 Prompt 应优先：

```text
独立资源文件
```

或：

```text
独立 Prompt Template
```

而不是在 Service 中拼接几百行字符串。

***

# 39. Resource 规范

资源文件：

```text
helloai-core/src/main/resources
```

典型：

```text
mapper/
scripts/
skills/
prompt/
```

读取资源：

```text
ClassPathResource
```

禁止：

```text
硬编码本机绝对路径
```

例如：

```text
E:\workspace\...
/Users/xxx/...
```

***

# 40. 配置规范

配置类：

```java
@ConfigurationProperties
```

命名：

```text
XxxProperties
```

例如：

```text
AgentProviderProperties
MossThreadPoolProperties
ReviewProperties
```

配置前缀：

```text
小写 + 点号
```

例如：

```yaml
helloai:
  agent:
    ...
```

***

# 41. 配置默认值

新增配置：

```text
尽量提供合理默认值。
```

但以下情况除外：

```text
缺失配置必须阻止应用启动
```

例如：

```text
生产环境必须配置的 Secret
```

不得使用：

```text
fake-secret
123456
```

作为默认生产凭据。

***

# 42. 安全规范

禁止：

```text
密码写入代码
API Key 写入代码
Token 写入代码
数据库密码提交 Git
```

敏感配置：

```text
application-local.yml
环境变量
Secret
```

具体采用项目现有配置体系。

***

# 43. 权限规范

> **口径修订（2026-09-13，BASE-4.4）**：本节原口径为「`/api/admin/**` 必须经过 Admin 授权，
> 禁止仅因为『用户已经登录』就允许 Admin API」。随角色体系落地（NORMAL_USER / GUEST），
> 该口径与事实冲突——业务只读页面（Agent 管理 / Team 组合 / Browser 会话 / 质量看板 /
> 打卡上班）的数据接口仍位于 `/api/admin/**` 前缀下，角色闸会在动作码之前把非管理角色全部拦成 403。
> 现修订为：**授权一律由动作级权限码承担**，路径前缀只承担「平台账号 vs 外部 Agent」的通道区分。

认证与授权分离：

```text
Authentication（你是谁）      AuthInterceptor：平台账号 Sa-Token 会话 / 外部 Agent API Key
    ↓
Authorization（你能干什么）   @SaCheckPermission 动作级权限码 + Sa-Token StpInterface
```

核心规则：

```text
接口授权一律以「动作级权限码」为准，
不以路径前缀或单一角色代替授权判定。
```

- **管理面路径**（`/api/admin/**`）：由 `AdminOnlyInterceptor` 限定为**平台账号**
  （拒绝外部 Agent 的 API Key，其不进 Sa-Token 会话体系）；角色与动作差异一律由权限码承担。
- **禁止**「路径在前缀下即视为已授权」：新增管理面接口必须声明动作级权限码；
  读接口若确认为「登录即可读」，须在专项目档中显式登记为已定口径（不允许静默无授权）。
- **外部 Agent 通道**（`/api/mcp/**` 等）不得加动作码注解（见《基础架构调整实施计划》§10 红线）。
- **唯一事实源**：`sys_permission` + `sys_role_permission` + `sys_user_role`
  （经 Sa-Token `StpInterface` 读取），不建第二套权限体系、不做权限双写。
- **不依赖角色判定的例外**：`/api/admin/**` 的「是否为管理角色」不再由拦截器判定，
  由该接口自身的动作码决定（如 `user:view` / `llm-provider:view`）。

***

# 44. 前端 API 路径

前端 API 路径统一通过：

```text
helloai-ui/src/api/paths.ts
```

维护。

禁止在多个页面中散落：

```javascript
request('/api/xxx')
```

新增接口：

```text
先增加 paths.ts
再由 API 模块引用。
```

路径参数统一：

```text
encodeURIComponent
```

避免重复编码。

***

# 45. 前端 Vue

项目使用：

```text
Vue 3
Element Plus
```

页面原则：

```text
结构清晰
状态明确
API 调用集中
避免页面直接承担复杂业务逻辑
```

***

## 45.1 页面职责

Vue 页面负责：

```text
展示
交互
表单
调用 API
页面状态
```

不应该：

```text
在页面中复制大量业务规则。
```

***

## 45.2 API

建议：

```text
页面
 ↓
api/*.ts
 ↓
HTTP
```

不要：

```text
多个页面重复写请求 URL
```

***

# 46. 前端复杂度治理

当一个 Vue 页面同时包含：

```text
大量 API
大量状态
大量弹窗
大量计算逻辑
大量业务规则
```

应考虑拆分：

```text
components/
composables/
api/
utils/
```

但同样：

> 不为了文件数量而机械拆分。

***

# 47. 测试

新增重要业务逻辑必须考虑测试。

优先测试：

```text
状态机
权限
事务边界
幂等
MQ
Outbox
Prompt Parser
核心业务规则
```

***

## 47.1 单元测试

适合：

```text
纯业务逻辑
状态转换
Parser
Calculator
Policy
```

***

## 47.2 集成测试

适合：

```text
数据库
Redis
MQ
Spring Bean
事务
Mapper
```

B 级集成测试资产（2026-09-29 建立，审计建议 #5）：

```text
位置：helloai-start/src/test/java/com/helloai/it/（*IT 命名，surefire 默认不跑）
基础：ItContainers（postgres pgvector/pgvector 0.8.0-pg16 / redis 7.2.5-alpine / rabbitmq 3.12.14-management-alpine 容器单例）
     + ItTestApplication（无 @EnableScheduling，调度由测试显式触发）
     + AbstractItTestBase（@DynamicPropertySource + seed 直插 + awaitUntil 轮询）
用例：FlywayMigrationIT（迁移全量 apply）/ MqExecutionCommandConsumerIT（幂等消费）
     / AgentCommandOutboxIT（三表同事务 + relay 闭环）/ AgentExecutionRecordCasIT（状态机 CAS）
门禁：scripts/ci/ci-gate.sh 门禁 5 —— 无 Docker 时输出 [NOT RUN]，不判 FAIL（协作规约 §27）
约束：外部 LLM 等真实代价边界用 @MockitoBean 隔离（如 RuntimeTurnExecutor / ChatModel），
     DB / Redis / MQ / 事务本体必须真实；禁用裸 sleep 等待，用 awaitUntil 轮询。
```

***

# 48. 验证方式

代码修改后至少根据影响范围执行：

```text
编译
单元测试
相关集成测试
依赖方向检查
前端检查
启动检查
```

后端基本验证：

```bash
mvn -pl helloai-start -am compile
```

如果修改 MQ / 数据库 / Spring 配置：

```text
必须增加对应启动或集成验证。
```

> **串行化约定**：同工作树同一时刻只允许一个 mvn/门禁进程；并发会互相删 `target/classes` 致 `ClassNotFoundException`（2026-10-06 实测两次踩踏）。
>
> 应用在跑（classpath 指向 `*/target/classes`）时运行门禁须加 `--no-clean`：`bash scripts/ci/ci-gate.sh --no-clean`，跳过 `clean` 以保留运行中应用的类文件。
>
> **共享工作树提交约定**：多人共用同一工作树时，索引（index）会被并发 `git add` 互相污染——裸 `git commit` 会把他人已暂存的文件一并带入你的提交（2026-10-07 实测：一次 `git commit` 误并入他人 15 个文件）。故提交**必须显式锁定路径**：`git commit -- <文件1> <文件2> …`，**禁止裸 `git commit`**（除非确认索引中仅有你的文件）。此约定是上述「同工作树串行」规则的配套例外（串行针对 mvn/门禁，本约定针对 git 索引）。

***

# 49. 自动化校验

能通过脚本检查的规则：

> **优先脚本化，而不是继续增加 Markdown 文字。**

例如：

```text
verify-dependency-direction.ps1
verify-admin-authz.ps1
verify-code-style-p1-ui-sync.ps1
```

自动化检查优先覆盖：

```text
跨域依赖
权限
前端 API 路径
Mapper 登记
禁止模式
```

***

# 50. AI Coding Agent 开发协议

HelloAI 经常使用：

```text
Qoder
Trae
Cursor
Claude Code
Codex
```

等 AI Coding Agent 进行开发。

因此 AI 修改代码必须遵守以下协议。

***

## 50.1 修改前

必须先：

```text
1. 找到真实代码
2. 找到调用方
3. 找到接口
4. 找到实现
5. 找到配置
6. 找到数据库 / MQ / MCP 等相关依赖
```

禁止：

```text
仅凭类名猜测代码结构。
```

***

## 50.2 先搜索，再修改

修改一个类之前：

```text
搜索类
    ↓
搜索接口
    ↓
搜索调用方
    ↓
搜索相关字段
    ↓
搜索配置
    ↓
确认影响范围
```

***

## 50.3 最小修改原则

AI 不得因为一个小需求：

```text
重构整个模块
```

除非：

```text
现有结构已经阻碍需求实现
```

***

## 50.4 优先复用

新增代码前必须搜索：

```text
是否已有相同 Service
是否已有 Mapper
是否已有工具类
是否已有 DTO
是否已有状态枚举
是否已有异常
是否已有配置
是否已有 Prompt
是否已有 MCP
```

禁止：

```text
同能力创建第二套实现。
```

***

## 50.5 禁止猜测

AI 不得擅自创造：

```text
数据库字段
数据库表
接口
文件路径
业务规则
状态
枚举值
MCP 工具
```

如果无法确认：

```text
保留不确定性
```

或者：

```text
向用户确认。
```

***

## 50.6 文档与代码冲突

如果：

```text
CODE_STYLE
    ≠
实际代码
```

AI 必须：

```text
先确认当前代码事实
```

然后：

```text
如果代码正确：
更新文档

如果代码错误：
修代码

如果无法判断：
暂停并询问。
```

禁止：

```text
为了满足旧文档
强行把当前代码改回旧实现。
```

***

## 50.7 不新增平行架构

禁止出现：

```text
OldService
NewService
V2Service
EnhancedService
```

仅仅为了绕开旧代码。

如果确实需要新架构：

```text
明确迁移策略
```

并最终：

```text
删除旧路径。
```

***

# 51. AI 修改复杂类的规则

如果目标类：

```text
> 800 行
```

AI 在继续增加大量逻辑之前，必须先判断：

```text
是否已经存在职责混杂？
```

但：

```text
本次需求 ≠ 自动触发全类重构
```

正确方式：

```text
先完成需求
+
必要时抽取本需求涉及的独立职责
```

不要：

```text
借需求之名
重写整个 Service。
```

***

# 52. AI 修改数据库的规则

涉及数据库：

```text
先查看 Entity
再查看 Mapper
再查看现有 SQL
再查看 migration
再查看调用方
```

新增字段必须考虑：

```text
数据库
Entity
DTO
Mapper
查询
写入
前端
兼容旧数据
```

禁止：

```text
只修改 Entity
不修改数据库。
```

***

# 53. AI 修改 MQ 的规则

涉及 MQ：

```text
先查看 Producer
再查看 Exchange
再查看 Queue
再查看 RoutingKey
再查看 Consumer
再查看 ACK
再查看幂等
再查看 DLX
```

禁止只修改其中一个环节。

***

# 54. AI 修改 MCP 的规则

涉及 MCP：

```text
先确认 Tool 定义
再确认参数
再确认调用方
再确认异常处理
再确认超时
```

禁止：

```text
仅凭 Tool 名称猜参数。
```

***

# 55. AI 修改 Prompt 的规则

Prompt 修改属于：

```text
业务行为修改
```

不能简单视为：

```text
字符串修改。
```

修改 Prompt 后必须检查：

```text
输入
输出
变量
上下文
Tool
JSON 格式
边界情况
```

Prompt 如果承担核心业务规则：

```text
必须有对应测试样例。
```

***

# 56. Prompt Enhancement 测试原则

PromptEnhancer 至少测试：

```text
简单需求
模糊需求
接口修改
数据库修改
Bug 修复
性能优化
MCP 请求
多条件业务规则
```

重点检查：

```text
语义是否保持
字段是否保持
数字是否保持
接口是否保持
工具名称是否保持
约束是否保持
```

禁止：

```text
用户说 A
AI 自己变成 B。
```

***

# 57. Git 修改原则

提交前检查：

```text
是否存在无关文件修改
是否存在调试代码
是否存在临时日志
是否存在本地绝对路径
是否存在密钥
是否存在无关格式化
```

禁止：

```text
一次功能提交顺便修改几十个无关文件。
```

***

# 58. 重构原则

HelloAI 已经经历多轮重构。

后续重构必须遵循：

```text
先发现问题
    ↓
证明问题真实存在
    ↓
明确收益
    ↓
最小范围重构
    ↓
验证
    ↓
删除旧代码
```

禁止：

```text
因为“感觉不够优雅”
```

就进行大规模架构重构。

***

# 59. 重构触发条件

以下情况可以触发重构：

```text
明显循环依赖
跨域 Mapper 直连
同一能力出现多套实现
核心 Service 持续膨胀
大量重复代码
状态机散落
事务边界错误
MQ 一致性问题
安全问题
性能问题
AI 修改错误率明显升高
```

***

# 60. 不触发重构的情况

以下通常不值得单独重构：

```text
命名略有不同
一个类多几十行
某个方法还能更优雅
某个工具类还能再抽象
某个 DTO 可以换成另一种写法
```

除非：

```text
已经形成实际维护成本。
```

***

# 61. 代码质量目标

HelloAI 的目标不是：

> “代码看起来像教科书。”

而是：

> **代码结构能够支撑持续快速迭代，并且让人和 AI 都能安全修改。**

核心指标：

```text
边界清晰
依赖单向
职责明确
修改可控
失败可追踪
数据可恢复
AI 可理解
```

***

# 62. 新功能开发标准流程

新增功能推荐：

```text
需求
 ↓
确认业务边界
 ↓
搜索已有实现
 ↓
确定所属业务域
 ↓
确定调用链
 ↓
确定数据变化
 ↓
确定事务 / MQ / MCP
 ↓
实现
 ↓
测试
 ↓
自动化校验
 ↓
更新必要文档
```

***

# 63. 新增文件前检查

新增类前问：

```text
这个类是否真的需要？
```

如果答案是：

```text
“只是为了符合某种设计模式”
```

则不要新增。

如果答案是：

```text
“已有类职责已经明显不同”
```

才新增。

***

# 64. 最终提交前 Checklist

## 架构

- [ ] 所属业务域正确

- [ ] 没有跨域直捅 Mapper

- [ ] 没有新增循环依赖

- [ ] 没有创建平行架构

- [ ] 没有无意义新增抽象

## Java

- [ ] 构造器注入

- [ ] Entity 没有重复 BaseEntity 字段

- [ ] 状态使用枚举

- [ ] Service 事务边界正确

- [ ] 异常统一处理

- [ ] 日志包含业务标识

## 数据库

- [ ] Migration 已增加

- [ ] Entity 已同步

- [ ] Mapper 已同步

- [ ] 索引已考虑

- [ ] 没有明显 N+1

## MQ

- [ ] Producer / Consumer 链路完整

- [ ] 消息幂等

- [ ] ACK 顺序正确

- [ ] DLX 正确

- [ ] Outbox 一致性正确

## Redis

- [ ] Key 命名统一

- [ ] 临时数据有 TTL

- [ ] 锁使用正确实现

- [ ] 没有新增手写 setIfAbsent 锁

## Agent / Planner

- [ ] Planner 不承担 Executor 职责

- [ ] Executor 不承担 Planner 职责

- [ ] Reviewer 不承担执行职责

- [ ] MCP 使用边界正确

- [ ] PromptEnhancer 不执行工具

- [ ] 新 LLM 可调用能力已登记技能包 + AgentTask.skills 挂点

- [ ] 新程序化能力已走工具回调（ToolCallbackContributor），未直给 LLM

## 前端

- [ ] API 路径使用 paths.ts

- [ ] 页面没有重复 URL

- [ ] 页面没有大量业务逻辑

- [ ] 修改范围可控

## AI Coding Agent

- [ ] 修改前已搜索真实代码

- [ ] 已搜索调用方

- [ ] 已搜索配置

- [ ] 没有根据猜测创建字段 / 接口

- [ ] 没有进行无关重构

- [ ] 没有新增重复能力

- [ ] 已执行必要测试 / 编译 / 校验

***

# 65. 一句话原则

如果只能记住这份规范的十句话：

```text
1. 先看代码，再写代码。

2. 先找已有能力，再新增能力。

3. 一个需求尽量只改一个闭环。

4. 业务域边界优先于类结构。

5. 跨域不要直捅 Mapper。

6. 一致性问题优先考虑事务、Outbox、幂等。

7. 定时任务用 ShedLock，业务互斥用 Redisson。

8. 不要为了设计模式而增加抽象。

9. AI 不允许猜测业务事实。

10. 让代码既适合人维护，也适合 AI 安全修改。
```

***

# 66. 规范维护原则

本文件只保留：

```text
当前有效规则
```

不记录：

```text
历史版本
重构过程
某次修复过程
某个具体 Bug
已经废弃的实现
```

这些内容分别进入：

```text
log/
doc/design/
HelloAI 项目基线文档.md
HelloAI 实现差距表.md
```

当代码事实发生长期变化时：

```text
先修改代码
    ↓
验证
    ↓
更新本规范
```

保证：

> **CODE\_STYLE 永远描述当前有效工程规则，而不是项目历史。**

<br />
