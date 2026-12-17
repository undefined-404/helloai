# HelloAI Git 交付可视化与本次任务执行复核报告（2026-12-17）

> **状态：Review / 时间点快照**
> 最后更新：2026-12-17
>
> 复核对象：① Git 交付可视化（任务级面板、子任务范围、操作端点）；② trade-cloud「商品 Excel 导入、发布与上下架能力」主任务的执行与交付状态；③ 本次任务暴露的内部 LLM 执行链、审核与证据链问题。
>
> 复核方法：代码走查、数据库只读查询、任务/子任务时间线核对；在最终候选 `cc60b7e` 上重跑 `mvn -B -o -pl trade-mall -am test -DskipTests=false`。复核时点为 2026-12-17 14:59（Asia/Shanghai），任务状态为 `IN_PROGRESS / DELIVERY_BLOCKED`。
>
> **本报告只承载检查结论**：修复方案、改造顺序和任务清单不在本报告，后续另立 `plan/`。

---

# 一、结论摘要

**业务侧基本完成，平台侧没有闭环；Git 交付面板是任务级半成品，不能作为本次交付的完整依据。**

1. trade-cloud 的 8 个子任务均为 `DONE`；最终候选 `cc60b7e` 已发布到任务分支；重跑 25 个后端自动化用例全部通过；240 的返工修复已在 `06c4a75` 落地，最终 UI review 通过（score 4），241 文档 review 通过（score 5）。
2. 主任务仍为 `IN_PROGRESS + DELIVERY_BLOCKED`，没有最终报告，也没有进入 `READY_FOR_HUMAN` 或 `HUMAN_ACCEPTED`。阻断始于 11:24 的 238 候选验收失败，后续成功交付没有恢复这个吸收态。
3. Git 交付面板后端已有任务级读取、`accept`、`reject`，不是“只有前端”。但任务级 **改动区**、**验收/审核区** 取数错误，**重跑验收** 没有后端和父页面处理，**子任务级视图** 完全不存在；截图中的空白改动、文档验收、空按钮都可以在代码中对应到具体位置。
4. 这次 11:24 阻断的直接根因是内部 LLM 执行链的 10 分钟总时长超时 + 旧执行迟到结果被接收；该组问题已经在 `LOG-20261217-004` 登记，尚未修复。
5. 240 的多次人工介入中有两次并非执行代码失败：一次是 reviewer 未按 U2/U3 编号处置，另一次是候选 diff 被截断/关键视图文件未物化；最终经人工驳回、执行者重传后通过。这暴露的是审核与证据链的可靠性问题。
6. trade-cloud 业务交付物仍存在与已确认口径不一致的缺口：`category_id` 必填/存在校验缺失、跨批次/并发重复导入缺少强约束、覆盖更新可创建不存在的 SKU（ASM-005）、服务端管理员鉴权与真实操作人未落地，以及真实 MySQL/前端构建未验证。

---

# 二、事实基线

## 2.1 主任务与子任务状态

复核时点（2026-12-17 14:59）数据库实测：

| 项 | 值 |
|---|---|
| 主任务 | `2133032037943418881` · trade-cloud商品 Excel导入、发布与上下架能力 |
| 主任务状态 | `IN_PROGRESS` |
| 交付状态 | `DELIVERY_BLOCKED` |
| 最终报告状态 | `NONE` |
| 子任务 | 8 个，8 个 `DONE` |
| 任务分支 | `helloai/t2133032037943418881` |
| 最新发布 SHA | `cc60b7ea80cef7f2a3fea9651dfdc629c0958999` |
| `gitPublished` | `ok=true`，发布时间 2026-12-17 14:12:41 |

8 个子任务全部为 `DONE`，分别覆盖数据模型、模板校验、导入落库、发布、覆盖更新、下架、管理端页面和接口/验收文档。

## 2.2 最终验证结果

- 最终候选：`cc60b7e`。
- 本轮独立重跑：`mvn -B -o -pl trade-mall -am test -DskipTests=false`。
- 结果：25 个用例全部通过（Persist 3、Validate 6、Publish 6、Overwrite 5、Offline 5），构建成功。
- 240 最终代码提交：`06c4a75`；修复了模板下载走 request 封装、未发布行禁用修改/下架、覆盖更新必填/空提交校验、上传 catch 与 60 秒超时、上传前清理旧结果。
- 240 最终 review：14:05 通过，score 4。
- 241 文档 review：14:12 通过，score 5。

