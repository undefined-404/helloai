# HelloAI 文档体系说明

> **文档治理版本：V2.2**（2026-10-09：新增 `plan/` 计划·方案层；`review/` 回归纯报告；已实施方案归位 `archive/implemented/`。上一版 V2.1 于 2026-09-30 收口：`design/` 准入规则 + `Status/Scope` 头 + 引用完整性修复 + 旧链口径清理）
>
> 本目录采用“当前事实 → 目标架构 → 演进差距 → 实施计划/方案 → 架构决策/日志”的单一主线。
>
> **权威优先级：代码/可验证事实 > 项目基线 > 目标架构 > 实现差距 > 实施计划 > 历史归档。**
>
> **分类与准入规则详见 [`文档体系分类与治理规则.md`](文档体系分类与治理规则.md)**（本文件为索引 + 读取顺序；该文件为分类规则 + 流转纪律）。

## 1. 权威文档

| 文档 | 职责 | 当前开发是否直接依据 |
|---|---|---|
| `HelloAI 项目基线文档.md` | 当前代码和已落地能力 | ✅ |
| `HelloAI 目标架构.md` | 稳定目标边界 | ✅ |
| `HelloAI 实现差距表.md` | Current → Target 差距（**只记当前状态，随迭代就地更新**） | ✅ |
| `archive/implemented/HelloAI 重构实施计划.md` | 已实施的历史重构计划（归档；当前实施顺序见 `plan/` 下在册计划索引） | — |
| `HelloAI_CODE_STYLE.md` | 代码与工程规范 | ✅ |
| `HelloAI_AI开发协作规约.md` | AI Agent 开发行为规约（生命周期 / 验证体系 / 红线） | ✅ |
| `文档体系分类与治理规则.md` | 文档分类、准入规则与流转纪律（元文档） | 参考 |

## 2. 专项设计

`design/` 只保留仍然具有独立技术价值且会影响后续实现的专项设计。

**准入规则（2026-09-30 确立，与《目标架构》§0 维护规则 3 同源）**

1. `design/` **只收设计文档**。过程性产物一律出列：
   - 实测 / 排查 / 复核 / 审计报告 → `review/`
   - 已执行的改造方案 / 缺陷修复方案 / 预研方案 → `archive/implemented/`
2. 每份设计文档必须在 H1 之后声明 **`Status` / `Scope` 头**：`Status` 取 `Implemented | Partial | Planned | Non-goal` 四值，`Scope` 写清边界与**不含项**，并给出差距表锚点（`G-0xx`）。
3. 进度百分比与逐条差距**只以 `HelloAI 实现差距表.md` 为唯一事实源**，`design/` 不复述数字。

当前主线：

| 文档 | Status | 差距锚点 |
|---|---|---|
| `Agent_Runtime.md` | `Implemented` | G-002 · G-003 |
| `Agent_Event_Stream.md` | `Partial` | G-001 |
| `Skill_Capability.md` | `Partial` | G-004 |
| `Sandbox_Provider.md` | `Partial` | G-005 |
| `Planner_Capability_Awareness.md` | `Implemented` | G-010 |
| `Requirement_Package_Uncertainty.md` | `Implemented` | G-011 |
| `HelloAI 需求包方案选择与反目标契约设计（2026-12-02）.md` | `Planned` | `G-011` / `G-033`（`SP-1` / `SP-2`） |
| `HelloAI 工作台与需求对话边界设计（2026-12-02）.md` | `Planned` | `G-059`（`CR-1`） |
| `HelloAI 工作台转任务充分性分流设计（2026-12-02）.md` | `Implemented` | `G-059`（`SP-15`） |
| `HelloAI 草案拆解质量改造设计（2026-12-16）.md` | `Partial` | `G-025` / `G-066` |
| `HelloAI 需求转任务设计（2026-12-16）.md` | `Partial` | `G-025` / `G-066` / `G-027` |
| `design/adr/ADR-001-run-turn-step-model.md` | （ADR） | — |
| `design/adr/ADR-002-embedding-provider.md` | （ADR · Accepted 2026-10-11） | `G-019` |

