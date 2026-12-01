# HelloAI git 能力集成实施计划（2026-11-24）

> **状态**：Active
> **范围**：git 能力集成专项（平台代 clone / 审计 / 执行者分支 / 渐进提交 / reviewer 验证 / 合并隔离 / 单向发布）；不含 worktree、PR 形态、页面运行时验收。
> **差距锚点**：`G-033`（承载体）、`G-027⑤⑥`（Git 线）、`G-037`（`repoPath` 前置）。
> **最后更新**：2026-12-01
> **当前进度**：13 项中 **11 项已完成**（`GT-0` / `GT-1` / `GT-2` / `GT-3` / `GT-5` / `GT-6` / `GT-7` / `GT-8` / `GT-9` / `GT-11` / `GT-12`），**2 项部分完成**（`GT-4` / `GT-10`）。`GT-9③` 于 2026-12-01 两轮真机闭环（`b2b056a`、`fca9769`；后者同时修复 `verifiesCode` 漏判 `python3`）。`G-027` 的 `V1` 按 Trae 无头执行判闭合（Qoder 证据后补），`V3`/`V4` 改判不适用，`V5` 保留在 `G-027`；剩余以 **`GT-4` 可选真机**、**容器形态 `GT-10`** 为主。
> **历史记录**：[批次演进记录与真机证据（2026-11-30 归档）](<../archive/reference/HelloAI git 能力集成实施计划（2026-11-24）· 批次演进记录（2026-11-30 归档）.md>) —— 逐批次交付、订正、反证与真机日志都在该文件，只读。
> **本文约定**：只保留**当前口径 / 验收判据 / 未完成动作**；新批次的过程证据追加到归档文件，不再回灌主文档。

---

# 0. 目标与范围

## 0.1 要解决的问题

平台已有「任务 → 静态 DAG → 派发 → 执行 → 审核 → 报告」内循环，但代码类任务缺少一条可审计的 git 闭环：仓库如何进入执行环境、改了什么、提交在哪里、审核依据哪份代码、多 agent 如何隔离、产出如何单向发布。本计划补齐这条闭环。

## 0.2 五小步

| 步骤 | 任务 | 出口 |
|---|---|---|
| 第 0 步 | `GT-0` 可行性实测 | 六项实测出结论，后续设计不靠猜 |
| 第 1 步 | `GT-1`~`GT-3` JGit 嵌入 | 平台代 clone + 平台侧 diff 审计 |
| 第 2 步 | `GT-11` 分支命名与执行者分支 | 每次执行一条可追溯分支 |
| 第 3 步 | `GT-4`~`GT-6` 渐进式提交 + reviewer 验证 | 提交可查、审核基于真实代码 |
| 第 4 步 | `GT-7`~`GT-9` 拉分支集成测试 | 外部 agent 分支可取回、隔离、合并 |
| 第 5 步 | `GT-12` 单向发布 | 过审后平台单向发布到远端 |
| 并行轨 | `GT-10` 容器形态工作区可见性 | 不阻塞主链，只影响容器验收 |

## 0.3 边界（不做）

- 不做 JGit 不支持的 linked worktree / PR 形态；隔离用「每执行者独立 clone」。
- 不做平台自持浏览器；「页面是否正常」不由 `GT-6` 自动回答（`VU-4` 已排除）。
- 不做沙箱挂载布局改造（只挂 `exec/`）；`.git` 保留 + 守卫为终态。
- 不做子任务分支 UI 展示、不做冲突自动解、不做凭证签发之外的远端权限管理。

---

# 1. 当前进度总览

| 编号 | 项 | 状态 | 剩余动作 |
|---|---|---|---|
| `GT-0` | JGit 最小闭环实测 | 已完成 | — |
| `GT-1` | JGit 依赖与白名单 | 已完成 | — |
| `GT-2` | 平台代 clone + 卷内就位 | 已完成 | — |
| `GT-3` | 执行器 git 审计工具 | 已完成 | — |
| `GT-4` | 代码文件增量提交 | 部分完成 | 六条 fail-close 逐条真机（可选）；容器形态归 `GT-10` |
| `GT-5` | 派发前置校验 | 已完成 | — |
| `GT-6` | reviewer 基于提交代码验证 | 已完成 | — |
| `GT-7` | 平台代建分支 + 短期凭证 | 已完成 | — |
| `GT-8` | 独立 clone + 合并队列 | 已完成 | — |
| `GT-9` | 分支集成测试 | 已完成 | — |
| `GT-10` | app 容器工作区可见性 | 部分完成 | Linux 同路径判据②③ |
| `GT-11` | 执行者分支与接力谱系 | 已完成 | — |
| `GT-12` | 单向发布与工作区前进 | 已完成 | — |

---

# 2. 剩余工作清单

## 2.1 本机可做（重启后端后即可）

- `GT-4`：六条 fail-close 逐条真机（可选，单测已覆盖）。

## 2.2 需服务器

- `GT-10`：Linux 服务器上验证同路径 bind mount（判据②）与「该形态下 diff 有内容」（判据③）；`deploy/app/docker-compose.gt10.yml` 已就绪。
- `GT-8` / `GT-4` / `GT-3`：容器形态归 `GT-10`，本地结论不替代容器结论。