25 个用例是 H2 `MODE=MySQL` 环境下的服务层/接口级用例，不等同于真实 MySQL 和浏览器端到端验证。

## 2.3 主任务未闭环的证据

2026-12-17 11:24:48–11:24:55（Asia/Shanghai）：

1. 238 第一轮内部执行在 11:24:42 迟到提交，候选 `ec704205` 进入验证；
2. 11:24:55 候选验收失败，任务交付状态从 `VERIFYING` 进入 `DELIVERY_BLOCKED`，原因是 `candidate_prepare_failed`；
3. 此后 238 最终修复通过、239/240/241 也陆续发布，但 task 级的 `delivery_state` 没有再出现 `task_delivery_state_changed`；
4. [TaskLifecycleServiceImpl.java](../../helloai-core/src/main/java/com/helloai/core/task/service/impl/TaskLifecycleServiceImpl.java:91) 中，任务 DONE 需要交付状态为 `NOT_REQUIRED` 或 `HUMAN_ACCEPTED`；`READY_FOR_HUMAN` 保持 `IN_PROGRESS`，`DELIVERY_BLOCKED` 则明确不收尾；
5. 因此当前不是“所有子任务完成但等待签收”的正常中间态，而是**被旧失败阻断、无法进入签收**的异常状态。

`DELIVERY_BLOCKED` 在 [DeliveryStateService.java](../../helloai-core/src/main/java/com/helloai/core/task/service/DeliveryStateService.java:82) 是吸收态；当前没有可用的重跑端点把它送回可执行态。

---

# 三、Git 交付可视化复核

## 3.1 已实现部分

后端并非空壳：

- [TaskGitDeliveryController.java](../../helloai-api/src/main/java/com/helloai/api/controller/TaskGitDeliveryController.java:28) 提供：
  - `GET /api/tasks/{taskId}/git-delivery`
  - `POST /api/tasks/{taskId}/delivery/accept`
  - `POST /api/tasks/{taskId}/delivery/reject`
- [TaskGitDeliveryServiceImpl.java](../../helloai-core/src/main/java/com/helloai/core/task/service/impl/TaskGitDeliveryServiceImpl.java:88) 从 task/workspace/project/时间线/JGit 现算四区；
- [TaskGitDeliveryPanel.vue](../../helloai-ui/src/views/task/components/TaskGitDeliveryPanel.vue:1) 已接入任务列表详情；
- `accept`/`reject` 是真实写接口，有归属、状态和未完成子任务校验。

因此“只有前端页面”并不准确。当前是**任务级只读面板 + 任务级签收端点的半成品**；问题集中在读模型正确性、重跑动作、子任务范围和任务级聚合。

## 3.2 截图中的异常与代码对应

两张用户提供的任务详情截图已随本报告归档：

![任务详情：交付受阻与空改动区](../images/2026-12-17-git-delivery-task-blocked.png)

![任务详情：验收与审核区](../images/2026-12-17-git-delivery-acceptance.png)

| 截图现象 | 复核结论 |
|---|---|
| 交付受阻 `cc60b7e` | 与数据库一致，是 11:24 的旧阻断；不是当前最新候选失败 |
| 改动 `d7acd0a → —`、0 个提交 | `buildChanges` 取 `mergedSha`，但 task 级 `git_boundary_synced` 实际只写 `publishedSha/candidateSha` |
| 基线显示 `d7acd0a` | 这是滚动 `gitAuditBase`；任务初始基线是 `ade19bc`，不是整个任务起点 |
| 验收显示 `STRUCTURAL / 不适用（文档类）` | 面板取了全任务最新的 241 文档验收事件，不是任务级代码验收 |
| `验收命令：未声明（AUTOMATED 任务缺命令 ⇒ 不可发布）` | 前端占位文案写死为 AUTOMATED，未按 `acceptanceKind` 分支 |
| “重跑验收”按钮 | 前端只 emit，父页面未监听，后端无 rerun 端点 |

