# HelloAI 项目级工作区与 Git 交付闭环方案确认书（2026-12-13）

> **Status**: `Planned`
> **Scope**：
> - **含**：代码类任务从「云端项目」到「人工确认提交」的目标形态——`project` / `workspace` 数据模型、串行租约、候选集成、交付闸门判据、交付状态与证据包、任务级交付面板字段契约、开源实现借鉴边界。
> - **不含**：非代码产物类型的验收器实现；PR 形态与冲突自动解；平台自持浏览器；多 workspace 并行。
> **差距锚点**：`G-065`（闸门强度）、`G-066`（工作区与串行缺位）、`G-027`（项目级交付编排）、`G-033`（执行环境）
> **最后更新**：2026-12-13
>
> 本文是**设计**（怎么建）。实施批次与出口判据在 `plan/HelloAI git 能力集成实施计划（2026-11-24）.md`（`GT-13`）与 `plan/HelloAI 项目级工作区与串行交付实施计划（2026-12-13）.md`（`GT-14`~`GT-16`），本文不复制；核对与裁定过程见 `review/HelloAI git 能力核对报告（2026-12-13）.md` 与 `log/2026-12.md`。设计总览在 `design/HelloAI 交付编排能力设计.md` §3.10。

---

# 1. 一句话目标与三条不变量

**目标**：用户在工作台选中一个云端项目 → 平台只在本机保留**一份**该项目代码 → 会话里拆需求成计划 → 任务**按顺序**在同一个工作区里执行与验收 → 用户确认后才提交到远端。

**三条不变量**（后面所有设计都不得违反）：

1. **一个 workspace 只有一份项目代码**（不按任务 clone 整份项目；任务只是借用者）。
2. **同一时刻只有一个任务持有该 workspace 的执行权**（租约）；持有者不交付不放锁。
3. **平台永不自动写主干**（`master` / `develop`）；发布只推平台命名空间的分支，合并由用户决定。

<img src="../diagrams/workspace-serial-lifecycle.svg" width="680" alt="单 workspace 串行执行的最小生命周期循环" />

> 图 1：四步循环 + 租约。现状差别只有一处——今天代码是按 `task-{T}` 各自 clone 整份仓库（`GitWorkspaceLocator#repoDir`），所以「同一个项目」在磁盘上是 N 份，串行无从谈起。

---

# 2. 需求确认清单

## 2.1 要做的（16 项）

| # | 要做什么 | 做成什么样 | 差距锚点 |
|---|---|---|---|
| R1 | `project` 实体 | `id / name / repo_url / default_branch / credential_binding_id`；一个云端仓库一行 | `G-066` |
| R2 | `workspace` 实体 | `id / project_id / base_branch / head_sha / local_path / status`，**`UNIQUE(project_id, base_branch)`** 保证同项目同基线只有一份检出 | `G-066` |
| R3 | 会话与任务挂工作区 | `conversation.workspace_id`、`task.workspace_id`；工作台「选项目」即选定 workspace | `G-066` |
| R4 | 首次 clone 与就位 | 建 workspace 时 clone **一次**到 `{root}/workspace-{W}/repo`；后续任务只 fetch + 快进 | `G-066` |
| R5 | 串行租约 | `workspace_lease`（owner_task / TTL / heartbeat / 人工释放）；拿不到就是排队 | `G-066` |
| R6 | 排队可见 | `TaskStatus` 增 `QUEUED`；面板显示 `queuePosition / queueTotal` | `G-066` |
| R7 | 子任务独立 clone | 仍在 workspace 内：`workspace-{W}/exec/t{T}-s{S}/repo`，写隔离不变 | `G-066` |
| R8 | **候选集成**（先验后进任务分支） | 执行者分支 → 临时集成 clone 得 `candidateSha` → 验收/审核都针对它 → 全过才推进任务分支 | `G-065` |
| R9 | 验收按类型分档 | 代码任务 `NOT_DECLARED` / `NOT_EXECUTED` **拦发布**；文档类 `NOT_REQUIRED` 可放行；`ENVIRONMENT_UNAVAILABLE` 一律拦 | `G-065` |
| R10 | 三 sha 一致闸 | `verifiedSha == reviewedSha == publishedSha`，不等即 `DELIVERY_MISMATCH` 拦发布；锁覆盖「合并→验收→发布」全程 | `G-065` |
| R11 | 交付状态 9 态 | `NOT_REQUIRED … HUMAN_ACCEPTED / DELIVERY_BLOCKED`，与 `TaskStatus` 分开 | `G-065` |
| R12 | 交付证据包 | `repoUrl / baseSha / candidateSha / publishedSha / verifiedSha / acceptanceCommand / exitCode / 环境 / reviewRunId / publishedAt` | `G-065` |
| R13 | 四区交付面板 | 工作区 / 改动 / 验收 / 操作；人工验收通过、驳回返工、重跑 | —（新增能力） |
| R14 | checkout 与本地复核说明 | 面板给可直接粘贴的命令 + 需要的前提（分支名、sha、依赖） | —（新增能力） |
| R15 | 失败处置 | 验收/发布失败 ⇒ 任务分支 reset 回合并前 tip，原 tip 记 `rolledBackFrom`；标记保留 | `G-065` |
| R16 | 验收命令显式声明 | `verifiesCode` 与 `acceptanceCommand` 由 planner 在计划里写；关键词启发式降为兜底并补全 `make` / `go test` / `gradle` / `cargo` / `dotnet` | `G-065` |