## 2.3 需外部 agent 在线

- `GT-9③`：**已真机闭环（2026-12-01，`task 2127569508023607298`）**——新契约下规划只出 1 条自包含子任务且验收命令无 git；claim/start 通过（`gitDispatch` 留存）→ Trae push `b2b056a` → 提交门接受 → review 前取回执行者分支 → reviewer 通过 → 平台复验 `PASSED`（`ACCEPTANCE_OK`）→ `MERGED + PUBLISHED` → 子任务/任务 `DONE`。更早的 `9114d048` 那轮为人工放行路径。
- `GT-9①`：`G-027` 的**凭证闭环**与 **V1 无头运行**均已真机（Trae 多轮全程无头，Qoder 证据后补）；**V3 验收机计时**与 **V4 touchedPaths 可用率**因口径变更改判**不适用**（验收命令禁 git、执行沙箱无 JDK；`touchedPaths` 仅事后归因）；**V5 worker 中断接续**仍待验证，归属 `G-027`。
- 已知风险：RV-3 覆盖批评仍可能把「通过」判成 `INCONCLUSIVE`（外部链复跑时出现过，属独立整改项）。

## 2.4 口径 / 文档

- `GT-12`：状态已按真机证据改为「已完成」；如需更严，可补一条「远端已前进」拒绝覆盖的真机反例。
- `GT-6②`：已于 2026-11-30 裁定——以「平台复跑 `acceptanceCommand` + `ReviewSpecGuard`」等价关闭「reviewer 本体三问」；不要求 reviewer 自身在沙箱再跑编译/测试。
- **收尾口径（2026-12-01 裁定，审核通过 ≠ 交付已发布）**：人工/自动审核通过后若合并、验收或发布未完成，`GitBoundarySyncService` 会挂 git 边界人工标记（`git_merge_failed` / `git_publish_failed` / `git_workspace_advance_blocked` / `git_acceptance_failed` / `git_acceptance_env_unavailable`）。子任务保持 `DONE`（审核结论不因「搬运」失败回滚），但 `TaskLifecycleServiceImpl#tryCloseTask` 对这些标记 **fail-close**：任务不收尾、不生成最终报告，停在 `IN_PROGRESS` 等人工处置；标记清除后由生命周期对账（`reconcileSettledTasks`）自动收尾。

- **规划/验收一致性（2026-12-01 落）**：prompt §11.1 改为「默认镜像无外网；`mvn` 必须 `spec: java` + `-DskipTests=false`、不给 `-o`、`timeoutSeconds` 给足」并补「验收命令禁止 git」；新增确定性兜底 `injectAcceptanceSpec`（`mvn` 缺省规格 ⇒ 自动补 `java`）；`spec-presets.java`（Maven Central 白名单）上收到基础 `application.yml`，dev/服务器同样可用；外部执行者契约允许「`spec: java` + 离线/白名单可达命令」，不再只限文件断言；`helloai.execution.pending-orphan-threshold-minutes` 5→1（confirm 后分支未就绪的补派延迟从 ~5min 降到 ≤ ~1.5min）。`PlannerExternalDraftFilterTest` 8 例、`PlannerDecomposeAsyncServiceImplTest` 70 例、`SubTaskPendingOrphanTaskTest` 18 例全绿。
- **凭证预检（2026-12-01 落，已真机）**：新增 `GitTransportErrors` 归因器（类型优先 + `isAuthenticationFailure` 兜底 + 消息兜底）与 `GitCredentialProbeService`（本地预检：https / 无内嵌凭据 / 白名单 / host 匹配，零网络；通过后 `ls-remote` 带超时，默认 10s）；接口 `POST /api/admin/config/gitCredential/verify`（对齐 `verifyWebSearchApiKey` 范式，返回 `errorKind/branchCount/elapsedMs/authMode`）；建分支链路把 `Fetch/Publish/CreateBranch` 结果带上 `Kind`，`AUTH_FAILED / HOST_MISMATCH / REPO_NOT_FOUND` **一次即达阈值**并写 `gitRemoteBranchLastError`，`NETWORK` 保持 3 次阈值。对照调研见 `research/HelloAI Gitee 凭证预检对照调研（2026-12-01）.md`（Argo `TestRepository` = `ls-remote HEAD`、Flux 类型化错误 + 本地配置校验）。git 包 222 例单测全绿；**真机已验**：secmis 会话预检 `success=true / branchCount=1 / authMode=settings`，整条链（建分支→push→取回→发布）跑通；错 token → `AUTH_FAILED`、建分支认证失败首轮 BLOCKED 两项反例待补。

---

# 3. 分步实施与验收