### 3.2.1 改动区取数错误（高）

`TaskGitDeliveryServiceImpl#buildChanges`：

- 第 334 行从 `task.context.gitAuditBase` / 证据包取 `baseSha`；
- 第 342 行从最新 `git_boundary_synced` 的 payload 取 `mergedSha`；
- 第 346 行要求 `baseSha` 和 `mergedSha` 同时存在才计算 diff。

实际事件 `git_boundary_synced` 的 payload 是：

```json
{"baseSha":"d7acd0a...","taskBranch":"helloai/t2133032037943418881","candidateSha":"cc60b7e...","publishedSha":"cc60b7e...","sourceBranch":"...-s2133212878000607241-a1","publishStatus":"PUBLISHED"}
```

没有 `mergedSha` 键。于是目标 SHA 为 null，`files`/`commits` 为空，前端出现“缺少基线或合并提交，无法计算改动清单”。该问题在 `LOG-20261215` 中已有遗留记录。

即使补上目标 SHA，当前基线仍不是任务整体基线：`SubTaskReviewServiceImpl#recordAuditBase` 在每次 review 后把 `gitAuditBase` 更新为当前 head；本任务当前 `gitAuditBase=d7acd0a`，初始 `gitRemoteBranchSha=ade19bc`。任务级视图需要的起点是后者或一个显式持久化的任务初始基线，而不是滚动审计基线。

### 3.2.2 验收与审核取的是“全局最新”，不是任务级聚合（高）

- `TaskGitDeliveryServiceImpl#get` 在第 97–98 行分别取 task 最新 `git_acceptance_verified` 和 `git_boundary_synced`；
- 第 400 行从 latestAcceptance 反推关联子任务；
- 第 198 行通过 `reviewPort.latestReviewByTaskId(taskId)` 取全任务最新一条 review。

多子任务任务中，最新事件属于最后一个子任务。本任务最后完成的是 241 文档子任务，所以面板把：

- 241 的 `STRUCTURAL / NOT_APPLICABLE` 当成整个任务验收；
- 241 的文档 reviewer 当成整个任务审核；
- 241 的验收命令为空体现为“未声明”。

这不是任务级聚合，而是“最后一个子任务的结果”。按任务级视图的目标口径，当前取数无法表示所有子任务，也不能用文档子任务的结果代表整个代码交付。

前端 [TaskGitDeliveryPanel.vue](../../helloai-ui/src/views/task/components/TaskGitDeliveryPanel.vue:277) 的命令为空占位文案写死为“AUTOMATED 任务缺命令 ⇒ 不可发布”。当 `acceptance.kind` 为 `STRUCTURAL` 时出现该文案，属于内容自相矛盾。

### 3.2.3 “重跑验收”没有实际动作（高）

- [TaskGitDeliveryPanel.vue](../../helloai-ui/src/views/task/components/TaskGitDeliveryPanel.vue:397) 的按钮只 `emit('rerun')`；
- [TaskList.vue](../../helloai-ui/src/views/task/TaskList.vue:381) 使用 `<TaskGitDeliveryPanel>` 时没有 `@rerun`；
- [TaskGitDeliveryController.java](../../helloai-api/src/main/java/com/helloai/api/controller/TaskGitDeliveryController.java:28) 只有 `get`/`accept`/`reject`，没有 rerun；
- 计划中 `B4-4` 把 `DELIVERY_BLOCKED → EXECUTING` 作为独立重开子任务链的工作，不在已落地的 `B4-3` 范围内。

当前任务正处在 `DELIVERY_BLOCKED`，因此“重跑验收”是任务恢复路径上的一个假按钮。

### 3.2.4 没有子任务级 Git 交付视图（高）

现有能力只有任务级：

- `TaskGitDeliveryView` 的根字段只有 `taskId`；
- `TaskGitDeliveryServiceImpl` 只有 taskId 参数；
- 任务列表使用面板，[SubTaskDetail.vue](../../helloai-ui/src/views/subtask/SubTaskDetail.vue) 没有对应面板；
- `TaskTimelineService` 只有 `latestByTaskIdAndEventType`，没有按子任务 scope 取最新事件的方法；
- task 级 `gitDelivery` 是单槽，会被最后一个子任务覆盖，不能保存多个子任务的历史交付证据。

