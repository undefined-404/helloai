# HelloAI superpowers 规划链借鉴落地实施计划（2026-12-02）

> **Status**：Active（2026-12-02 决策已拍板；**除 `SP-14` 登记外，按 §5 次序实施**）｜ **依据**：`research/HelloAI superpowers 规划链对照调研（2026-12-02）.md` §3 / §4 / §6.3 ｜ **建号**：2026-12-02 ｜ **号段**：`SP-x`
> 最后更新：2026-12-02

---

## 0. 定位与边界（★先读）

### ① 问题来源

| 来源 | 具体指向 |
|---|---|
| `research/HelloAI superpowers 规划链对照调研（2026-12-02）.md` | §6.3「借鉴项处置（逐条）」给出 14 项处置（采纳 / 采纳评估 / 推迟 / 先核对再定 / 需用户拍板）；§4 给出粗粒度先后建议。**该文档只给方向，不给落点、编号与验收**（治理规则 §3.6） |
| 同文档 §2「HelloAI 现状对照」 | 四个已核实的缺口：需求包无 `antiGoals` / 无方案选择字段；拆解输出无计划级 `reviewFocus[]` / 无 `fileScope`；G4 只输出裸 `conflicts[]`；G2 无「空话行」检测 |
| 差距表 `G-033`（拆解链）/ `G-011`（需求包准入与不确定性）/ `G-037`（任务约束类型化） | 本计划承接的三个差距项；`DV-x`（依赖与矛盾校验，设计 `Status: Planned`）与 `TD-13`（`S0`/`S5`/`S6` 待开始）是**相邻未立项项**，本计划不重复建号，只做接口对齐（见 ③） |
| 用户请求（2026-12-02） | 「调研文档修完了，按治理规则给出对应的 plan 文档，我再审核」 |

### ② 本计划做什么

**一句话目标**：把调研中判定为「采纳 / 采纳评估」的 10 项，落成**澄清链（需求确认 → 需求包）**与**拆解链（需求包 → 草案）**两段里可验证的字段、提示词约束与机械规则；每项先 warn / 先观察，不改现有放行语义。

具体产出（与 §3 任务表逐项对应）：

1. **需求包扩展**：`antiGoals` + 方案选择三字段（`approaches` / `selectedApproach` / `decisions`），clarify 卡承载方案取舍（`SP-1` / `SP-2`）。
2. **拆解输出扩展**：计划级 `reviewFocus[]`、平台级内联约束单源、任务右尺寸硬约束、子任务 `fileScope`（`SP-3` / `SP-4` / `SP-5` / `SP-8`）。
3. **规则闸 / 语义闸补强**：G2 空话行 warn；G4 输出改「逐对扫描表」+ 拆解后自审挂同次调用（`SP-6` / `SP-7`）。
4. **两项评估型产出**：`UNCONFIRMED` 错了代价三档（`SP-9`）；Rulings 等价物核对结论（`SP-11`）。
5. **登记与守卫**：差距表 §0 `SP-x` 行、总览 §1 指针、`verify-plan-status.sh` 白名单与正则、日志（`SP-14`）。

### ③ 本计划不做什么

| 不做 | 为什么 | 依据 |
|---|---|---|
| **不做任务级验收 → 草案覆盖映射** | 已有归属：`TD-13` 的 `S0`（待开始）。本计划只在 `SP-7` 的扫描表里沿用其 `draftRef` 口径，不另建映射 | 调研 §4-2；`plan/HelloAI 任务拆解领域无关化实施计划（2026-10-24）.md` §3 |
| **不做 `consumes`/`produces` 的 G1 存在性校验** | 已有归属：`TD-13` 的 `S5`（`G3A_INPUT_UNPRODUCED`，待开始）与 `DV-1` 设计。`SP-7` 只负责语义闸一侧的输入格式 | 调研 §3.2-5；`design/HelloAI 任务依赖与矛盾校验设计（规划期双闸）.md` |
| **不做全任务复核闸（发布前）** | 它是执行 / 评审链的新节点，不是规划链；且与最终报告、发布闸职责重叠需单独设计 | 调研 §4-3（建议挂 `G-027` / `GT` 计划） |
| **不做「无证据不得驳回」的返工证据强制** | 属核验双域（`RV-x`）范围；本计划不碰 reviewer 判定口径 | 调研 §3.2-7 |
| **不建独立 DesignDoc 实体、不加 `DESIGNING`/`DESIGN_APPROVED` 状态** | 平台定位低打扰；方案选择用 `requirementPackage` 扩展字段 + decompose 前校验即可达到同等门禁 | 调研 §6.4 |
| **不实现 `G5` 运行期契约闸、不把 `DV-x` 整体立项** | `DV` 设计 `Status: Planned`，立项与排期本身待用户拍板；`SP-7` 只落 G4 输出契约这一格 | DV 设计文档头 |
| **不借**：强制 TDD / worktree / 文件 ledger / 每轮一问 / 最贵模型评审 / Spike | 与领域无关平台、独立 clone 裁定（`GT-8`）、DB 时间线单一事实源、卡片 UI、能力/负载选模、审查链分别冲突或重复 | 调研 §3.3 |
| **Builder check / Scope check 本轮不做** | 推迟：前者需新的独立模型调用时点与成本评估，后者与现有拆解 / 派生机制如何衔接需单独设计。登记为 `SP-12` / `SP-13`（暂缓），保留号位 | 调研 §6.3 |

### ④ 诚实边界

