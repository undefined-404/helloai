# HelloAI git 能力核对报告（2026-12-13）

> **结论先行**：`plan/HelloAI git 能力集成实施计划（2026-11-24）.md` 的 13 项 `GT` 状态**无虚报**——逐位对读代码，无「文档说做了、代码没做」。但其中 **5 项「已完成」的闸门强度不足**，且有 **1 项业务前提整体缺位**（同项目任务串行），两者均不属「已做的没做」，而是「做了但拦不住」。
>
> **本报告只承载检查结论**：目标口径、批次与实施动作在 `plan/` 与 `design/`，不在本报告。

---

# 1. 核对范围与方法

- **对象**：`GT-0` ~ `GT-12` 共 13 项，按**链路上 13 个动作位**逐一读实现，不读注释结论。
- **口径**：只判「代码是否具备该动作」与「该动作的边界是否真的封住」两件事；不看测试数量、不看文档承诺。
- **证据等级**：本文标 `[实测]` 者为代码走查定位到方法名 + 行；未做真机者一律标「未构造反例」。

# 2. 结论一：13 项状态无虚报

其余 10 项（`GT-0` / `GT-1` / `GT-2` / `GT-3` / `GT-4` 已验部分 / `GT-5` / `GT-7` / `GT-9` / `GT-11` / `GT-10` 已验部分）逐位对读**与计划口径一致**。

下列 5 项功能存在、但闸门强度不足（`[实测]`）：

| 项 | 代码事实（方法名 + 行） | 判定 |
|---|---|---|
| 合并串行 `GT-8` | 锁作用域 = `GitMergeCoordinator#mergeExecutorIntoTask` 的 `doMerge` 段（`:155` `taskLocks.computeIfAbsent` → `:156` `lock.lock()` → `finally unlock`）；`GitBoundarySyncService#onSubTaskApproved` 的 verify(`:407`) / publish(`:425`) 在锁外 | 动作正确、**并发强度不足** |
| 验收机 | `AcceptanceVerifier.Result#publishable`（`:138`）= `PASSED` 或 `NOT_APPLICABLE`；`verify(taskId, subTaskId, command)` 不收 sha，沙箱跑 `/workspace/repo` 当前工作区 | **没验过可发布**、**验的不是要发的 commit** |
| reviewer 基于提交 `GT-6` | 复验走 `acceptanceCommand` 与 `mergedSha` 无绑定；`AcceptanceKind`（V125 已落库）只被 `DraftGateChecker` / `DeliveryEvidenceEvaluator` 消费，发布闸门不读 | 判据成立，但「哪个 commit」无锚 |
| 单向发布 `GT-12B` | 发布读本地任务分支 tip，不受 `mergedSha` 约束 | 单独看一致；与上一行叠加即成「验 A 发 B」 |
| 失败处置 | 验收/发布失败只 `markManual` 五码（`UNSETTLED_GIT_DELIVERY`），合并成功的 ref 不回退；`TaskLifecycleServiceImpl#findUnsettledGitDelivery`（`:164`）fail-close 收尾 | 有阻断、**无回退** |

**整体缺位一项**：存储是任务属性（`GitWorkspaceLocator#repoDir` / `#execRepoDir`），无 `project` / `workspace` / `TaskStatus.QUEUED` / 待执行计数 ⇒ 同一云端项目被不同任务各 clone 一份并行跑。

# 3. 结论二：三处「看起来是缺口、实际是设计」

下轮不要误修：

1. **`REVIEW_SIDE_MARKS` 不含 git 侧原因码**（`SubTaskReviewServiceImpl:146`）：git 标记的消费方是 `tryCloseTask` + 人工处置，评审出口若顺手清掉，「已发布」与「待人工」两个事实会互相覆盖。归因方向应是「谁清 git 标记」而非「把 git 码加进评审白名单」。
2. **`/workspace/repo` 保留完整 `.git`**：执行镜像是 `python:3.12-nogit` 且代提交守卫已挡写入，剥掉 `.git` 反而让平台侧取回/审计失去依据。
3. **`GitAuditReader` 无状态入参**：纯读取器不依赖状态机。

# 4. 结论三：文档分叉三处（已就地订正）

| 分叉 | 事实 |
|---|---|
| `design/HelloAI 交付编排能力设计.md` §3.5 | 原写「`git worktree` 隔离 + `task/<subTaskId>`」；JGit 7.8.1 无 `WorktreeAddCommand`、不解析 `commondir`，`plan` §0.3 早已改独立 clone |
| 差距表 `G-027` 目标列 | 同写 worktree |
| `research/…调研（2026-11-24）` §7.7 | 标题写「计划正文未改」，实际 7 条建议已全部采纳 |

订正处置见 §6 引用；`research` 只加口径订正注记、正文不改史。

# 5. 核对边界（未证实项）

1. **未复核**：外部反馈称「未过审的提交可能被带出」——`syncExecutorBranchForReview` 会把 exec 工作区 `reset --hard` 到执行者分支，但「是否真带出到下一子任务」需构造反例（驳回后查下一子任务 clone 的基线与审计基线），本报告不下结论。
2. **未真机**：全部结论为静态代码走查，不替代部署后端到端验收。
3. **未覆盖**：容器形态（`GT-10`）、外部 agent 在线路径（`GT-9③`）沿用原计划结论。

# 6. 引用材料

- 计划：`plan/HelloAI git 能力集成实施计划（2026-11-24）.md`（13 项口径与验收判据）
- 设计：`design/HelloAI 交付编排能力设计.md` §3.3 / §3.5 / §3.6
- 调研：`research/HelloAI git 能力集成与外部代码任务调研（2026-11-24）.md` §7.2 / §7.6 / §7.9
- 差距：`G-027` / `G-033` / `G-065` / `G-066`
- 过程与裁定：`log/2026-12.md` `LOG-20261213`