## 2.2 明确不做的（8 项）

| # | 不做 | 依据 |
|---|---|---|
| N1 | 不引入 `git worktree` | JGit 7.8.1 无 `WorktreeAddCommand`、不解析 `commondir`；独立 clone 隔离等价（`research` §7.2） |
| N2 | 不整体嵌入 Orchestrator.inc / Agent Valley / Vibe Kanban | 会造出第二套任务事实源 |
| N3 | 不搬 AGPL 代码（Agent Valley） | 许可证边界：只借架构、判据、测试场景 |
| N4 | 不让 Agent push 主干 / 平台不自动合 master | 不可逆副作用 |
| N5 | 不做 PR 形态、不做冲突自动解 | 冲突即中止回 `BLOCKED`，保归因 |
| N6 | 平台不做自持浏览器 | `VU-4` 已裁定排除 |
| N7 | 不引入 Temporal 等工作流引擎 | 与 DB 状态机双写必分叉（判据 4） |
| N8 | 同一 workspace 不并行跑多个主任务 | 你的业务前提；并行只在子任务层（DAG 就绪）内成立 |

---

# 3. 数据模型（目标形态）

<img src="../diagrams/project-workspace-model.svg" width="680" alt="project → workspace → conversation / task 数据模型" />

> 图 2：四层 + 租约表。关键点：**仓库归属从 task 上移到 workspace**，`task` 只借不持有。

| 决策 | 理由 | 代价 |
|---|---|---|
| 仓库归 workspace，不归 task | 同一项目多任务共享一份代码，否则「串行」只是把 N 份副本排队 | 迁移：`task-{T}/repo` → `workspace-{W}/repo`；`GitWorkspaceLocator` 内部改解析，**20 处调用点零改动**（实测 `.repoDir` 13 + `.execRepoDir` 7；原写「80 处」为估值，2026-12-13 核正，见新计划 §2 第 4 条） |
| `UNIQUE(project_id, base_branch)` | 同一项目不同基线（如 `release/2.x`）允许各自一份；同基线只允许一份，从库层面挡「重复 clone」 | 建 workspace 需处理并发插入冲突 |
| 租约**单独一表**，不是 `workspace` 的列 | 租约要历史（谁持有过、为何释放），写在 workspace 行会被覆盖 | 多一次 join |
| 交付状态**落列**（`task.delivery_state`） | 面板、收尾闸、审计三方都要读；靠 `DONE + manualIntervention` 推导会分叉（判据 4） | 新增一列 + 状态迁移点 |

---

# 4. 交付状态与候选集成（最要紧的一段）

<img src="../diagrams/delivery-candidate-pipeline.svg" width="680" alt="交付状态机与候选集成流水线" />

> 图 3：上半是交付状态（独立轴），下半是候选集成流水。

**为什么必须先验后进**：现在 `GitBoundarySyncService#onSubTaskApproved` 的顺序是 merge(`:392`) → verify(`:407`) → publish(`:425`)。一旦 merge 成功，任务分支就已经含有该提交；验收失败只是「不发布」，那段失败的合并永远留在任务分支历史里。更麻烦的是 verify 跑的是 `/workspace/repo` 的**当前工作区内容**，而 `doMerge` 结束会切回 `originalBranch`——验的对象和要发的 commit 未必是同一份。

**候选集成怎么落**（不依赖 worktree）：