1. **`SP-3` / `SP-4` / `SP-5` 是提示词改动：改了提示词 ≠ 模型照做。** 每项须用真实草案抽样核对填写率与质量（判据 37：「实测章节」≠「设计已修正」），未核对前不标「已完成」。
2. **`SP-6` / `SP-7` / `SP-8` 全部 warn-only：warn 不改变放行结果。** 观察期跑出误报率后才决定是否升级为 block；升级决定不在本计划承诺范围。
3. **`SP-7` 的「rows=0 ⇒ 留痕」只是把「没扫」变成可见的 warn，仍可能放行一份未被扫描的计划。** 若要 block 须用户拍板（§7-2）。
4. **`SP-2` 落地后，「人类已选方案」与「LLM 推断方案」仍只靠标注区分，没有独立审批门。** 这是 §6.4「可选层」口径的直接后果，须在差距表 `G-011` 行写明。
5. **`SP-9` 的 `impact` 字段本身不改变 `UNCONFIRMED` 的阻塞语义。** 「低代价一键降级」只对 `UNCONFIRMED + LOW` 生效：确认页放行后该条 `kind` 才改为 `ASSUMPTION`；`MEDIUM` / `HIGH` 无降级入口，保持原有待确认语义。
6. **G4 逐对扫描表能否提升缺陷发现率无实测数据**（调研 §5 未运行其 harness）；本计划只保证「扫过 / 没扫」可区分，不保证扫得准。
7. **需在差距表登记的事实**：`G-033` / `G-011` / `G-037` 行加 `SP-x` 指针；`DV-x` 行注明「G4 输出格式的载体是 `SP-7`」。

---

## 1. 编号建号声明（防撞号）

- **号段**：`SP-1` ~ `SP-15`
- **`x` 取值域**：正整数，本计划内连续，**不跳号**；追加任务从 `SP-16` 起续编
- **登记位置**：`doc/HelloAI 实现差距表.md` §0 编号体系表（新增 `SP-x` 行）；`plan/HelloAI 计划编排与排期总览.md` §1 指针行
- **防撞核对**：`[实测]` 2026-12-02 `grep -rn "\bSP-[0-9]" doc --include=*.md`（排除 `archive/`）零命中 ⇒ 不撞号；与 `S-x`（沙箱）/ `SR-x`（自审）/ `SKX-x` 并列
- **与相邻号段的关系**：`SP` 是**借鉴落地任务**编号；`TD-13` 的 `S0`/`S5`/`S6` 与 `DV-1`~`DV-3` 是**相邻专项的任务**编号，本计划只引用、不复用

| 编号 | 语义 | 来源（调研 §6.3） |
|---|---|---|
| `SP-1` | 需求包补 `antiGoals`（与 `outOfScope` 分工：不做什么 vs 做了也算失败） | 采纳 |
| `SP-2` | 需求包补方案选择三字段 `approaches` / `selectedApproach` / `decisions` + clarify 方案卡 + decompose 前校验 | 采纳方向 |
| `SP-3` | 计划级 `reviewFocus[]`（≤5 条，每条带 `draftRef`）+ reviewer 注入 | 采纳 |
| `SP-4` | 平台级内联约束单源（在 `G-037` `constraintRefs` 之上，不重复建设） | 采纳 |
| `SP-5` | 提示词两项：任务右尺寸硬约束 + 「常见自欺」表 | 采纳 |
| `SP-6` | G2「空话行」检测（`G2_VAGUE_ACCEPTANCE`，warn） | 采纳（warn） |
| `SP-7` | G4 输出改逐对扫描表 + 拆解后自审挂同次调用 + rows=0 留痕 | 采纳，优先 |
| `SP-8` | 子任务级 `fileScope` + 「并行任务共享文件 ⇒ warn」机械检查 | 采纳评估 |
| `SP-9` | `UNCONFIRMED` 增「错了代价」三档（字段 + 确认 UI 降级） | 采纳评估 |
| `SP-10` | 首轮 why 未知时允许一次 freeform 开放问 | 需用户拍板 |
| `SP-11` | Rulings（决定—原因—错了的代价）等价物核对（只核对出结论） | 先核对再定 |
| `SP-12` | Builder check（独立读者列「必须猜且猜错有影响」的点，三堆分流） | 推迟 |
| `SP-13` | Scope check（多个独立项目建议拆成多任务） | 推迟 |
| `SP-14` | 登记与守卫：差距表 §0 / 总览 §1 / `verify-plan-status.sh` / 日志 / 差距表行指针 | — |
| `SP-15` | 工作台转任务充分性分流（内容足够直接终稿/拆解；一句话先提问） | 用户 2026-12-02 追加 |

---

## 2. 现状（勘察结论，`[实测]`）

勘察日期 **2026-12-02**。行号会漂移，实现前以**方法名 / 常量名**为准重新定位（判据 38）。`[内部]` 均已在调研 §6.2 复核。

### 2.1 规则闸与语义闸的现有能力

| 事实 | 证据 |
|---|---|
| 规则闸常量只有 `G1_*`×3 / `G2_BLANK` / `G2_LEN_MIN` / `G2_KIND_FORM_CONFLICT` / `G3_DEPTH_LIMIT`；语义闸只有 `G4_UNSATISFIABLE_CONTRACT`。**无 `G3A_*` / `G3B_*`，无空话行检测** | `helloai-common/.../util/DraftGateChecker.java` `:57-82`（常量声明）；G2 三处判定在 `:363` / `:371` / `:378`；全仓 main 代码 `grep G3A_\|G3B_` 零命中 |
| 语义闸提示词与调用点分离；输出契约是裸 `conflicts[]`，**无扫描行、无 rows 计数** | `core/planner/policy/SemanticContractGate.java:52`（`PROMPT_PATH = "prompts/planner-semantic-gate.md"`）；`prompts/planner-semantic-gate.md:31`（输出格式）、`:39`（「无冲突时只输出 `{"conflicts":[]}`」） |
| `TD-13` 的 `S0`（覆盖矩阵预研）/ `S5`（门 3a 三规则，含 `G3A_INPUT_UNPRODUCED`）/ `S6`（门 3b）**均为待开始** | `plan/HelloAI 任务拆解领域无关化实施计划（2026-10-24）.md` §3 `:365`（剩余动作 `S0 → S5 → S6`）、`:504` / `:509`（状态列） |
| `DV-x` 设计 `Status: Planned`，「实施立项与排期待用户拍板」 | `design/HelloAI 任务依赖与矛盾校验设计（规划期双闸）.md` 文档头 |