## 第 0 步：可行性实测（`GT-0`）

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：在接线前钉死六项可行性（EOL / mode、diff 一致性、clone 深度、卷挂载、合并并发、push 成功判定）。
- **已定结论**：
  - `clone` 必须显式 `core.autocrlf=false`，否则 JGit diff 误报未改文件；
  - 合并必须平台侧按任务串行化，不能依赖 JGit 抛「锁被占」；
  - 工作区 `--depth 1` 可用（提交、`git diff <base> HEAD`、push 回全量 bare 均实测通过）；
  - JGit 7.8.1 不支持 linked worktree；
  - push 成功必须逐条判 `RemoteRefUpdate.status == OK`，不能靠「没抛异常」；
  - 平台 JGit diff 与原生 `git diff` 逐文件逐字节一致。
- **验收判据**：六项各出结论并落到实现口径（已完成）。

## 第 1 步：JGit 嵌入（`GT-1` ~ `GT-3`）

> **状态**：已完成 ｜ **剩余动作**：—

### `GT-1` JGit 依赖与仓库白名单

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：根 POM 锁定 `org.eclipse.jgit:7.8.1.202611041320-r`；`GitProperties` 提供 `enabled` + 仓库白名单；白名单支持「以 `/` 结尾的前缀匹配」与「精确匹配」两种写法。
- **硬约束**：`org.eclipse.jgit` 只许出现在 git 运行时包内，架构守卫拦住越界 import；白名单外仓库一律拒绝。
- **验收判据**：白名单外 clone 被拒；版本锁定；守卫生效；clone 出仓库 `core.autocrlf=false`。

### `GT-2` 平台代 clone + 卷内就位

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：任务声明 `repoUrl/baseSha/branchName/startFrom` → 平台 JGit clone 到 `{root}/task-{taskId}/repo` → 挂进沙箱 `/workspace/repo`（只读基线）。
- **关键口径**：
  - 启用 git 需要两个开关同时成立：`helloai.git.enabled=true` **且** `volume-enabled=true` + `workspace-root` 非空；
  - 工作区回收分三层：容器终态可杀；目录「终态且已发布」立即到期，取消/失败保留窗口；配额层按 LRU 淘汰，且不能绕过前两道判据；
  - 目录名只认 `task-{正整数}`，解析失败即跳过，不猜。
- **验收判据**：clone 成功；沙箱内可见 `/workspace/repo`；不同任务/agent 目录互不覆盖；交付物与宿主目录回收可解释（已完成）。

### `GT-3` 执行器 git 审计工具（已完成）

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：提供平台侧 `internal_git_status` / `internal_git_diff`；执行器读约束走 `repoPath`（仓库内相对路径）。
- **关键口径**：
  - 工具必须是**平台侧 JGit**，不假设沙箱内有 git；
  - diff 审计绑定子任务终态，不用「diff 看起来完整」推断写完；
  - 审计基线三档：显式传值 > `task.context.gitAuditBase` > 任务分支名；
  - 在飞态调审计只加提示、不拦截（`statusGateReason`）。
- **真机证据（2026-11-30 14:09）**：执行者调用 `internal_git_status` 得到 `A gt3-final-probe.txt`、调用 `internal_git_diff` 得到 `new file` + `+helloai gt3 final probe`，并调用 `internal_commit_stage` 得到 `COMMITTED/sha=7c3e1e0c…`。**同轮修掉两个缺口**：①两个工具此前不在 `INTERNAL_LLM_TOOLS` 白名单（模型不可见），已补并冻结测试；②审计原先读平台仓（执行者写在 `exec/s{sid}/repo`，diff 恒空），已改为「载荷带 `workDir` ⇒ 读执行者 clone」，新增仓库定位单测。
- **剩余**：容器形态随 `GT-10`。

## 第 2 步：分支命名与执行者分支（`GT-11`，已完成）

> **状态**：已完成 ｜ **剩余动作**：—

- **命名**：任务分支 `helloai/t{taskId}`；执行者分支 `helloai/t{taskId}-s{subTaskId}-a{n}`；全名必须匹配 `^helloai/t[0-9]+(?:-s[0-9]+-a[0-9]+)?$`。
- **禁嵌套**：`helloai/` 之后不得再出现 `/`；身份不进分支名，放 commit trailer `Agent-Id` / `SubTask-Id`。
- **序号事实源**：本地 `refs/heads` ∪ 远端 `ls-remote` 的 max+1；原子创建、失败重算、不重试同名；不加 `current_branch_seq` 列。
- **起点策略**：租约超时/离线回收 ⇒ `continue`；审核驳回 ⇒ `fresh`；人工入口必须显式给起点，缺省即 `START_POINT_UNDECIDED`。
- **旧分支保留**：`a{n}` 永不删除，驳回打 `rejected` tag，作为审计证据。
- **验收判据**：同一子任务 `a1`/`a2` 共存且旧分支可读；`t{taskId}` 上零执行方直推；序号并集推导有反证（本地 a1 + 远端 a2 ⇒ 新建必须是 a3）。

## 第 3 步：渐进式提交 + reviewer 验证（`GT-4` ~ `GT-6`）

> **状态**：部分完成 ｜ **剩余动作**：见 §2 剩余清单

### `GT-4` 代码文件增量提交（部分完成）

> **状态**：部分完成 ｜ **剩余动作**：见 §2 剩余清单

