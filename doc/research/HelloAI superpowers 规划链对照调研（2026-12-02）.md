# HelloAI superpowers 规划链对照调研（2026-12-02）

> **状态：Analysis**
> 最后更新：2026-12-02
>
> **结论先行**：
> 1. **两者主线相似但切分不同**：superpowers = `brainstorming`（需求/为什么/方案取舍 → 设计文档 → 硬门禁）→ `writing-plans`（文件结构、任务右尺寸、步骤粒度、自检清单）→ `subagent-driven-development` / `executing-plans`（逐任务新上下文 + 逐任务评审 + 收尾全支评审）。HelloAI = 需求澄清（`requirement-decision.md` + `ConfirmCardProtocol`）→ 终稿需求包 → 拆解草案（规则闸 `G1/G2/G3` + 语义闸 `G4`）→ 人工确认 → 外部/内部执行 → 逐子任务评审 → 合并/发布闸。
> 2. **最值得借鉴的不是流程形状，而是三张「写计划时的自检表」**：spec 覆盖映射、接口 consumes/produces、Review Focus（spec 沉默但会咬人的输入类）。前两项与 `TD-13` 的 `S0/S5/S6` 方向一致；Review Focus 是新增维度。
> 3. **执行/评审侧有两个机制值得吸收**：逐任务「spec 合规 + 质量」双维评审（我们已有，但验收覆盖边界可借 Review Focus）；收尾「全支最终评审」（我们目前只有最终报告与发布闸，没有独立的全任务复核）。
> 4. **不建议照搬的部分**：强制 TDD、worktree 隔离、对话式 brainstorm 长流程、`$skill` 插件/harness 布局——与我们的定位（派单方、前端无测试基建、每条执行者独立 clone）冲突或已裁定不做。
> 5. **可落地的最小包**：planner prompt 增「全局约束引用 + Review Focus（计划级）+ 任务右尺寸」三项；结构化「任务级验收 → 草案」覆盖映射（`TD-13` 的 `S0`，当前只有提示词软约束）；收尾增「全任务复核」闸（可复用现有 reviewer）。其余作为后续候选。

> **调研口径**：外部结论基于 2026-12-02 浅克隆的源码（`.tmp/superpowers`，commit `22f0b463e7a5e579904dd6211a520321035526f7`；`E:\workspace\superpowers-main` 为无 `.git` 的解压副本，仅用于行号抽查；15 个 SKILL.md / 3358 行），逐条给 `path:line`；标注 `[实测]` 为对外部源码逐行阅读（附 `路径:行号`）、`[推断]` 为由文本结构得出的判断（单列）、`[内部]` 为 HelloAI 现状核对（附内部 `path:line`）。未运行其 harness，行为效果未实测。
> **Scope**：只对照「需求确认 → 设计方案 → 任务计划 → 执行/评审」这一条链；不含其 skills 分发/插件机制、hooks、可视化 companion 的实现细节。
> **差距锚点**：`G-027`（交付编排）、`G-033`（拆解链）；计划载体 `plan/HelloAI 任务拆解领域无关化实施计划（2026-10-24）.md` `TD-13`。

---

# 1. 外部取证（superpowers）

## 1.1 brainstorming（需求确认 → 设计）

路径：`skills/brainstorming/SKILL.md`。**证据口径：`[实测]`**（commit `22f0b46` 逐行阅读；下表「位置」列为该文件行号）。

| 机制 | 位置 | 要点 |
|---|---|---|
| 「先看再问」 | `:42-50` | 有仓库/上下文时先读相关代码与材料，能自己回答的绝不问；不重开已定决策 |
| 首条消息的结构 | `:52-97` | 复述需求（what/for whom/why）+ 已发现的相关现状 + 一个开放式问题；「怎么做」留到方案环节 |
| 「一次只问会改变结果的问题」 | `:99-108` | 答案不改变产出的问题不问；流程性动作自己决定 |
| 方案取舍单独一条消息 | `:156-167` | 列 2~3 个真实方案、逐项 trade-off、推荐一个；只有一条路时说明为什么别的都不合适 |
| 设计文档必含 | `:229-248` | intent/why、goals、non-goals、**anti-goals**、constraints、approaches、人已定的部分、留给 builder 的部分 |
| **HARD-GATE** | `:269-283` | 设计文档获批前不得写产品代码/脚手架/装依赖；获批后下一步只能是 writing-plans |