### 2.2 需求包与澄清链的现有能力

| 事实 | 证据 |
|---|---|
| `RequirementPackage` 记录组件为 `goal` / `scope` / `outOfScope` / `acceptanceCriteria` / `assumptions` / `openQuestions`；**无 `antiGoals`、无方案选择字段** | `core/planner/policy/RequirementPackage.java` `:28-32`；全仓 `grep "antiGoals\|approaches"` 在 planner 包零命中 |
| 首次追问**必须** structured（硬规则） | `prompts/requirement-clarify.md:22` |
| 六维自检第 6 维产出去向是 `outOfScope`；`progress` 是 LLM 自评（≥85 倾向终稿） | `prompts/requirement-clarify.md:46`（六维）、`:57`（progress）、`:132`（package 字段口径） |
| 不确定性四类 `ASSUMPTION` / `UNCONFIRMED` / `TO_LOOK_UP` / `TO_DERIVE`；实体字段只有 `kind` / `note` / `ref` / `blockedBy`，**无「错了代价」** | `common/constant/UncertaintyKind.java:34-37`；`core/task/entity/Uncertainty.java:49-75` |

### 2.3 拆解提示词的现有能力

| 事实 | 证据 |
|---|---|
| 契约子任务：仅 BUILD 可为 `true`，至多 1 个，排第 1 位 | `prompts/planner-decompose.md:103`（规则）、`:311`（字段约束）；落库在 `PlannerDecomposeAsyncServiceImpl#buildDrafts`（`:1753`，`item.getContract()`） |
| 任务级验收覆盖只有**软约束**：acceptance 文本标注「对应任务级验收条目 N」，无结构化映射 | `prompts/planner-decompose.md:210`（P1-1） |
| 粒度口径偏模糊：「一次专注工作可交付」 | `prompts/planner-decompose.md:202` |
| `constraintRefs` 已是「ref + scope 引用、不复制正文」的单源机制，且 `{{CONSTRAINT_DEFAULT_SET}}` 已按任务类型预选默认契约集（**引用侧已单源**）；**缺的是平台级内联约束正文**（版本下限、禁 git 验收等）仍由草案各自重写 | `prompts/planner-decompose.md:9` / `:72` / `:311`；`PlannerDecomposeAsyncServiceImpl#renderConstraintDefaultSet:1538`；`G-037` / `CT-x` |
| **无** `reviewFocus` / `fileScope` / `globalConstraints` 字段 | `grep -rn "fileScope\|reviewFocus\|globalConstraints"` 在 `helloai-core/src/main` + `helloai-common/src/main` 零命中 |
| reviewer 提示词存在两份：`subtask-review.md` / `task-final-report-review.md` | `helloai-core/src/main/resources/prompts/` 目录清单 |

### 2.4 现状结论

`[实测]` **全部 15 项均为零 schema 迁移或可选键迁移**：`SP-1` / `SP-2` 走 `requirementPackage` JSONB 加键；`SP-3` / `SP-8` 走草案 `context` / `sub_task.context` 加键；`SP-9` 若落 `uncertainty` 序列化列亦为加键。**唯一需要新调用时点的项（`SP-12`）已暂缓**，其余均挂在现有 LLM 调用（clarify 轮 / decompose 轮 / G4 轮）上，不新增模型调用。

---

## 3. 任务表（`SP-1` ~ `SP-15`）