这符合原“任务级交付面板”的设计范围，但不符合现在要求的“任务 + 子任务都能看交付”。现有 API、聚合服务和前端组件都没有子任务 scope 的查询与视图。

---

# 四、内部 LLM 执行链复核

本次 238 的第一轮是 10 分钟总时长超时后被重派，但旧 LLM 线程没有停止。后续链路的复核结论如下（详细审计记录见 `LOG-20261217-004`）：

| 编号 | 事实 | 等级 |
|---|---|---|
| LLM-1 | `runningTimeoutMinutes=10`，`noProgressDetectionEnforced=false`；无进展检测只观察不处置 | 高 |
| LLM-2 | `applyResultAtomically` 在 `markSuccess/markFailed` 返回 false 后仍继续回写；成功路径只按子任务 `IN_PROGRESS` 判断 | 高 |
| LLM-3 | 超时后旧 Runtime 没有按执行记录取消；`RuntimeTurnExecutor` 只装单工具超时 | 高 |
| LLM-4 | `ExecutionProgressRecorder`/`touchProgress` 按 `sub_task_id + status=RUNNING` 更新，旧执行可刷新新记录 | 中 |
| LLM-5 | `ExecutionCommandPoller` 只扫 PENDING；`agent_execution_record` 的 RUNNING 没有启动恢复，重启后等补偿超时 | 高 |
| LLM-6 | 后端 `toolCallTimeoutMillis` 默认 300s，包住 `internal_run_in_sandbox` 的显式 Java 1800s 规格，长 Maven 命令会被外层截断 | 高 |
| LLM-7 | `ReviewLockTtlResolver` 只按 LLM 调用次数计算审核锁 TTL，不覆盖候选验收和复验；长 Java 任务可能锁过期后并发审核 | 中 |
| LLM-8 | 失败结果回写未传 `recordId`，旧失败可能误阻塞新尝试；先终态化再因状态变化丢弃结果时可留“SUCCESS 但结果未应用”的记录 | 中 |

其中 LLM-1/2/3 的组合正是本次 238 的直接因果：

- 10 分钟到点 → 旧记录 TIMEOUT、重派；
- 旧 LLM 未取消，迟到结果在第二执行处于 `IN_PROGRESS` 时被接收；
- 第二执行的结果随后因状态变化被丢弃；
- 第一轮的候选验收失败把任务交付态写入 `DELIVERY_BLOCKED`；
- 后续修复无法自动清掉该吸收态，导致 14:12 已成功发布、任务仍 `IN_PROGRESS`。

所以本次主任务未闭环不是 trade-cloud 业务代码再失败，而是内部执行链竞态留下的平台级后果。

---

# 五、审核与证据链复核

240 的执行日志包含两次非代码质量原因造成的人工介入：

1. 13:36:21 Kimi reviewer 给出 score=4、pass=true，但 `ReviewCoverageCritic` 发现 2 条 UNCONFIRMED（U2 权限码假设、U3 无 Node/无法构建）未在 reviewer 判定文本中按编号处置，落 `INCONCLUSIVE` 并转人工；
2. 14:03 另一轮 review 因候选 diff 被截断、`import/index.vue` 与 `pending/index.vue` 未进入物化附件清单，判定验收标准 2/3/4/5 不可核验而驳回；执行者重新上传 6 个源文件后，14:05 才最终通过。

同时，reviewer 首次调用 MiniMax 的输出在 13:35 解析失败（2 次尝试），随后才由 Kimi 产生最终判定。

结论：

- U2/U3 是执行者的**声明/环境限制**，不是执行失败；最终通过说明代码本身可以在人工裁决/正确 reviewer 输出下被接受。
- 但平台存在两类可复现的误返工风险：reviewer 未按结构要求输出，以及候选证据物化/截断导致 reviewer 无法核验。
- 240 的最终修复（request 封装、未发布行禁用、必填校验、上传错误处理）确实是代码返工；这部分在最终 review 中已通过。

---

# 六、trade-cloud 业务交付物复核

业务实现层面，AC-001 ~ AC-007 的自动化证据与最终发布均成立；但仍存在以下缺口或未确认项：