> **2026-09-30 出列记录（design/ 只留设计文档）**：
> - 改造 / 修复方案 → `archive/implemented/`：`HelloAI_契约层能力注入与最终报告整合改造方案.md`、`HelloAI_外部Agent执行通道缺陷修复方案.md`（均为**已实施**）；
> - 报告类 → `review/`：`HelloAI_附件存储一致性排查报告.md`、`HelloAI_外部Agent_v3反馈代码级复核.md`、`HelloAI 文档治理审计.md`（命名规范化为「（2026-09-07）」）；
> - 资产类 → `helloai_avatar/`：`HelloAI_登录页原创AI虚拟人物生成提示词.md`（与生成产物同目录）。

> **代码侧同名概念**：`helloai-core/src/main/resources/onboarding/{role}/guide.md` 是**外部 Agent 接入手册**（交付 ZIP 内仍名为 `SKILL.md`），不属于文档体系。
> 能力包另在 `helloai-core/src/main/resources/skills/plugins/*.md`——**「接入手册」与「能力包」是两件事，禁止混用 SKILL 一词**。

## 2.1 引用完整性规则（2026-09-30）

文档迁移后，**引用必须同步修**。本次治理修复了 **137 处**失效路径引用，覆盖三类来源：`scripts/`（脚本头 Ref 注释，最多）、生产代码 javadoc（`Doorbell*` / `*Properties` / `prompts/*.md` 等）、`doc/`（权威文档与专项设计）。

**不修的失效引用（有意保留）**：

1. `archive/**` 与 `log/**` 内指向旧路径的引用——它们是**当时事实的现场记录**，改写等于篡改历史；
2. `helloai-start/src/main/resources/db/migration/V*.sql` 注释里的已归档方案路径——**Flyway 对已应用迁移做 checksum 校验，改注释会导致 `flyway validate` 失败**，故登记不改（涉及 V1 / V62~V73 共 12 处，指向 `archive/implemented|reference/` 下的 Phase0/1/2 方案）；
3. 裸文件名引用（如 javadoc 里的 `prompts/subtask-review.md`）——同目录唯一，按名可解析，保留可读性。

> **补充（2026-10-09）**：上列 1~3 为「**路径变更型**」失效引用（有意保留）；**若被引用对象被整体删除/退役（非路径变更），其引用不再可解析、必须改写** —— 详见 [`文档体系分类与治理规则.md`](文档体系分类与治理规则.md) **§7 例外②**（`C-NN` 编号退役即实例：43 处文件名引用 + 134 处锚点同批改写）。
>
> 新增/移动文档后，请用「引用完整性」自检：搜索旧路径字符串是否仍有命中，命中的活文档必须同批修正。

## 2.2 调研文档（`research/`）

`research/` 收集**对外部项目 / 方案 / 技术的调研与借鉴分析**，回答「别人怎么做的、哪些值得借鉴、哪些明确不抄」。

**准入规则**

1. 只收**调研 / 借鉴 / 预研**类文档，`Status` 固定用 **`Analysis`**（不改变实现、不承诺排期）。
2. 调研得出的**可执行结论**若进入实施，另立 `design/` 设计文档或差距表条目，**不在 `research/` 里写排期与进度**。
3. 引用外部源码时必须标明**勘察口径**（`[实测]` 附 `路径:行号` / `[推断]` 单列），不可验证的实现不得当已确认事实。