| 编号 | 任务 | 落点 | 状态 | 剩余动作 |
|---|---|---|---|---|
| `SP-1` | `RequirementPackage` 加 `antiGoals`（`List<String>`，可空）；`RequirementPackageParser` 防御读取（缺键 ⇒ 空表）；clarify 第 6 维拆写「排除项 / 反目标」；finalize 口径同步（description 与 package 双写同口径，判据 4） | `core/planner/policy/RequirementPackage.java`、`RequirementPackageParser.java`；`prompts/requirement-clarify.md`、`requirement-finalize.md`；契约见 `design/HelloAI 需求包方案选择与反目标契约设计（2026-12-02）.md` §D1 | 已完成 | — |
| `SP-2` | `RequirementPackage` 加 `approaches[]`（`name` / `tradeoff`）、`selectedApproach`、`decisions[]`；clarify 模式**在 why 已明确后**用一张 structured 卡承载 2~3 个方案（每方案一选项 + 取舍）；**仅当 `approaches` ≥2 且存在实质取舍时出卡**，只有 1 个可行方案时不出卡、终稿写「推荐方案 + 为什么其它不成立」；`/task` 直出由 LLM 自选并标「（推断，可否决）」；decompose 前校验：`approaches` 非空而 `selectedApproach` 空 ⇒ warn finding | 同上 + `prompts/requirement-decision.md`、`planner-decompose.md`（注入 `{{REQUIREMENT_PACKAGE}}` 处）；契约见 `design/HelloAI 需求包方案选择与反目标契约设计（2026-12-02）.md` §D2~§D9 | 已完成 | — |
| `SP-3` | decompose 输出计划级 `reviewFocus[]`（≤5 条；每条 = 输入/失败模式 + 合理预期 + `draftRef`）；落 `task.context.reviewFocus`；`subtask-review.md` 注入「本子任务被哪几条 reviewFocus 钉住」 | `prompts/planner-decompose.md`、`subtask-review.md`；`DecomposeOutputParser`（对象/数组容错 + draftRef 归一）；`PlannerDecomposeAsyncServiceImpl`（落 context）；reviewer 上下文装配处 | 已完成 | — |
| `SP-4` | 平台级**内联约束正文**（版本下限、禁 git 验收、提交契约等）单源化：一处定义、逐字注入每个草案与执行上下文；草案只能追加任务特有约束，不得改写全局项。**默认契约集引用（`{{CONSTRAINT_DEFAULT_SET}}`）已单源，本项只补内联正文；复用 `G-037` 的 `constraintRefs` 机制承载，不另建通道** | `common/constant` 或 `core/planner/policy` 新增常量类（名待定）；`prompts/planner-decompose.md`；执行上下文装配（`CT-7` 接线处） | 已完成 | — |
| `SP-5` | 提示词两项：① 任务右尺寸硬约束（「不能被评审单独驳回/放行的草案不独立成项；setup / config / 汇总折入交付任务」）；② 「常见自欺」表（Thought → Reality 形式，≥5 条）分别写入 clarify 与 decompose | `prompts/planner-decompose.md`、`requirement-clarify.md` | 已完成 | — |
| `SP-6` | 新增 `G2_VAGUE_ACCEPTANCE`（`SEVERITY_WARN`）：acceptance 命中空话正则（TBD / 适当处理 / 考虑边界 / 做好异常 / 后续优化 等）即 warn；中文正则只做保守匹配 | `helloai-common/.../util/DraftGateChecker.java`（常量 + 门 2 判定）；`RULE_VERSION` 若存在则递增 | 已完成 | — |
| `SP-7` | ① `planner-semantic-gate.md` 输出契约改逐对扫描表：`{rows:[{a,b,produces,consumes,verdict}], conflicts:[…]}`；② 同一次调用追加「拆解后自审」（跨子任务命名 / 签名一致）；③ `SemanticContractGate` 解析 `rows`，并机械计算 **expected pairs**：按 `dependsOn` 传递闭包 + `fileScope` 交集得到「本应扫描的任务对」；`expected>0 && rows=0` ⇒ finding「语义门未执行」（warn）；`expected=0 && rows=0` 视为合法空集，不告警。**技术边界以 DV 设计文档为准，本任务不另立口径** | `prompts/planner-semantic-gate.md`；`core/planner/policy/SemanticContractGate.java`；`DraftGateChecker` 常量区 | 已完成 | — |
| `SP-8` | 草案可选字段 `fileScope`（`create[]` / `modify[]` 路径）；可并行判定按**传递闭包**：A、B 之间不存在任一方向的依赖路径（不是「无直接 dependsOn」）才算可并行；两条可并行草案 `modify` 集合交集非空 ⇒ warn `FILE_SCOPE_OVERLAP`；先只统计填写率与命中率 | `prompts/planner-decompose.md`（字段）；`DraftGateChecker`（新规则）；草案实体 / VO | 验证中 | 抽样基线：4 任务 13 草案中 6 份标 `fileScope`（BUILD 类 6/9，DOCUMENT 0/4）；`FILE_SCOPE_OVERLAP` 0 命中，路径均为仓库相对路径；两周填写率 / 命中率观察窗口未满，继续累计 |
| `SP-9` | `Uncertainty` 加 `impact`（`LOW` / `MEDIUM` / `HIGH`，缺省 `MEDIUM`）；decompose 提示词要求 LLM 给 `UNCONFIRMED` 标代价；确认页**折叠 LOW 项**，仅 LOW 提供「按 ASSUMPTION 放行」一键降级，强制留痕（原 kind/ref、操作人、时间、操作理由）；`MEDIUM` / `HIGH` 保持阻塞语义 | `core/task/entity/Uncertainty.java`；`prompts/planner-decompose.md`；草案确认页（前端） | 已完成 | — |
| `SP-10` | 放宽 `requirement-clarify.md:22`：仅当对话历史中**没有任何**「为什么做 / 成功长什么样」陈述、且无法枚举有意义的选项时，首次追问允许**一个** freeform 开放问；第二轮起强制 structured；其余首轮仍 structured | `prompts/requirement-clarify.md`；若硬规则有代码侧守卫则同改 | 验证中 | 10 轮首轮抽样：7 structured / 3 freeform，第二轮起 0 freeform；`A1`（开放选题）与 `A9`（缺原文）符合 freeform 条件，`A3`「帮我写个网页」在选项可枚举时仍用 freeform，属 1/10 偏差；需补强首轮枚举判定提示词后复测 |
| `SP-11` | 核对 timeline / `manualIntervention` / activity 是否已有「决定—原因—代价」等价物；只出核对结论（有 ⇒ 指出读取路径；无 ⇒ 给最小字段建议），**不改代码** | `core/task`（timeline 相关服务）；结论回填本计划 §4 | 已完成 | — |
| `SP-12` | Builder check：终稿后、拆解前一次独立调用，列「必须猜且猜错有影响」的点，三堆分流（已答 ⇒ 补 package；次要 ⇒ 标 ASSUMPTION；只能人答且改变交付 ⇒ 只追问一轮） | 新调用时点 + `prompts/` 新模板 | 暂缓 | 触发条件：`SP-2` / `SP-3` 落地并观察一轮后，仍出现「关键缺口漏报」再立项；先出成本评估 |
| `SP-13` | Scope check：终稿前判「这其实是几个独立项目」，是则建议拆成多个任务 | `prompts/requirement-finalize.md`；任务派生入口 | 暂缓 | 触发条件：与 `ADR-008` 派生式子任务的衔接方案出设计稿后再立项 |
| `SP-14` | 登记：差距表 §0 新增 `SP-x` 行；总览 §1 指针行；`verify-plan-status.sh` 白名单 + `ID`/`SEC` 正则扩 `SP`；差距表 `G-033` / `G-011` / `G-037` / `DV-x` 行加指针；日志 `LOG-20261202` | `doc/HelloAI 实现差距表.md`、`doc/plan/HelloAI 计划编排与排期总览.md`、`scripts/shell/verify-plan-status.sh`、`doc/log/2026-12.md` | 已完成 | — |
| `SP-15` | **工作台转任务充分性分流**：`createTaskFromContext` 写入来源元数据（`seedSource=workbench_selected` / `selectedCount` / `seedChars`）；`requirement-clarify.md`：勾选内容已覆盖目标/范围/验收/关键约束且无未决取舍 ⇒ 首轮可直接 final；仅一句话或缺关键维度 ⇒ **必须提问，不得直接终稿**；可选兜底 `selectedCount==1 && 极短 ⇒ mustClarify`。派生会话保持 `KIND_REQUIREMENT + MODE_CLARIFY`，不新增模型调用 | `AssistantChatServiceImpl`；`prompts/requirement-clarify.md`；`ClarifyPromptRenderServiceImpl`（来源实时推导 + 分流渲染） | 已完成 | — |
| `SP-16` | **草案评审人工收尾**：单条草案删除（`DELETE /tasks/deleteDraftByCode/{taskId}/{code}`，置 DISCARDED + 清理他人 `dependsOnCodes` 引用 + 派生/唯一草案拦截）+ 整批重新自检（`POST /tasks/recheckPlanDrafts/{taskId}`，只跑规则闸并回写 `gateFindings`，不触发语义门模型调用）。**动机**：GT-9 探针七轮真机证明续拆抑制是形态级对抗，用户裁定「LLM 80–90% + 人工收尾」为最终形态 | `TaskController`、`PlannerAnalysisService(Impl)`、`PlanDraftService(Impl)`；`helloai-ui/.../PlanReviewDialog.vue`（更多菜单加删除 + 工具栏重新自检按钮）；设计 `design/HelloAI 草案评审人工收尾设计：单条删除与重新自检（2026-12-03）.md` | 已完成 | — |