- **做什么**：执行成功路径由平台把工作区提交到执行者分支；执行中可经 `internal_commit_stage` 按阶段提交，并登记 `sub_task.context.codeCommits`（sha / branch / note / paths / at / storageUrl，最近 20 条）。
- **关键口径**：
  - 平台代提交**永不 checkout**，避免 `fresh` 起点失真；
  - `storageUrl` 是 `commit:<branch>@<sha>` 逻辑定位，不是对象存储地址；
  - `gitDispatch.workDir` 必须进执行者提示词；代提交侧加反向守卫：`workDir` 已声明、exec 仓干净、平台仓脏 ⇒ `FAILED` 并写两个路径；
  - 伪 commit 三类根因已收口（CRLF、执行位、被 ignore 的已跟踪文件），审计与提交共用 `WorktreeSnapshot`；
  - 浅克隆边界必须覆盖复用分支与驳回重跑路径（`inheritShallowBoundary` + 提交前守卫）。
- **验收判据**：零改动 ⇒ `UNCHANGED`；有改动 ⇒ `COMMITTED` 且 sha ≠ 基线、平台仓干净；阶段提交 reviewer 可见；提交落在 `-s{subId}-a{n}`。
- **真机证据（2026-11-30）**：`codeCommits` 两次落库（`f380baf4…`、`7c3e1e0c…`），分支提交均含探针文件 `1 file changed, 1 insertion(+)`；阶段提交后结束时代提交正确返回 `UNCHANGED`。
- **剩余**：六条 fail-close 逐条真机；容器形态随 `GT-10`。

### `GT-5` 派发前置校验（已完成）

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：派发前校验 `accessType` + execution 环境；git 四字段缺项时阻塞并指名缺哪个。
- **关键口径**：
  - `ENV_UNSUPPORTED` / `START_POINT_UNDECIDED` / `REMOTE_BRANCH_UNAVAILABLE` ⇒ `BLOCKED` + `blockedSource=precheck`；
  - `REJECTED` / `FAILED` 保持可重试（不落 precheck）；
  - 人工阻塞、超时回收等 `reporterAgentId=null` 的场景不得被推导成 precheck。
- **验收判据**：缺项任务 `BLOCKED` 且原因可读；补全后正常派发；时间线 `source=platform_precheck`。

### `GT-6` reviewer 基于提交代码验证（已完成）

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：reviewer 基于真实提交 + 同一规范验证（编译 / 规范命中 / 测试），报告引用 commit sha / diff 行号。
- **关键口径**：
  - 外部 agent 的提交只在远端 ⇒ 必须先经 `GT-12A` 把工作区前进，否则 reviewer 审旧代码且不报错；
  - 新增确定性复验：`ReviewVerificationService` 复跑 `sub_task.context.acceptanceCommand`；命令失败而 reviewer 通过 ⇒ `INCONCLUSIVE`，不自动返工；
  - `ReviewSpecGuard` 对执行方 diff 做路径级守卫（`.env` / 私钥 / 证书 / 产物目录等），命中 ⇒ `INCONCLUSIVE`；
  - 前端任务无测试基建，「测试：不适用」必须显式记录，空集不得判通过；
  - `GT-6` 通过 ≠ 页面正常；运行时证据只来自外部 agent 截图或人工验收。
- **真机证据（2026-11-30）**：①正向路径 `ReviewVerificationService` 复跑 `acceptanceCommand` 得 `PASSED/exitCode=0`，自动核验 `APPROVED`；②规范守卫命中：执行者写 `.env` ⇒ `review_spec_violation`（`violations=[".env"]`），自动核验落 `INCONCLUSIVE` + 人工介入。正向路径在 `coverage-critic-enabled=false` 下验证（RV-3 会拦截 reviewer 的 UNCONFIRMED 申报）。
- **剩余**：容器形态归 `GT-10`；「三问本体」已裁定由平台复跑 + 规范守卫等价关闭。

## 第 4 步：拉分支集成测试（`GT-7` ~ `GT-9`）

> **状态**：部分完成 ｜ **剩余动作**：见 §2 剩余清单

### `GT-7` 平台代建分支 + 短期凭证（已完成）

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：`confirmPlan` 落「待建意图」→ 异步 job 建远端任务分支并回写 `gitRemoteBranchSha`；向外部 agent 下发短期凭证。
- **关键口径**：
  - 同步路径零网络 IO，派发前置只读记账值；
  - `KEY_READY` 只在结果 `ok()` 且 sha 非空白时写，否则按失败计数、保留意图；
  - 未就绪只拦 `CLI_CLIENT`；失败计数达 3 ⇒ `REMOTE_BRANCH_UNAVAILABLE` ⇒ `BLOCKED`（precheck）；未达阈值只缓一轮（`PENDING`）；
  - 内部 LLM 不跑 git，不因远端分支不可用被连带阻塞；
  - 凭证两半：平台出站（clone / ls-remote / push 共用同一 provider）与下发（`POST /api/agent/git-credential`，TTL 是平台授权时窗、不是远端吊销）；
  - 白名单 / 凭证只存 `sys_config`（令牌 AES-GCM），不写 yml；设置页白名单非空即只认设置页。