```text
执行者分支 a{n}（exec clone）
  → 在第二个独立 clone（integration clone）合并，得 candidateSha
  → 验收：在 candidate clone 上跑 acceptanceCommand，记 verifiedSha = candidateSha
  → 审核：reviewer 只看 candidateSha 的 diff
  → 三 sha 相等 ⇒ 把 t{taskId} 快进到 candidateSha（仅 FF）
  → publish ⇒ publishedSha = candidateSha ⇒ READY_FOR_HUMAN
```

**好处**：任务分支只含已通过集成验收的提交；验收失败不留历史；同一个 sha 贯穿验收/审核/发布，`G-065③` 的「验 A 发 B」不可能发生。

---

# 5. 交付面板（四区字段契约）

<img src="../diagrams/git-delivery-panel-wireframe.svg" width="680" alt="TaskGitDeliveryPanel 四区线框" />

> 图 4：四区线框。前端契约见 `helloai-ui/src/types/gitDelivery.ts`（`DeliveryState` 九态与四区接口）；后端真值来源见下表「真值落点」。

四区的字段即「后端必须给得出什么」的验收清单：

| 区 | 字段 | 真值落点 |
|---|---|---|
| 工作区 | 项目 / 仓库 / 工作区 id / `baseBranch` / `branch` / `headSha` / `leaseOwner` / `queuePosition` | project + workspace + lease（**R1/R2/R5**） |
| 改动 | `baseSha` / `mergedSha`（目标叫 `candidateSha`）/ 文件列表 / 行数 / 提交列表 / diff | JGit `DiffCommand` 现算，**不落库**（落库＝第二事实源） |
| 验收 | `kind` / `command` / `status` / `exitCode` / 环境 / `verifiedSha` / `publishedSha` / 一致性 / reviewer | `AcceptanceVerifier` 结论 + 交付证据包（**R9/R10/R12**） |
| 操作 | 查看 diff / 查看提交 / 验收日志 / 复制 checkout / 通过 / 驳回 / 重跑 | 聚合端点 + 人工动作接口（**R13/R14**） |

**若这四个区填不满**，说明表建错了——面板是数据模型的探针，不是装饰。

---

# 6. 可借鉴的开源实现（借什么 / 怎么借）

| 项目 | 值得借的模块 | 借法 | 不借 |
|---|---|---|---|
| **Orchestrator.inc**（Apache-2.0，Go） | `autoreview/coordinator.go` 的**幂等判定**（HEAD sha 是否已审、是否在跑、同 sha 是否已要求改、失败可否重试、重试上限）；`gitworktree` 的清理/孤儿回收/清理串行化判据；`pull_request_feedback` 的失败回流 | 移植**判据与测试场景**，落到 `subTaskId + attempt + sourceSha`；Java 重写 | 不嵌它的调度器、不引 Go 侧运行时 |
| **Agent Valley**（AGPL-3.0，TS/Bun） | `verification-gate.ts`（交付前验证、输出截断、超时+进程树终止、失败输出作为修复上下文、**环境变量白名单**）；`disk-budget.ts`；`safety-net.ts`（未提交改动保护） | 只借**架构和判据**；代码**不搬**（AGPL 义务） | 不搬源码、不引 Bun 运行时 |
| **Vibe Kanban**（已 sunset） | 文件级 diff + 行内评论 → 转返工输入；分支/PR/Checks/Review 同一界面 | 只作**产品参照**，Vue 自写 | 不引运行时、不装组件 |
| **OpenHands** | Issue-to-PR 自动化、Docker 执行、ACP 后端 | 仅作**可选 Executor Provider**；任务归属/分支/审核/发布仍归平台 | 不接它的 Git 主链 |
| **Claude Squad** | tmux + worktree 的极简隔离 | **跳过**（本平台已超出其范围） | — |

> 许可证一项是 Kimi 复核给的，**建议自行核对 LICENSE 文件后落纪律**（尤其 Agent Valley 的 AGPL 边界：链接/衍生/分发义务不同）。可借鉴的落点排序：`autoreview 幂等判据` > `验证门禁的环境/超时/变量白名单` > `diff 行内评论转返工`。

---

# 7. 对 Kimi 建议的逐条裁定