## 1.2 writing-plans（设计方案 → 任务计划）

路径：`skills/writing-plans/SKILL.md`。**证据口径：`[实测]`**（同上；「位置」列为该文件行号）。

| 机制 | 位置 | 要点 |
|---|---|---|
| 面向「没见过仓库的工程师」 | `:10` | 计划只承载「实现者无法独自决定」的东西：文件、签名、spec 值、证明用测试 |
| 任务右尺寸 | `:34-41` | **最小「自带测试周期且值得一次独立评审」的单元**；setup/config/scaffold/doc 折入需要它的交付任务；**只在「评审核准一项可放行邻项」处切分** |
| 步骤粒度 | `:43-50` | 每步一个动作 + 可检查结果（写失败测试→跑并确认失败→最小实现→跑通过→提交） |
| 计划头：全局约束 | `:70-75` | 项目级版本/依赖/命名/平台要求**逐字**进 `Global Constraints`；每个任务隐式继承 |
| 计划头：Review Focus | `:77-88` | 列 5 类「spec 沉默、任务测试不覆盖、但最可能咬人」的输入/失败模式，并在拥有该代码的任务里补测试 |
| 任务结构：Interfaces | `:94-107` | 每任务声明 Consumes/Produces 的**精确签名**；实现者只看自己任务，这是跨任务接口的唯一告知通道 |
| 计划自检清单 | `:163-177` | ①spec 覆盖：每条需求能指到任务；②步骤扫描：每步恰好一个合理动作；③类型/签名一致；④Review Focus 有对应测试；⑤比例：计划不应写成代码誊本 |
| 执行方式二选一 | `:179-205` | 计划完成后让用户选「subagent 驱动（每任务独立实现+评审）」或「native 内联（最后统一评审）」，并给推荐理由 |

## 1.3 执行与评审

**证据口径：`[实测]`**（下表「位置」列为对应 SKILL.md 的行号）。

| 机制 | 位置 | 要点 |
|---|---|---|
| 每任务 fresh implementer | `skills/subagent-driven-development/SKILL.md:8-12` | 上下文隔离；控制器只构造该任务所需的最小上下文，不继承会话历史 |
| 逐任务双维评审 | 同上 `:253-295` | spec 合规 **和** 任务质量两个 verdict 都必须有；实现者自审不能替代任务评审 |
| 评审输入三件套 | 同上 `:271-280` | brief + report + diff 包 + 本任务绑定的全局约束（逐字取） |
| 修复环与上限 | 同上 `:297-319` | 每轮修复后只做 scoped re-review；到上限后必须「裁定 + 记账」，不得静默丢弃 |
| 全支最终评审 | 同上 `:321-325`；`executing-plans/SKILL.md:236-291` | 全部任务完成后，独立上下文评审整条分支；Critical/Important 一次修复，Minor 记账不上修 |
| Ledger（断点恢复） | 同上 `:106-128`；`executing-plans:115-129` | 以文件账本记录每任务完成行；上下文压缩后**先信账本与 git log，不信记忆** |
| 裁定而非停摆 | 同上 `:19-31` | 冲突/歧义自己裁定并记账（`Ruling: 决定—理由—错了的代价`）；只有不可逆/安全/越界副作用/计划完全不可行为才停 |
| 模型按任务复杂度选档 | 同上 `:140-175` | 机械任务用便宜模型；集成/调试用标准；最终评审用最强；**轮数成本常高于单价** |
| 完成前强制验证 | `skills/verification-before-completion/SKILL.md:14-37` | 没有本轮新鲜命令输出，不得声称通过；「应该/看起来」属红旗 |