- **真机证据**：非耗尽 ⇒ 400「远端任务分支尚未就绪」+ `PENDING`、无 `gitDispatch`（2026-11-30 12:19，新类）；耗尽 ⇒ 400 + `BLOCKED`，`blockedSource=precheck`（2026-11-30 11:49）；外部链签发凭证并成功 push/取回/合并/发布（2026-11-30，`9114d048`）。
- **剩余**：无。

### `GT-8` 独立 clone 隔离 + 合并队列（已完成）

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：每个执行者一份独立工作区；合并按任务串行；合并后重跑验收机，通过才发布；无 git 执行镜像。
- **关键口径**：
  - clone 落点 `{root}/task-{T}/exec/s{subId}/repo`；这是**写隔离**，不是读隔离；
  - 合并锁按 `taskId`（不是 `batch_key`）；只用真实 merge，禁 squash；冲突即中止回 `BLOCKED`；
  - `touchedPaths` 只能事后归因，不能用于「派发时判并行」；
  - 验收命令硬约束：显式 `spec: java`（缺省回落全局 `python:3.12`，没有 mvn/java）、`-DskipTests=false`、timeout 给足、`cwd` 指执行方真实目录；`AcceptanceVerifier` 自动前置 `set -o pipefail`（管道吞退出码会假通过）；
  - 执行沙箱无 JDK / Maven / 网络，不要求「容器内跑 `mvn test`」；验收由验收机承担；
  - 执行镜像 `helloai/sandbox-python:3.12-nogit`（真机探针 `GIT_ABSENT`）；`.git` 保留 + 提示词/代提交守卫为终态。
- **真机证据（2026-11-30）**：`git_boundary_synced` 得 `mergeStatus=MERGED`、`publishStatus=PUBLISHED`、`mergedSha=f380baf4…`；同轮阶段提交与审计工具均已跑通。该轮自动核验被 RV-3 拦截，合并/发布走的是人工通过；「自动核验通过 → 验收闸 → 发布」的同轮串联已于 2026-12-01 真机补齐（`task 2127569508023607298`：reviewer 通过 → 复验 `PASSED` → `MERGED + PUBLISHED`，见 `GT-9` 第十一轮）。
- **2026-11-30 规划输出守卫（已落）**：对声明 `repoUrl` 的任务，在 planner 输出后把**正向写入** `/workspace/repo` 的指令改写为执行者实际工作目录（内部 `workDir` / 外部 clone 目录）；带「不要 / 禁止 / 只读」的负向句保持原样。与外部执行者过滤同批，`Planner*Test` 共 73 例全绿。
- **2026-11-30 内部自动链真机（通过）**：代码子任务执行后平台仓 `git status` 为空（守卫生效）；reviewer `APPROVED`；`git_boundary_synced` 得 `MERGED + PUBLISHED`、`mergedSha=4f8b1a04…`。本轮勘察子任务被 RV-3 人工放行，属独立整改项。
- **剩余**：容器形态随 `GT-10`。

### `GT-9` 分支集成测试（部分完成）

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：平台侧取回外部 agent 的远端分支 → 本地 ref → 合并；G-027 V1~V5 前置逐项验证。
- **关键口径**：
  - `fetchInto` 只刷远端跟踪 ref，必须在合并前显式落 `refs/heads/{branch}`；
  - 「远端没这条分支」= `NOTHING_TO_SYNC`（不是失败）；取回失败才挂人工；
  - 分支形态判据必须早于取回，防止在任务分支位置造本地 ref；
  - 沙箱内不执行 git，取回由平台侧 JGit 完成。