`SP-3` 真机验收证据（2026-12-02）：3 份真实计划 / 10 份草案，`reviewFocus` 条数 5/2/5（均 ≤5），SQL 校验 `draftRef` 全部命中同任务草案 code（bad_refs=0）；`ReviewPromptRenderTest` 4 例全绿，新增用例验证按 `draftCode` 命中且不串其他草案。改动未 commit。

`SP-7` 验收证据（2026-12-02）：`SemanticContractGateTest` 22 例、确认链路/规则门 66 例全绿；真机正向 `drafts=3, expectedPairs=3, rows=3, verdict 全可解析`，两份空集任务（1/6 草案）`expected=0` 且 findings 为空、不告警。`expected>0 && rows=0` 的真机样本经故障注入仍未复现（模型仍返回 `rows=1`），经用户 2026-12-02 裁定以 `SemanticContractGateTest#shouldWarnWhenRowsMissing` 单测覆盖为准，SP-7 收口；该降级路径的真机样本留作观察期自然命中，不再单独构造。改动未 commit。

`SP-4` 真机验收证据（2026-12-03）：同一报销需求第四轮拆解 8 份草案 + 同需求副本 9 份草案，`constraint_refs` 全部命中 `{kind:DOCUMENT, ref:code-style, scope:[s1,s2]}`（副本另含 `unip-code-style`），manifest 注册校验通过；`gateBlock=0`、`findings` 全空。根因不在生成侧：`buildDrafts` 的默认契约集兜底产出了引用，但落库映射 `PlanDraftRoundServiceImpl#toEntity` 未写 `constraintRefs`，在暂存区落库时被静默丢弃；已补映射并新增 `shouldPersistConstraintRefsFromDraft` 回归。同时收紧 `planner-decompose.md` 的「结构化引用是唯一声明方式」与输出前自检。目标单测 `PlannerDecomposeAsyncServiceImplTest` 73 + `PlanDraftRoundServiceImplTest` 4 全绿。改动未 commit。

`SP-6` 真机验收证据（2026-12-03）：修复两类平台误报——`AcceptanceKindValidator` 未识别全角 `（1）` 且把 `emp01.` 计为枚举（导致 `G2_KIND_FORM_CONFLICT` 误阻断），`DraftGateChecker` 在否定语境（“全文无 TBD、待定”“禁止出现 TODO”）误报 `G2_VAGUE_ACCEPTANCE`。修复后同一需求第三/四轮草案 `findings` 全空、`gateBlock=0`；`DraftGateCheckerTest` 27 例、`AcceptanceKindValidatorTest` 24 例全绿（含全角/半角/种子账号/否定语境回归）。改动未 commit。