| 文档 | Status | 主题 |
|---|---|---|
| `Octop全库借鉴分析_综合版.md` | `Analysis` | 合并沙箱/技能/WebAgent 与全库两份分析 · 含对既有结论的实测裁决 · §10 按**性质**分档（不承载排期）、§10.6 为借鉴项索引；硬约束 1 订正（2026-10-09） |
| `AgentTeams最新版借鉴分析_Java落点.md` | `Analysis` | AgentTeams v1.0.1→v1.2.2 演进对照 · `A1~A16` 借鉴项 · §七为借鉴项索引（不承载排期）、**§八事实核查表逐条标注勘察口径**（`[实测]`/`[推断]`/`[未核实]`）（2026-10-09） |
| `AgentTeams_Octop_源码复核与helloai借鉴对照.md` | `Analysis` | 两项目源码独立复核 · Fork/Return/沙箱/外部Agent/RAG 四主题对照 · §六为借鉴项索引 + 硬约束 1 订正、硬约束 2 转为 `REF-6.5`（2026-10-09） |
| `helloai四能力完善优先级与借鉴路线.md` | `Analysis` | 用户裁定四项优先级（skills > 备份/恢复 > 沙箱 > RAG；**同日两项调整：Fork 收缩为 WONTFIX、沙箱降级为条件触发**）· **§三排序块已移出**、§六为落点索引（`REF-x.y`），含实现判断勘误（2026-10-09） |
| `helloai借鉴清单_四项之外_完整版.md` | `Analysis` | 四项之外 A/B/C/D 四档借鉴清单 · 判据级与明确不抄 · §汇总为落点索引 · **全部来源行已补 `[实测]` + `路径:行号`**（2026-10-09） |
| `Agent 运行时开源选型参考（2026-10-12）.md` | `Analysis` | 外部 agent runtime（DSH / octop-harness）与 Java 等价物（LangGraph4j）选型；结论「借鉴 > 替换」（2026-10-12） |
| `HelloAI 自建 java-harness 可行性分析（2026-10-12）.md` | `Analysis` | 照 DSH / octop-harness 自建可独立运行 Java harness 的可行性；结论：从零 ≈45k–50k 行 / 10–24 人月，改走「按 DSH 补半套」（2026-10-12） |
| `HelloAI 内部 agent 内核收敛与借鉴思路（2026-10-12）.md` | `Analysis` | 内部内核收敛轴「可见面收敛」（L1 工具集 / L2 技能目录 / L3 上下文）+ `D1~D4`·`E1` 落点（引流 `REF-8`）；**§1.5~§1.7 追加**：DSH 调用链源码复核 / 角色形态与 LLM 全生命周期（14 节点 + 2 旁路）/ 抄袭影响面评估与两条红线；**只答「别人怎么做、会碰什么」，不含排期与进度**；非设计、非计划（2026-10-12，§1.5~§1.7 于 2026-10-13 补登） |
| `HelloAI 对话式澄清与模式切换对照调研（2026-12-02）.md` | `Analysis` | superpowers / ZLAgent / Task Master / Dify / DeepSeek 网页版对照：clarify 应是回复路由而非模式门（2026-12-02） |
| `HelloAI superpowers 规划链对照调研（2026-12-02）.md` | `Analysis` | superpowers 五技能源码对照（brainstorming / writing-plans / 执行评审）· 借鉴项按依赖与风险排序（不承载排期）· §6 为两份外部分析的复核与订正记录（2026-12-02） |

## 2.3 计划与方案（`plan/`）

`plan/` 承载**进行中 / 待执行 / 待拍板**的实施计划、方案与执行清单——这是 `design/`（稳定设计）与代码（已落地）之间的**行动层**。

**准入规则**

1. 只收**计划 / 方案 / 执行清单与预案**；已成文的稳定设计 → `design/`，对既成事实的检查 / 审计结论 → `review/`，外部调研 → `research/`。
2. 每份建议声明 `Status`（`Active | Done | Superseded`）+ 依据 + 日期。
3. **执行完成后必须迁入 `archive/implemented/`** 并标 `Done`，`plan/` 只保留进行中项。

| 文档 | 主题 |
|---|---|
| `HelloAI 重构实施计划.md` | 业务主线实施顺序（Event Stream → Dual Executor → AgentRuntime → Capability；2026-10-09：备份/恢复提前到 Sandbox 之前，Fork WONTFIX 后 Event 消费面回到 Recovery 收尾） |
| `HelloAI_RM存量缺口清偿计划（2026-10-04）.md` | 代码质量路线图 RM5/6/8/9 分轮清偿（**RM9 未动，仍在办**） |
| `HelloAI 上线核对清单.md` | **只在部署环境可验**的核对项（口径：本地可验项归各专项验证集，不进本清单）；首节「备份/恢复（`REF-2`）」三条：镜像内 `pg_dump`、服务器侧首次真备份、停机恢复路径 C 演练 |
| `HelloAI 借鉴落地实施计划.md` | 借鉴落地专项（`REF-x.y`，已登记进《差距表》§0 编号口径表）：技能可装配 > 备份/恢复 > RAG（可后置）+ 四项之外 A 档 + `REF-6` 判据登记 + `REF-7` 工作详情快照；含各组验证集与文档回填口径。已裁定：Fork 收缩（`D-2026-10-09-5`）、**REF-3 沙箱降级为条件触发**与 **REF-7 新增**（`D-2026-10-09-6`）。**当前版本与逐项 `Status` 以文档头 / 各节为准，本索引不复述（避免腐烂）** |
| `HelloAI 计划编排与排期总览.md` | 各计划之间的**依赖与冲突视图 + 统一执行次序**（编排视图，**不承载状态**）；含 2026-10-12 横向比对（陈旧快照冲突 / 无编号待排项 `D1~D4`·`E1`）与 `T0~T3` 分层排期 |