- **2026-11-30 真机发现（外部 agent）**：Trae claim / start / submit / rework 全通；凭证签发事件 7 条；执行者分支远端确有提交 `22a946e1…`。但 ① 复验在 fetch 前执行 `acceptanceCommand` ⇒ exit 1；② 边界收口仍从 `exec` clone 取分支（得到 base `ce02f81e`）⇒ 合并无改动、验收失败、未发布。`git_boundary_synced` 结果 `ACCEPTANCE_FAILED` 并挂人工标记。⇒ 外部链需要「review 前把远端执行者分支取回并更新 exec 工作区」（或在外部链跳过确定性复验），边界收口复用同一取回结果。
- **方案 A 已实现**：`GitRemoteGateway#fetchBranchForReview` + `GitBoundarySyncService#syncExecutorBranchForReview` + reviewer prompt 注入 `workDir`；84 例单测全绿。
- **2026-11-30 第四轮真机**：取回与 `workDir` 注入均生效（`status=FETCHED`，reviewer Prompt 含 exec 路径），但 review 在 Trae push 前启动，取回到 base `ce02f81e`；远端分支随后才到 `6fbc63ea` ⇒ 复验 `exitCode=1`，仍 `INCONCLUSIVE`。⇒ 需在 review 前校验远端执行者分支 sha 存在且 ≠ base，未就绪则延后 review（或强制外部 agent push 后再 submitResult）。
- **两者都做已实现（2026-12-01 已复跑，见下方第十/十一轮）**：`McpAgentReportServiceImpl#submitResult` 对带 `acceptanceCommand` 的外部 git 任务校验「远端执行者分支存在且 HEAD ≠ base」，未推进则拒绝提交（`executor_branch_not_ready`）；`prepareExternalExecutorBranchForReview` 增加 20s 等待窗口；`submitResult` 门也增加最多 30s 等待；门控仅对 `AcceptanceCommand#verifiesCode()` 的命令启用（纯 git/勘察命令不误拦）。相关 169 例单测全绿。
- **2026-11-30 第五轮真机**：提交门按预期拒绝 3 次「分支仍为 base」的提交；Trae 的 push 在最后一次拒绝后才到达（远端 `1e0ebe32`），随后它 reportBlocked。⇒ 已把提交门改为最多 30s 等待窗口，避免「晚几秒的 push」被误判；待重启复跑。
- **2026-11-30 第六轮真机**：平台提交门在 30s 窗口内反复取到 base 并拒绝 4 次；Trae 直到最后一次拒绝后才把远端分支推到 `e31745ad`，随后自行 `reportBlocked`。⇒ 平台门控行为正确，卡点是 **Trae 未按「先 push 再 submitResult」执行**；需让 Trae 重新下载/加载最新 SKILL.md（§1.2.bis），或切换遵守该契约的 Qoder agent。
- **2026-11-30 第七轮真机（规划过滤 + claim 绕过）**：外部执行者感知过滤生效——`task 2127425575678423041` 只生成 1 条代码草案，勘察/内部工具条目被剔除且 `dependsOn` 重映射正确。但 Trae 在平台异步派发（建分支 + 写 `gitDispatch`）完成前就 claim 了 PENDING 子任务：claim 走 `claimAtomic` 绕过 `startSubTask` 的 git 前置，结果无执行者分支、`gitDispatch` 缺失、提交门不启用、平台仓库被脏写。⇒ 已补 **claim 准入闸门**：git 任务在 `gitDispatch` 未完整写入时返回 `claimed=false, reason=git_dispatch_not_ready`，不记拒绝、不消耗原子认领（`McpTaskClaimServiceImpl` + `gitTaskWithoutDispatchCannotBeClaimed` 单测，仅记录认领拒绝事件、不触发原子认领）。
- **同批守卫**：规划器对 git 任务的 `acceptanceCommand` 做路径归一（`/workspace/repo/`→`./`、`/workspace/repo`→`.`，去掉 `/workspace` 类 cwd），防止外部执行者在自己的 clone 目录因绝对平台路径验收失败；技能包 §1.2.bis 补充 `git_dispatch_not_ready` 的等待重试语义。相关单测（`McpToolServiceTest` / `PlannerExternalDraftFilterTest` / `PlannerDecomposeAsyncServiceImplTest`）此前 157 例全绿；本批新增验收命令归一 2 例，重跑 89 例通过。
- **2026-12-01 第八轮真机（claim 闸门命中 + 两个新缺口）**：Trae 在派发完成前 claim，平台按预期返回 `git_dispatch_not_ready` 并记时间线，闸门生效。随后暴露两个缺口：① `GitTaskContextPortAdapter.findContext` 用 `Map.copyOf`，任务 context 含 JSONB null（`gitRemoteBranchIntent: null`）时 NPE，claim 500；② 首次派发因远端任务分支未就绪被延后，但执行者分支 a1 已创建且载荷未落库，下一轮重派按 a2 要求 `sub_task.context.startFrom` ⇒ `START_POINT_UNDECIDED` 置 BLOCKED。修复：`findContext` 改为 null 容忍的不可变副本；`GitDispatchPreparer` 在远端未就绪时返回 `REMOTE_BRANCH_NOT_READY` 且**不创建** a1；另为外部-only 规划补「外部执行者契约」提示，禁止再写出「提交由平台统一完成/不执行 git」。真机任务 `2127433614343053313` 保留为 BLOCKED 证据，未改库。
- **2026-12-01 第九轮真机（链路推进到 review，暴露 gitDispatch 被状态流转清掉）**：`task 2127438165100015618` 上验证：① claim 连续 6 次被 `git_dispatch_not_ready` 拦住，NPE 未再出现；② 远端任务分支就绪前**未创建 a1**，孤儿巡检后以 a1 正常派发；③ Trae 完成 clone/commit `8b1c15c5`/push/ls-remote，提交被接受。但 review 在 `/workspace/repo` 找不到文件并以“无改动”驳回：`sub_task.context.gitDispatch` 在 ASSIGNED→IN_PROGRESS 的整行回写中丢失（同一 SqlSession 的 L1 旧快照覆盖了 REQUIRES_NEW 刚写入的键）。修复：`SubTaskMapper.selectByIdFresh`（`flushCache=TRUE` 强制回源），`changeStatus` 一律用它读取后再整行回写。相关状态机 / claim 单测 113 例全绿。
- **同批订正（第九轮的修复自身引入回归）**：首版 `selectByIdFresh` 写成 `@Select("SELECT * FROM sub_task ...")`，自定义语句不走 MP 的 `autoResultMap`，JSONB 列（`depends_on` / `context`）读成 null，整行回写即触发 `null value in column "depends_on" violates not-null constraint`——真机表现为手动 claim（traceId `319c14c1682649d5`）与 Trae 的 start/submit（`883246d2d21545cf`、`d8756e71f4104104`）全部 500，事务回滚，库内 `depends_on=[]` 未被破坏。改为 `flushSessionCache()`（`@Select("SELECT 1") + @Options(flushCache=TRUE)`）后调用标准 `selectById`；**不做成接口 default 方法**——Mockito 会拦截 default 方法而不执行真实逻辑，单测里 `stub(selectById)` 全部失效（实测 8 例报「子任务不存在」）。同批补 `SubTaskMapper.xml` 写侧兜底：`depends_on = COALESCE(#{et.dependsOn}::jsonb, depends_on)`，对齐 `required_skills` / `uncertainties` / `round_base` 既有范式（NOT NULL 列不允许整行回写写 NULL，清空依赖走显式空数组或 `updateDependsOn`）。新增 `shouldFlushSessionCacheBeforeReadingForStatusChange` 断言 flush 先于读。`SubTaskStateMachine*` + `McpToolServiceTest` + `GitTaskContextPortAdapterTest` 共 126 例全绿。
- **2026-12-01 第十轮真机（链路走到 review 复验，暴露「验收命令依赖 git / 沙箱无 git」的平台侧冲突）**：`task 2127444239689494529` 在其上：① claim→start→submit 全通，`selectByIdFresh` 修复生效——`IN_PROGRESS` 后 `context.gitDispatch` 仍在、`depends_on=[]` 未被破坏（此前 500 的根因是自定义 `@Select *` 绕过 JSONB 映射，本批已改回 `flushSessionCache()+selectById`）；② Trae 推送 `a2ac0fd` 到执行者分支，review 前平台成功取回（`FETCHED, sha=a2ac0fd`）；③ reviewer 判通过，但平台复验命中 `exitCode=127`。定位：验收命令含 `git ls-files` / `git branch -r`，而全局默认沙箱镜像是 `helloai/sandbox-python:3.12-nogit`（架构约定沙箱内不执行 git）；`docker run` 探查确认镜像内 git 缺失、cat/grep/wc/tr/stat 均在。宿主工作区人工重放验收断言全部通过（HEAD `a2ac0fd`、文件 19 字节 1 行无 CR、`ls-files` 命中、远端分支包含 HEAD）⇒ 产物正确，属**平台侧声明越界**，不是代码不合格。修复：`AcceptanceVerifier` 执行前识别 git 调用（独立词匹配）并按 `ENVIRONMENT_UNAVAILABLE` 处置（不记 FAILED、不触发返工），提示把「已提交/已跟踪/已推送」交回平台；外部执行者契约改为**禁止 acceptanceCommand 出现任何 git 命令**，只断言文件与内容。发布闸门对 `ENVIRONMENT_UNAVAILABLE` 仍拒绝发布（口径不变：没跑过就不能声称验过），故本条命令需随新计划重生成——按约定**未改库**，保留 REVIEW + 人工标记证据。本批新增 2 例验收机单测，`AcceptanceVerifierTest` 24 / `PlannerDecomposeAsyncServiceImplTest` 70 / `GitDispatchPreparerTest` 25 / `PlannerExternalDraftFilterTest` 5 全绿。
- **2026-12-01 第十一轮真机（GT-9 外部执行者上层编排完整闭环）**：新任务 `2127569508023607298`（新契约生效）：① 规划只产出 1 条自包含子任务，`acceptanceCommand` 无任何 git 调用（仅 `test -f` / 内容相等 / `grep -c .`）；② confirm 后自动派发因远端任务分支未就绪被正确挡下，任务分支建好后孤儿巡检补派，写入 `gitDispatch` 并自动分配给 Trae；③ Trae `startSubTask` → `IN_PROGRESS`（`gitDispatch` 留存）→ 推送 `b2b056a` → submit；④ review 前取回执行者分支，reviewer 通过；⑤ 平台复验 `PASSED`（exit 0，输出 `ACCEPTANCE_OK gt9-gate-probe4`）；⑥ 合并 `MERGED` 到 `helloai/t2127569508023607298`，单向上传 `PUBLISHED`（`mergedSha=b2b056a`）；子任务 `DONE`、任务 `DONE`。远端任务分支本地复核包含 `b2b056a`，文件已跟踪。`GT-9③` 上层编排闭环完成。
- **2026-12-01 收尾口径补丁（真机反例驱动）**：存量任务 `2127444239689494529` 在人工放行后合并成功、验收 `FAILED`（`bash: line 3: git: command not found`）⇒ 未发布，但子任务/任务仍记 `DONE` 并触发了最终报告，远端任务分支不含该提交。⇒ 新增 `tryCloseTask` 闸门（原因码见 §2.4「收尾口径」），单测 17 例通过（`TaskLifecycleServiceImplTest`，含「git 标记挡收尾 / 非 git 标记不挡」正反两例）。
- **2026-12-01 第十二轮真机（`verifiesCode` 补丁后复验，secmis）**：任务 `2127711184197185537` 全链一次通过——规划单条自包含草案（`python3 -c` 字节断言）→ claim 先被 `git_dispatch_not_ready` 正确拦截 → 派发后签发临时凭证 → Trae push `fca9769` → review 前 `FETCHED fca9769` → 平台验收 `ACCEPTANCE_OK bytes=17` / `PASSED` → `MERGED + PUBLISHED` → 子任务/任务 `DONE`，首轮评审通过。同批修复 `AcceptanceCommand#verifiesCode` 漏判 `python3`（此前导致 review 跳过取回、合并旧基线并连续误驳）；平台任务分支与执行者分支 tip 均为 `fca9769`。
- **剩余**：—。`G-027` 的 `V5`（worker 中断接续）留差距表；`V3`/`V4` 改判不适用；存量任务 `2127444239689494529` 保留为历史证据（`DONE` + 人工标记 `git_acceptance_failed`，新闸门只约束之后任务），不清理。