`SP-7` 运行期补证（2026-12-03）：真机确认首次暴露语义门 **30s 有界等待必然过期**（DeepSeek 生成 3751 字判定需 45.8s，`语义门判定超时（30s，降级放行）`），G4 实际从未执行。已将该窗口改为 90s（`SemanticContractGate.TIMEOUT_SECONDS`，附实测依据注释）；并以同需求副本复验：`drafts=8, expectedPairs=20, rows=20, conflicts=0, selfReviewIssues=3`，确认耗时 57s。首次复验（90s 已生效）仍出现 `rows=0/20`，根因是提示词输出契约自留逃逸口（“`rows` / `selfReview` 允许为空数组”与“每对必须一行”自相矛盾）；已改为「`rows` 不允许为空，N>0 时必须恰好 N 行」，热更新提示词资源后复验 `rows=20/20`。冲突路径仍以单测覆盖（真实样本模型判定为无冲突）；`G4_CONTRACT_SCAN_MISSING` 降级留痕已在真机出现。改动未 commit。

`SP-9` 真机验收证据（2026-12-02）：后端 PID `34564`（启动 21:54:50，目标类 mtime 21:54:49）；真实草案 task `2128044930036752386` / code `202612020001` 的 U3——`MEDIUM`、`HIGH` 放行均返回 HTTP 400；`LOW` 放行 HTTP 200，`task_timeline` 的 `task_plan_uncertainty_released` payload 含 `draftCode` / `ref` / `note` / `fromKind` / `toKind` / `impact` / `releaseReason` / `operatorId` / `releasedAt`；清空理由放行返回 400；放行后暂存区 JSONB 不含 `releaseReason`。复核后已把 U3 复原为 `UNCONFIRMED`，时间线审计保留。改动未 commit。

`SP-15` 代码与单测证据（2026-12-02）：设计见 `design/HelloAI 工作台转任务充分性分流设计（2026-12-02）.md`。种子 payload 三字段（`seedSource` / `selectedCount` / `seedChars`）由 `ClarifyReplyParser#buildSeedSourcePayload` 统一序列化；澄清渲染按会话血缘与种子当前正文**实时推导**（不读创建时刻 payload），首轮 = 尚无 assistant 消息，`selectedCount==1 && seedChars<=200` 渲染 `mustClarify` 硬约束；非派生会话渲染「不适用」。单测：`ClarifyReplyParserProcessPayloadTest` 7 例（新增 1 例）、新增 `ClarifyPromptRenderServiceImplWorkbenchSeedTest` 5 例、`RequirementPromptTemplateContractTest` 8 例（白名单补 `WORKBENCH_SEED_CONTEXT`）、相关回归 `RequirementClarifyServiceTest` 115 + Media 8 + Compaction 3 + SeedSelection 3 全绿；`ci-gate.sh --no-clean --skip-ui` 最终 0 项失败（首跑因模板契约白名单未登记失败，补登记后全绿）。真机验收（2026-12-02，重启后新 JVM PID `33108`，启动 22:50:53；目标类 mtime 22:50:51/52）：原工作台会话 `2128140204493254657` 仍为 `ASSISTANT/CHAT`；勾选 2 条（`selectedCount=2`、`seedChars=556`）派生 `2128140273997066241`，首轮 assistant 消息 payload 无 `mode`（仅 `webSearch`）且正文以「已按你勾选的内容整理为终稿」开头 ⇒ `final`，`finalizeById` HTTP 200 建任务 `2128140798259900418`；`planById` 异步拆解 `SUCCEEDED`，状态 `AWAITING_PLAN_CONFIRM`，`round=1` 的 `ACTIVE` 草案 7 份、`reviewFocus` kept=5、`gateBlock=0`。勾选单条一句话（`selectedCount=1`、`seedChars=48`）派生 `2128140911736795138`，首轮统一走 `structured`（`progress=18`、2 题），会话保持 `ACTIVE` 且 `finalTitle=null`，未产出 `final`。清理：测试任务级联删除 HTTP 200；短样本会话 `abandonById`+`deleteById` 后 `ABANDONED/deleted=1`；`FINALIZED` 富样本会话与无删除端点的助理会话按边界登记遗留。改动未 commit。

---

## 4. 关键设计决策

### 4-1 为什么 G4 自审挂同一次调用，而不是新增一道门

调研 §6.3：「不新增模型调用时点」是本项目的纪律（模型调用时点受控）。拆解后自审（跨子任务命名 / 签名一致）与 G4 冲突扫描的输入完全相同（整批草案），拆成两次调用只增加成本不增加信息。**代价**：单次输出的 JSON 变长，解析失败面变大 ⇒ `SP-7` 必须把 `rows` 与 `selfReview` 都设为可缺失字段，缺失时降级为 warn 而不是整轮失败（fail-close 到 warn，不 fail-open 到 block）。

### 4-2 为什么 `SP-7` 的 rows=0 先 warn 不 block

空 `conflicts[]` 分不清「扫过没冲突」与「没扫」（判据 30 守卫零条目假绿）。但直接 block 会在模型偶发漏输出 `rows` 时把整条拆解卡死，而当前没有数据证明漏输出率。先 warn + 留痕，拿到「rows 为空」的真实占比后再决定（与 `MA-4` / `MA-8` 观察期纪律同源）。

### 4-3 为什么方案选择不加状态

调研 §6.4 已裁定：平台是低打扰任务编排，给所有任务加设计审批会拉长路径。`SP-2` 的门禁形态是「字段存在性校验」——decompose 前检查 `selectedApproach` 是否为空，空则 warn；生成侧另有设计 §D10 窄门禁：普通澄清终稿出现 ≥2 方案且选择为推断/缺失时转方案卡，不改任务状态机。这与 `task.context.gitPublished` 的做法同构（`GitBoundarySyncService.KEY_PUBLISHED`，`[实测]` `:85`）：**用数据字段 + 消费点校验代替状态机节点**。