| 编号 | 事实 | 等级 |
|---|---|---|
| TC-1 | 任务确认口径 DEC-006 要求 `category_id` 必填且必须存在；最终模板说明改为“选填”，`ProductImportValidator` 仅校验非空时的正整数格式，未校验必填和 `product_category` 存在性 | 高 |
| TC-2 | `ProductImportPersistService#findDuplicateBatch` 只按“同文件名 + 同行数 + 同 SKU 集合”判重；无文件哈希唯一键、无跨批次 pending SKU 查重、无并发锁，改文件名或并发上传仍可能产生重复待发布记录 | 中 |
| TC-3 | `SkuOverwriteUpdateService` 在 `sku_code` 不存在时按新增处理（`created=true`，ASM-005）；这会绕过导入/发布路径，且新建时只填有限字段 | 中 |
| TC-4 | 商品导入/发布/更新/下架控制器没有服务端权限注解或拦截器；管理端限制目前只在前端 router guard；`import.operator` 默认固定为 `admin` | 高 |
| TC-5 | 25 个自动化测试使用 H2 `MODE=MySQL`；真实 MySQL 执行 V3.3、真实鉴权/操作人、trade-ui `npm run build` 和浏览器冒烟未完成 | 中 |
| TC-6 | 模板说明与最终接口说明/代码口径不一致：错误清单字段 `column/value` vs `columnName/rawValue`、配置 `trade.mall.import.max-rows-per-batch` vs `import.max-rows`、HTTP 状态码表 vs 实际 HTTP 200 业务失败 | 低 |

这些缺口不影响 25 个用例结果，但会影响“是否完全符合已确认需求/能否直接上线”的结论。

---

# 七、复核结论与边界

1. **业务实现**：AC-001 ~ AC-007 范围内的主链路、管理端页面和后端事务行为已实现并有自动化证据；240 最终返工已通过。
2. **平台交付**：主任务不是 DONE，而是被 11:24 的旧失败阻断在 `DELIVERY_BLOCKED`；没有最终报告，未进入人工签收。
3. **Git 交付可视化**：任务级读取/签收端点存在，但改动区、验收范围、重跑动作和子任务范围均不完整；当前面板不能支持完整的交付决策。
4. **内部执行链**：238 的超时/迟到结果竞态已确认，相关 P0 问题尚未修复；它已经真实阻塞过一次主任务交付。
5. **审核证据链**：reviewer 输出不按结构要求、候选证据截断/物化缺失，已经造成与代码质量无关的返工。
6. **trade-cloud 需求口径**：category、重复导入并发、ASM-005、服务端鉴权、真实环境验证仍未闭合。

**未证实 / 未覆盖**：

- 真实 MySQL 上执行 V3.3 和接口回归；
- trade-ui 构建与浏览器端到端；
- 任务分支合并到主线；
- 任务最终报告生成；
- 本次复核之后的任何人工状态修复或新提交。

---

# 八、引用材料

- 设计：`doc/design/HelloAI 项目级工作区与 Git 交付闭环方案确认书（2026-12-13）.md` §5（四区字段契约）、§3（交付状态）。
- 计划：`doc/plan/HelloAI 项目级工作区与串行交付实施计划（2026-12-13）.md`（`GT-15`/`GT-16`、`B4-3`、`B4-4` 边界）。
- 日志：`doc/log/2026-12.md` 中 `LOG-20261215`（交付面板遗留：`mergedSha=null`）、`LOG-20261217-004`（内部 LLM 执行链审计）。
- 设计/界面：`doc/images/2026-12-17-git-delivery-task-blocked.png`、`doc/images/2026-12-17-git-delivery-acceptance.png`（用户提供截图）。
- 代码：`TaskGitDeliveryServiceImpl`、`TaskGitDeliveryView`、`TaskGitDeliveryController`、`TaskGitDeliveryPanel.vue`、`TaskList.vue`、`SubTaskDetail.vue`、`TaskTimelineService`、`SubTaskReviewServiceImpl`、`ProductImportValidator`、`ProductImportPersistService`、`SkuOverwriteUpdateService`。
- 数据：任务 `2133032037943418881` 的 task/sub_task/task_timeline 当前快照；复核时点 2026-12-17 14:59。