## 1.4 源码形态与工程约束（供判断可借鉴性）

- 15 个 skill 合计 3358 行（`wc -l skills/*/SKILL.md`），单 skill 100~300 行，纯 Markdown 行为规约。
- 强调「skills 是塑造行为的代码」：`AGENTS.md` 要求改 skill 必须做对抗性压力测试与 eval，不接受无证据的改写 `[实测]`。
- 提供 `skills/writing-skills` 作为元技能，规定 skill 的结构与验证方式 `[实测]`。

---

# 2. HelloAI 现状对照

> 下表 HelloAI 列均为 `[内部]` 核对（附内部 `path:line`；未附行的为类/模块级事实）。由文本推断的判断已在行内标 `[推断]`。

| 维度 | superpowers | HelloAI 现状 | 差距判断 |
|---|---|---|---|
| 需求澄清 | 对话式、一次一问、方案单独消息 | 澄清卡片 + 确认卡 + 终稿（路由见 `requirement-decision.md`、`ConfirmCardProtocol`）`[内部]` | **形态不同**；我们的用户要求低打扰，不照搬对话节奏 |
| 规格载体 | design doc（仓库文件，人工批准） | `requirementPackage`（goal/scope/outOfScope/acceptanceCriteria） | 缺 **anti-goals** 与「人类已批准」的独立文档载体；anti-goals 可低成本补进 package |
| 拆解门禁 | 计划自检 5 条（人/模型自查） | `DraftGateChecker` 规则门 `G1`（依赖图）/ `G2`（字段与写法）/ `G3_DEPTH_LIMIT` + 语义门 `G4`（[DraftGateChecker.java:57-82](file:///E:/yhzx/1027/helloai/helloai-common/src/main/java/com/helloai/common/util/DraftGateChecker.java#L57)） | 机械项比 superpowers 强；缺「spec 覆盖映射（S0）」「跨草案接口一致性」 |
| 任务尺寸 | 明确结构判据（可独立评审） | 外部执行者过滤用「必须含 commit/push」结构判据（[PlannerDecomposeAsyncServiceImpl](file:///E:/yhzx/1027/helloai/helloai-core/src/main/java/com/helloai/core/planner/service/impl/PlannerDecomposeAsyncServiceImpl.java)）；内部任务按四要素 | 外部场景已对齐；内部「勘察/复验」类拆分仍靠提示词约束 |
| 全局约束 | 计划头逐字复制到每任务 | `G-037` 已有 `constraintRefs`（按 ref+scope 引用已登记文档，不复制正文）；平台级内联约束（版本下限、禁 git 验收等）仍由草案各自重写 `[推断]` | **可借**：在 `G-037` 之上补平台级内联约束单源，草案只引用不改写 |
| Review Focus | 每计划一节（一次、≤5 条）+ 落到 owning 任务 | 验收由 acceptanceCriteria 派生；无「spec 沉默输入」专节 | **可借**：计划级 `reviewFocus[]`，每条带归属草案，注入 reviewer |
| 接口契约 | 每任务 consumes/produces 精确签名 | 「契约定义」子任务模式（[planner-decompose.md:103](file:///E:/yhzx/1027/helloai/helloai-core/src/main/resources/prompts/planner-decompose.md#L103)）+ dependsOnCodes | 已有上游契约任务；缺逐任务接口引用一致性校验 |
| 执行隔离 | worktree | 每执行者独立 clone（GT-8 已裁定）`[内部]` | 等价，不借 worktree |
| 逐任务评审 | spec + quality 双 verdict | RV-1~RV-15 / SR-1~SR-5；确定性复验 + 规范守卫 `[内部]` | 已覆盖，且多了确定性检查；验收覆盖边界可借 Review Focus |
| 全支最终评审 | 独立评审整条分支 | 最终报告（`FinalReportReviewServiceImpl`）+ 发布闸；**无「合并后整任务复核」节点** `[内部]` | **可借**：发布前全任务复核（可复用 reviewer，不一定新 agent） |
| 断点恢复 | 文件 ledger 优先 | DB 时间线 + 子任务状态机 + `resultId` 幂等；关闭闸门 `findUnsettledGitDelivery`（[TaskLifecycleServiceImpl.java:164](file:///E:/yhzx/1027/helloai/helloai-core/src/main/java/com/helloai/core/task/service/impl/TaskLifecycleServiceImpl.java#L164)） | 等价且更强（DB 为准）；无需文件账本 |
| 修复环 | 上限 + 裁定记账 + scoped re-review | 返工上限 3 → DEAD_LETTER；人工处置留痕 | 已有；可借「修复必须有 RED→GREEN 证据」的要求 |
| 完成声明 | 新鲜命令输出 | 提交门/验收门/收尾闸门 + RV 证据 | 理念一致，无需改 |

---

# 3. 值得借鉴的清单（按依赖与风险排序）

> 本节是可借鉴方向，不是实施承诺；具体落点、编号、验收与排期由后续 `plan/` 决定，技术边界由 `design/` 收敛。

## 3.1 建议优先吸收（低成本、直接补现有缺口）

1. **Review Focus（spec 沉默的输入类）**
   - 来源：`writing-plans/SKILL.md:77-88`（「Write the list here, once」）、`:163-177` 第 4 条。
   - 做法：**计划级**输出一份 `reviewFocus[]`（≤5 条；每条 = 输入/失败模式 + 合理预期 + 归属草案编号），随计划落 `context`，reviewer prompt 注入；不改变现有 `acceptance` 判定，只作为审查注意力清单。
   - 价值：补「验收只覆盖 happy path」的盲区，且不引入新判定口径。**注意颗粒度**：不是每个草案各 5 条（会产生噪音），是每计划一次。

2. **任务级验收 → 草案覆盖映射（`TD-13` 的 `S0`）**
   - 来源：`writing-plans:167-168`「每条需求能指到任务」。
   - 基线：`planner-decompose.md:210` 已要求子任务 acceptance 标注「对应任务级验收条目 N」并做软审计；但**没有结构化映射，也没有未覆盖判定**。
   - 做法：确认草案时，对 `requirementPackage.acceptanceCriteria` 逐条做「草案编号」归属映射；未覆盖项 → 结构化 `findings`（对应 `TD-13` 的 `S0`；代码侧无 `G3A_`/`G3B_`，`S0` 条目见该计划正文）。
   - 价值：可计算的是**映射完备性**（每条 AC 至少有一个 claimant），不是映射正确性——claim 本身仍由 LLM 产出，需 reviewer 抽检。

3. **任务右尺寸的结构判据**
   - 来源：`writing-plans:34-41`「最小可独立评审单元；setup/config/docs 折入交付任务」。
   - 做法：把它写成 planner 提示词的硬约束（不是新关键词黑名单），并用于外部执行者过滤的判定说明：一个草案若不能被评审单独驳回/放行，就不该独立成项。
   - 价值：与 `feedback-structural-checks-over-keywords` 一致，减少「勘察/复验/汇总」类噪声拆分。

4. **全局约束单源**
   - 来源：`writing-plans:70-75`、`:102-106`。
   - 基线：`G-037` 的 `constraintRefs` 已是「草案按 ref+scope 引用已登记文档、不复制正文、执行侧注入、审查侧核验」的单源机制；缺的是**平台级内联约束**（版本下限、禁 git 验收、提交契约等）仍由草案各自重写。
   - 做法：在 `G-037` 之上补一个平台级内联约束块，逐字注入每个草案与执行上下文；草案只能追加任务特有约束，不得改写全局项（不重复建设已有的 `constraintRefs`）。
   - 价值：消除同一事实在 N 个草案里被重写后漂移（判据 4）。

## 3.2 值得评估（中等成本，需拍板）

5. **逐任务接口 consumes/produces**
   - 来源：`writing-plans:94-107`。
   - 做法：草案可选 `provides/consumes`（文本签名即可），`G1` 做「consumes 必须有上游 provides」的存在性校验；不做类型系统。该输入形态正是 `DV-1`（依赖方向）与 `DV-2`（验收互斥）所需，设计与实测锚点见 [`design/HelloAI 任务依赖与矛盾校验设计（规划期双闸）.md`](file:///E:/yhzx/1027/helloai/doc/design/HelloAI%20任务依赖与矛盾校验设计（规划期双闸）.md)（差距表 `DV-x` 为唯一事实源，本文不另立口径）。
   - 风险：planner 可能写成空泛字符串；需先观察一批真实草案的填写质量，再决定是否 block。

6. **全任务复核闸（发布前）**
   - 来源：`subagent-driven-development:321-325`、`executing-plans:236-260`。
   - 做法：所有子任务 DONE 后、`gitPublished` 前，增加一次「整任务复核」：复用现有 reviewer，输入 = 任务分支全量 diff + 各子任务验收结论 + Review Focus；只输出 block/warn，不重跑已跑过的测试。
   - 风险：与现有最终报告/发布闸职责重叠，需明确「复核不替代逐子任务评审」。

7. **返工证据强制**
   - 来源：`executing-plans:262-291`（修复必须有失败测试 RED→GREEN）。
   - 做法：reviewer 驳回必须附可复现失败点（命令 + 期望/实际）；无失败点的驳回按 `INCONCLUSIVE` 处理（RV-1 已有部分能力，可补齐「无证据不得驳回」）。
   - 价值：减少「评分 1/2/1 但说不出哪里错」的返工。

## 3.3 不建议借

| 项 | 原因 |
|---|---|
| 强制 TDD / RED-GREEN 每步 | 前端无测试基建（GT-6 已裁定「测试：不适用」须显式记录）；后端已有确定性复验兜底 |
| worktree 隔离 | 已裁定「每执行者独立 clone」（GT-8 / ADR），不引入 linked worktree |
| 对话式 brainstorm 长流程（一次一问、方案单独消息） | 与现行澄清卡片 + 低打扰产品形态冲突；用户已明确交互偏好 |
| 文件 ledger + `.superpowers/` 工作区 | DB 时间线已是更强的事实源；再加文件账本会产生第二事实源 |
| `$skill` 分发、hooks、可视化 companion | harness 特定，与本平台定位无关 |
| 强制「最贵模型做最终评审」 | 我们的评审选择走能力/负载，不按单价；可借「复杂度分档」思想，不照搬档位 |

---

# 4. 建议先后顺序（供后续 `plan/` 参考）

> 以下只是调研结论中的粗粒度顺序建议，不是实施承诺。**正式任务拆解、编号、验收与排期由后续 `plan/` 决定；技术边界由 `design/` 收敛。** 本节不写日期、工期、里程碑，也不附逐项完成状态。

1. **拆解提示词三项增量**（`planner-decompose.md`）：`reviewFocus[]`、`globalConstraints` 引用规则、任务右尺寸硬约束。改动集中在提示词与字段契约，具体落点与验收由 `design/`、`plan/` 决定。
2. **`S0` 覆盖映射**：建议随 `TD-13` 的 `S0` 一起做；先 warn 后 block，保存 `acceptanceCriterionId → draftRefs` 映射。
3. **全任务复核闸**：建议作为独立能力单独评估，先只告警不阻断；落点与验收由 `design/`、`plan/` 决定。
4. **接口 consumes/produces**：先做「填写率与质量」观察（不阻塞），再决定是否纳入 G1。

> 以上 1~2 与现有 `G-033/TD-13` 路线重合，不需要新立项；3 属新节点，建议在 `plan/HelloAI git 能力集成实施计划` 或 `G-027` 名下登记后再做。

---

# 5. 证据与未验证项

- **已逐行核对**：`brainstorming`、`writing-plans`、`subagent-driven-development`、`executing-plans`、`verification-before-completion` 五个 SKILL.md（commit `22f0b46`）。
- **仅结构浏览**：其余 10 个 skill（`test-driven-development`、`systematic-debugging`、`requesting-code-review` 等）只看了目录与首段，未纳入本结论。
- **未实测**：未运行其 harness，因此「Review Focus 是否真的提升缺陷发现率」「全支评审的误报率」均无数据；按 `feedback-external-analysis-verification` 口径，本报告不把这些当已证事实。
- **未采纳的外部断言**：其 `AGENTS.md` 的 PR 拒绝率等工程治理数字与本计划无关，未引用。
---

# 6. 外部复核与订正记录（2026-12-02）

## 6.1 复核口径

本日收到两份外部独立分析。第一份方向与本文一致；第二份（GLM5.4）逐条核对了本文的外部引用与内部锚点，指出若干内部事实错误。经实测确认后订正如下。

- 外部源码：`.tmp/superpowers` 浅克隆（commit `22f0b46`，可复现）；`E:\workspace\superpowers-main` 为无 `.git` 的解压副本，仅用于行号抽查。
- 内部锚点：均以当前工作区代码为准复核（`[内部]`）。

## 6.2 已订正的事实错误

| # | 原表述 | 实测 | 订正后口径 |
|---|---|---|---|
| 1 | 拆解门禁 = `G1/G2` + 结构门 `G3a/G3b` + `G4` | `DraftGateChecker` 常量只有 `G1`×3 / `G2`×3 / `G3_DEPTH_LIMIT` / `G4_UNSATISFIABLE_CONTRACT`（[DraftGateChecker.java:57-82](file:///E:/yhzx/1027/helloai/helloai-common/src/main/java/com/helloai/common/util/DraftGateChecker.java#L57)）；全仓 main 无 `G3A_`/`G3B_` | 规则闸 = `G1/G2/G3`，语义闸 = `G4`；`G3a/G3b` 是 `TD-13` 的 `S5/S6` 拟议项，**当前不存在** |
| 2 | §6「验收覆盖（`G3a`）已有实现」 | `planner-decompose.md:210` 只有提示词软约束（acceptance 标注「对应任务级验收条目 N」），无结构化映射；`S0` 属 `TD-13` 的拟议条目（见该计划正文） | 覆盖映射属**待补**，不是已有；本文此前据此打折外部建议的结论作废 |
| 3 | 契约子任务锚 `planner-decompose.md:103`、`:763` | `planner-decompose.md` 共 313 行，无 `:763`；`:763` 实为 `PlannerDecomposeAsyncServiceImpl#regenerateById` 的 JSON 解析报错；契约落库在 [PlannerDecomposeAsyncServiceImpl.java:1753](file:///E:/yhzx/1027/helloai/helloai-core/src/main/java/com/helloai/core/planner/service/impl/PlannerDecomposeAsyncServiceImpl.java#L1753) | 契约机制存在（`contract=true`），落库锚点改为 `:1753` |
| 4 | 澄清链「意图门（`G-059`）」 | `G-059` 是「工作台转任务缺仓库声明与意图识别（git 链入口）」；澄清路由是 `requirement-decision.md` + `ConfirmCardProtocol` | §2 已改为「澄清路由见 `requirement-decision.md` / `ConfirmCardProtocol`」 |
| 5 | Review Focus「每个草案 3~5 类」 | 原文是**每计划一次、≤5 条**，各钉到 owning 任务（`writing-plans:86-88`） | 改为计划级 `reviewFocus[]`，每条带 `draftRef`；不是每草案一份 |
| 6 | 「单源 `globalConstraints`」忽略 `G-037` | `G-037` 的 `constraintRefs` 已提供「ref+scope 引用、不复制正文」的单源机制 | 改为「在 `G-037` 之上补平台级内联约束」，不重复建设 |
| 7 | commit `22f0b46` 不可复现 | 该哈希来自浅克隆 `.tmp/superpowers`；zip 副本无 `.git` | 已在调研口径写明 clone 路径与 zip 用途 |

## 6.3 借鉴项处置（逐条）

| 借鉴项 | 处置 | 理由 |
|---|---|---|
| G4 输出「逐对扫描表」（共享接口/文件的任务对：`{a,b,produces,consumes,verdict}`） | **采纳，优先** | 空 `conflicts[]` 分不清「扫过没冲突」与「没扫」，正是判据 30（守卫零条目假绿）在语义闸的形态；同时是 `DV-1/DV-2` 的输入格式 |
| 拆解后自审（重点：跨子任务命名/签名一致）挂到 G4 同一次调用 | **采纳** | 不新增模型调用时点；契约子任务只覆盖 BUILD 的一处，非契约任务之间无 produces/consumes 对照 |
| 需求包补 `antiGoals` | **采纳** | 与 `outOfScope` 分工明确：不做什么 vs 做了也算失败；JSONB 加键零迁移，parser 防御读取 |
| G2 增「空话行」检测（TBD / 适当处理 / 考虑边界…） | **采纳（warn）** | 机械规则不调模型；中文空泛正则不可靠，只 warn 不做 block |
| clarify/decompose 模板加「常见自欺」表 | **采纳** | 纯 prompt 改动，针对「progress 自评 ≠ 覆盖」「缺口不重要不报」等已知形态 |
| 方案选择（`approaches[] / selectedApproach / decisions[]`） | **采纳方向** | 放 `requirementPackage` 扩展字段；clarify 用 structured 卡（2~3 方案 + 取舍），`/task` 直出由 LLM 自选并标「（推断，可否决）」；**不新增 `DESIGNING/DESIGN_APPROVED` 状态**（外部分析也注明「不一定要真加状态」），用 `task.context` 字段 + decompose 前校验 |
| Builder check（独立读者列「必须猜且猜错有影响」的点，三堆分流） | **推迟** | 价值真实，但需要新的「独立模型调用时点 + 成本」评估；先观察方案选择与 Review Focus 的落地效果 |
| Review Focus（计划级 ≤5 条） | **采纳** | 成本低，补「验收只覆盖 happy path」盲区 |
| Scope check（多独立项目建议拆成多任务） | **推迟** | 与现有拆解/派生机制如何衔接需要单独设计，避免出现第二套「拆任务」入口 |
| 子任务级 `fileScope`（Create/Modify 路径） | **采纳评估** | 平台按 `dependsOn` 并行派发，共享文件冲突比 superpowers 的串行执行更危险；先做「并行任务共享文件 ⇒ warn」的机械检查 |
| Rulings 格式（决定—原因—错了的代价） | **先核对再定** | 需确认 timeline / `manualIntervention` / activity 是否已有等价物，避免双写；执行期裁定记账方向可借 |
| 首轮 why 用开放式问题（而非强制 structured 卡） | **需用户拍板** | 与现行「首轮必须 structured」硬规则冲突；建议未知 why 时首轮 freeform 一问，第二轮起 structured |
| `UNCONFIRMED` 增加「错了代价」（低/中/高），低可一键降级 `ASSUMPTION` | **采纳评估** | 裁决权仍在人手里，但不必逐条读小缺口；需产品交互确认 |
| 强制 TDD / 每轮只问一个问题 / Visual companion / 执行方式二选一 / SessionStart hook / Spike | **不借** | 分别与领域无关平台、卡片 UI、archify、平台绑定执行者、自有技能系统、审查链冲突或重复 |

## 6.4 对外部「设计文档层」建议的处置

外部分析建议把 DesignDoc 作为最优先项并加批准门禁。本文维持**可选层**口径：

1. 平台定位是低打扰任务编排，给所有任务加设计文档审批会显著增加路径长度；小任务用「short design（需求包扩展字段）+ 显式跳过」。
2. 不新增 `DESIGNING/DESIGN_APPROVED` 状态；用 `task.context` 字段 + decompose 前校验达到同等门禁。
3. 优先扩 `RequirementPackage` 的 `approaches / selectedApproach / antiGoals / decisions` 四字段，比新建独立 DesignDoc 实体轻。

> 本节与 §3、§4 冲突时，以本节订正后的口径为准；正式落点仍由后续 `design/`、`plan/` 决定。