### 4-4 为什么 `SP-4` 复用 `constraintRefs` 而不是新建 `globalConstraints` 通道

`G-037` 已建立「ref + scope 引用、不复制正文、执行侧注入、审查侧核验」的单源机制。再开一条通道就是同一事实双写（判据 4）。`SP-4` 做的是把「平台级内联约束」登记为 `ConstraintDocCatalog` 里的一份**只读平台文档**（`CT-2` 的目录机制），由 `constraintRefs` 默认骨架引用；草案文本里的重写项由 reviewer 按 `CT-7` 接线核验。**若实施时发现目录机制不支持「平台级默认引用」，退回方案是新增常量类 + 提示词注入，但须先在日志记录该判断。**

### 4-5 `SP-1` 与 `SP-2` 为什么是两个任务而不是一个

`antiGoals` 是纯字段扩展、无交互变化、可独立交付；方案选择涉及 clarify 卡片形态与 `/task` 直出路径两条链，需用户确认字段契约。合并会让前者被后者拖住。

### 4-6 `SP-11` 核对结论：现有结构没有完整「决定—原因—代价」三元组

**判定：无完整等价物；最接近的是 timeline 的「事件类型 + payload.reason」，但「代价」没有独立字段。** 三条读取路径如下（只读核对，未改代码）：

| 载体 | 已有什么 | 缺什么 | 读取路径 |
|---|---|---|---|
| `task_timeline` | `eventType`（决定 / 动作类型）+ `role` + `payload` 自由 Map；现状 payload 惯用 `reason` 与业务细节（返工数 / 上限等） | 无 `costIfWrong` 之类的代价字段；payload 无 schema，各写入方自由拼键，不能机械区分「决定」与普通事件 | `TaskTimeline#eventType / #payload`（`core/task/entity/TaskTimeline.java:38-49`）；读取经 `TaskTimelineServiceImpl` / `TaskTimelinePortAdapter` |
| `sub_task.context.manualIntervention` | `reason`（介入原因码）+ `ts` + 调用方 `extra`（如 `reworkCount` / `maxRework` / git 的 `action` 建议动作） | 无「这个决定如果错了会怎样」的代价字段；`extra` 为自由 Map，同一 fact 在 timeline payload 与 context mark 双写 | 写入 `SubTaskStateMachineServiceImpl#markManualIntervention`（`:845-865`）；契约 `SubTaskCommandPort#markManualIntervention`；前端 `SubTaskDetail.vue` 读 `context.manualIntervention` |
| `activity_log` | `action`（动作类型）+ `detail` 自由 Map + level/source | 无结构化的原因 / 代价字段；detail 完全自由，只适合审计流水，不适合作为决策登记 | `ActivityLog#action / #detail`（`core/agent/entity/ActivityLog.java:17-25`）；读取 `ActivityController#toView`（`helloai-api/.../ActivityController.java:76-84`） |

**最小字段建议（若后续要建 Rulings 等价物，不必新建表）**：在 timeline payload（以及需要同步的 `manualIntervention` mark）统一约定三个可选键——`decision`（做了什么决定；简单事件可省略，由 `eventType` 承担）、`reason`（为什么）、`costIfWrong`（错了的代价，建议复用 `SP-9` 的 `LOW` / `MEDIUM` / `HIGH`）。`decidedAt` 已有 `createTime`、`decidedBy` 可用现有 `role` / `agentId`。先做「约定 + 写入方遵循」，不要先加通用闸门；现有自由 Map 已能承载，新增列属过度设计。

---

## 5. 依赖与实施次序

> 不写日期与工期；「先 / 后 / 可并行」是依赖结论，不是排期承诺。

| 序 | 任务 | 前置 | 说明 |
|---|---|---|---|
| 1 | `SP-14` | — | 登记先行（本文件落盘即生效），差距表行指针随首批任务一起加 |
| 2 | `SP-5` → `SP-6` | 审核 | 零 schema、零交互变化：先 prompt 再机械规则，出问题各自可独立回退 |
| 3 | `SP-1` → `SP-2` | `SP-5` 不依赖，可并行 | 需求包字段先简后繁；`SP-2` 字段契约需用户确认一次 |
| 4 | `SP-3` ｜ `SP-4` ｜ `SP-8` | `SP-2` | 三者都改 decompose 输出字段，可并行；`SP-4` 需先盘点约束清单 |
| 5 | `SP-7` | §7-2 拍板；与 `DV` 设计对齐 | 改 G4 输出契约，影响面最大，放最后 |
| 6 | `SP-10` | §7-1 拍板 | 与其他项无依赖，拍板即做 |
| 7 | `SP-9` | §7-3 拍板 | 字段可先落，UI 后做 |
| 8 | `SP-11` | 审核 | 只核对，随时可做 |
| 9 | `SP-15` | CR-1 + SP-10 | 充分性分流；先有边界与首轮追问形态 |
| — | `SP-12` / `SP-13` | 触发条件见 §3 | 暂缓，不排期 |

**硬约束**：`SP-7` 开工前必须确认 `DV` 设计文档的输出格式章节已按本计划 §3 口径更新，否则形成第二事实源。

---

## 6. 验收