## 第 5 步：单向发布（`GT-12`，已完成）

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：`A 前进` 把远端执行者提交取回并仅快进平台工作区；`B 发布` 把任务分支单向 push 到远端。
- **关键口径**：
  - 写前必 fetch、仅 `FAST_FORWARD`、`setForceUpdate(false)`、ref 白名单、逐条判 `RemoteRefUpdate.status == OK`；
  - `A` 必须先 checkout 到目标分支再 FF，`headSha` 取工作区 HEAD；脏工作区拒绝且不 stash；
  - `A` 与 `B` 的「写前 fetch」复用同一段代码；
  - 术语统一用「发布（publish）」，不用「同步（sync）」。
- **真机**：`A` 2026-11-30 通过（`ALREADY_MERGED` / `UP_TO_DATE`，平台 HEAD = mergedSha）；`B` 2026-11-28 4/4 通过。
- **剩余**：可选补一条「远端已前进」拒绝覆盖的真机反例。

## 并行轨：`GT-10` 容器形态工作区可见性（部分完成）

> **状态**：部分完成 ｜ **剩余动作**：见 §2 剩余清单

- **问题**：容器部署时 app 进程看不见沙箱工作区；仅容器形态受影响。
- **解法**：独立 override 文件承载同路径 bind mount：`- "${SANDBOX_VOLUME_HOST_PATH:?}:${SANDBOX_VOLUME_HOST_PATH}"`；不得无条件写入主 compose（空值会静默退化为匿名卷挂非法路径）。
- **真机**：Windows 冒烟通过（容器内 `/workspace-root` 可见）；Windows 无法做同路径 bind mount。
- **剩余**：Linux 服务器判据②（app 容器内 `test -d $SANDBOX_VOLUME_HOST_PATH`）与判据③（该形态下 diff 有内容）。