| 编号 | 它的建议 | 裁定 | 理由 / 落点 |
|---|---|---|---|
| K1 | 深读 worktree 生命周期（越界防护、已检出、删除失败修复、孤儿回收、未提交保留、清理串行化） | **形态不采纳，判据采纳** | worktree 无 JGit API；但它的六类判据已部分存在于本仓（配额 LRU 回收、脏工作区拒绝 checkout、按 taskId 加锁）。映射到 clone 生命周期即可，不新增 worktree |
| K2 | autoreview **幂等判定**（同 sha 不重复审、在跑不重入、失败重试有上限） | **强采纳**（价值最高的一条） | 落 `(subTaskId, attempt, sourceSha)`；同时补上「旧结论不得覆盖新提交」。直接补 `G-065③` 的锚 |
| K3 | CI/Review 意见回流**原执行者** | **部分采纳** | 保留本仓「新 attempt + 新分支 + 旧分支打标」形态（不照搬「回原 PR」）；补统一 `RepairRequest` 入口 + 次数/时间上限 |
| K4 | 许可证：Apache-2.0 可移植设计，AGPL 不搬代码 | **采纳为纪律** | 见 §6，标注「待自行核实」 |
| K5 | 代码任务「未声明验收命令」不得发布；规则写成 `approved && PASSED && verifiedSha==candidateSha` | **采纳** | 即 `G-065①` + `R10`；同时保留文档类 `NOT_REQUIRED` 放行 |
| K6 | 「先合并再验收」改「候选集成验收」 | **采纳** | 即 `R8`；用第二个独立 clone 实现，不依赖 worktree |
| K7 | 任务执行状态与 Git 交付状态分开（它列了 9 个值）+ 交付证据 | **采纳** | 九态与前端 `DeliveryState` 逐值一致（`NOT_REQUIRED` / `PREPARING` / `EXECUTING` / `VERIFYING` / `REVIEWING` / `INTEGRATING` / `READY_FOR_HUMAN` / `HUMAN_ACCEPTED` / `DELIVERY_BLOCKED`）；后端由 `R11` / `R12` 补齐 |
| K8 | 它建议的先后：正确性 → 自动修复 → 人工验收台 → worktree | **调整** | 把「workspace + 串行租约」提到闸门正确性之后、其余之前：它是业务前提，也决定面板「队列位次」有无真值；否则先做面板等于给空字段做 UI |
| K9 | OpenHands 只作执行后端 | 采纳（保持可选，不排期） | 与 `G-033` 执行环境维度一致 |
| K10 | Claude Squad 跳过 | 采纳 | 增量近零 |

**Kimi 没看到的三处**（避免按它的口径误判「已完成」，证据见核对报告 §2）：

1. 它称「按任务串行合并」——实际锁只包 `doMerge`，**验收与发布在锁外**；
2. 它建议「验收与审核都针对同一 `candidateSha`」——现状**连 `mergedSha` 都没往 `verify()` 传**，属改签名 + 改取代码方式，不是加字段；
3. 它未提**同项目多任务并行 clone** 这条业务前提冲突（`G-066`）。

---

# 8. 外部代码检查的三个反馈点（结论）

三条外部反馈的复核结论、证据与「哪条未证实」全部在 `review/HelloAI git 能力核对报告（2026-12-13）.md`。对本文有约束的只有两条：

- **代码任务的验收命令必须显式声明**（关键词启发式漏判 `make` / `go test` / `gradle` / `cargo` / `dotnet`）⇒ `R16`；
- **锁必须覆盖「合并 → 验收 → 发布」全程**（现状只包合并）⇒ `R10` / `R9`。

「未过审提交是否被带出」**未证实**，不进设计前提。

---

# 9. 批次依赖顺序

`GT-13` 不依赖工作区模型，可先独立开工；`GT-14` 以它为前提——失败处置口径先定，否则迁移期出现的失败案例无从判读。

| 顺序 | 批次 | 覆盖 | 前置 |
|---|---|---|---|
| 1 | `GT-13` | `R9` + `R10` + `R16` + 锁扩到「合并→验收→发布」+ 失败回退 | 无 |
| 2 | `GT-14` | `R1` ~ `R6` + 迁移 `task-{T}/repo` → `workspace-{W}/repo` | `GT-13` |
| 3 | `GT-15`（预留） | `R8` 候选集成 + `R11` / `R12` | `GT-14` |
| 4 | `GT-16`（预留） | `R13` / `R14` 面板接真值 + 聚合端点 | `GT-15` |