> **2026-10-09 出列记录（`plan/` 只留在办项）**：3 份**已执行完成**的方案 / 清单迁入 `archive/implemented/` 并标 `Done` —— `HelloAI_V2回归测试方案（2026-10-04）.md`、`HelloAI_全面复测清单（2026-10-06）.md`、`deploy-checklist-arch-collect-2026-10.md`。
>
> **2026-10-12 出列记录**：`HelloAI 基础架构调整实施计划.md`（`BASE-1.x`~`BASE-4.x` 批次一~四全部 PASS + 6 项技术债清零）迁入 `archive/implemented/` 并标 `Done`；同批从 §1 权威文档表与本节表格摘出。残留两项归差距表 `G-013`（`active-timeout` 过期触发未实测 + `McpAuthFilter` 有意设计），**不在该专项范围**。

## 2.4 对外手册（`manual/`）

`manual/` 是对外交付的**使用手册**：回答「怎么用」，随接口演进；不承载内部架构决策与进度数字（进度只认《实现差距表》）。

| 目录 | 主题 |
|---|---|
| `executor-duty/` | 外部执行者（Agent）职责手册（`00-manual-contract` ~ `06-consistency-audit` + 拼装产物 `manual-assembled.md`） |
| `helloai-integration-guide/` | 第三方接入指南 + 端到端演练记录 |
| `platform-backup-restore/` | 平台备份与停机恢复流程（`runbook.md`：能力边界 / 备份判据 / 恢复三路径与三门 / 停机清单） |

## 2.5 报告（`review/`）

`review/` 收**对既成事实的检查结论**（审计 / 代码级复核 / 排查 / 独立验证 / 优先级与决策分析），属**时间点快照**：
不承诺排期、**不含待执行动作** —— 待执行的方案与清单一律归 `plan/`（见 [治理规则](文档体系分类与治理规则.md) §3.5）。

文档按**日期或主题**命名（如 `…审计报告（2026-10-02）.md`、`HelloAI_外部Agent_v3反馈代码级复核.md`）。
**本表不逐份维护** —— 该目录文档增删频繁，写死列表必然腐烂；**全量以目录为准**，新报告在对应 `LOG-YYYYMMDD-NNN` 的
「### 关联」段登记出处即可。

## 3. 历史文档

`archive/` 中的文档只用于追溯背景、已完成的设计和被替代的方案。**冻结只读。**

| 子目录 | 存什么 |
|---|---|
| `archive/implemented/` | 已执行完成的改造 / 修复 / 预研方案、Phase 执行方案 |
| `archive/legacy/` | V2 文档体系重组前的旧事实源快照与旧体系文档 |
| `archive/log/` | 已归档的月度 Log（如 `2026-09.md`） |
| `archive/reference/` | 只读参考资料（架构设计参考 / 长期思路 / 历史进度） |

各子目录均带目录级 `README.md`（存放类型 + 准入规则 + 只读纪律）。

**禁止将 archive 中的文档重新当作当前 Roadmap 或架构入口。**

## 4. 读取顺序

AI 编程 Agent 修改代码前必须按以下顺序建立上下文：

```text
README.md
→ 文档体系分类与治理规则.md
→ HelloAI 项目基线文档.md
→ HelloAI 目标架构.md
→ HelloAI 实现差距表.md
→ plan/HelloAI 重构实施计划.md
→ 对应 design/ 专项文档
→ 代码
```

若历史文档与当前文档冲突，以当前文档和代码为准。

## 5. 脚本索引

`../scripts/README.md` 是验证与运维脚本的全量分类索引（82 个 PowerShell + 28 个 Shell + 1 Java 工具 + 1 SQL，按「验收 / 运维 / 外部 Agent 守护 / 一次性」分组），含各脚本前置条件、双平台对实现映射与已知问题。新增脚本前先查该索引。