| 任务 | 验收判据 |
|---|---|
| `SP-1` / `SP-2` | parser 单测覆盖缺键 / 非数组 / 空数组；旧任务（无新键）读取不报错；clarify 终稿样例中 `antiGoals` 与 description 口径一致（抽 5 份）；方案卡仅在 why 明确且 ≥2 个实质方案时出现，**首轮不出现方案卡**（抽 10 轮对话） |
| `SP-3` | 抽 10 份真实草案：`reviewFocus` 条数 ≤5、每条 `draftRef` 命中真实草案编号；reviewer 上下文可见注入文本 |
| `SP-4` | 盘点清单中每条平台级约束在草案文本里的重写次数降为 0（抽 10 份）；`constraintRefs` 命中平台文档 |
| `SP-5` | 抽 10 份草案：无「只含勘察 / 汇总」的独立草案；自欺表在 prompt 中可见 |
| `SP-6` | 正则单测命中 / 不命中各 ≥5 例全绿；真实草案 warn 率有统计记录 |
| `SP-7` | 输出契约单测（含 `rows` 缺失降级）；真实任务一轮：`rows` 非空且 `verdict` 全部可解析；`expected>0 && rows=0` 时 finding 可见，`expected=0 && rows=0` 不告警（各 ≥1 例） |
| `SP-8` | 填写率统计两周；可并行判定按传递闭包（含 A→C、B→C 不算并行的用例）；命中共享文件时 warn 可见；路径规范化单测 |
| `SP-9` | 字段缺省 `MEDIUM`；仅 LOW 可一键降级且留痕（原 kind/ref、操作人、时间、理由）可查；MEDIUM/HIGH 保持阻塞（回归用例）；未改 UI 前阻塞语义不变 |
| `SP-10` | 仅「无任何 why/成功标准陈述且无法枚举选项」时首轮 freeform；第二轮起 structured；其余首轮 structured（抽 10 轮澄清对话） |
| `SP-11` | 核对结论落日志，含「有 / 无等价物」判定与证据路径 |
| `SP-14` | `verify-plan-status.sh` 对本文件报 `[OK]` 且条目数 = 15；`verify-doc-gap-table.sh` 通过；总览 §1 可反查 |
| `SP-15` | 清楚勾选样本 ⇒ 首轮 final→建任务→拆解；一句话样本 ⇒ 结构化提问、不得 final；原工作台会话保持 `KIND_ASSISTANT+MODE_CHAT` |

---

## 7. 前置决策（2026-12-02 已拍板）

| # | 决策 | 影响 | 执行口径 |
|---|---|---|---|
| 1 | **首轮 why 允许有限 freeform** | `SP-10` | 仅当对话历史中没有任何「为什么 / 成功标准」陈述、且无法枚举有意义的选项时，允许**一个** freeform why 问题；第二轮起强制 structured；其余首轮仍 structured |
| 2 | **`SP-7` 本计划做、warn 起步，并引入 expected pairs** | `SP-7`、`DV-3` | 由 `dependsOn` 传递闭包 + `fileScope` 交集机械计算 expected pairs；`expected>0 && rows=0` ⇒ warn「语义门未执行」；`expected=0 && rows=0` 视为合法空集；block 升级等观察期数据再定 |
| 3 | **`UNCONFIRMED` 先落字段，UI 只做 LOW 档** | `SP-9` | 确认页折叠 LOW 项；仅 LOW 提供「按 ASSUMPTION 放行」一键降级，强制留痕（原 kind/ref、操作人、时间、操作理由）；MEDIUM/HIGH 保持阻塞语义 |
| 4 | **方案选择卡不默认全开** | `SP-2` | 仅当 `approaches` ≥2 且存在实质取舍时出卡；只有 1 个可行方案时不出卡，终稿写「推荐方案 + 为什么其它不成立」；`/task` 直出始终标「（推断，可否决）」；**首轮不出现方案卡**（why 明确后才可能出卡） |
| 5 | **接受 `SP-x` 号段与当前命名** | 全部 | 不改号；后续续编从 `SP-16` 起 |

---

## 8. 引用材料

- **上游调研**：`doc/research/HelloAI superpowers 规划链对照调研（2026-12-02）.md`（§2 现状对照 / §3 借鉴清单 / §4 先后建议 / §6.3 处置表）
- **外部源码口径**：superpowers `commit 22f0b46`（`.tmp/superpowers` 浅克隆）；`writing-plans/SKILL.md:34-41`（右尺寸）/ `:70-88`（全局约束 + Review Focus）/ `:163-177`（自检）；`subagent-driven-development/references/preflight.md:13-18`（逐对扫描表）；`brainstorming/SKILL.md:136-137`（anti-goals）/ `:128-129`（方案标注为作者判断）
- **差距表锚点**：`G-033`（拆解链）/ `G-011`（需求包准入与不确定性）/ `G-037`（任务约束类型化）/ `DV-x`（依赖与矛盾校验）/ `G-027`（全任务复核闸的归属）
- **相邻计划**：`plan/HelloAI 任务拆解领域无关化实施计划（2026-10-24）.md`（`TD-13` `S0`/`S5`/`S6`）；`plan/HelloAI 任务约束类型化试点实施计划（2026-11-23）.md`（`CT-x`）；`plan/HelloAI git 能力集成实施计划（2026-11-24）.md`（`GT-x`，全任务复核闸归属）
- **设计**：`design/HelloAI 需求包方案选择与反目标契约设计（2026-12-02）.md`（`SP-1`/`SP-2` 契约）；`design/HelloAI 任务依赖与矛盾校验设计（规划期双闸）.md`；`design/Requirement_Package_Uncertainty.md`（§0.3 不建自动闸门口径；`SP-9` 与其「过度阻塞」段落相关）
- **治理依据**：`doc/文档体系分类与治理规则.md` §3.2（计划骨架五节 / §0 四段 / 九态）、§6.5（分期标签冻结）
- **判据**：判据 4（同一事实双写必分叉）/ 判据 30（守卫零条目假绿）/ 判据 31（加白名单必同批扩正则）/ 判据 37 / 判据 38