> **批次载体**：`GT-13` 在 `plan/HelloAI git 能力集成实施计划（2026-11-24）.md`；`GT-14`~`GT-16` 在 `plan/HelloAI 项目级工作区与串行交付实施计划（2026-12-13）.md`（2026-12-13 拆分：主题、归档边界与出口判据都不同，见该计划 §0）。

> **出口判据只在 `plan` 各批次内，本文不复制**。`WorkspaceStrategy` 抽象（`CLONE` / `LINKED_WORKTREE`）**不占号**，默认实现 `CLONE`，仅在实测磁盘/耗时成瓶颈时立项。自动修复闭环（`RepairRequest` 统一入口 + 重试上限）排在 `GT-15` 之后，不与正确性改造同批。

---

# 10. 六个决策点（裁定值）

| # | 问题 | 裁定 | 钉住的口径 |
|---|---|---|---|
| D1 | 验收/发布失败后本地任务分支怎么办 | **A 回退** | 任务分支 reset 回本次合并前 tip，原 tip 记 `rolledBackFrom`（不删 commit 对象）；标记保留 |
| D2 | 串行严格度 | **A 不可让位** | 持有者不交付不放锁；TTL 到期回收；人工强制释放须填原因并留历史行 |
| D3 | 任务级验收命令由谁声明 | **A + B 兜底** | planner 显式写 `verifiesCode` 与 `acceptanceCommand`；没写按 BUILD 类要求补；补不出即未声明 |
| D4 | 代码任务「未声明验收命令」 | **A 拦发布** | `NOT_DECLARED` / `NOT_EXECUTED` 拦；文档类 `NOT_REQUIRED` 放行；`ENVIRONMENT_UNAVAILABLE` 一律拦 |
| D5 | 交付状态存哪 | **A 落列** | `task.delivery_state`（9 态），面板 / 收尾闸 / 审计同读一列 |
| D6 | 外部 agent 提交可见性 | **A 不变** | 仍推任务分支到远端；`GT-12B` 链不动 |

**两条边界**：

1. `D1` 的回退**只回退任务分支 ref**，不回退执行者分支、不动远端已发布分支；已发布后才失败走人工处置，不自动 reverse-push。
2. `D2` 的「不可让位」只约束**主任务**；同一任务内子任务仍按 DAG 并行，子任务层的锁只扩作用域、不新增语义。

---

# 11. 批次与决策点映射

| 批次 | 落哪个决策 | 覆盖需求 |
|---|---|---|
| `GT-13` | `D1` / `D3` / `D4` | `R9` / `R10` / `R16` |
| `GT-14` | `D2` | `R1` ~ `R6` |
| `GT-15`（预留） | `D5` | `R8` / `R11` / `R12` |
| `GT-16`（预留） | — | `R13` / `R14` |

> `GT-15` / `GT-16` 为预留号，不进进度总览，避免空号被当已完成；展开时按 `plan` §5 登记。

---

# 12. 引用材料

- 核对与裁定过程：`review/HelloAI git 能力核对报告（2026-12-13）.md`、`log/2026-12.md` `LOG-20261213`
- 计划：`plan/HelloAI git 能力集成实施计划（2026-11-24）.md`（`GT-13` 批次与出口判据）、`plan/HelloAI 项目级工作区与串行交付实施计划（2026-12-13）.md`（`GT-14`~`GT-16`）
- 调研：`research/HelloAI git 能力集成与外部代码任务调研（2026-11-24）.md` §7.2 / §7.6 / §7.9
- 设计：`design/HelloAI 交付编排能力设计.md` §3.3 / §3.5 / §3.6 / §3.10
- 差距：`HelloAI 实现差距表.md` `G-027` / `G-033` / `G-065` / `G-066`
- 面板骨架：`helloai-ui/src/types/gitDelivery.ts`、`helloai-ui/src/api/gitDelivery.ts`、`helloai-ui/src/views/task/components/TaskGitDeliveryPanel.vue`
- 图：`diagrams/workspace-serial-lifecycle.svg`、`diagrams/project-workspace-model.svg`、`diagrams/delivery-candidate-pipeline.svg`、`diagrams/git-delivery-panel-wireframe.svg`
- 外部对照：[OrchestratorInc/agent-orchestrator](https://github.com/OrchestratorInc/agent-orchestrator)（Apache-2.0）、[first-fluke/agent-valley](https://github.com/first-fluke/agent-valley)（AGPL-3.0）、Vibe Kanban（sunset）、OpenHands、Claude Squad —— 许可证与 sunset 状态须自行核验