---

# 4. 验收总判据

> 白名单仓库经 JGit 代 clone 进沙箱 `/workspace/repo`（commit 锁定）→ 平台侧工具做 git status/diff 审计、约束走 `repoPath` → 代码文件渐进提交 + 前置校验阻塞缺项 → reviewer 基于提交代码 + 同一规范验证并引用 diff → agent 分支可被取回、独立 clone 隔离、合并触发验收机重跑 → 同一子任务多次尝试各有分支且旧分支保留 → 内部产出在子任务边界单向发布到远端。`GT-0` 六项结论成立 + 五小步全通 + G-027 前置待验证项有结论，即验收通过。

**形态口径**：主链在「本地 IDEA 直跑」形态验收成立；「云服务器容器形态」需 `GT-10` 收口后单独补一轮，不拿本地结论替代容器结论。

**证据口径（`GT-6` 限定）**：后端证据 = 编译 + 架构/规范守卫 + 单测；前端证据 = `type-check` + `build` + 3 个跨端 parity 守卫，**无测试基建**，评审须显式记「测试：不适用」；`GT-6` 全绿 ≠ 页面正常。

---

# 5. 编号与登记

- 号段：`GT-0` ~ `GT-12`，`x` 为正整数、不跳号。
- `GT-11` 已由扩展号升为主链（`GT-4` / `GT-6` 前置）；`GT-10` 为并行轨；`GT-12` 拆 `A 前进` / `B 发布`、分两处落地。
- 登记位置：差距表 §0（`G-033` 锚点）与 `G-027⑤⑥`。

---

# 6. 引用材料

- 调研：`research/HelloAI git 能力集成与外部代码任务调研（2026-11-24）.md`
- 设计：`design/HelloAI 交付编排能力设计.md`、`design/HelloAI 任务约束类型化设计（正式引入）.md`、`design/adr/ADR-008-task-decomposition-derivation.md`
- 差距表：`G-033`（承载体）、`G-027`（Git 线⑤⑥）、`G-037`（`repoPath` 前置）
- 并行轴：`archive/implemented/HelloAI 视觉验收与沙箱浏览器实施计划（2026-11-24）.md`（平台不做自持浏览器）
- 历史与逐批证据：`archive/reference/HelloAI git 能力集成实施计划（2026-11-24）· 批次演进记录（2026-11-30 归档）.md`
