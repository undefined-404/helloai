# HelloAI git 能力集成实施计划（2026-11-24）

> **状态：Active**（立项完成，实施批次待排——按「JGit 嵌入 → **分支命名与执行者分支** → 渐进式提交 + reviewer 沙箱验证（含工作区前进前置）→ 拉分支集成测试 → 单向发布」五小步推进；**★2026-11-27 重排**：`GT-11` 由第 4 步提前至第 2 步、`GT-12` 拆 A/B 两处落地，理由见 `§0.2` 末注与 `GT-11` ★矛盾段）
> 最后更新：2026-11-29（**本日五批**。**批次 14（本批）：收 C1/C4 两条「漏检 / 失自愈」缺陷 + `GT-11` 造 a2 + 三处状态订正**。**①`acceptanceCommand` 补上写入方**（此前 `toMap()` 全仓零调用点 ⇒ 验收机恒读 `NOT_APPLICABLE`，而 `NOT_APPLICABLE.publishable()==true` ⇒ 闸放行 ⇒ **该拦的没拦**，劣质代码照样推远端且不报错）：`PlanDraftItem.acceptanceCommand` 以 `JsonNode` 防御式接收 → `resolveAcceptanceCommand` 归一 → `context.put`；**不替模型猜** cwd/超时/shell 前缀（只给 `"npm test"` 判未声明），测试用读侧真实入口 `AcceptanceCommand.parse()` 回读。**②人工重派摘 `manualIntervention`**：此前只有 `redispatchDeadLetter` / `reworkFresh` / 自动分支会清，`dispatchBlockedSubTask` 的 MANUAL 分支不清 ⇒ 人工拍板后标记仍在 ⇒ 自动巡检与兜底重派全部 `skip(manual_intervention)` ⇒ **git 失败永远无法自愈、必须人肉反复点**；修法放在 `assignNext` **之后**（先清后派会让「派单失败 + 标记已清」把该等人工的任务交给自动链）。**③`GT-11` 造 a2**：`GitLsRemoteBranchListerTest` 5 例，真 bare 远端 + 真 `ls-remote`；核心是制造「本地只有 a1、远端有 a1+a2」⇒ 必须算 `a3` 且本地不得凭空出现 `a2`；**A/B 判别力实测**（改成只看本地即红）。**④三处状态订正**：`GT-6` ④「审计绑终态」**早已落地**（`statusGateReason` 两工具均调用，`GitAuditReader` 无状态入参是设计）；`GT-8` 订正九里「`acceptanceCommand` 写入方缺失」改为已补齐；`setTags(false)` **不是**「tag 不混分支」的守卫（A/B 改成 `true` 仍进不来，真正拦住的是 `refs/heads/` 前缀过滤 ⇒ 那条断言属恒真，已如实标注）。**前序 批次 13**：**批次 13（本批）：`GT-8` 代提交段真机验通 —— 拦路的是一条浅克隆三重缺陷**。三条判据全绿：`status=COMMITTED` / `sha=dce45ba3` **≠** 基线 `ce02f81e` / 平台仓 `git status --porcelain` **0 条**；提交 `2 files changed, 286 insertions(+)`，落在 `helloai/t...-s...-a1`，未推远端。**核心现象**：`Missing commit 93785dc5`（三次复现），平台仓 `cloneDepth=1` 带 `.git/shallow`，而 **JGit 从浅克隆源再 clone 不继承该文件** ⇒ 执行方仓 `is-shallow-repository` 自报 `false`（「自称完整、实际残缺」），失败点在**最末端** `RefUpdate.update()` 的 `isMergedInto` 沿 parent 链遍历时——`writeTree` / `CommitBuilder.insert` / `parseCommit(tip)` 全部成功，只有最后一步炸。**三层根因**：①`ensureExecutorClone` **只给 clone 分支补边界**，复用分支 `isRepository()` 命中即 `ALREADY_PRESENT` 返回 ⇒ 沙箱按 `subTask` 复用（`ADR-005`）时修复**永远执行不到**；②**驳回重跑绕过派发链**——`ensureExecutorClone` 只在 `SubTaskDispatchServiceImpl#prepareGitDispatch` 被调，人工驳回走 `ReviewServiceImpl#createReview → reworkFresh → createAssignedCommand` 直接建命令 ⇒ 守卫必须**下沉到提交侧**；③我自己把 `ensureShallowBoundary(repoDir, commitRepo)` 写在 `commitRepo = exec` **之前**，两参数同值 ⇒ 被当「共享形态」跳过（症状像载荷解析失败，实为赋值顺序）。**两条修法**：`inheritShallowBoundary` 改包内可见 + **无条件覆盖**（目标仓可能带过期边界，跳过会让新旧并存）、`ExecutorCommitCoordinator` 建提交前守卫。**同批两条订正**：①**执行沙箱无 JDK/Maven/网络**（`java`/`javac`/`mvn`/`gradle` 全 not found、全盘 `*.jar` **0** 个、Maven 中央仓 DNS 不可解析）⇒「容器内跑 `mvn test`」是恒 `BLOCKED` 的死结，验收口径已改为**静态一致性判定 + 平台侧编译**（详见 `GT-8` 订正九；**注意与订正七不矛盾**：能跑 mvn 的是**验收机**，规格由 `AcceptanceVerifier` 显式声明，执行者是另一套默认规格）；②**`acceptanceCommand` 写入方仍缺**——`toMap()` 全仓**零调用点**，验收机恒读 `NOT_APPLICABLE`，本批靠 SQL 直写绕过（判据 40 第二形态）。**批次 11：`GT-8` 执行段真机首次跑通，同轮抓出丙形态两处真缺陷**——任务 `2126884607122427905` 的子任务 1 走完「派发 → 沙箱执行 → 15,582 B 产出进 MinIO → 代提交 → 评审 2 分驳回（真实 GBK/CP1252 二次解码乱码「瀹炴祴」，与报告自己的编码自检自相矛盾） → 返工 → 4 分通过 → `DONE`、`rework_count=1`」，**这是执行 → 产出 → 评审 → 驳回 → 返工 → 通过整环第一次真机闭合**。同轮三条根因（都是一类：不报错、只让下游读到错东西）——①**执行密集闸的判据前提已过期**：闸立于 2026-08-10（`95e646d3`），判据只有 `supportsMCP`；而平台给内部 LLM 配沙箱执行通道是 2026-11-15/19（`fdc61af8` / `18deac4d`）——**闸的立论前提在它自身代码之后三个月就被推翻了，而判据没跟着改**。修法不是补扫 `context.acceptanceCommand`，而是把 `hasLocalExecutionCapability` 改为「自带 MCP **或** 平台代跑沙箱」任一成立即放行（沙箱可用性由调用方传入，本类是纯静态零依赖工具）。**对照实验**：同一子任务、同一 agent，只改判定 ⇒ 旧判据 `manualIntervention: dispatch_skip_execution_dense`，新判据 `path=primary, attempt=2` 正常派出。②**`gitDispatch.workDir` 从未进执行者提示词**（详见 `GT-4` 状态行⑤）：执行者写 `/workspace/repo`、平台去 `exec/s{sid}/repo` 提交 ⇒ 静默 `UNCHANGED`，连续四轮，**语义与事实相反**。③**沙箱内禁 git 只写在注释里**：`GIT_FORBIDDEN`/`forbidGit`/`blockGit`/`DENY_GIT` 全仓**零命中**，执行者真跑了 `git -C /workspace/repo status --porcelain`、`git branch --show-current`，且 `hellogit` 仓那份 `.git` 带着平台独占写分支 `helloai/t{taskId}` 可读。**另一条被推翻的判断**：中途我曾把**全局默认沙箱规格**改成 `maven:3.9-eclipse-temurin-17` 好让执行者跑 `mvn`——**已回滚**。理由：唯一需要 mvn 的是**验收机**（`AcceptanceVerifier` 已显式传 `command.spec()`），执行者只需要写文件（`python:3.12` 有 python3/sed/cat）；改全局默认会让所有技能执行 / 计算 / 附件处理一起被逼到 2 GB 镜像上。回滚已用两条独立判据核实：PyYAML 读 `application.yml` 无 `spec` 节点，JMX `Configprops.configurationPropertiesWithPrefix("helloai.sandbox")` 的 `spec` 块**无 `value`/`origin`**（即无 yml 覆盖）**批次 10：`GT-7` 换轻量仓真机，clone / `gitDispatch` / 远端任务分支三段一次跑通**（任务 `2126884607122427905`，`secmis` 仓，`head=ce02f81e`）——卡了两轮的「不在白名单」真因不是任何配置文件，而是 **IDEA 进程环境块里的旧 `HELLOAI_GIT_ALLOWEDREPOSITORIES`**：进程环境块是启动时快照、永不回读注册表，故改 `resources/` / `./config/` / `.idea/workspace.xml` / 重启后端全部无效，必须换掉 `idea64.exe` 进程（PID 7816→30424）。**判据改为 JMX `Env` 端点的 `origin`**（须为 `class path resource [application-local.yml]`），不再靠日志猜；顺带修 `GitRemoteBranchPreparer:174` 日志占位符与参数错位（曾印出「第 2126884607122427905 次 / taskId=1」）。**`GT-7` 剩余两条**：短期凭证（下发那一半）+ 外部 `CLI_CLIENT` 未就绪拦截分支（本轮派中内部 LLM，走「不拦」那条路）。**批次 9：`GT-11` 状态行与正文不同步已对齐**——两处陈旧陈述订正：①状态行仍写「守卫脚本随 `GT-7` 同批落（`GT-7` 未开工，建空守卫恒绿）」，而 `scripts/shell/verify-git-ref-naming.sh` **11-27 22:00 就已交付**（14179 B，8 断言 + 3 条反证）并接入 `ci-gate.sh` 门禁 3 `:268`；②状态行仍写「远端侧没验真机，真实远端一次都没连过」，实际 `nextAttempt` **每次**都走 `remoteBranchNames` → `GitLsRemoteBranchLister#listBranchNames` 对 `origin` 真发 `ls-remote`，而平台仓 `origin` 由 `GitRepoProvisioner#clone` 的 `setURI(repoUrl)` 写入、`GitDeterministicConfig.apply()` 不动 remote ⇒ `GT-7` 真机那轮**确实连过真远端**。**但结论要收窄、不能结案**：那次远端集合为空 ⇒ `a1` 在「本地空 + 远端空」下算出，任何实现都得 1，**无判别力**（判据 32）⇒ `GT-11` 剩余动作精确化为一条「**造出 `a2`**」（`a1` 先落远端 → 打回重派 → 新号必须从远端集合取到 2），单个场景同时覆盖「本地∪远端 max+1」与「不重号」。**顺带记一条文档治理教训**：正文 `:377` 早在 11-27 就补了「口径订正：脚本已交付」，状态行 `:178` 却停在旧口径——**同一事实在两处写、只订正一处，必然分叉**（判据 4），故批次 9 改的是状态行、不是再往正文加一遍。**前序 2026-11-28**（`GT-7` 上层编排首次真机跑通 + 揪出 `G-058` 在执行方 clone 路径复发（已修）**——真任务 `2126657986490093569` 走完 `confirmPlan` 落意图 → `GitRemoteBranchPrepareTask` **32s 后**建成 `helloai/t2126657986490093569` → 回写 `gitRemoteBranchSha` → `ls-remote` 核对远端真有该 ref → 派发前置放行 → 沙箱 `exitCode=0` 转 `REVIEW`。**同轮发现执行方仓 `git status` 报 2355 文件全改（`--ignore-all-space` 为 0）**：`cloneExecutor` 只调 `apply` 漏了 `normalizeWorktree`，已补 + 两条回归用例（13 例全绿、反证删调用即 1 红）。**★外部 `CLI_CLIENT` 的拦截分支仍未被覆盖**（本轮派中的是内部 `API_KEY_LLM`，走「不拦」那条路）；**★载荷 `workDir` 不进执行者提示词**，执行者实际在 `/workspace/repo` 操作，属「写隔离非读隔离」既定边界。**★2026-11-29 补充**：该轮的 `G-058` 修复**从未在真机生效**（后端 20:40 启动、`.class` 是 20:12、源码 20:59 才改；`javap -c` 直证 `cloneExecutor` 段内无 `normalizeWorktree` 调用）⇒ `G-058` 真机口径是「代码已修、**待生效**」，闭环判据＝重编译重启后日志出现「执行方工作区行尾归一化」且 `git status` 为 0）**前序 2026-11-28**（`GT-7` / `GT-9` / `GT-12B` 首次真机验证——真实 Gitee 私有仓 11 例全通 + 三条反证；此前所有 git 链路只验过本地 bare 仓**；前序 `GT-4` 起点声明闭环——修掉「任何 git 任务返工一次即死锁」；更前 `GT-9` 平台侧取回链路补齐——此前的「待开始」实为缺一段生产代码，不是缺测试）——**先说清一个被误判的环境事实**：本仓**匿名可读、不可写**，而 `git push --dry-run` 从 CLI 走是成功的（`credential.helper=manager`，Windows 凭据管理器）——**JGit 不读它**，实测无凭证 push 抛 `Authentication is required but no CredentialsProvider has been registered`。⇒「CLI 能推、平台不能推」**不是权限差异**，是两套凭证体系；不先分清，后面所有失败都会被误归因成「token 权限不够」。**三处真机结论**：①`GT-7` `createRemoteBranch` **4/4**（首次 `CREATED` / 重投 `ALREADY_EXISTS` 幂等 / 拒建执行者分支 `FAILED`｜形态判据早于任何 IO / 基线不可解析 `FAILED`｜**不降级到 HEAD**）；②`GT-9` `fetchBranch` **3/3**（`FETCHED` 并核对本地 ref 真落下 / `ALREADY_LOCAL` 不覆盖=不丢平台自己的提交 / `REMOTE_ABSENT` **没有**被归成 `FAILED`——两者处置相反：前者=执行方真没提交，后者=挂人工介入）；③`GT-12B` `publish` **4/4**（`PUBLISHED` 且 `ls-remote` 核对远端真有该 ref / `UP_TO_DATE` 幂等 / 拒发 `master` / 本地无该分支明确失败）。**三条反证都必须失败才算成立**：无凭证（私有仓连 clone 都失败）/ 错 token（`not authorized`）/ 发布侧错 token（排除「发布恒成功」假绿）。**★两处必须记清的边界**：①验的是**网关层方法**，**没有**走「`confirmPlan` → job 异步建 → 回写 sha」与「子任务过审 → 取回 → 合并 → 发布」两条上层编排，故三项**都不算完成**；②`application-local.yml` 已补 `helloai.git.credentials`（`secretRef` 指向环境变量 `HELLOAI_GIT_TOKEN`、`username` 显式写真实用户名——Gitee 不认默认 `oauth2`），但 **token 尚未注入 IDEA**，平台运行时仍会按匿名访问并打 `ERROR 远端凭证的环境变量为空`（该日志是排障唯一线索）。**过程里判据 32 又踩一次**：探针首版用例 1 期望 `CREATED`，第二次跑却返回 `ALREADY_EXISTS`（上一轮已建同名分支）——断言落在被前次运行改掉的前置上，已改**动态任务号**。**前序 2026-11-28**（`GT-4` 起点声明闭环——修掉「任何 git 任务返工一次即死锁」）——新增 `GitRemoteGateway#fetchBranch`（`fetch` 指定 refspec → `RefUpdate` 落 `refs/heads/{branch}`，逐条判 `Result` 只接受 `NEW`/`FORCED`/`NO_CHANGE`；本地已有即 `ALREADY_LOCAL` 不覆盖）、`BranchFetchResult` + `BranchFetchStatus`（`FETCHED`/`ALREADY_LOCAL`/`REMOTE_ABSENT`/`FAILED`）、`GitBoundarySyncService#onSubTaskApproved` 的外部 agent 分支（`workDir == null` 走取回，`REMOTE_ABSENT` ⇒ `NOTHING_TO_SYNC` 不挂人工标记，其余失败 ⇒ `MERGE_FAILED` + 人工介入）。**此前对该项的认知是错的**：`GitMergeCoordinator#doMerge` 只读本地 `refs/heads/{执行者分支}`，外部 agent 的提交**从来只在远端**，全仓无任何代码取回 ⇒ 每个外部 agent 子任务都返回 `SOURCE_MISSING`（语义是「执行方没提交」，**与事实完全相反**）。**三条口径**：①`fetchInto` 只刷 `refs/remotes/origin/*`、不建 `refs/heads/*`，合并前必须显式落本地 ref；②「远端没这条分支」与「取回失败」必须分开且**用状态位判、不匹配异常文案**（远端缺 ref 时 JGit 抛 `TransportException`，与「fetch 成功但无跟踪 ref」文案完全不同，`contains` 永不命中）；③**形态判据必须早于取回**（取回会真写本地 ref，非法名会污染「任务分支恒由平台独占写」的位置并改变下游校验前提）。**两处订正推翻了我原先的结论**：JGit 的 `setCloneAllBranches(false)` **不会**收窄 refspec（仍写 `+refs/heads/*:refs/remotes/origin/*`，据 git CLI `--single-branch` 实验得出的推断不成立）⇒ `fetchInto` 里那行显式 refspec 是**防御性代码而非缺陷修复**（反证 M2 全绿即证，注释已改）；引入取回会让 `doesNotPublishWhenMergeFails` 的前提被改掉——不是用例错（判据 35），是取回越过了判据，前移即恢复绿、断言一行未改。证据：git 包全量 **302 例零失败**、`SingleBranchCloneShape` 5 例新用例（含端到端「不取回 ⇒ `SOURCE_MISSING`，取回后能合上」）、**反证四条**（M1 删落 ref ⇒ 2 红 / M3 归回笼统 `FAILED` ⇒ 2 红 / M4 去形态前移 ⇒ 1 红 / M2 ⇒ 全绿即「无作用」的诚实结论）、架构守卫红线组全 0。**前序** ｜ 2026-11-28（**`GT-2` 宿主目录回收第 ②③ 层交付；第 ① 层显式登记为缺口**）——新增 `WorkspaceRetentionService`（扫描 + 三判据 + 配额 LRU）、`WorkspaceRetentionTask`（`@Scheduled` + ShedLock）、`WorkspaceRetentionProperties`（`enabled=false` / `dryRun=true` 双闸默认关）、`TaskStatePort` + 适配器、`WorkspaceDirectoryCleaner`（与 `GitRepoProvisioner` 清场单源化）。**第 ① 层（终态 + 已发布 ⇒ 回收）不做**：「已发布」这个事实只在 `GitBoundarySyncService` 返回值里、没落库，缺它时「终态即删」会在 `GT-12B` 发布失败时删掉代码唯一副本。**三处设计上的坑值得复用**：①配额层首版在扫描循环里对「未到保留期」目录提前 `continue` ⇒ 候选恒空，「盘满了但可删集合为空」的死局；②配额层首版自己重新收集一遍候选 ⇒ 第二条删除入口 + 重复 I/O；③配额用例先用 `maxTotalGb=0` 想「逼出配额支路」，而实现里 `<=0` 是**关闭配额** ⇒ 该用例走的是另一分支、等于没测（判据 32），改用**稀疏文件**造 700MB×2 才真进配额分支（`RandomAccessFile#setLength`，1.2GB/159ms）。证据：`WorkspaceRetentionServiceTest` 15 例全绿 + **反证五条全部变红** + 全量测试源集编译 + 架构守卫（`agent→task` 仍 0）。**前序** ｜ 2026-11-28（**`GT-8` 沙箱层真机验证 + 四条 LLM 链路真机验证**）——`GT-8` 的沙箱执行前提四条全部实测成立（java 规格镜像 `mvn`/`java`/`git` 齐备、卷双向可见、退出码三档可取回、`mvn test` 端到端 + egress 联网可用），并抓出两条会让验收**假通过**的陷阱：**管道吞退出码**（`mvn ... | tail` 使 `exit_code` 由 1 变 0，需 `set -o pipefail`）与 **`skipTests`**（根 POM 默认 `true` ⇒ `mvn test` 印 `Tests are skipped` 且退出 0，必须显式 `-DskipTests=false`）；另订正一处此前写错的回落口径——不声明 `spec` 时回落的是 `python:3.12` 而**不是** `node`，故 `spec: java` 必须显式声明。四条 LLM 链路（`deepseek`/`moonshot`/`minimax`/`dashscope`）真机全通，其中 `minimax` 走 `anthropic_compatible` 协议、其余走 `openai_compatible`。**前序** ｜ 2026-11-27（晚·十六）（**`GT-8` 合并后验收机落地——结构化验收命令定形**）——三件事：①把「结构化验收命令」的**形态**定死为 `sub_task.context.acceptanceCommand`（五字段，`cmd` 必填其余有缺省），**不加列**——草案 `PlanDraft.context` → `SubTaskDraft` → `SubTask.context` 已有现成通路，加列则草案期还没有 `sub_task` 行；来源定为**人工/API 显式声明**，不开 planner 自动产出。②接线「**合并 → 验收 → 通过才发布**」，失败**不发布 + 挂人工介入**：已推送的远端 ref 收不回来，故验收不过就不推。③**三档结论分开**（`NOT_APPLICABLE` / `ENVIRONMENT_UNAVAILABLE` / `FAILED`）——合成一档会让「镜像缺 `mvn`」被记成「代码不合格」。结构上封死三处：执行方写不了 `context`（`submitResult` 无该参数，**类型层面**的边界）、规格名不存在返回 `-3` 而**绝不回落默认规格**、`cwd` 失败自带退出码 `125`（否则与「测试没过」同为普通非零码）。**过程里最值得记的是判据 32 又踩一次且是更隐蔽的一版**：脚本编译单元注释写着「含 `SandboxRuntimeAdapter`」，参数里却没有，也没带被改动的 `GitBoundarySyncService` 与其测试 ⇒ 加载的是旧快照、`AcceptanceGate` 4 例一次没跑，注入「验收恒通过」后**33 例全绿**；补齐编译单元后立刻 37 例、注入即 3 红。反证只能证明「跑到的代码有断言依赖它」，证明不了「用例被跑到了」——这是两件事。基线 git 包 **295 例全绿**，全量测试源集编译 + 架构守卫 + 文档守卫均通过。**前序** ｜ 2026-11-27（晚·十三）（**`GT-12A` 前进的两处静默缺陷 + 测试源集编译破损收口**）（**`GT-7` 正解改造 + `GT-6` 审计基线接线 + `agent→task` 反向依赖清零**）——三件事：①`GT-7` 把「远端任务分支预建」从派发前置的**同步 HTTP 路径**移出（上一版把 `createRemoteBranch` 内联进了 `confirmPlan`，违反本节「不得内联」明文），改为「`confirmPlan` 落意图 → `helloai-job` 异步建 → 回写 `gitRemoteBranchSha`」，同步侧只读记账值、**零网络 IO**；未就绪**只拦 `AgentAccessType.CLI_CLIENT`**（内部 LLM 在沙箱内不跑 git，对远端分支完全不必需，硬拦会因「远端暂不可达」把内部任务一起挡住）。②`GT-6` 的审计基线**读写两侧接线**——`resolveAuditBase` 与 `KEY_AUDIT_BASE` 此前全仓**零调用方**（判据 39 第二形态），而审计 `base` 留空即取 `HEAD`、`HEAD` 会随别的子任务合入前移 ⇒ 差异恒为空、reviewer 读成「一行没改」且不报错；现由 `GT-12A` 前进成功后写冻结值，`resolveBase` 按「显式传值 > 记账值 > 任务分支名」三档取。③架构守卫 `agent→task` 由 **8 → 0**（端口反转 `GitTaskContextPort`，实现落 task 侧，`task→agent` 顺属合法）。**过程里最值得记的是判据两次被自己的反证推翻**：「同步路径零网络 IO」第一版看「远端有没有 `helloai/` 分支」（静默失败时远端同样没分支）、第二版看远端 ref 快照 + `FETCH_HEAD`（`FETCH_HEAD` 写在**发起方**仓库，bare 远端被 fetch 时 ref 不变），**两版注入缺陷后都全绿**；最终改为 spy 观测**网关调用次数**（+ `verifyNoInteractions` 兜底）才真正打得红。**前序** ｜ 2026-11-27（晚·三）（**`GT-4` 第三小步：调用点 + 审计口径对齐 + 两条配置禁忌**）——三件事：①`ExecutorCommitCoordinator` 成为代提交**唯一入口**，接在执行成功路径、`afterTurn` 之后，结论写时间线 `sub_task_code_committed`（失败**不阻断**结果回写但必须留痕，否则伪装成「没改动」）；②抽 `WorktreeSnapshot` 让「审计列出的改动」与「提交会包含的改动」**同算一棵树**（上一批记的遗留 3 关闭），同批修 `DELETE` 条目报 `/dev/null` 的缺陷；③`reuse-enabled=false` 与 `scope=subtask` 两种组合会**静默**让仓库挂不进沙箱（沙箱内无 `/workspace/repo` / 审计恒为「无改动」），新增 `ENV_UNSUPPORTED` 直接拒绝——判据只有一条：**工作区的 owner 粒度必须与仓库一致**。**首次跑全量单测：4219 例全绿**（此前从未跑过全量），并顺带修掉 `McpToolConfigTest` 自 `GT-3` 起就编译不过的构造器破绽（手写 `new` 不在「受影响六类」里，只有全量 `test-compile` 才暴露）。**前序** ｜ 2026-11-27（晚）（**★排期重排：执行者分支一律建，`GT-11` 由第 4 步提前至第 2 步；`GT-12` 拆 A/B，「前进」提前为 `GT-6` 前置**）——本轮**不动代码**，只改计划与契约，三处实质调整：①**删掉「串行单次直写 `t{taskId}`」这条退化路径**——它与 `GT-8`/`GT-12` 的写者切分、「未过审不发布」不能同时成立（①+②直接冲突；①+③让审核闸门失效**且不报错**），改为**每个子任务的每次执行一律一条 `helloai/t{taskId}-s{subId}-a{n}`**，`t{taskId}` 恒由平台独占写；②**`GT-11` 因此从「多 agent 可选扩展」变成「主链地基」**——`GT-4` 的提交目标、`GT-6` 的 diff 基线都以它为准，故提前；③**`GT-12` 拆成 `A 前进` / `B 发布`**——前进是「审外部 agent 代码」的前提（不做则 reviewer 看到旧代码并判「没改」，**同样不报错**），提前到 `GT-6` 之前；发布仍在最后。同批补齐原文档四处缺失：**ref 字符集**（除 `/` 外还禁 `#`——原方案 `#1-llm-deepseek` 的 `#` 在 URL 里是 fragment 分隔符，`-b` 在部分 shell 也会被截断）、**`Agent-Id` trailer**（分支名只有序号不带身份，「这条 `a1` 是谁做的」原无事实源）、**`a{n}` 序号事实源**（原文只说「独立只增」却没说 `n` 从哪来 ⇒ 必然重号覆盖；定为**本地 + 远端分支名集合并集 max+1 + 原子创建**，不新增列）、**合并触发点**（原文只有「合并队列」没写触发事件，已绑到「子任务 `DONE` 且审核通过」，与发布**同一个闸门、两个出口**）。守卫规格已写进 `GT-7` 但**脚本未建**——`GT-7` 未开工，此刻建空守卫恒绿即判据 32 的假绿，故脚本随建分支代码同批落并须带反证。**前序** ｜ 2026-11-27（**GT 批 1 落地 + 沙箱配置面收口：`GT-1` 已完成 / `GT-2` 前置 A 交付 / `GT-10` 代码侧交付 / `opensandbox-config.toml` 已删除**）——**配置面订正（本条优先于下文所有历史表述）**：`G-037` 试点那个本机 toml 的全部意义就是承载一条写死的项目路径白名单，属试点夹具而非常态配置，已连模板一起删除；server 配置内联回根 `docker-compose.yml`，白名单与 `application.yml` 的 `volume.workspace-root` **同源一个 env**，仓库内零机器绝对路径。附带查清：11-24 记的「`content:` 改版不同步、重建后仍为旧内容」是**误诊**——隔离探针实测 `up -d` 不重建容器时陈旧、`--force-recreate` 后正确更新。以下三件事都可独立核对：①`GT-1` 的「`org.eclipse.jgit` 只许在 `runtime.git`」守卫**刻意不进基线棘轮**——基线语义是「允许经评审上升」，而这条的正确值恒为 0 且永不该上升，写成基线项等于留了「加个数字就放开」的路；且扫源必须是 `git ls-files -co`（含未跟踪文件），只用 cached 会漏掉尚未 `git add` 的新文件，那正是最易违规的一类，漏掉后表现为「守卫全绿」（判据 32）。②`GT-2` 前置 A 把「挂不挂卷 / 挂哪个目录 / 要不要预建 `/workspace`」收口到**同一个返回值**——原来分两处各算一次，配上隔离根后必然出现「日志说挂了、实际没挂」；并定下两条保守口径：配了 `workspace-root` **不再回落 `host-path`**（回落等于留「没算出归属就退回共享目录」的口子）、`Kind.ONESHOT` **不挂卷**（`ownerId` 恒 0 ⇒ 会共用 `oneshot-0`）。③`GT-10` 的独立 override 实测四条：开启 ⇒ `type: bind` 且 source/target 同路径、关闭 ⇒ `target: ':'` 命中 0、加载 override 缺变量 ⇒ RC=1 点名变量、脚本 `dc()` 用桩 docker 逐档核对；**踩过的坑**：`docker compose config` **不渲染非活动 profile 的服务**，quickstart 的 `opensandbox-server` 在 `profiles: ["sandbox"]` 下 ⇒ 核白名单必须带 `--profile sandbox`，否则表现为「配置里根本没有 `allowed_host_paths`」，会误判成插值失败。**前序** ｜ 2026-11-26（深夜）（**`GT-6` 前端验收口径订正 + 复核发现两项空产出**）——`VU-4` 裁定排除、`VU-5` 不做之后，`GT-6` 是前端任务唯一还能自动拿到的证据，故本轮把它到底能证明什么写死：①**「测试」项在前端恒为空**（`helloai-ui` 无 `test` 脚本、`src` 下 0 个测试文件 ⇒ 不是「待补」而是「无测试基建」），评审须显式记「测试：不适用」，**不能因「没有测试失败」判通过**（空集恒真＝判据 9 的 fail-open）；②**前端可得的自动规范证据只有 3 个跨端 parity 守卫**（事件码 / 供应商 / 技能词表三源一致性，在门禁 3），它们只覆盖特定词表，**不是通用代码规范**；`eslint` 存在但**不在 `ci-gate.sh` 门禁内**（无 `lint` 调用）⇒ 通用前端规范只能靠 reviewer 读 diff；③**`GT-6` 通过 ≠ 页面正常**，运行时证据只有「外部 CLI Agent 自带截图 → `uploadArtifact` → reviewer 带图核验」或「人工验收（须预先写进 `acceptance`）」两条来源，**禁止把门禁绿当页面正常**、**也禁止因等外部取证就缓办本项**。同批订正 §5 引用材料（`VU-1`~`VU-7` → `VU-1`~`VU-10`、`RUI-4/5/6/10` 失消费方）与 §0.4 诚实边界+ §4 证据范围口径。**前序** ｜ 2026-11-26（晚）（**行号漂移订正**）——本轮第二件事：`G-054` 改代码后本节三处 `path:line` 全部漂移（`invalidateAttachmentsOnRework` 由 `:594` 附近 → `:711`；`reworkFresh` 的 `resetAttemptTotal` 由 `:590` → `:598`；`redispatchDeadLetter` 的由 `:405` → `:406`），已改为「方法名 + 精确行」双标注，避免下次改代码后只剩一个不存在的行号。**这正是判据 5 的同类问题**：移动/改名后必须全仓复核引用点，`path:line` 只在当次提交内可靠。**前序** ｜ 2026-11-26（**`GT-0` 六项结论回灌下游四个任务**——这是本轮唯一实质动作：`GT-0` 出结论后，`GT-1`~`GT-3` / `GT-6` / `GT-8` / `GT-12` 的正文**一条都没吸收**，等于「实测做了、设计没改」。逐条回灌：`GT-1` 补 clone 必须显式 `core.autocrlf=false`（`fileMode=false` 够但 autocrlf 会真的误报未改文件）；`GT-2` 把「clone 深度待定」结案为「工作区 `--depth 1`、合并点必须全量」（总收益仅 14%，价值在首次 clone 快慢不在省空间）并补白名单外路径的实测错误码；`GT-6` 补「审计时机必须绑定终态，不能靠 diff 自证完整」（半写文件读到的是合法但偏短的前缀快照）；`GT-8` 补「merge 必须平台侧自行串行化」（并发失败形态是 Windows 文件句柄冲突，跨平台不一致，不可当可重试判据）；`GT-12` 补最关键的「发布成功必须显式判 `RemoteRefUpdate.getStatus()`——非快进不抛异常，只 catch 会静默失败」并给反例验收要求。**前序** ｜ 2026-11-24（**本轮新增 `GT-12` 单向发布与工作区前进**：混合协作（内部 LLM + 外部 agent 交替）下内部产出须发布到远端外部 agent 才拉得到；`GT-7` 创建时机由 lazy ensure 改为 **confirmPlan 后异步建**（lazy ensure 降为兜底）；`GT-8` 补写者切分（本地 bare 仓只作缓存与合并执行点、发布方向单向）；实测双向「同步」同名 ref 会静默覆盖提交（`research` §7.9）。**前序**：本轮早先新增 `GT-11` 分支谱系与 attempt 接力（多 agent 接力场景的尝试分支建法 + 起点策略 + 派发载荷四项）；`GT-7` 定扁平命名（ref D/F 冲突实测）、`GT-8` 定合并方向与禁 squash、`GT-3` 补 `SubTask-Id` trailer、`GT-5` 补 git 四字段拦截；`research` §7.6 为结论来源。**更早**：按 research §7 续研订正回写——新增 `GT-0` 可行性实测；`GT-2` 补两个前置；`GT-3` 收窄为平台侧工具；`GT-8` worktree → 独立 clone。当日另修复 `deploy/quickstart` 缺 `[storage]`+`SANDBOX_VOLUME_*` 的部署侧覆盖缺口，见 `LOG-20261124` 补充批次 3。**再次修订**：原 `GT-3` 的「硬前置 C 容器可见性」抽出为独立并行轨 `GT-10`——它与 JGit 无耦合、且影响面仅容器部署形态，不应作为 `GT-3` 子项阻塞主链；同时回填空值 bind mount 静默降级实测，明确 `volumes:` 须走独立 override 文件））

---

# 0. 定位与边界（★先读）

## 0.1 问题来源

- 差距表 `G-033` 待办①「仓库注入适用性调查」：执行侧沙箱工作区仅 `/workspace/draft.md`，**仓库不进沙箱**——外部 agent 代码开发类任务无法基于真实仓库作业，也无法审计「改了什么」。
- 用户 2026-11-24 演进思路（验证报告 §5）：外部 agent 代码任务需「git 地址 / 拉取方式 / 运行环境」前置准备 + **渐进式代码提交**（代码即交付物）+ **reviewer 沙箱基于提交代码验证** + 中期 **gittree 类拉分支集成测试**。
- 本计划形态定案来源：`research/HelloAI git 能力集成与外部代码任务调研（2026-11-24）.md`（选型 JGit / 参照 CAID 与 AGENTS.md / 三小步论证）。

## 0.2 本计划做什么（五小步 + 前置实测）

0. **第 0 步 `GT-0`：可行性实测**——JGit 最小闭环（clone → 挂沙箱 → diff 与原生对账）+ 六项待实测项出结论。先钉死可行性再接线。
1. **第 1 步 `GT-1`~`GT-3`：JGit 嵌入**——平台代 clone（白名单仓库 + commit 锁定；深度待 `GT-0` 定，见 `GT-2`）→ 仓库卷内就位（挂 `/workspace/repo` + 只读基线）→ 平台侧 git status/diff 审计工具；`repoPath` 约束通道随之生效（G-037 正式引入 §4 末行）。
2. **第 2 步 `GT-11`：分支命名契约与执行者分支（★2026-11-27 由第 4 步提前）**——**每个子任务的每次执行一律一条执行者分支** `helloai/t{taskId}-s{subId}-a{n}`，`helloai/t{taskId}` 恒由平台独占写。**为什么必须前移**：`GT-4` 的提交目标、`GT-6` 的 diff 基线都取决于「提交到哪条分支」；而「条件建分支」（原表述：串行单次直接用 `t{taskId}`）与 `GT-8`/`GT-12` 的写者切分、`GT-12`「未过审不发布」**三条规则不能同时成立**（推导见 `GT-11` ★矛盾段）。
3. **第 3 步 `GT-4`~`GT-6`：渐进式提交 + reviewer 沙箱验证**——产物通道补「执行中代码文件」增量提交语义（**目标为执行者分支**）；`ExecutionPrereqChecker` 派发校验（缺前置信息阻塞领取）；reviewer 基于**执行者分支的 commit diff** + 同一规范在沙箱内验证（编译 / 规范命中 / 测试）。**`GT-6` 的前置含 `GT-12` 的「前进」**——外部 agent 的提交在远端，不先取回工作区，reviewer 看到的是旧代码。
4. **第 4 步 `GT-7`~`GT-9`：拉分支集成测试**——承接 G-027⑤⑥：平台代建任务分支（**扁平命名**，禁嵌套）+ 短期凭证 + **独立 clone 隔离**（非 worktree）；沙箱拉取 agent 分支做集成测试；审查基于 commit diff；多 agent 的 `touchedPaths` 做**合并前同文件告警**（原「按交集判串行」不可实现，见 `GT-8` 订正三）、每合并一支重跑验收机。
5. **第 5 步 `GT-12`：单向发布**——混合协作（内部 LLM + 外部 agent 交替）时，内部产出必须**发布**到远端外部 agent 才拉得到。**禁双向「同步」**（实测会静默覆盖提交）。★本项的「工作区前进」部分已于第 3 步先行交付（`GT-6` 的前置），本步只做发布。
6. **并行轨 `GT-10`：部署形态能力（app 容器工作区可见性）**——**不在主链上、不阻塞任何主链任务开发**：本地直跑形态无需它，仅容器部署形态（`deploy/app` / quickstart）的验收依赖它。建议并入 `GT-2` 批次实施（同改卷挂载链路）。

> **★2026-11-27 排期重排的唯一判据**：不是「顺手提前」，而是 **`GT-11` 从「多 agent 可选扩展」变成「主链地基」**——一律建执行者分支之后，`GT-4`/`GT-6` 全部以它为前置。反过来，只要保留「串行单次直写 `t{taskId}`」这条退化路径，`GT-11` 就只能是可选项，而那会同时破坏写者切分与审核闸门。

## 0.3 本计划不做什么（边界）

| 不做 | 为什么 |
|---|---|
| 前端工作台 git 可视化（commit 图 / 文件树） | gittree 类 UI 后置，不参与执行链 |
| 审查策略规则化（ClaudeShip approvals.yml 式 override） | 待 reviewer 门禁数据支撑后评估 |
| AGENTS.md 生态对齐（约束文档入仓） | 随 `repoPath` 生效自然演进，不独立立项 |
| 任务依赖/矛盾规划期校验 | 另立专项（`design/HelloAI 任务依赖与矛盾校验设计（规划期双闸）.md`） |
| 完整 git 服务托管（Gitea 部署） | 目标仓库已在远端托管时直接透传；Gitea 仅按需作网关 |
| 子任务分支的 UI 展示（分支图 / 谱系树） | gittree 类 UI 后置，同「前端工作台 git 可视化」 |
| 自动合并策略（rerere / 自动解冲突） | 冲突须人工介入：自动 rerere 会让「哪次合入引入错误」不可归因，违背审计初衷 |
| **本地↔远端双向「同步」** | 实测双向写同名 ref 会静默覆盖提交（`research` §7.9.1）；平台侧只做**单向发布**，每个 ref 只有一个写者 |

## 0.4 诚实边界

- 本计划为**立项文档**：调研锚点已齐（形态已定案），五小步实施批次待排——每步开工前须按既有纪律补 [实测] 验证（同沙箱集成时先直测后接线）；
- **分支谱系的结论有一半是语义推导**：`research` §7.6 的 ref D/F 冲突是原生 git 2.55.0 实测，但 **JGit `RefUpdate` 对同类冲突的错误码未实测**（归 `GT-0` 待实测清单第 5 项）；「`continue` vs `fresh` 哪种起点验收通过率更高」也**未经对照实验**，本计划只定「按失败语义分档」的规则，不下「哪种更好」的结论；
- **写者切分的分叉有实测，拦截手段未实测**：`research` §7.9.1 三条佐证证明双向写同名 ref 会丢提交，但「JGit 侧 `setForceUpdate(false)` 是否真能拦住」未实测（归 `GT-0` 第 6 项）；「子任务边界发布」的 push 耗时尚无数据；
- 外部 Agent 无头运行能力（Trae / Claude Code CLI / Aider）等 G-027 前置待验证项，在本计划第 2~3 步内逐项完成，不预设结论；
- **★前端任务的 `GT-6` 只有两项证据，且平台永远给不出「页面正常」（2026-11-26 复核）**：`helloai-ui` 无 `test` 脚本、`src` 下 0 个测试文件、`eslint` 不在 `ci-gate.sh` 门禁内 ⇒ 前端任务可得的自动证据只有 `type-check` + `build`。且 `VU-4` 撤销后平台不做自持浏览器 ⇒ 运行时界面证据**不由平台产生**，须靠外部 CLI Agent 自带截图或人工验收。**本计划不对「页面是否正常」作任何承诺**——这是平台定位（派单方 ≠ 执行方）的直接后果，不是本计划的缺口；
- 本轮改动不自动 commit（沿用约定）。

---

# 1. 编号建号声明（防撞号）

- **号段**：`GT-0` ~ `GT-12`（**GiT** – git 能力集成；`GT-0` = 可行性实测前置，`GT-10` = 并行轨部署形态能力，`GT-11` = 分支命名契约与执行者分支（★2026-11-27 由扩展号升为主链、前移至批次 2），`GT-12` = 单向发布（拆 `A 前进` / `B 发布` 两处落地，编号不变））
- **`x` 取值域**：正整数，不跳号（`GT-10` 为并行轨扩展号、`GT-12` 为混合协作发布扩展号，均按序接在 `GT-9` 之后；**`GT-11` 已不再是扩展号**——它现在是 `GT-4`/`GT-6` 的前置；**不复用 `GT-13` 空号**——治理规则禁跳号；同理 `GT-12` 拆两半也**不新开号**，语义上仍是同一件事的两面）
- **登记位置**：差距表 §0（`G-033` 锚点，`GT-x` 号段并入）
- 实测 `doc/**` 全库 `GT-` 零命中，不撞号；刻意不用 `G-`（前缀冲突）、`GR-`（语义过泛）

---

# 2. 现状（勘察结论，[实测]）

| # | 锚点 | 现状事实 |
|---|---|---|
| 1 | 沙箱卷挂载（OpenSandbox） | `allowed_host_paths` 白名单 + `configs` 内联 + `/workspace` 卷内语义已通（G-037 实测）；仓库本体不进沙箱；**★配置面已订正（2026-11-27）**：白名单不再指向任何项目路径——`opensandbox-config.toml`（G-037 试点为放那条本机白名单而建的**临时文件**）与其模板已删除，配置内联回根 `docker-compose.yml` 的 `configs.opensandbox-config`，白名单取 `${SANDBOX_VOLUME_WORKSPACE_ROOT}`（默认不可命中占位 ⇒ 未配即全拒），与 `application.yml` 的 `volume.workspace-root` **同源一个 env**，仓库内零机器绝对路径 |
| 2 | 执行器形态 | 技能型执行（宿主循环 + 持久 shell + 文件工具直读），无「repo 拷贝进工作区」环节；JGit 接管 clone/diff 不改变执行内核 |
| 3 | 平台仓库触达 | 平台进程唯一 `ProcessBuilder` 为 `PgDumpRunner`；无 git 操作能力 |
| 4 | 产物通道 | `attachment` 方向已支持产物登记；缺「执行中代码文件」增量提交语义 |
| 5 | 派发校验 | 无 `ExecutionPrereqChecker`，技能 AND 硬匹配不派发 ⇒ 无原因 `PENDING` |
| 6 | 约束通道 | manifest 有平台侧 `path`；`sandboxPath` / `repoPath` 字段**已落地**（G-037 第 3 项②，2026-11-24），`repoPath` 待 GT-3 启用为第一通道 |
| 7 | 卷隔离 | **无**——只有一份全局 `volume.host-path`（`application.yml:199`），所有任务开卷即同一目录；GT-2 须先补按 `WorkspaceRef` 解析 |
| 8 | 沙箱内 git 能力 | **无**——预设镜像不带 git（`node:20-bookworm-slim`），且 `network-policy.default-action: deny` 拉不到远端 ⇒ clone 必须平台侧完成 |
| 9 | JGit worktree | **不支持**——7.8.1 jar 无 worktree 命令类、不解析 `commondir`（research §7.2 类级实测）⇒ GT-8 用独立 clone |
| 10 | 容器形态工作区可见性 | **缺失**——`deploy/app` 的 app 服务只挂 jar + `./logs`，quickstart 的 app 无 volumes（jar 打进镜像）⇒ app 容器内**看不见** `SANDBOX_VOLUME_HOST_PATH` 目录；本地「IDEA 直跑」形态不受影响（进程即宿主）。归 `GT-10` |
| 11 | 空值 bind mount 行为 [实测] | **静默降级不报错**——`- ${V}:${V}` 在 `V` 为空/未定义时，`docker compose config` RC=0，展开为 `type: volume` + `target: ':'`（匿名卷挂非法路径）。⇒ **`volumes:` 不得无条件写入主 compose**，须用独立的 override 文件按需 `-f` 加载（不启用时零影响，启用时正确合并为 `type: bind`）。归 `GT-10` |
| 12 | 双向写同名 ref [实测] | **静默覆盖提交**——`local.git` 与远端各自在 `helloai/t42` 上提交后，平台向远端 push：普通 push 被拒（non-fast-forward），`--force` 成功但**退出码仍为 0**，被覆盖的提交退出 ref 后变为不可达（`cat-file -e` 在远端返回 RC=128，对象根本不存在）。⇒ 本地↔远端**只做单向发布**，每个 ref 只有一个写者。归 `GT-12` |

| 13 | Windows 宿主 mode/EOL [实测·GT-0①] | **`core.fileMode=false` 足够，但 `autocrlf` 必须显式关**——`fileMode=false` 下执行位不参与比对（`git ls-files -s` 全 `100644`，容器内 `stat` 全 `777`，二者都不影响判断，mode 不是噪声源）；**但 `autocrlf=true` 会让 JGit 误报**：同一仓库我改 `text_lf.txt` 后，原生只报 1 个文件，JGit 额外把**未改动的 `text_crlf.txt`** 报成 MODIFY（原因为 JGit 不做 `autocrlf` 归一化，拿工作区 CRLF 字节直接与 HEAD 的 CRLF blob 比 ⇒ 反而稳定；一改 `autocrlf=false` 后换成反向误报）。⇒ **`clone` 必须显式 `core.autocrlf=false`**，且平台 JGit 与原生 git **必须在同一 `autocrlf` 取值下对账**（GT-0 验收集的证据） |
| 14 | 半写文件一致性 [实测·GT-0②] | **读到「某一时刻的前缀快照」，不出残行，但无法区分「正在写」与「已写完」**——容器每 8ms 追加一行到 3.6KB 文件，宿主 JGit 连读 3 次分别看到 81 / 187 / 200 行，**每次末行都完整**（`LINE-0081-ENDMARK` 之类整行收尾，无截断半行），且读不到 `EOF` 信号。⇒ 审计 diff 必须绑定「子任务已终态」再算，**不能靠 diff 结果自行推断「写完了」**；写中途调用只会拿到一份看起来合法但偏短的快照 |
| 15 | 单任务 clone 体积/耗时 [实测·GT-0③] | **浅克隆只省 `.git` 历史，省不了工作区**——本仓 1112 提交：全量 **118MB / 8.9s**（`.git` 42MB）；`--depth 1` **101MB / 6.5s**（`.git` 24MB）；`--single-branch --depth 1` **101MB / 7.5s**。⇒ `--depth 1` 把 `.git` 砍掉 43%，但工作区（`doc/` 33MB + `helloai-ui/` 7MB 等）一份不少，**总收益仅 14%**。浅克隆的真实价值在「首次 clone 变快」而非「省空间」，且换来 `merge-base` 的额外限制（见 GT-2） |
| 16 | 白名单空列语义 [实测·GT-0④] | **fail-close，且报错可诊断**——OpenSandbox `release-1.1.0`：白名单外路径建沙箱返回 `VOLUME::HOST_PATH_NOT_ALLOWED`，message 直接列出 `Allowed prefixes: ['E:/yhzx/1027/unip-review-workspace']`；白名单内路径挂载成功，`docker inspect` 显示 `RW=false`，容器内可正常列目录。⇒ **不是「空列=放行一切」也不是「静默忽略卷」**，而是逐条前缀校验；GT-2 前置 B 只需把**工作区根**配进 `SANDBOX_VOLUME_WORKSPACE_ROOT`（不是仓库根、更不是项目目录）并 `--force-recreate opensandbox-server`——前缀语义登记根一次即覆盖 `{root}/{kind}-{ownerId}` 全部任务子目录。文中 `E:/yhzx/1027/unip-review-workspace` 是试点期取值（该目录已不再被任何配置引用，仅作实测记录保留） |
| 17 | JGit 并发 merge [实测·GT-0⑤] | **一线程成功、另一线程抛 `JGitInternalException`，无 `index.lock` 残留**——两个线程同时 `MergeCommand` 同一 feature→main：T1 `status=Merged`，T2 `JGitInternalException: FileNotFoundException: .git/MERGE_MSG（拒绝访问）`，事后 `.git/index.lock` 不存在、仓库状态正常。**根因是 Windows 文件句柄独占（`MERGE_MSG` 写冲突），不是 git 锁语义**。⇒ 平台侧**必须自己串行化 merge**（同一 `batch_key` 一把进程内锁），不能指望 JGit 抛「锁被占」这种可重试异常；且该异常**跨平台形态不一致**，不能作为判据 |
| 18 | JGit push 非快进 [实测·GT-0⑥] | **不抛异常，只给结构化的 `REJECTED_NONFASTFORWARD`——这是 GT-12 最大的坑**——本地与远端各自在 main 上前进（真分叉，`merge-base` 确认）：原生 `git push` 打印 `! [rejected] ... (non-fast-forward)` 且 **`RC=0`**；JGit `RefSpec.setForceUpdate(false)` 下 `PushCommand.call()` **正常返回、不抛异常**，只有逐个检查 `RemoteRefUpdate.getStatus()` 才能看到 `REJECTED_NONFASTFORWARD`（`msg` 为空、`expectedOld`/`new` 都有值），远端 ref 未被改动。反证：`setForce(true)` 后 status=OK、远端被覆盖、被覆盖提交变为不可达。⇒ **GT-12 的「永不 force」不能靠 catch 异常实现**，必须显式遍历 `getRemoteUpdates()` 判 `status == OK`，否则**静默失败**（以为推上去了实际没动） |

---

# 3. 任务表（GT-0 ~ GT-12）

## 第 0 步：可行性实测（GT-0，开工前置）

### GT-0 JGit 最小闭环实测

> **状态**：已完成（2026-11-26）｜ **剩余动作**：—
>
> **六项结论已回填 §2 第 13~18 行**。核心验收判据成立：**平台 JGit diff 与原生 `git diff` 逐文件逐字节一致**（`script.sh` 内容修改 / `src/A.java` 删除 / `text_lf.txt` 文本修改 三类，`diff -u` 零差异）；JGit 额外覆盖未跟踪文件（`FileTreeIterator` 语义，对审计是加分不是偏差）。
>
> **实测环境**：`JGit 7.8.1.202611041320-r` + `node:20-bookworm-slim` + OpenSandbox `release-1.1.0` + Windows 宿主 + `git 2.55.0.windows.3`。测试仓 `.tmp/gt0/`（bare origin + 种子提交 + 三种 clone）。
>
> **三条会影响后续设计的硬结论**：①`clone` 必须显式 `core.autocrlf=false`（否则 JGit diff 误报未改文件）；②merge 必须平台侧串行化（JGit 的并发失败形态是 Windows 文件句柄冲突，不可作为可重试判据）；③push 必须判 `RemoteRefUpdate.getStatus()`（非快进不抛异常，只看异常会静默失败）。

- **做什么**：钉死可行性再接线（同沙箱集成时的做法）。六项实测（research §7.8）：①Windows 宿主 clone 后挂进 Linux 容器的 mode/EOL 表现（`core.fileMode=false` 是否足够）；②平台 JGit 读「容器正在写的挂载目录」的一致性（`FileTreeIterator` 快照 vs 半写文件）；③单任务多 agent 独立 clone 的体积/耗时（决定浅克隆/单分支）；④本仓钉住的 OpenSandbox 1.1.0 与 latest 在「空 `allowed_host_paths`」上的行为差异；⑤JGit `MergeCommand` 在同一分支两处 checkout 下的失败形态与并发合并锁行为；⑥**JGit `PushCommand` 在非快进下的异常类型 + `RefSpec.setForceUpdate(false)` 实际行为**（`GT-12` 的「永不 force」依赖它，须确认 JGit 侧是否与原生 git 一样拒绝而非静默覆盖）。
- **验收判据**：平台 JGit 算出的 diff 与原生 `git diff` 逐行一致；六项实测各出结论并回填本计划 §2。

## 第 1 步：JGit 嵌入（GT-1 ~ GT-3）

### GT-1 JGit 依赖与仓库白名单

> **状态**：已完成 ｜ **剩余动作**：—
>
> **交付记录（2026-11-27）**：根 POM `<jgit.version>7.8.1.202611041320-r</jgit.version>` + `dependencyManagement`（`helloai-core` 显式依赖，注释写明「不得假设沙箱内有 git——预设镜像不带 git 且沙箱默认禁网」）；`common/config/GitProperties`（前缀 `helloai.git`，`enabled` 默认 false、`allowedRepositories` 空表 **fail-close**、`isAllowed` 精确/前缀两态、**刻意不支持通配符**，scheme 与 host 小写化而 path 保留大小写）；`runtime/git/GitDeterministicConfig` 写死 `core.fileMode=false` + `core.autocrlf=false` 并 `save()` 落盘；`check-arch-freeze.sh` **组 5 零容忍**「`org.eclipse.jgit` 只许在 `runtime.git` 包」。**两处必须知道的口径**：①组 5 **刻意不进基线棘轮**——基线的语义是「允许经评审上升」，而这条规则的正确值恒为 0 且永不该上升，写成基线项等于留了「加个数字就放开」的路；②组 5 扫的是 `git ls-files -co --exclude-standard`（**含未跟踪文件**），只用 `git ls-files` 会漏掉尚未 `git add` 的新文件——那正是最易违规的一类，且漏掉后表现为「守卫全绿」（判据 32）。证据：15 例单测（`GitPropertiesAllowlistTest` 11 + `GitDeterministicConfigTest` 4，含 `shouldNotCrossRepositoryBoundary` / `shouldKeepPathCaseSensitive` / `shouldBeIdempotent` 三条安全与幂等断言）+ 组 5 反证探针（临时造 `runtime/TmpJgitProbe.java` import jgit ⇒ 守卫红并列出该文件，删除后复绿）。**边界**：「白名单外 clone 被拒」在 `GT-1` 只到 `GitProperties.isAllowed` 判据层（clone 本体归 `GT-2`），不声称已端到端验过。

- **做什么**：根 POM 加 `<jgit.version>` 属性 + `dependencyManagement` 条目（对齐 `opensandbox.version` 做法），`helloai-core/pom.xml` 直接依赖；仓库白名单配置（`sys_config` 或配置文件，防任意仓库拉取）。
- **★`clone` 必须显式 `core.autocrlf=false`（`GT-0` ① 实测，2026-11-26）**：`core.fileMode=false` 本身足够（执行位不参与比对，`ls-files -s` 全 `100644`、容器内 `stat` 全 `777` 都不影响判定，mode 不是噪声源），**但 `autocrlf` 会真的让 JGit 误报**——同一仓库只改 `text_lf.txt`，原生 git 报 1 个文件，JGit 额外把**未改动**的 `text_crlf.txt` 报成 MODIFY。故 clone 时两个开关都要显式设，不能依赖宿主 git 的全局配置（服务器上根本没有 `~/.gitconfig`）。
- **★JGit 与原生 git 的 `autocrlf` 取值必须一致才能对账**：这条是对账纪律而非代码要求——`GT-3` 的验收判据「JGit diff 与原生 git diff 一致」只在两侧同一 `autocrlf` 下成立。改一侧不改另一侧，会得到「平台说改了 2 个文件、原生说 1 个」这种最难解释的形态。
- **版本**：`org.eclipse.jgit:org.eclipse.jgit:7.8.1.202611041320-r`（`JavaSE-17` 与根 POM `java.version=17` 匹配，无升级 JDK 压力；`GT-0` 的实测就是这个版本，见 §2 第 13~18 行的实测环境）。HTTPS 远端无需 `jgit.ssh.apache`（目标仓库是 Gitee HTTPS）。
- **架构守卫**：`check-arch-freeze.sh` 只统计跨域 import、**不拦第三方包** ⇒ 须新增「`org.eclipse.jgit` 只许出现在 `com.helloai.core.agent.runtime.git`」规则，挂 ci-gate 门禁 3。
- **验收判据**：白名单外仓库 clone 请求被拒；JGit 版本锁定并过架构守卫（git 包外出现 `org.eclipse.jgit` 即红）；**clone 出的仓库 `core.autocrlf=false` / `core.fileMode=false` 且 `git config --get` 可核**。

### GT-2 平台代 clone + 卷内就位

> **状态**：部分完成 ｜ **剩余动作**：**宿主目录清理的第 ②③ 层已交付（2026-11-28）**，第 ① 层（主通道：终态**且**已发布 ⇒ 回收）**已落地（2026-11-29）**——审核链把「最近一次发布结果」写进 `task.context.gitPublished`（`{ok, at, sha?}`，失败也覆盖），`TaskStatePort` 透出 `publishedRemote`，回收扫描对 `DONE && publishedRemote` 立即到期（容器 / 交付物两道判据仍照跑，`CANCELLED` 仍按失败档长留）；单测：Retention +2、Adapter 3、Review +2。交付内容见下方「宿主目录回收已交付」段；**真机容器验收已完成**（联调窗口 A，见下）；**clone 调用点已由 `GT-4` 落地（2026-11-27）**。
>
> **宿主目录清理口径已定（2026-11-27，三层，不是二选一）**——原提法把两类资源混成一类：容器**可重建**（spec 在库）故可终态即杀，目录**不可重建**（仓库与未上传交付物只有这一份）故删错不可逆。定三层：①**主通道（事件驱动）**＝任务终态**且**全部执行者分支已发布到远端 ⇒ 回收（与容器 `releaseByTask` 同构，语义最准）；②**兜底（`helloai-job` 定时扫）**＝回收「无主 ／ 已终态超保留窗」目录，保留期**按最后访问时间而非创建时间**，**成功 24h ／ 失败·放弃·死信 168h**（失败现场是唯一要人回看的东西）；③**配额上限（与时间无关）**＝根目录总占用超阈值（默认 `workspace.max-total-gb=50`）时按 LRU 淘汰，只动**可删集合**（时间窗挡不住量）。四条硬口径：**(a) `GT-4` 落地前 ① 不许启用**——今天没有任何 push，仓库是唯一副本，终态即删＝删掉全部成果；**(b) 删除前三判据**＝该任务容器不在池 ＋ 任务行已终态且超窗 ＋ 目录内交付物已进 `attachment`（否则删的是唯一副本）；**(c) 只删 `{root}/{kind}-{ownerId}` 且 owner 行存在过**，绝不对 root 通配，首次上线 `dry-run=true` 先观察；**(d) 不与容器释放同一处执行**——容器 kill 失败只 warn（可重建），目录删失败必须留痕（不可重建，静默即永久泄漏）。**参数已确认（2026-11-27，用户裁定）**：三个默认值（成功 24h ／ 失败 168h ／ 配额 50GB）即实现值；③ 的 LRU 基准**先退化为 `repo/HEAD` 的 mtime**——须写明退化代价：`HEAD` mtime 只在提交/切换时变，**读文件不会刷新它**，故它其实是「最后一次提交时间」而非「最后访问时间」；实际风险受 (b) 的第二条判据约束（只动已终态且超窗的），活跃任务不在可删集合内。有真实访问数据后再升级。

**★宿主目录回收已交付（2026-11-28，第 ②③ 层；第 ① 层显式登记为缺口）**：`runtime/sandbox/WorkspaceRetentionService`（扫描 + 三判据 + 配额 LRU）+ `job/task/WorkspaceRetentionTask`（`@Scheduled` + ShedLock）+ `common/config/WorkspaceRetentionProperties`（`helloai.workspace.retention`，`enabled=false` / `dryRun=true` 双闸）+ `agent/port/TaskStatePort` 与 `task/adapter/TaskStatePortAdapter`（§7.2 情形①：消费方 `agent` 低于提供方 `task` ⇒ 端口落 `agent.port`，`task → agent` 顺向合法）+ `agent/runtime/sandbox/WorkspaceDirectoryCleaner`（`GitRepoProvisioner` 清场与回收**单源化**：原来两处各写一份「先清只读位再删」，典型后果是只给一处修了 Windows `AccessDeniedException`）。**六条必须知道的口径**：
> ①**容器与目录的回收语义不得合成一处**——故本服务**不挂**在 `SandboxTaskTerminalListener`（那里是「终态即销毁容器」的事件驱动路径）上，否则容器那套宽松标准迟早被顺手套到目录上。为此在 `SandboxRuntime` / `SandboxExecutionService` 两级各加**只读询问** `hasActiveSlot` / `hasActiveTaskWorkspace`，与 `releaseByTask`（主动销毁）显式分工。
> ②**配额层不设第二条删除入口**——候选**只**来自扫描阶段已过三判据的集合（`Candidate.due` 只区分「第 ② 层可否删」）。首版在扫描循环里对「未到保留期」的目录提前 `continue`，导致配额层永远拿不到候选 ⇒「盘满了但可删集合为空」的死局；首版还让 `reclaimByQuota` 自己重新收集一遍（重复目录遍历 + 每任务两次查询），已删。
> ③**「未到保留期」≠「不该判」**——未到期的目录**照样**要过容器 / 交付物两道判定，否则配额层没有候选。这是 ② 的前提。
> ④**交付物判据只核对登记、不证明代码没丢**：扫描深度 2、只认 `.md`、跳过 `repo/` 与 `exec/`（与 `DeliverableReader` 同口径，两边不统一则所有目录永远「未归档」）。排除之后纯代码任务可直接回收，写文档的任务要等附件登记——这个分野是有意的。附件查询**异常 ⇒ 保守不删**（一次 DB 抖动不能变成一批不可逆删除）。
> ⑤**目录名解析绝不猜**：只认 `task-{正整数}`，`task-0` / `task--1` / `task-` / `subtask-7` 全 `null` ⇒ 跳过。解析刻意**不放进** `WorkspaceLayout`（那个类是「拼路径」纯函数，放进去会让一个类同时拼与拆，将来规则一改就分叉）。
> ⑥**`maxTotalGb <= 0` 是「关闭配额」而不是「上限为零」**——把 0 当上限会让误填一个 0 变成每轮全量淘汰，现场表现是「盘不满了、目录也没了」，比「配额不生效」难查得多。
> **证据**：`WorkspaceRetentionServiceTest` **15 例全绿**（该删的删 / 活任务不删 / 容器在池不删 / 未归档不删 / 附件查询失败保守 / `dry-run` 一字节不删 / 关闭空转且不查库 / 未配 root 空转 / 只动 `task-*` / 解析严格 / 配额 LRU 只淘汰最旧一条 / 配额超限但集合空不删 / `maxTotalGb<=0` 不淘汰）。**配额用例的夹具用稀疏文件**（`RandomAccessFile#setLength`，实测 1.2GB/159ms）：先用 `maxTotalGb=0` 想「逼出配额支路」，但它走的是「关闭配额」分支，**等于没测**——这正是判据 32 的同类（断言必须落在会因该条件而改变的那个分支上），现已改为「上限 1GB + 两个各 700MB 目录」。**反证五条全部按预期变红**（删「非终态不删」/ 删「容器在池不删」/ 删「未归档不删」/ `dry-run` 闸失效 / `<=0` 改成 `<0`）。**边界**：①仅单测 + 全量测试源集编译，**未做真机**（要等 `GT-9` 的真任务链路，届时先开 `dryRun=true` 观察一轮清单再关闸）；②`application-local.yml` 未加该段（默认关闭，不影响现网）。

**挂载点口径已收口（2026-11-27，同批前置）**：仓库落 `{root}/task-{taskId}/repo`——挂的是**整个任务目录**，故容器内自然就是 `/workspace/repo`，**不需要第二条挂载**；`DeliverableReader.pick()` 已跳过 repo 子树（按**路径段**判，不是子串：`repo-like.md` 这类同名文件仍可作交付物），三道反例已入单测。

**★真机容器验收已完成（2026-11-27，联调窗口 A）**——之前长期挂着的「挂载后容器内能否看到 `/workspace/repo`」这一项，已用真机实测结案。**开启前必须先改沙箱侧白名单**：容器内 `allowed_host_paths` 原本是占位值 `["__helloai_volume_disabled__", ...]`（故意设成无法命中的值＝全拒），只开 `volume-enabled=true` 会直接吃 `HOST_PATH_NOT_ALLOWED`——必须 `SANDBOX_VOLUME_WORKSPACE_ROOT` 与 `--force-recreate` 同批（`up -d` 不重建则配置陈旧，见 11-24 那条误诊订正）。三项证据：①宿主目录按 `{kind}-{ownerId}` 精确落成 `.../helloai-workspace/task-9100000000000000001`，里面只有 `repo/`（**不是共享目录**：根下无其他任务目录）；②`docker inspect` 得 `bind E:/.../task-... -> /workspace, rw=true`，容器内 `ls /workspace` 只有 `repo`，`cat /workspace/repo/.git/HEAD` 为 `ref: refs/heads/master`；③**双向读写**实测——宿主新写的 `.probe-vol.txt` 容器内可读（只验证单向会漏掉「挂了另一个目录但看起来像」）。同时确认 `SandboxFactory` 的 `resolveVolumeSource` 与白名单**同源一个 env**（`volume.workspace-root` / `SANDBOX_VOLUME_WORKSPACE_ROOT`），不存在「应用认为挂了、容器拒绝挂」的错位。

**★配置通道的坑（比结论更值得复用）**：四个开关**全由环境变量驱动**，`helloai.git` 段在四个 profile 里都不存在（`GitProperties#enabled` 默认 false、白名单空表全拒），所以只能从外部注入。先试 IDEA Run Config 的 `envs` 块——**失败**：18:57 写入 `workspace.xml`，IDEA 在 19:05:01 重写了该文件（把我的绝对路径规范化成 `$PROJECT_DIR$` 宏，说明它**读到了**），但 19:05:02 启动的进程仍拿到 `volume-enabled=false`——**IDEA 启动进程时用的是内存里的 Run Config 快照，写文件与生效是两件事**。改用 Spring Boot 的「工作目录 `config/` 覆盖」通道（`file:./config/` 优先级高于 classpath），**不依赖 IDEA 是否重载**，重启即生效——这才是确定性解。教益：**依赖 IDE 内存态的配置通道不可用于自动化验证**，验一次就会被「配置没生效」假失败坑一次。

**clone 本体已交付（2026-11-27）**：`runtime/git/RepoDeclaration`（四字段契约 `repoUrl`/`baseSha`/`branchName`/`startFrom` + `missingFields()`，`GT-5` 阻塞原因的唯一来源）+ `runtime/git/GitRepoProvisioner`（平台 JGit clone 到 `{root}/task-{taskId}/repo`，`setDepth(cloneDepth)` + `setCloneAllBranches(false)` + `GitDeterministicConfig` 落盘 + `baseSha` 锁定）。**四条必须知道的口径**：①**失败必须清场**——半个 `.git` 会被幂等判据（「`.git` 存在即已就位」）当成成功，症状是「任务能跑、diff 全是缺失对象」；清场要先清只读位（JGit 对象只读，Windows 上直接删会 `AccessDeniedException`，第一版吞掉异常＝「清场了但目录还在」）；②**白名单在落盘之前判**，拒绝动作不留可写副作用（否则重试一次多一个空目录）；③**`baseSha` 不可解析 ⇒ 失败，不降级到分支 HEAD**（降级＝静默用错基线，之后所有 diff 都在与错的 commit 比且不报错）；全零 ObjectId 要单独判掉，否则报成 `Missing unknown 000…` 并被归到「clone 失败」，与真实原因差很远；④**`RepoDeclaration` 只接受字符串标量**（`Map.toString()` 会造出一个「像地址但永远命中不了白名单」的串，错误推迟到 clone 阶段才暴露）。证据：`GitRepoProvisionerTest` 11 例 + `RepoDeclarationTest` 6 例（含「拒绝/失败均不残留目录」两条反例、"确定性配置可核"、"幂等"、"声明分支克隆"）；git 包 49 例全绿；`check-arch-freeze.sh` 通过（新文件均在 `runtime.git`，组 5 零容忍）。**边界**：`GT-0` ③ 的「浅克隆下 `git diff <baseSha> HEAD` 可用」只在 `baseSha` 就是被克隆那条 ref 的 tip 时实测过；早期提交在 `depth=1` 下取不到对象，本类的处理是**失败并说明「加深度或换声明」**，不声称支持「浅克隆 + 任意历史基线」。

**前置 A（隔离）已交付（2026-11-27）**：`OpenSandboxProperties.Volume.workspaceRoot`（默认空 ⇒ 零变化）+ `SandboxFactory.resolveVolumeSource(ref)` 单一判定点 + `workspaceDir(root, ref)` 纯函数（`{root}/{kind}-{ownerId}`）。三条必须知道的口径：①**「挂不挂卷」「挂哪个目录」「要不要预建 `/workspace`」由同一个返回值决定**——原来 `workspaceVolumeConfigured()` 与目录解析分两处各算一次，配上隔离根后必然出现「日志说挂了、实际没挂」（卷已挂时若仍走 `prepareWorkspace`，建的是容器可写层、挂载后被遮掉）；②**配了 `workspace-root` 就不再回落 `host-path`**——回落等于留一个「某条路径没算出归属就退回共享目录」的口子，症状是「偶尔又能看到别的任务的文件」；③**`Kind.ONESHOT` 不挂卷**——它 `ownerId` 恒为 `NO_OWNER`，参与命名会落成 `oneshot-0`，所有一次性沙箱共用一个目录，比不隔离更糟。两处调用点（`SandboxWorkspaceRegistry.open` / `OpenSandboxRuntime.executeOneShot`）改为传 `WorkspaceRef`；`reuse-enabled=false` 时句柄仍可能是池化作用域 ⇒ 仍按 `task-N` 挂（关掉复用只该改「容器活多久」，不该顺带把目录换回共享）。证据：`SandboxWorkspaceIsolationTest` 15 例（含 POSIX 根 `/` 不被削成空串、Windows 根不拼混用分隔符、`root` 胜出 `host-path`/`pvc`、一次性与空句柄不挂卷）+ 沙箱域 167 例全绿。

**前置 B（白名单）已交付（2026-11-27，口径与实测见下方「硬前置 B」条，同一事实只写一处）**：白名单取值与 `volume.workspace-root` **同源一个 env**，默认是不可命中的占位（未配即全拒）；三种取值形态各已实测；本机文件已删除，不再需要 `cp` 模板。**为什么不再用一条固定的默认路径**：`deploy/app` 原默认 `/home/admin/helloai/sandbox-workspace` 已改为占位——一个「出厂就写死并放行」的目录等于替运维人员做了选择，而那个目录既可能不存在、也可能正是他要挂的项目树。

- **做什么**：任务声明 `repo`（地址 + 分支/commit 锁定）→ 平台 JGit 克隆到任务工作区 → 经沙箱卷挂载进 **`/workspace/repo`**（只读基线，防止篡改）。
- **★clone 深度已定（`GT-0` ③ 实测，2026-11-26——原「待定」结案）**：本仓 1112 提交的实测数据是**全量 118MB / 8.9s**（`.git` 42MB）、**`--depth 1` 101MB / 6.5s**（`.git` 24MB）、**`--single-branch --depth 1` 101MB / 7.5s**。⇒ `--depth 1` 把 `.git` 砍掉 43%，但工作区（`doc/` 33MB + `helloai-ui/` 7MB 等）一份不少，**总收益只有 14%**；`--single-branch` 反而因多一次 ref 协商慢了 1s。
  - **结论**：**agent 工作区用 `--depth 1`**（首次 clone 快 2.4s，且浅克隆下提交、`git diff <baseSha> HEAD`、push 回全量 bare 均实测可用）；**合并点（`GT-8` 的本地 bare 仓）必须全量**——浅克隆下 `merge-base` 返回 RC=1、merge 报 `refusing to merge unrelated histories`，`--unshallow` 或 `--depth=100` 才恢复。
  - **不要指望浅克隆省磁盘**：它的价值是「首次 clone 变快」，不是「省空间」。按「省空间」设计会在 `GT-8` 合并时被 `merge-base` 打回。
- **硬前置 A（隔离）—— 已交付（2026-11-27）**：`application.yml` 只有一份全局 `volume.host-path`，`SandboxFactory` 直接读它 ⇒ 所有任务开卷即同一目录。现新增 `volume.workspace-root`（env `SANDBOX_VOLUME_WORKSPACE_ROOT`），目录取 `{root}/{kind}-{ownerId}`。**实现口径已与本节原设计不同，按新口径读**：`SandboxFactory.create()` 收的是**句柄 `WorkspaceRef`**，不是「解析后的 hostPath」——目录解析留在工厂内的 `resolveVolumeSource(ref)`/`workspaceDir(root, ref)`，因为「挂不挂」与「挂哪」必须同源；把 hostPath 提前解析再传进来，等于让调用方各自决定「没归属时挂哪」，而那正是要收口的地方。
- **硬前置 B（白名单）—— 已交付，且不再需要任何本机文件（2026-11-27 订正）**：白名单取值来自 `SANDBOX_VOLUME_WORKSPACE_ROOT`（与 `application.yml` 的 `volume.workspace-root` **同一个 env**），根 `docker-compose.yml` 与两套部署一律以 `${SANDBOX_VOLUME_WORKSPACE_ROOT:-<不可命中占位>}` 内联，**仓库内不出现机器绝对路径**。原方案（`opensandbox-config.toml` 本机文件 + `cp` 模板 + 手填 `E:/yhzx/1027/unip-review-workspace`）已删除——那个文件是 `G-037` 试点为放一条本机项目路径临时建的，**不是常态配置**（配一个项目目录意味着任务产出会写进别人的源码树，且白名单人各一份、配置无法入库）。该字段是 **path prefixes** allowlist ⇒ 登记 root 一次即覆盖 `{root}/{kind}-{ownerId}` 子目录，不必逐任务登记；改后需 `--force-recreate`——**实测（隔离探针）**：`up -d` 不重建容器时配置确实陈旧（marker 仍为 1），`up -d --force-recreate` 后正确更新（marker = 2），**11-24 记的「重建后仍为旧内容」是没带该参数的误诊**。**版本陷阱**：钉住的 release-1.1.0 实测「空列表=全拒」（server breaking change #750/#751），不要照 latest 文档把白名单清空；**同样不要写成 `[""]`**——空串是「空前缀」等于放行一切，三份配置的默认值因此都用了不可命中的占位（见 `GT-10`）。
- **★克隆落点口径（2026-11-27 定，勿再回到项目目录）**：仓库最终位于**沙箱内的** `/workspace/repo`。字节由平台 JGit 写进 `{root}/{kind}-{ownerId}/repo` 再挂进沙箱——**不在沙箱内执行 `git clone`**（预设镜像不带 git，且 `network-policy.default-action: deny` 拉不到远端；`GT-3` 的审计工具同样是平台侧 JGit）。工作区根是**平台自建的空目录**，与任何项目/仓库源码树无关；换机器只是换这个根的值，不动代码、不动 compose。
- **★白名单外路径的报错形态已实测（`GT-0` ④）**：`VOLUME::HOST_PATH_NOT_ALLOWED`，且 message 会直接列出当前 `Allowed prefixes: [...]` ⇒ 这既是 fail-close（不是「空列=放行一切」也不是「静默忽略卷」，而是逐条前缀校验），也意味着**配置错了能自己看出来**，不需要额外诊断日志。验收时按这个错误码断言，别按「挂载失败」泛泛判。
- **挂载点修正**：**必须 `/workspace/repo` 而非 `/workspace`**——`DeliverableReader` 在 `/workspace` 下按 depth=2 挑最新 `.md`，仓库挂进根目录会让 `README.md`/`CLAUDE.md` 被误当交付物；同时给 `DeliverableReader` 加「跳过 repo 子树」。
- **本批次建议顺带做 `GT-10`**：`GT-2` 改的正是卷挂载链路（`SandboxFactory` 签名 / `application.yml` 的 `workspace-root` / 宿主目录解析），而 `GT-10` 的 app 容器 bind mount 依赖同一个 `SANDBOX_VOLUME_HOST_PATH` 变量——两件事同批实施可一次到位，避免 `GT-10` 单独改一遍后又被 `GT-2` 的链路改动作废。
- **验收判据**：clone 成功后沙箱内 `git status` / `git diff` 可查；工作区与远端基线条目一致；commit 锁定在基线 sha；**两个不同任务/agent 的卷目录互不覆盖**；交付物回读不捞到仓库内 `.md`；**白名单外路径返回 `HOST_PATH_NOT_ALLOWED` 而非静默降级**。

### GT-3 执行器 git 审计工具 + 约束 `repoPath` 生效

> **状态**：部分完成 ｜ **剩余动作**：①**「diff 审计在时间线留痕」已核实具备（2026-11-27 晚·十四）**——落点 `ChatModelToolLoop#executeToolSafely`（方法名+精确逻辑：`recordEvent(input, 4, TOOL_CALL_COMPLETED, safeMap("tool", …, "success", …, "output", truncate(result.output()), "callId", …))`）⇒ 每次工具调用（含 `git_diff_audit` 两个工具）都会落一条 `TOOL_CALL_COMPLETED`，payload 带工具名 / 成败 / 输出 / callId。**★边界必须记清**：`output` 走 `truncate()`，阈值 `OUTPUT_TRUNCATE_CHARS=500` ⇒ **超过 500 字符的 diff 只留前 500 字符**。这不构成缺陷，因为审计是**确定性可重算**的（输入是 base+HEAD，同一对提交必得同一结果），留痕的职责是「记录发生过这次审计 + 结论 + 谁调的」，不是「完整存一份 diff」；需要完整 diff 时按 callId 前后文重算即可。**故本项不再挂「待核」**；②**容器形态验收**（app 容器工作区可见性）随 `GT-10` 收口后补测；③两条入口已在单测里用**真实执行者分支**验过（`GT-4` 批次），但**端到端（真派发 → 真提交 → 真审计）仍无**；④**聚合入口已修（2026-11-27）**——`commitsByTrailer` 原来**只从 `HEAD` 走**，而平台代提交**永不 checkout** ⇒ 执行者提交从 HEAD 不可达 ⇒ **聚合恒为空**（空集恒真，看起来像「还没提交过」）；已改为 HEAD + 全部本地分支 + 全部远端跟踪分支；⑤**★读取口径已与代提交对齐（2026-11-27）**——原 `audit` 用 `FileTreeIterator`（**不**应用 `.gitignore`）而代提交用临时索引 + `add .`（应用），两处算的不是同一棵树：有 `node_modules/` 时审计被产物填满、`MAX_ENTRIES` 截断把真实改动挤掉。现两侧共用 `WorktreeSnapshot`（唯一实现），并同批修掉 `DELETE` 条目报 `/dev/null` 的缺陷（改取旧路径）。**代价**：审计从纯读变为「会写 loose tree 对象」，但不动 ref / 索引 / 工作区文件

**交付记录（2026-11-27）**：`runtime/git/GitAuditReader`（平台侧 JGit 读，**不读写 index**：`DiffFormatter` + base 提交树 vs 工作区 `FileTreeIterator`，避免与沙箱内正在写文件的执行器抢 `index.lock`）+ `GitAuditTools`（`internal_git_status` / `internal_git_diff`）+ `GitAuditToolContributor`（**可用性两条 AND**：`git.enabled` 且 `workspace-root` 已配——只判前者会留下「工具在、恒返回未就位」的故障态）+ `GitWorkspaceLocator`（仓目录解析唯一实现，两个消费方共用）+ `ConstraintDocCatalog.load(ref, scope, repoRoot)`（`repoPath` 通道优先、读不到回落平台版，结果带 `source`）。**三条口径**：①**工具只读 `ToolInvocationContext.currentTaskId()`，不用 `taskId` 形参兜底**——注入是覆盖模型所给值，用形参等于允许模型指定「去读哪个任务的仓库」；②`repoPath` 越界必须在这一处拦（`normalize()` + `startsWith(base)`），校验放调用方早晚会被忘；③**回落平台版是功能不倒退的前提**（多数仓库没有该文档），故失败语义只有一条「两条通道都读不到才 unavailable」，且 `source` 如实标 `repo`/`platform`——「按仓库版规范」与「按平台版规范」是两个不同结论，光看正文分不出来。证据：`GitAuditReaderTest` 9 例（含 index 字节+mtime 前后一致、`7` vs `70` 反子串、trailer 只认行首、失败分类）+ `GitAuditToolContributorTest` 8 例 + `ConstraintDocCatalogTest` 14 例 + git 包 49 例全绿。

- **做什么**：执行侧工具补 `internal_git_status` / `internal_git_diff`（改了什么可审计）；manifest `repoPath` 字段生效（规范随仓库版本一致，G-037 正式引入 §4 末行通道首次可用）。
- **前置依赖（形态相关，非开发阻塞）**：本任务的**开发**在「本地 IDEA 直跑」形态下即可完成（平台进程即宿主，直接读挂载目录无阻）；**容器部署形态的验收**依赖 `GT-10`（app 容器工作区可见性）。二者解耦——GT-10 未完成不阻塞本任务开发，只阻塞 `deploy/app` / quickstart 形态的验收。详见 `GT-10`。
- **实现收窄（重要）**：**工具必须是平台侧 JGit 实现**，不得假设沙箱内有 git——预设镜像 `node:20-bookworm-slim` 不带 git，且 `network-policy.default-action: deny` 使沙箱拉不到远端。原「执行侧 git 语义」表述据此收窄为「平台侧工具 + 卷内目录只读」。
- **diff 算法**：base commit tree 对工作区 `FileTreeIterator` 走 `DiffFormatter`，**不读写 index** ⇒ 与沙箱并发写文件不抢 `index.lock`。
- **★子任务归属标注（2026-11-27 订正：口径反过来了）**：`GT-11` 已改为**每个子任务的每次执行一律一条执行者分支**（「串行单次直写任务分支」这条退化路径已删，理由见 `GT-11` ★矛盾段）⇒ 归属的**第一来源变成分支名**（`-s{subId}-a{n}` 自带归属），commit trailer `SubTask-Id` 降为**跨分支聚合时的辅助索引**——需要把同一子任务的多次尝试（`a1`/`a2`）并起来看时，按 trailer 聚合比按分支名反解更稳。
  - 本任务的 `internal_git_diff` 因此有两条入口：**按分支读**（默认路径，`RevWalk` 从该执行者分支 HEAD 走）与**按 trailer 过滤**（聚合路径，`--grep` 语义由 JGit `RevWalk` 实现，**不解析 CLI 输出**）。
  - **`Agent-Id` trailer 与本条同批定稿**（见 `GT-11`）：分支名只有序号 `a{n}`、不含执行者身份 ⇒「这条 `a1` 是 trae 还是 codex 做的」只能从 trailer 读；**不新增 `current_agent_id` 之类列**（同一事实双写必分叉）。
  - **一条必须知道的边界**：分支名里的 `a{n}` 是「该子任务第 n 次执行」，**不等于**「第 n 个 agent」——同一 agent 返工也会进 `a2`。agent 身份只在 trailer 里，两处不要互相推断。
- **验收判据**：执行器读约束走 `repoPath`（仓库内相对路径 `repo/doc/…`）；diff 审计在时间线留痕；平台 JGit 与原生 `git diff` 一致（GT-0 已证）；**按执行者分支能单独读出一个子任务一次执行的改动**；按 `SubTask-Id` trailer 能把同一子任务的 `a1`/`a2` 聚合起来；不新增 `ProcessBuilder`。**本地直跑形态**即可判本任务完成；容器形态验收随 `GT-10` 收口后补测。

## 第 2 步：分支命名契约与执行者分支（GT-11，★2026-11-27 由第 4 步提前）

### GT-11 执行者分支与多 agent 接力谱系

> **状态**：部分完成 ｜ **剩余动作**：**调用点已由 `GT-4` 落地（2026-11-27）**——`GitDispatchPreparer` 在派发前置里调 `nextAttempt` + `create`，并负责「分支未被写过就复用、已写过且未声明起点就 fail-close」；**远端建分支**仍归 `GT-7`（`create` 只建**本地** ref，往远端推是 `GT-7` 的事，两者不重叠）。~~**远端侧只验了逻辑、没验真机**（`LsRemote` 实现已写但单测注入假实现，真实远端一次都没连过）~~ **★本条已于 2026-11-29 订正为「已连真远端、但只覆盖 `n=1`」**：`ExecutorBranchService#nextAttempt` 每算一次序号都会同时取本地 `refs/heads` **与** `remoteBranchNames(repo)`，后者经 `GitLsRemoteBranchLister#listBranchNames` 对 `origin` 真发 `ls-remote`（读 `remote.origin.url`，为空才返回空集，抓不到即 `BranchSequenceUnavailableException` fail-close）；而平台仓的 `origin` 由 `GitRepoProvisioner#clone` 的 `setURI(decl.repoUrl())` 写入、`GitDeterministicConfig.apply()` 只改确定性配置**不动 remote**，故 `GT-7` 真机那轮派发时它必然真的连过远端。**但那次远端集合是空的 ⇒ `a1` 在「本地空集 + 远端空集」下算出，任何实现都会得 1，不具备判别力**。⇒ 剩余动作精确化为一条：**造一个 `a2`**（先让 `a1` 落远端，再打回重派 ⇒ 新序号必须从**远端集合**取到 2），这是唯一能证「本地∪远端 max+1 且不重号」的反证。**★已于 2026-11-29 交付**（`GitLsRemoteBranchListerTest`，5 例）：真 bare 远端 + JGit 本地传输（走完整 Transport 栈，非打桩）⇒ ①`a1` 真推远端 ②再建得 `a2` ③把 `a2` 推远端后**删掉本地 a2**，制造「本地只有 a1、远端有 a1+a2」⇒ 必须算出 `a3`，且本地不得凭空出现 `a2`。**A/B 判别力实测**：把 `Math.max(local, remote)` 改成只看本地，该用例红（`expected: a3 / but was: a2`）⇒ 断言确实落在「远端参与推导」这条分支上（判据 32）。**同时推翻了本项原先的一条自述**：`setTags(false)` **不是**「tag 不混进分支」的守卫——A/B 实测把它改成 `true`，形似分支的 tag 仍进不来，真正拦住的是 `refs/heads/` 前缀过滤，故那条断言属恒真，已在测试类注释里如实标注。**守卫脚本**：~~仍随 `GT-7` 同批落（`GT-7` 未开工，建空守卫恒绿＝判据 32 假绿）~~ **已于 2026-11-27 22:00 交付** `scripts/shell/verify-git-ref-naming.sh`（14179 B，8 断言 + 3 条反证），并接入 `ci-gate.sh` 门禁 3 第 268 行 —— **本项守卫无剩余动作**，详见下方「★口径订正（2026-11-27）」。**★状态行与正文此前不同步**（正文早已订正、状态行停在 `GT-7` 开工前），已于 2026-11-29 对齐。

**本地侧已交付（2026-11-27）**：`BranchNaming`（两个构造 + 反向解析共用**同一条正则** `^helloai/t[0-9]+(?:-s[0-9]+-a[0-9]+)?$`，与 `GT-7` 守卫规格逐字一致；`attempt≥1` 的语义下限在构造处收口，因为正则只管字符形态）+ `ExecutorBranchService`（序号＝本地 `refs/heads` ∪ 远端 `ls-remote` 的 max+1；`setForce(false)` 原子创建，被抢先则**重算号、不重试同名**；远端**不可达即 fail-close**——把不可达当空集会让序号重号并静默覆盖他人提交；`Created.startSha` 回读出来<b>直接就是派发载荷的 `baseSha`</b>；`markRejected` 幂等、分支永不删）+ `RemoteBranchLister` 端口与 `GitLsRemoteBranchLister`（只取 heads、不带凭证）+ `StartPointPolicy`／`StartFrom`／`StartTrigger`（三档映射；**人工两个入口没有默认值**，用 checked 异常在编译期拦住「忘了给起点」）+ `GitTrailers`（读写两侧键名收口，`GitAuditReader` 原有的两个 `TRAILER_*` 常量已删、全仓零残留）。证据：git 包 **93 例全绿**（+44）；全量主源码 970 文件 → **1304 classes，exit 0**；`check-arch-freeze.sh` 未超基线（组 5 零容忍成立）。

- **★为什么从第 4 步提前（2026-11-27，这是本次排期重排的全部根据）**：原设计把「尝试分支」当**可选扩展**——「仅在该子任务存在多次尝试或被并行派给多个外部 agent 时创建；串行单次执行只用 `helloai/t{taskId}` + commit trailer」。这条退化路径与另外两条既有规则**不能同时成立**：

  | # | 规则 | 出处 |
  |---|---|---|
  | ① | 串行单次执行，执行方直接提交到 `helloai/t{taskId}` | 原 `GT-11` 第 1 条 |
  | ② | 「agent **永不**写 `t{taskId}`」，`t{taskId}` 归平台 | `GT-8` / `GT-12` 写者切分 |
  | ③ | 「未通过审核**不发布**——外部 agent 拿不到半成品」 | `GT-12` 第 2 条 |

  - ①+② **直接冲突**：串行单次时执行方就在写 `t{taskId}`。
  - ①+③ **让审核闸门失效**：代码已落在任务分支上，下一个 agent clone 即得未过审代码，审核退化成事后追认。**且不报错**——这是最麻烦的一类缺陷。
  - ⇒ **删掉 ①**，改为一律建执行者分支。代价：`GT-4` 的提交目标、`GT-6` 的 diff 基线都绑到 `a{n}`（已同批改）。收益：写者切分与审核闸门同时成立。
- **做什么**：
  1. **一律建执行者分支**：`helloai/t{taskId}-s{subTaskId}-a{n}`（扁平、`-` 分隔，命名形态与字符集见 `GT-7`）。**每个子任务的每次执行一条，无例外**——串行单次也建。`t{taskId}` 由平台在合并时独占写。
  2. **起点策略**：按**失败语义**定，不让人猜——租约超时 / 离线回收（未跑完）⇒ `continue` 从 `a{n}` HEAD；审核驳回（这版不合格）⇒ `fresh` 从 `t{task}` 基线；`reworkFresh` / `redispatchDeadLetter`（人裁定）⇒ **人显式选**。
  3. **旧分支保留**：`a{n}` **永不删除**，返工时打 `rejected` tag——它是审计证据，reviewer 对比 `a1` vs `a2` 即可判「新 agent 是修复还是重写」。**比你原话「主任务完成前保留」更严一档**：主任务完成后也不删——删了就永远答不了「这次是修复还是重写」。
  4. **派发载荷四项**：`repoUrl` / `baseSha` / `branchName` / `startFrom`（+ 参考分支）写进派发上下文，缺项由 `GT-5` 阻塞（本任务只定契约，不实现校验）。**`branchName` 必须是平台算好的 `a{n}` 全名**——不许 agent 自己起名，否则平台不知道去哪个分支找产出，也无法验证「它基于哪个基线」。
  5. **两个 commit trailer**：`SubTask-Id: <id>`（跨分支聚合）+ `Agent-Id: <agentId>`（谁执行的）。**身份只在这里，不进 branch 名**（见 `GT-7` ref 字符集）。
- **★`a{n}` 的序号事实源（原文档未定，2026-11-27 补齐）**：原文只说「独立只增序号」+「禁加 `current_branch_seq` 列」，却没说 `n` 从哪来——**没有事实源的序号必然重号覆盖**。定为：
  - **并集取 max+1**：扫描**本地 bare 仓 + 远端**所有匹配 `refs/heads/helloai/t{taskId}-s{subId}-a(\d+)$` 的 ref，取最大值 +1。**只取远端不够**（内部 LLM 的分支在发布前只存在于本地），**只取本地也不够**（外部 agent 的分支直接建在远端，平台本地从未见过）。
  - **建分支必须原子**：以「目标 ref 已存在即失败」的方式创建（`CreateBranchCommand` 对已存在分支抛异常；`ls-remote` 到建之间仍有竞态窗口，只能靠原子创建兜住）。失败即重取 max 重算，**不重试同名**。
  - **不加列**：序号是**分支名的函数**，落库就是双写（`ADR-008` §14）。
- **★三处必须避开的坑**：
  - **旧提交失效 ≠ 删分支**：`invalidateAttachmentsOnRework` 现把旧附件置 `INACTIVE`（`SubTaskStateMachineServiceImpl#invalidateAttachmentsOnRework:711`，由 `reworkFresh:574` / `rework:633` 两处调用）；分支版等价动作是打 tag，删分支会连审计证据一起删。
  - **分支代次不得复用 `attempt_total`**：`reworkFresh` / `redispatchDeadLetter` 都会 `resetAttemptTotal` 清零该计数器（`SubTaskStateMachineServiceImpl#reworkFresh:598`、`SubTaskDispatchServiceImpl#redispatchDeadLetter:406`）。复用会让「预算已清零」与「分支已到 `a3`」语义对不上；让分支号跟着回 `a1` 则发生覆盖。⇒ **独立只增序号**（按上条从 ref 集合推导）。
  - **「当前有效分支」是投影，不是新事实源**：从最新 `agent_execution_record` 推导，**禁加 `current_branch_seq` 列**（同一事实双写必分叉，同 `ADR-008` §14）。与上一条不矛盾：**序号**来自 ref 集合，**「哪条当前有效」**来自执行记录投影——问的不是同一件事。
- **不做什么（边界）**：
  - 不改沙箱作用域（`WorkspaceRef` / 槽池不动）——并行是外部 agent 的固有属性，不是平台沙箱的需求；
  - 不做子任务分支的 UI 展示（归 gittree 类 UI，§0.3 已划出）；
  - 不实现 `GT-5` 的校验逻辑（本任务只定字段契约）；
  - **不做远端建分支 + 凭证签发**（归 `GT-7`，第 4 步）。本任务只定「本地怎么建、怎么命名、序号怎么算」，两边命名契约一致即可并行开发。
- **前置**：`GT-2`（工作区目录形态）。**不再以 `GT-7` 为前置**（原表述如此，但它现在是下游）——这条是本次提前能成立的关键：分支命名与序号推导是纯本地语义，不依赖凭证。
- **验收判据**：同一子任务 `a1`（trae）与 `a2`（codex）两分支共存且 `a1` 仍可读；**串行单次执行也产出 `-s{subId}-a1`，且 `t{taskId}` 上零执行方直推 commit**；`continue` 与 `fresh` 两种起点产出的 diff 基线可区分；旧分支 tag `rejected` 后不被当作当前基线；派发上下文含四项且缺项时 `GT-5` 能指名缺哪个；**序号并集推导有反证**（本地只有 `a1`、远端只有 `a2` 时新建必须是 `a3`，不能是 `a2`）；commit 含 `SubTask-Id` + `Agent-Id`；**派生链（`t{X}` → `t{Y}` → `t{Z}`）三层存在时分支名形态一致、无 ref 冲突**。

---

## 第 3 步：渐进式提交 + reviewer 沙箱验证（GT-4 ~ GT-6；`GT-6` 含 `GT-12` 前进前置）

### GT-4 代码文件增量提交通道

> **状态**：部分完成 ｜ **剩余动作**：①**调用点 + 留痕已交付**（2026-11-27，第三小步）——执行成功路径接 `ExecutorCommitCoordinator`，结论写时间线 `sub_task_code_committed`（成功/失败都可见；失败不阻断结果回写）；②**「按阶段登记」仍缺**——当前是「执行成功即一次性提交」，尚无「执行中途分阶段提交」与「代码文件集增量登记（storageUrl / 路径 / 改动说明）」；③~~**起点声明通道缺写入方**~~ **已交付（2026-11-28）**，见下「★起点声明闭环」段——此前 `sub_task.context` 无任何代码写 `startFrom` ⇒ 任何 git 任务**返工一次后必然死锁**（不是「缺个字段」：下一次派发判 `START_POINT_UNDECIDED` ⇒ 被 `isPrecheckFailure` 当配置类阻塞置 `BLOCKED + blockedSource=precheck` ⇒ 自动重派巡检**永久跳过**，而人工点「返工」正是那个不写声明的入口，所以点了也不会解除）；④真机容器形态验收随 `GT-10`；⑤**★丙形态（`GT-8` 独立 clone）下代提交「恒 `UNCHANGED`」已抓出并修（2026-11-29 批次 11）**——`gitDispatch.workDir` **有写方、有读方、唯独没告诉执行者**：`GitDispatchPreparer` 恒写入（`prepareExecutorWorkspace` 返回 null 即 FAILED，所以一定会写），`ExecutorCommitCoordinator` 恒读取，但全仓 `task.getContext()` 的消费方只有 `taskId`/`subTaskId`/`scene` 三项，**提示词里连 `/workspace` 这个词都没出现过**。后果：执行者按自己的习惯写 `/workspace/repo`，平台去 `exec/s{sid}/repo` 提交 ⇒ 平台仓恒干净 ⇒ 返回 `UNCHANGED`（「本次执行什么都没改」），**与事实相反且不报错不留痕**，连续四轮如此。已修两处：①提示词侧 `AgentRuntimeContextAssembler` 注入「工作目录 + 只在该目录读写 + 沙箱内禁 git」；②代提交侧 `ExecutorCommitCoordinator` 加反向守卫——`workDir` 已声明、exec 仓干净、平台仓脏 ⇒ 判 `FAILED` 并把两个路径一起写进原因（把「静默无改动」变成「可诊断的失败」）。**剩余动作收窄为一条**：重启后重跑，验「代提交真产出 commit」（此前四轮全 `UNCHANGED`）。**★该条已验通（2026-11-29 批次 13）**：`COMMITTED` + `sha=dce45ba3 ≠ 基线 ce02f81e` + 平台仓 0 条，详见 `GT-8` 状态行。**附（★口径订正）**：`INCONCLUSIVE/review_verdict_invalid` 那一轮**不是评审误判**，但当时归因只说到一半——真因是**两层叠加**：①验收口径要求 `mvn test` 的 `Tests run:` 输出，而**当前执行镜像根本没有 JDK/Maven/网络**（见下条实测）；②同一条缺陷的另一面是执行者写错目录（`/workspace/repo` vs `exec/s{sid}/repo`）

**建分支调用点已交付（2026-11-27，本项第一个小步）**：`GitDispatchPreparer` 成为 `GT-2`（clone）+ `GT-11`（建分支）的**唯一调用点**，接在 `SubTaskDispatchServiceImpl#doDispatchPendingAuto`（planner 首次派发 / 下游连锁 / 孤儿扫描 / 健康检查补偿的公共入口）里，位置**在消耗重派预算之前**（前置不满足属「未派出」，不该扣预算）。产出的 `GitDispatchPayload` 四项写进 `sub_task.context.gitDispatch`——**计算在 agent 域、写入在 task 域**（与 `recordDispatchSnapshot` 同一跨域切分），写完**回读确认**（`mergeContext` 在取不到最新行时静默返回）。三条硬口径：非 git 任务**零副作用**（连目录都不建）；派发重试时**分支未被写过（tip == 载荷 `baseSha`）就复用**，否则连点几次就把序号烧到建不出来；分支已被写过且未声明起点 ⇒ `START_POINT_UNDECIDED` 且**不建新分支**。同批把「同名不同义」拆成两个类型：`RepoDeclaration.branchName`=**克隆哪个分支**，`GitDispatchPayload.branchName`=**执行者分支全名**。证据：git 包 **114 例全绿**（+21）、`SubTaskDispatchServiceTest` **48 例全绿**（+3）、受影响六类合计 **267 例全绿**；全量主源码 972 文件 → **1308 classes，exit 0**；`check-arch-freeze.sh` 未超基线。

**★代提交真机首跑通过，但产出了伪 commit（2026-11-27，联调窗口 A → 新立 `G-058`）**——链路本身是通的：`PlatformCommit` 判 `status=COMMITTED`、`sha=eb3279dfd239c662d75d4e4ad49ca3ca1f420993`、时间线 `sub_task_code_committed` 的 payload 含 `outcome=COMMITTED` + `branch` + `reason`，且 `git branch -r` 里只有 `origin/master` ⇒ **未推送远端**，符合「子任务 DONE 且审核通过才发布」的闸门设计（合并与发布同一闸门两个出口）。六条 fail-close（开关关／分支名非法／指向 `t{taskId}`／子任务与分支名不符／缺 `Agent-Id`／分支不存在）本轮未逐条真机验，只有单测背书。

**★但 commit 内容是错的**：`2383 files changed, 767328 insertions(+), 767457 deletions(-)`，而 agent **一个文件都没写**。根因：JGit clone 走**系统级** `core.autocrlf=true`（`git config --system` 实测 true，本机没设全局）⇒ 工作区落盘即 CRLF，而索引仍是 LF；`GitDeterministicConfig.apply()` 确实写 `autocrlf=false`，但**它在 `clone()` 返回之后才调**（`GitRepoProvisioner#cloneInto`：`try (Git git = clone(...))` → `GitDeterministicConfig.apply(repository)`）——autocrlf 只影响之后的索引写入，**改不了已落盘的工作区字节**。`WorktreeSnapshot.stage` 用 `add -A` 把 CRLF 工作区与 LF 索引比对 ⇒ 每行都「删了又加」。决定性判据是 `git ls-files --eol .dockerignore` = `i/lf  w/crlf  attr/` —— **`attr/` 为空**证明没有任何 gitattributes 规则参与，排除「仓库自己声明了 eol」这条岔路。

**对照实验（不可只凭推断）**：①按系统 autocrlf=true clone → 临时索引 `add -A` ⇒ **逐位复现** `2383 files changed, 767328 insertions(+), 767457 deletions(-)`；②clone **前**设 `-c core.autocrlf=false` ⇒ 降到 **30 个**，`ls-files --eol` 变 `w/lf`。但那 30 个是**另一类**：`delete mode 100644 .impeccable/live/config.json` + `mode change 100755 => 100644`（`deploy/install.sh`、`scripts/ci/*.sh` 等）——源自平台自己写的 `core.fileMode=false`（Windows 无执行位），**必须同批修**，否则修完 EOL 仍有 30 个伪变更。修复方向：JGit `CloneCommand` **没有** `setAutoCRLF`，只能在 clone 前经 `SystemReader`/临时 config 设定，或 clone 后对工作区做一次 LF 归一化（只改工作区字节、不动索引）；判据统一为 `git ls-files --eol` 全 `w/lf`。

**★这条缺陷的性质要说准**：它**不报错**，`LocalExecutionCommandConsumer` 照常打 `status=COMMITTED`，时间线也记 `outcome=COMMITTED`——下游 reviewer 按 `GT-6` 读这个 diff 时会看到「2383 个文件被改」，**要么把整仓判成待审改动、要么直接淹掉真实改动**。属「不报错只让下游读到错东西」那一类，与 `GT-5` 揪出的三个归因缺陷同族。

**代提交通道本体已交付（2026-11-27，本项第二个小步）**：`ExecutorCommitService` 把工作区快照提交到执行者分支。**核心决定是「绝不 checkout」**——建提交本来不需要它，而 `checkout` 会同时改 HEAD / 索引 / 工作区，后果三条且都不报错：抢 `index.lock`（失败出现在**执行器那一侧**）、覆盖执行器正在写的文件、**毁掉 `fresh` 起点的唯一依据**（`resolveStartPoint` 在任务分支未建时退回「HEAD = 任务基线」，HEAD 被挪走就会在别人那条分支的 tip 上开工）。判据不是「哪种写法更常见」而是**「谁在工作区里写」**：裸仓库场景（Gerrit / Gitaly）没有工作区只能走 plumbing，CI 场景（Jenkins / Actions）工作区独占故 checkout 无副作用，本项目工作区有**第二个写者**（沙箱内执行器）⇒ 只能走前者。树的来源是**当前工作区全量快照**：把 JGit 的索引临时指向一个临时文件（等价 `GIT_INDEX_FILE`）+ `add .`，**不自己实现 `.gitignore`**（自己写必漏取反 `!` / 目录尾斜杠 / 嵌套，症状是 node_modules 进仓库）。六条校验：功能开关 / 分支名可解析 / **拒绝任务分支**（执行者直推 `t{taskId}` 会让「未过审不发布」失效）/ 子任务与分支名一致 / `Agent-Id` 必填 / 分支必须已由 `GT-11` 建好（绝不顺手建）。**空改动不提交**（树与父提交相同 ⇒ `created=false`），否则复用判据「tip == `baseSha`」会以为分支已被用过、平白烧掉一个序号。同批修掉一个 `GT-3` 的真缺陷：`commitsByTrailer` 原来**只从 HEAD 走**，而本设计永不 checkout ⇒ 执行者提交从 HEAD 不可达 ⇒ **聚合恒为空**，看起来像「还没提交过」；已改为 HEAD + 全部本地分支 + 全部远端跟踪分支。证据：git 包 **126 例全绿**（+12）、受影响六类 **279 例全绿**；全量主源码 973 文件 → **1313 classes，exit 0**；`check-arch-freeze.sh` 未超基线。**未做**：按阶段登记与 reviewer 可见、调用点、真机验收。

**调用点与口径对齐已交付（2026-11-27，本项第三个小步）**：三件事同批落地。①**调用点**——`ExecutorCommitCoordinator` 成为代提交的**唯一入口**（读 `sub_task.context.gitDispatch` → 判完整度 → 定位仓库 → 提交 → 结论），接在 `LocalExecutionCommandConsumer` 的**执行成功路径**、`afterTurn` 之后；结论写时间线 `sub_task_code_committed`（`outcome` / `branch` / `sha` / `reason`），失败**不阻断**结果回写但必须留痕（否则伪装成「没改动」）。②**★审计与提交的口径对齐**——原先 `GitAuditReader.audit` 用 `FileTreeIterator`（**不**应用 `.gitignore`）、`ExecutorCommitService` 用临时索引 + `add .`（**应用**），有 `node_modules/` 时审计清单被产物填满、`MAX_ENTRIES` 截断把真实改动挤掉（上一批记的「遗留 3」）；现抽 `WorktreeSnapshot` 作**唯一实现**，两侧同算一棵树 ⇒「审计列出的改动 == 提交会包含的改动」由同一份代码保证，而非「两处碰巧一致」。同批修 `DELETE` 条目取 `getNewPath()` 得 `/dev/null` 的缺陷（改用旧路径，否则删除清单里全是同名条目、真实文件名无处可查）。③**★两条配置组合禁忌 fail-close**——`reuse-enabled=false`（一次性句柄**不挂卷** ⇒ 沙箱内根本没有 `/workspace/repo`）与 `scope=subtask`（工作区在 `subtask-{sid}`、仓库在 `task-{tid}/repo` ⇒ 执行器改的不是平台读的那份，审计恒为「无改动」）都新增 `ENV_UNSUPPORTED` 直接拒绝；判据只有一条：**工作区的 owner 粒度必须与仓库一致**（仓库是任务级的）。校验放在 `hasRepoUrl()` 之后、`ensureRepo()` 之前：非 git 任务零影响，且拒绝一个注定不可用的派发不该顺带 clone 100MB。副产物：审计从「纯读」变为「会向 `.git/objects` 写 loose tree 对象」，已在 `WorktreeSnapshot` / `GitAuditReader` 类注释单列「已知副作用」（会打架的是 ref / 索引 / 工作区文件三样，对象库写入原子且可 gc）。证据：**首次全量单测 4219 例全绿**（1m35s，此前从未跑过全量）、`check-arch-freeze.sh` 未超基线；同批修掉 `McpToolConfigTest` 自 `GT-3` 起就编译不过的构造器破绽（手写 `new` 不在「受影响六类」里，只有全量 `test-compile` 才暴露）。**未做**：按阶段登记（分阶段提交 + 文件集增量登记）、起点声明写入方（`GT-5`）、真机验收（`GT-10`）。

**★伪 commit 已修（`G-058`，2026-11-27，本项第四个小步）**：真机「agent 零改动 ⇒ 出现 `2383 files changed`」的三类根因同批收口，**判据统一为「零改动 ⇒ `unchanged`」**（单测已红/绿对照验证）。
- **①行尾（2355 个，最大头）**：`clone()` 按宿主 `core.autocrlf=true` 落盘即 CRLF，而 `GitDeterministicConfig.apply()` 在 `clone()` **之后**才写配置——配置只管「今后写入索引」，**改不了已落盘的字节**。修法选「clone 后归一化工作区」（不动 `CloneCommand` 既有行为、风险最小），落点 `GitDeterministicConfig#normalizeWorktree`，调用点在 `GitRepoProvisioner#cloneInto` 的 `applyBaseSha()` **之后**（`checkout` 会把工作区再写一遍，早做会被冲掉）。**★判据只有一条**：把工作区内容里的 `\r\n` 去掉后若**逐字节等于基准 blob** ⇒ 是基准的换行变体，安全还原；否则一律不动。这条同时排掉三类危险情形：真实改动（内容不等）、二进制（含 `\r` 但与基准不等）、**刻意 CRLF 提交**（基准自身含 `\r` 直接跳过）。无条件 `\r\n→\n` 会把「我的编辑器用了 CRLF」也当噪声抹掉——用同一种手法（无依据改写字节）修它，等于把一类静默错误换成另一类。
- **②执行位（28 个）**：基准是 `100755` 的脚本在工作区是 `644`（Windows 无执行位），`add .` 按 `644` 建条目 ⇒ 与基准一比就是 mode 变更。**★`core.fileMode=false` 挡不住它**——该开关只影响 `git status` 的判定，`DiffFormatter` 比的是 tree 条目（`FileMode` 只有 `MISSING/TREE/SYMLINK/GITLINK/REGULAR_FILE/EXECUTABLE_FILE` 六种，没有「忽略 mode」这一态）。故在 `WorktreeSnapshot#alignWithBase` 里**显式对齐到基准 mode**；新增文件没有基准则保持 `add` 得到的 mode（不臆造 755）。
- **③已跟踪但被 ignore（2 个，最危险）**：`add .` 会跳过被 `.gitignore` 命中的路径，**即使它已在基准里被跟踪** ⇒「文件还在、内容没变」被算成**删除**（本仓实测 `.impeccable/live/config.json`、`scripts/powershell/tools/PgExec.java`）。这会让代提交**真删两个文件**且照常返回 `COMMITTED`。修法：基准里有 + 工作区文件在 + 临时索引里没有 ⇒ 按**工作区当前内容**补回（用工作区内容而非基准内容，是为了让「agent 改了一个被 ignore 的已跟踪文件」仍能进提交）；工作区真没了则保留删除判定。
- **落点与不变量**：三类都在 `WorktreeSnapshot`（审计与提交的**唯一**树实现）里收口，故「审计列出的改动 == 提交会包含的改动」这条不变量继续由同一份代码保证。`stage(repo, baseCommit)` 的基准由**调用方显式给出**（提交传 `tip`、审计传 `baseRef` 解析出的 `baseId`），不默认成 `HEAD`——基准取错等于把对齐做错。
- **证据**：新增 `WorktreeSnapshotTest` **9 例**、`ExecutorCommitServiceTest` +3 例（零改动 ⇒ `unchanged` 三条），git 包受影响五类合计 **58 例全绿**；**对照实验**：临时关掉 `alignWithBase` 后 **6 例转红**，证明用例确实在约束这个缺陷而非「碰巧通过」；真实仓库端到端探针：`2383 → 30 → 0`，且真实改动（改 1 / 增 1 / 删 1）正确识别为 3 条。
- **成本**：全仓一次归一化约 2355 文件 / 20s，只发生在 clone 成功那一次；换来的是「不再每次代提交都产出 2383 文件伪 commit」。
- **★真机进程内复验已通过（2026-11-27 晚，判据 `outcome != COMMITTED`）**：夹具「只读核对、不改文件」派发 → clone `rewritten=2355` → 分支 `helloai/t9100000000000000888-s9100000000000000889-a1` → 时间线 `sub_task_code_committed` 的 **`outcome=UNCHANGED`**、`sha=d37e3eab`（== `baseSha`，即没有新提交）。同一场景修复前返回的是 `COMMITTED` + `2383 files changed`，故这是**红转绿**。仓库侧交叉验证：该分支 `rev-list --count = 1`（只有基线）、原生 `git status --porcelain` **0 条**、`git ls-files --eol` 全 `w/lf`（无一条 `w/crlf`）、两处「已跟踪但被 ignore」文件（`.impeccable/live/config.json` / `scripts/powershell/tools/PgExec.java`）**都在且与索引一致**、`git branch -r` 只有 `origin/master`（未推送）。另用生产类直跑独立复验：零改动 `created=false`、幂等复跑仍 `false`、真实改动 `created=true`（排除「把所有改动都吞掉」的假绿）。

**★起点声明闭环已交付（2026-11-28，本项第五个小步 / 剩余动作③）**——`sub_task.context.startFrom` 从「无人写」到「三个入口都写 + 端到端可读」。

- **★这不是「补一个字段」，而是一条必然死锁**。`StartFrom` / `StartTrigger` / `StartPointPolicy` 三件套 2026-11-27 就写好了（映射表 + 人工触发无默认值 + checked 异常），但**全仓零调用方**（判据 39 第二形态：能力位写好了、没人调用）。后果链：`GitDispatchPreparer#startFromOf` 从 `sub_task.context` 读不到键 ⇒ `attempt>=2` 时返回 `START_POINT_UNDECIDED` ⇒ `SubTaskDispatchServiceImpl#isPrecheckFailure` 把它归为**配置类阻塞** ⇒ 置 `BLOCKED` + `blockedSource=precheck` ⇒ `SubTaskPendingOrphanTask` 的自动重派**永久跳过**该子任务。于是**任何 git 任务只要返工一次就再也派不出去**，而人工点「返工」走的正是那个不写声明的入口 ⇒ **点了也不解除**。症状读起来是「配置没配好，等人工」，与真因（少一行 `put`）毫无关系——同类于 `GT-5` 那三个归因缺陷。
- **写入方收口到一处**：新增 `StartFromRecorder#record(context, trigger, explicit)`，映射表仍只有 `StartPointPolicy` 一份（本类只做「按原因要一个起点 + 写进键」这两件落地的事，不做决策）。三个入口接线：`SubTaskStateMachineServiceImpl#rework`（默认 `REVIEW_REJECTED` ⇒ `FRESH`）、`#reworkFresh`（`MANUAL_REWORK` + 显式档）、`SubTaskDispatchServiceImpl#redispatchDeadLetter`（`MANUAL_REDISPATCH` ⇒ `FRESH`）。
- **★`rework` 必须拆成两个重载，否则人工与自动共用不出错的默认值**：二参版保持给**自动**路径（自动核验驳回 ⇒ 这版整体作废 ⇒ `FRESH`）；四参版 `rework(id, agentId, trigger, explicit)` 给**人工**路径。理由：`rework` 同时被 `SubTaskReviewServiceImpl#rejectAndRework`（自动）与 `SubTaskController#reworkById`（人工）调用，签名相同 ⇒ 实现里无法区分，而两者想要的起点相反。人工入口沿用二参版等于**替人做了「这版整体作废」的决定**且不报错。
- **★`reworkFresh` 默认 `FRESH`（已裁定）**：方法名本身就是「从基线重来」；需要「接着补完」的人工返工走 `rework(..., MANUAL_REWORK, CONTINUE)`，不改这个默认值——两档语义互斥，混用会让「返工」变成随机行为。
- **★返回副本而不是就地改 map**：`sub_task.context` 为空时，JSONB 反序列化可能给出 `Map.of()` / `Collections.emptyMap()` 这类**不可变**实例，就地 `put` 抛 `UnsupportedOperationException`，症状是「点了返工报 500」，根因只是「空 context 恰好不可变」。一次防御性拷贝换掉这类环境耦合。
- **键常量的归属按依赖方向定，不按名字像不像**（判据 16）：写入方在 **task 域**、读取方在 **agent 域**，依赖链 `task(2) > agent(4)` ⇒ task 可以依赖 agent 的类型，反过来不行 ⇒ 键名只能落 `helloai-common`（`SubTaskContextKeys.START_FROM`，与 `ACCEPTANCE_COMMAND` 同族）。`RepoDeclaration.KEY_START_FROM` 改为**转发**该常量（core→common 合法），全仓只剩一个字面量。
- **★顺带补上一个「文档声称有、代码里没有」的守卫**：`CreateTaskRequest` 的 Javadoc 早已写明「两处字符串一致由 `CreateTaskRequestContextKeysTest` 的相等性断言守住」，但该测试**全仓不存在**。现补上（`api` 模块，双向集合相等 + 单独一条「不得含 `gitDispatch`」的权限判据）。这不是顺手加测试——DTO 刻意写字面量避免对外契约依赖内部类型，代价正是「两处可以各改各的」：内部把 `startFrom` 改名、DTO 仍放行旧键 ⇒ 调用方写"成功"了、派发侧读不到，**全链无一层报错**。
- **证据**：`StartFromRecorderTest` **8 例**（含「空 context 不可变不崩」「落库原文能被 `RepoDeclaration` 读回」）+ `CreateTaskRequestContextKeysTest` **2 例** + `GitDispatchPreparerTest` 新增**端到端 2 例**（★走生产路径：先 `record` 再让 `prepare` **不传 explicit** 只读 context；对照例只差「有没有那次写入」⇒ `START_POINT_UNDECIDED`）。四个类合计 **44 例全绿**。**反证三条**：M1 写入方恒返回 null（= `GT-4③` 之前的现场）⇒ **8 红**；M2 键名写错（`startFromX`，写入成功但读取方永远读不到）⇒ **8 红**；M3 落库值改大写（`continue` → `CONTINUE`，与读取方字面量不一致）⇒ **8 红**；恢复后 44/44 全绿。`check-arch-freeze.sh` RC=0（`agent→task` 反向仍 **0**；`task→agent` 前向 64→78 属 §6 顺向合法）。
- **★做反证时踩到两个「归因反向」的坑（值得复用）**：①反证脚本的 `recompile` 只编 `StartFromRecorder` 一个类，而 classpath 上是**旧版** `helloai-common` jar、没有新常量 ⇒ 报「找不到符号」，被 `if recompile` 读成「变异导致编译失败」，本该全绿的基线被判失败；必须同批编 `SubTaskContextKeys.java`。②`javac` / `java` 的 classpath 上万字符直接作 argv 会 `Argument list too long`，而这条失败同样会被读成「变异导致编译失败」——两处都必须走 `@argfile`（判据 40 的同一形态：退出码/错误来源被管道或外层判断吞掉）。

- **做什么**：产物通道补「执行中代码文件」语义——执行器按阶段提交代码文件本体 + 改动说明，报告退居说明位。
- **★提交目标（2026-11-27 随 `GT-11` 提前而明确）**：内部 LLM 的产出**由平台代 commit 到该子任务的执行者分支** `-s{subId}-a{n}`，**不写 `t{taskId}`**。这与 `GT-8`/`GT-12` 的写者切分同源（`t{taskId}` 恒由平台在合并时写）；写错目标会让「审核通过才合入」的闸门失效——代码已经躺在任务分支上，下游 agent clone 即得未过审代码。
- **★内部 LLM 不执行 git，所以「代写」是必须说明的豁免**：写者切分写的是「`-s*-a*` 归执行 agent」，而内部 LLM 在沙箱内只改文件、不跑 git（镜像无 git + 默认禁网）⇒ 它的 `a{n}` 由平台代 commit。**这条豁免只对「执行者不执行 git」的场景成立**，外部 agent 的 `a{n}` 仍由它自己写。
- **验收判据**：代码文件集增量登记可查（storageUrl / 文件路径 / 改动说明），reviewer 侧可见；**内部 LLM 的提交落在 `-s{subId}-a{n}` 且 `t{taskId}` 上不出现任何执行者直推的 commit**；commit 里两个 trailer 齐全。

### GT-5 ExecutionPrereqChecker 派发校验

> **状态**：已完成 ｜ **剩余动作**：—

**★真机验证已做（2026-11-27 晚·十）——fail-close 路径全通，并当场揪出三个归因缺陷**。本批做法：在库里造一对隔离夹具（`task.context.repoUrl` 非空 + `sub_task` 为 10 分钟前的 `PENDING`、无 `execution_record`），让 `SubTaskPendingOrphanTask`（60s 一轮）自然捡起 ⇒ `dispatchPendingSubTaskAuto` → `prepareGitDispatch` → `GitDispatchPreparer.prepare`。**不经过任何 HTTP 接口**（登录需鉴权，且不该为一次验证改业务数据），走的是平台自己的自动兜底链，比手工触发更接近真实形态。**结果**：①`ENV_UNSUPPORTED` 正确命中，文案完整点名 `volume-enabled=false` 与「宿主 `task-9100000000000000001/repo` vs 沙箱内看不到」；②子任务落 `BLOCKED` 且 `context.blockedSource=precheck`、`blockedAt` / `blockedReason` 齐全；③两轮复现一致（复位到 `PENDING` 后再跑一次，结果相同）；④自动重派巡检确实跳过它（`skipped("precheck_blocked")`，不选人、不动状态）。夹具验证后已全量删除（`task` / `sub_task` / `task_timeline` 三处归零）。**仍待做（归联调窗口 A）**：`clone` / 卷挂载 / 代提交三项需开 `helloai.git.enabled=true` + `volume-enabled=true` + `workspace-root` 后重跑。

**★真机当场揪出的三个归因缺陷（本批已修）**——三者共同点是「不报错、只是把人指向错的地方」，纯读代码看不出来：

1. **`blockedSource` 用 `reporterAgentId == null` 推导是错的（最严重）**。该参数为 `null` 的情形不止「平台派发前置」：人工经 API 标记阻塞（`SubTaskController`）、超时任务标记阻塞（`SubTaskTimeoutTask`）**同样传 `null`**。推导的后果是它们被一并标成 `precheck` ⇒ 自动重派巡检对它们**永久跳过**，而配置根本没配错。现在来源只能由**显式入参**决定：`block()` 新增四参重载 `block(id, reason, reporterAgentId, blockedSource)`；三参版只按「有执行者」写 `executor`，两者都不成立时**不写该键**（缺键 ⇒ 读侧按非 precheck ⇒ 与 `GT-5` 之前行为完全一致）。
2. **时间线事件把平台判定伪装成执行者上报**。原先固定记 `(SUB_TASK_REPORT_BLOCKED, role=EXECUTOR, source=agent_report)`，而 `agent_id` 为空——角色说执行者、身份说没有，前端时间线看不出是谁报的。现按来源分流：`precheck` ⇒ `role=SYSTEM` + `source=platform_precheck`；自报 ⇒ 原语义不变。
3. **巡检汇总把 `precheck_blocked` 混进「闸门/退避」桶**。`SubTaskBlockedAutoRedispatchTask` 只显式区分 `no_candidate` / `manual_intervention`，其余全落 else ⇒ 汇总行打成「跳过（闸门/退避）=1」，读起来像「在等退避窗口」，实际是**永远等不到**。现单列「跳过（派发前置阻塞）」。

**★三个缺陷的修复已真机复验（2026-11-27 晚·十一，第二轮）**。上一轮那份「三个缺陷已修」的证据只有单测——缺陷是 16:32 用**旧字节码**跑出来的，源码 16:48 才改、17:55 才编译、17:58 才启动，故「已修」当时**未经真机**。复验前先做两件事：①**核运行字节码**（`javap -p` 见 `block(Long,String,Long,String)` 四参在）；②**对齐三处时间戳**（源码 16:48:10 < class 17:55:47 < 进程 17:58:58，日志 17:59:28 `Tomcat started`）。复验结果（同一自动兜底链、同一夹具形态）：

| 观察点 | 修复前（16:32 旧字节码） | 修复后（18:05~18:10） |
|---|---|---|
| `context.blockedSource` | 无该键 | `precheck` |
| 时间线 `role` | `EXECUTOR`（而 `agent_id` 空） | `SYSTEM` + `agent_id` 空 |
| 事件 `payload.source` | `agent_report` | `platform_precheck` |
| 巡检汇总 | 落 else ⇒ 混进「闸门/退避」 | 单列「跳过（派发前置阻塞）=1」 |

★**分流而非全归一类**：18:10:29 那轮 `扫描=2`，一条无 `blockedSource` 的历史任务走「人工介入」、一条本次夹具走「派发前置阻塞」，两桶各计 1 ⇒ 证明是新分支命中，不是把全部记录都归到同一桶的假绿。★**阈值陷阱（差点误判）**：自动重派巡检有 5 分钟 `blockedAt` 阈值，而夹具 18:05:29 才落 `BLOCKED`，18:06/18:07 两轮扫到的其实是另一条历史任务 ⇒ 连看两轮「派发前置阻塞=0」像「分支没生效」，实为**尚未越过阈值**（判据 36 的近亲：先查时序前提再归因）。夹具事后三表归零。

**★真机验证的方法学**（比结论更值得复用）：①**先确认运行中的字节码含新逻辑**——`javap -p` 查 `prepare` 是否 6 参、`hasVolumeSource` / `isPrecheckFailure` / `isPrecheckBlocked` 是否存在。只重启不重编译时会验到旧代码，而症状是「新判据没生效」，极易误判成实现 bug；②**走自动兜底链而不是直接调 Service**——前者连带验证了「谁来捡起它」，后者验不到；③**夹具必须可整条删除**并事后核对归零；④**复位再跑一轮**才叫「可复现」，只跑一次分不清「稳定」与「碰巧」；⑤★**修完必须再验一次**——「缺陷用旧字节码发现、修复只经单测」是极易漏的组合，会让人以为闭环了。

**三项已交付（2026-11-27）**：

①**★卷判定补第三条（本批真机测试发现的新缺陷）**——`checkSandboxCompatibility` 原先只拦 `reuse-enabled=false` 与 `scope=subtask`，漏了 `volume-enabled=false`。后果比已拦那两条更隐蔽：`ensureRepo` 照样 clone 成功并返回 `CLONED`，而沙箱不挂卷 ⇒ `/workspace` 在容器可写层、执行器看不到 `/workspace/repo`，平台审计去宿主盘读那份没人碰过的目录，结论恒为「无改动」。**两个都成功、中间断了一节**。判据从一条扩为两条：**盘得挂进去**（`volume-enabled` 且至少配了一种卷源）→ **挂的必须是同一个目录**（owner 粒度与仓库一致）。顺序不可颠倒：先答「挂没挂」再答「挂哪份」，否则没挂卷的部署会先被告知「请把 scope 设回 task」、改完再跑第二次才被告知「请开启卷」。`volume-enabled=true` 但四种卷源（`workspace-root` / `host-path` / `pvc` / `ossfs`）全空时**单独报**——处置动作不同（上一条翻开关、这一条翻卷配置）。

②**`CreateTaskRequest.context` 写入通道（联调窗口 A 的严格前置）**——此前没有任何接口能把「这个任务用哪个仓库」传进来，`task.context` 是只出不进的 JSONB，只能改库。现加 `context` 字段并接进 `TaskService.createTask` 的**新重载**（不改既有六参签名，避免工作流建任务被顺手塞空 context）。★**白名单键而非自由透传**：只接受 `repoUrl` / `baseSha` / `branchName` / `startFrom`，其余**整单拒绝**（不是静默丢弃——静默丢弃会让调用方以为写进去了）。不放 `gitDispatch`（调用方伪造即等于跳过分支计算）。更新路径 `updateById` **显式拒绝**改 context：换仓库地址意味着已克隆仓库、已建执行者分支、已落库载荷全属旧地址，处置未定义，显式拒绝好过假装成功。

③**起点声明通道接通 + 缺项落 BLOCKED 带原因**——`prepare` 新增 `subTaskContext` 形参，起点从 `sub_task.context.startFrom` 读。★**起点是子任务级语义，不能从 `task.context` 读**：同一任务下 A/B 两个子任务可以一个 `continue`、一个 `fresh`（返工只针对其中一个）；读任务级会让「返工 A」把 B 也带成 continue。非法值（拼错 `Continue` / `reuse`）同样返回未声明——静默落到某档等于替人做了他没做的决定。

**★同批补的状态机迁移（判据 36：先查允许的迁移）**：`PENDING → BLOCKED` 原先是**非法**的（`PENDING` 只能去 `ASSIGNED` / `CANCELLED` / `DEAD_LETTER`），而派发前校验恰好发生在 PENDING 阶段。已加该迁移，并同步 `block()` 允许 PENDING 入参。同时新增 `sub_task.context.blockedSource`（`executor` / `precheck`）：`SubTaskBlockedAutoRedispatchTask` 据此**跳过配置类阻塞**。依据是 2026-11-27 实测——git 开关没开时派发被拒、子任务留 PENDING，孤儿巡检每 5 分钟拾起一次，单个探针任务十几分钟内触发 **32 次**孤儿巡检日志；配置不改，重派一万次结果恒定，只会烧掉重派预算（默认 5 次后转 `DEAD_LETTER`），把「等人工改配置」变成「已进死信池」。缺键的历史数据按「非 precheck」处理，避免既有阻塞子任务突然不再自动重派。

**四字段缺项的处置分级**：`ENV_UNSUPPORTED`（配置禁忌）/ `START_POINT_UNDECIDED`（未声明起点）落 `BLOCKED` + 可读原因；`FAILED`（clone 失败 / 网络 / 序号）保持抛异常留 PENDING。判据是**「重派一次会不会得到不同结果」**——配置不改结果恒定，网络故障则可能自愈，后者恰恰应该被重试。`REJECTED`（地址不在白名单）按可重试处理：它可经改声明修复，而改声明就是重派时会重新读的东西。

**★启用 git 的两个必备开关**：`helloai.git.enabled=true` **且** `volume-enabled=true` + `workspace-root` 非空。`deploy/app/.env.example` 的 `SANDBOX_VOLUME_ENABLED=false` 保持不变（卷涉及宿主目录与容器权限，属部署决策，不该由代码替人打开）；代价是第一次配 git 的人必然先撞一次 `ENV_UNSUPPORTED`，文案已指明该改哪一项。

**证据（本批，2026-11-27 晚·十）**：全量单测 **core 4234 / job 115 / api 174，零失败零跳过**（`mvn` 汇总行；本批 +8 例：`SubTaskDispatchServiceTest` 48→51、新建 `SubTaskStateMachineBlockedSourceTest` 5 例）；`check-arch-freeze.sh` 未超基线（`api->core.entity +4` 仅提示）；`verify-doc-gap-table` 7/7、`verify-plan-status` 18/18、`verify-event-key-parity` PASS=5。**反向验证**：把 `block()` 改回「从 `null` 推导 precheck」后，失败的恰好是「人工/超时阻塞不得被标 precheck」那一条 ⇒ 判据确实落在要禁的路径上（判据 35），不是假绿。

**证据（2026-11-27 首批）**：`GitDispatchPreparerTest` **18 例**（+3）；`check-arch-freeze.sh` 未超基线（`api->core.entity +4` 仅提示）；`verify-doc-gap-table` 7/7、`verify-plan-status` 18/18、`verify-event-key-parity` PASS=5。

> **★上句的 `4236` 已订正（2026-11-27 晚·九）**：它是 **`helloai-core` 单模块**的数、且**虚高 14 例**——`V159` 删 `WEB_BROWSER` 链时删了三个 `Browser*Test`，但 `target/surefire-reports/` 里的孤儿 XML 还在（4+3+7=14），而汇总脚本只遍历目录不问时间。**`core` 的真实值：`4226`**（`mvn` 自己的 `Tests run:` 汇总行，**已含**晚·九本批新增 4 例 ⇒ `GT-5` 当时真值应为 **4222**；另 `api=174` / `job=115`）。计数口径与教训见 `doc/log/2026-11.md` 同日条目：`target/` 是增量目录，**删源码不删报告** ⇒ 「目录里有什么」≠「这次跑了什么」；**计数以 `mvn` 的 `Tests run:` 汇总行为准，目录遍历只能用来定位单个测试类**，且报数必须带模块范围。（附带一条负结果：`-Dsurefire.reportsDirectory` 在 surefire 3.6.0 下不生效，别指望用它隔离历史报告。）

- **做什么**：派发前校验 `accessType` + 执行环境（git 地址 / 拉取方式 / 运行环境缺项 → 阻塞领取并带原因，替代无原因 `PENDING`）。
- **git 四字段**：外部 agent 在**自己机器**上执行，平台无法约束其行为，只能在派发时把 git 语义写死（`repoUrl` / `baseSha` / `branchName` / `startFrom`，见 `GT-11`）。缺任一项即 `BLOCKED` 并指名缺哪个——否则 agent 自行决定基线，diff 不可比、留痕不可核。这与本任务原有「无原因 `PENDING`」缺陷同源，同批修。
- **验收判据**：缺前置信息的任务被 BLOCKED 且原因可读；补全后正常派发；git 四字段缺项时阻塞原因能指出具体字段名。

### GT-6 reviewer 沙箱基于提交代码验证

> **状态**：部分完成 ｜ **剩余动作**：①**审计基线读写两侧已接线（2026-11-27）**——`GT-12A` 前进成功后把新 HEAD 写 `task.context.gitAuditBase`（`updateContextInNewTx`），`GitAuditTools#resolveBase` 按三档取值（显式传值 > 记账值 > 任务分支名）；此前 `resolveAuditBase` 与 `KEY_AUDIT_BASE` **全仓零调用方**（判据 39 第二形态），审计的 `base` 留空即取 `HEAD`，而 `HEAD` 会随别的子任务合入前移 ⇒ 差异恒为空、reviewer 读成「一行没改」且不报错；②**reviewer 在沙箱内做「编译 / 规范命中 / 测试」三问本体**仍未做；③**前端任务须显式记「测试：不适用」**目前只在文档里，代码侧无落点（`helloai-ui` 无 `test` 脚本、0 个测试文件）；④~~**diff 审计绑定「子任务已终态」**尚未落成硬判据~~ **★已于 2026-11-29 核实为「早已落地」**：`GitAuditTools#statusGateReason` 已实现，且两个审计工具（`internalGitStatus` / `internalGitDiff`）都调用了它；配套 `GitAuditToolsStatusGateTest` 9 例（已结算态不加提示 / 在飞态必须加提示 / 判不了不编）。`GitAuditReader` 仍无状态入参——**这是设计而非缺口**：reader 是纯读取器，把状态判定塞进去会让「读 diff」依赖状态机；`statusGateReason` 的注释已写明「只加提示、不拦截」的理由（执行中途调审计是合法自查，要防的是把中途快照当终态结论，故处置落在结论的语气上）。**★2026-11-29 批次 16：reviewer 侧确定性复验已落地（本项部分收口）**——新增 `ReviewVerificationService`：reviewer 判通过前，用**同一** `AcceptanceVerifier` 通道复跑 `sub_task.context.acceptanceCommand`（不另建执行通道，避免 `FAILED` 与 `ENVIRONMENT_UNAVAILABLE` 的语义分叉）。命令失败而 reviewer 通过 ⇒ `INCONCLUSIVE` + `review_verification_failed` 转人工，**不自动返工**（不消耗返工预算）；命令未声明 / 环境不可用 ⇒ 不阻断（沙箱缺工具不得记成代码错）。单测 `ReviewVerificationServiceTest` 6 例 + 主链冲突用例 1 例全绿。**★2026-11-29 批次 18：规范命中与前端测试项收口**——①新增 `ReviewSpecGuard`：对执行方工作区相对 `gitDispatch.baseSha` 的 diff 做路径级守卫（`.env` / 私钥 / 证书 / `node_modules` / `target` / `class`/`jar` 等），命中 ⇒ `INCONCLUSIVE` + `review_spec_violation` 转人工；仓库缺失 / base 不可解析 / diff 截断一律降级不阻断；代码风格类规范仍由 `acceptanceCommand` 或发布前 `ci-gate` 承担，本守卫不冒充覆盖。②「前端任务测试不适用」经核实**早已实现**（`ReviewTestDimensionSignal` 注入 `{{TEST_DIMENSION_SIGNAL}}` + `test_dimension_unaddressed` 标记），此前「代码侧无落点」是过期描述，已订正。单测 `ReviewSpecGuardTest` 6 例全绿

- **做什么**：reviewer 在沙箱内基于提交的代码 + 同一规范做验证（编译 / 规范条款命中 / 测试）；审查报告引用 commit diff 而非整包回传。
- **★前置分场景（2026-11-27 新增：这是排期重排的第二个理由）**：本项的 diff 基线来自**执行者分支**，而「执行者分支在哪」两种形态不同——
  - **内部 LLM 执行**：分支在平台本地 bare 仓 ⇒ 直接读，`GT-3` + `GT-4` 就够，**不等 `GT-12`**。
  - **外部 agent 执行**：它的提交只存在于**远端**，平台侧没有任何副本 ⇒ **必须先有 `GT-12` 的「工作区前进」**（`fetch` + 仅快进），否则 reviewer 拿到的是旧基线。
  - **★错判形态要说清**：缺这一步时不会报错，而是 reviewer 看到「一行没改」然后判「这条没做」——**看起来完全像 agent 没干活**，极难归因。所以 `GT-12` 的「前进」已从第 5 步提前到本项之前（见 `§0.2` 第 5 步注）。
  - **反向也成立**：`GT-12` 让工作区前进之后，**必须重新计算 diff 基线**（基线是「前进后的 `t{taskId}` HEAD」，不是前进前的缓存值）；用旧基线比新工作区，会把别人的提交算成这个 agent 的改动。
- **★审计时机必须绑定终态，不能靠 diff 结果自证完整（`GT-0` ② 实测，2026-11-26）**：容器每 8ms 向 3.6KB 文件追加一行，宿主 JGit 连读三次分别看到 81 / 187 / 200 行——**每次末行都完整**（无截断半行），且读不到 `EOF` 信号。⇒
  - **不能**用「diff 看起来完整 / 文件末尾正常」来推断「执行方写完了」——写中途拿到的是一份**看起来完全合法、只是偏短**的快照，任何基于它的结论（尤其「这条验收点没做」）都可能是在评审一个尚未完成的中间状态。
  - **正解**：diff 审计只在子任务进入终态（`DONE` / `INCONCLUSIVE` / 死信）之后计算，与 `GT-12` 的「子任务边界发布」同一时机。
  - **反过来也不成立**：终态 ≠ 文件完整（执行方可能提前提交后继续写）。真正可靠的锚点是「执行方的提交动作」本身，`GT-4` 的增量提交通道正是为此——**diff 以 commit 为界，不以工作区当前状态为界**。
- **★前端任务的「测试」项恒为空，不得当作通过（2026-11-26 复核发现，与 `VU-4` 撤销无关）**：本节验收判据的「编译 / 规范条款命中 / 测试」三项，**在前端任务上只有前两项有真实产出**——`helloai-ui/package.json` 无 `test` 脚本、`src` 下 0 个 `*.spec.ts` / `*.test.ts`、`ci-gate.sh` 门禁 4 只跑 `type-check` + `build`。⇒
  - 前端任务的 `GT-6` 证据 = **`type-check` 通过 + `build` 通过**两项，「测试」**不存在产出**（不是「待补」，是当前无任何测试基建）。评审须显式记「测试：不适用」，**不能因「没有测试失败」就判通过**——空集恒真，属 fail-open（判据 9）。
  - **「规范条款命中」在前端覆盖面窄于后端**：前端可得的自动规范证据只有 **3 个跨端 parity 守卫**（`verify-event-key-parity` 事件码三源 / `verify-provider-catalog-parity` 供应商四源 / `verify-skill-capability-parity` 技能词表三源，均在 `ci-gate.sh` 门禁 3），它们只覆盖**特定词表与字典的一致性**，不是通用代码规范；后端另有 `check-arch-freeze` 等架构守卫。**`eslint` 存在但不在门禁内**（`ci-gate.sh` 无 `lint` 调用）⇒ 通用前端规范只能靠 reviewer 读 diff 判，不能凭「门禁绿」推断。
  - **本条不是缺陷清单、不改判据范围**：只是把「哪几项真有产出」说清，避免 reviewer 对着一个空项打分。若将来补前端测试基建，须同批改本节。
- **★`GT-6` 通过 ≠ 页面正常（`VU-4` 撤销后的口径，2026-11-26）**：本项只能回答「改了哪几处」「能不能构建通过」，**「页面是否还正常」平台永远无法自动回答**——平台不做自持浏览器（`VU-4` 已裁定排除、`VU-5` `RUNTIME_UI` 不做）。前端 / 界面 / 游戏网页类任务的运行时证据只有两条来源：
  1. **外部 CLI Agent 自带浏览器截图 → `uploadArtifact`（`mimeType` 支持 `image/png`）→ reviewer 带图核验**（`VU-2` 已真机验证「有视觉能力可读到图中编号」，无视觉模型保留从严核验）；
  2. **人工验收**——须在该子任务的 `acceptance` 描述里**预先写明验什么**，不能事后补。
  **禁止把 `GT-6` 通过当作「页面正常」的证据**；也**禁止因「运行时证据要等外部 Agent」就把本项缓办**（§4 排期口径第 3 条同理）。
- **验收判据**：reviewer 验证基于真实提交代码；判据矩阵引用 commit sha / diff 行号；**执行中途调用审计不产出「缺交付」类结论**（只产出「尚未完成」）；**前端任务须显式记「测试：不适用」而非留空**；行为对齐 ClaudeShip CodeReview 对抗式校验语义。

## 第 4 步：拉分支集成测试（GT-7 ~ GT-9，承接 G-027⑤⑥）

### GT-7 平台代建分支 + 短期凭证

> **状态**：部分完成 ｜ **剩余动作**：①**正解改造已落地（2026-11-27）**——同步路径不再建分支（原实现把 `createRemoteBranch` 内联进了 `confirmPlan` 的同步 HTTP 链，违反本节「不得内联」明文）；改为 `confirmPlan` 落「待建意图」→ `GitRemoteBranchPrepareTask`（30s，ShedLock）异步建 → 写 `gitRemoteBranchSha` 回记账值；派发前置只读记账值（**零网络 IO**），未就绪只拦 `AgentAccessType.CLI_CLIENT`（内部 LLM 在沙箱内不跑 git，对远端分支完全不必需）；失败计数达 3 次转阻塞并带可读原因；②**命名守卫已交付**——`scripts/shell/verify-git-ref-naming.sh` 接入 `ci-gate.sh` 门禁 3，8 断言 + 断言 ⑤「校验器自检」（放宽规则必须被语料打红）；③**短期凭证（签发给外部 agent 那一半）未做**；平台侧 `CredentialsProvider` 已由早前批次补齐（`GitRepoProvisioner` / `GitLsRemoteBranchLister` / 推送三处共用同一 provider）；④~~**真机未验**~~ **网关层 + 上层编排均已真机验证（2026-11-28）**——真实 Gitee 私有仓上 `createRemoteBranch` **4/4 PASS**，三条反证均按预期失败；**上层编排同日跑通**（任务 `2126657986490093569`）：`confirmPlan` 落 `gitRemoteBranchIntent` → `GitRemoteBranchPrepareTask` **32 秒后**建成 `helloai/t2126657986490093569` 并回写 `gitRemoteBranchSha=d37e3eab` → `ls-remote` 核对远端真有该 ref → 派发前置读记账值放行、内部 LLM 子任务在沙箱内 `exitCode=0` 跑通并转 `REVIEW`。**★该轮真机同时揪出 `G-058` 在执行方路径复发**（见 `GT-4` 遗留），已修。**⑤2026-11-29 换轻量仓（`secmis`，匿名可读、9 个 Maven 模块）二次真机，三段一次跑通**：任务 `2126884607122427905` 在 `task.context` 显式声明 `repoUrl/baseSha/branchName/startFrom` 后 —— `clone` 完成（`head=ce02f81e`，3.6s，9 模块目录齐全）→ `sub_task.context.gitDispatch` 五字段齐全（含 `startFrom=fresh`、`branchName=helloai/t...-s...-a1`）→ 派发前置放行 → `GitRemoteBranchPrepareTask` 建成 `helloai/t2126884607122427905`、`ls-remote` 实查确有该 ref、`gitRemoteBranchSha` 回写、intent 清零。**★这轮卡了两天的「不在白名单」真因是环境变量而非配置**：IDEA 进程（`idea64.exe`）的环境块里存着旧值 `HELLOAI_GIT_ALLOWEDREPOSITORIES`，而**环境块是启动时快照、永不回读注册表** ⇒ 改 `resources/`、改 `./config/`、改 `.idea/workspace.xml`、重启后端全部无效，只有换掉 `idea64.exe` 进程本身才行（PID 7816 → 30424 后即刻通过）；判据不能看日志，要看 **JMX `Env` 端点 `environmentEntry` 的 `origin`**（须为 `class path resource [application-local.yml]`，出现 `systemEnvironment` 即未清）。**★剩余两条**：短期凭证（下发那一半）+ 外部 `CLI_CLIENT` 未就绪拦截分支仍未真机覆盖（本轮派中的是内部 LLM，走「不拦」那条路）。**★2026-11-29 批次 17：下发通道已落地（本项部分收口）**——`POST /api/agent/git-credential`（Bearer API Key 认证，身份只取 `_authId`，请求体只收 `subTaskId`）。四道准入：①`assignedAgentId == agentId`；②`accessType=CLI_CLIENT`；③`sub_task.context.gitDispatch` 完整（repoUrl / branchName 不接受请求体自报）；④白名单 + 已配置凭证（与出站通道共用同一 `GitRepoConfigStore` 判据）。返回 `{repoUrl, branchName, username, token, expiresAt}` + `Cache-Control: no-store`；令牌不落库，审计事件 `git_credential_issued` 不含令牌与用户名。TTL `helloai.git.credential-ttl-minutes` 默认 15，**是平台授权时窗、不是远端吊销时间**（Gitee 无通用短时令牌 API，吊销只能设置页轮换 / 清除）。单测 `AgentGitCredentialServiceImplTest` 7 例全绿；事件码 parity 守卫 PASS=5。**仍未做**：①`CLI_CLIENT` 未就绪拦截分支的真机覆盖；②上层编排（过审 → 取回 → 合并 → 发布）真机未跑（归 `GT-9③`）

- **做什么**：平台为每个 agent 任务代建分支；短期凭证签发（Gitea 网关或远端透传）；不 push 主干。
- **★凭证有两个消费方，缺的是「平台自己那一半」（2026-11-27 真机测试发现，**不新开号，并入本项**）**：`git` 包**零 `CredentialsProvider`**——`GitRepoProvisioner#clone` 与 `GitLsRemoteBranchLister` 都是**匿名访问**（后者类注释还写着「私有仓库的读权限由 `GT-7` 的短期凭证通道注入」，即把缺口推给了本项）。而本项原表述的「短期凭证」指的是**签发给外部 agent 去 push 用的**那一半。两者是**不同的通道、不同的消费方**：

  | 半边 | 消费方 | 在哪一侧发起 | 缺了它的症状 |
  |---|---|---|---|
  | 出站（平台 → 远端） | `GitRepoProvisioner` / `GitLsRemoteBranchLister` / 将来的 `PushCommand` | 平台进程内 | **平台连私有仓库直接失败**：`clone 失败: TransportException: Authentication is required` ⇒ 按 `GT-5` 的分级落 `FAILED`、留 `PENDING` 等兜底重试 ⇒ **重试到 5 次进死信**，而配置不改结果恒定（正是 `GT-5` 想避免的那条形态） |
  | 下发（平台 → 外部 agent） | 外部 agent 的 shell | 远端那台机器 | agent 推不上去，报错在**它**那一侧 |

  ⇒ **不可读作「`GT-7` 会顺手做掉」**：本项验收判据里的「凭证短时有效」讲的是下发那一半，**没有任何一条覆盖平台自己连远端**。**要做的最小集**：`GitProperties` 加凭证配置（**只存引用，不存明文**——平台已有 AES-GCM 的 `credential_vault` 与 `AgentLlmCredentialResolver` 两条现成范式，密钥本身绝不进 `application.yml`），`GitRepoProvisioner` / `GitLsRemoteBranchLister` / `GT-12B` 的 `PushCommand` **三处共用同一个 `CredentialsProvider` 提供者**（各写一份必然分叉：一处只支持 https token、一处只支持 ssh key，症状是「clone 能过、push 不过」）。
- **★验收判据补一条关于凭证**：**私有仓库（`https` + token）能 clone、能 `ls-remote`、能 push**，且三处用的是同一个 provider；配置缺失或凭证失效时**报错文案点名「凭证」而不是泛泛的 `TransportException`**（`GT-5` 的分级判据要靠它区分「配置类不可自愈」与「网络类可重试」）。
- **★命名形态（已定，research §7.6.2 实测）**：`helloai/t{taskId}`——**扁平单段，禁止 `helloai/t{taskId}/sub` 这类层级**。git ref 是目录树，父段一旦被用作分支名其下永不能再建子段（`git branch a` 后 `git branch a/b` 报 `cannot lock ref`，RC=128）；反向同理（先建 `a/b` 则 `a` 永不能作分支名）。`taskId` 全局唯一 ⇒ 派生 Task 天然拿到 `helloai/t{Y}`，**不需要把 `depth` 编进名字**，分支名长度与派生深度无关。
- **★三层语义 → 扁平命名的映射（2026-11-27 用户确认）**：设计意图里的三层（主干 / 任务 / 执行者）**一层不少**，只是从「名字里的斜杠」搬到「名字里的连字符 + commit 图」：

  | 层 | 谁写 | 扁平写法 | 原嵌套写法（**不可用**） |
  |---|---|---|---|
  | 主干 | 人 | `master` | `master` |
  | 任务汇总 | 平台 | `helloai/t{taskId}` | `master/subtask1127001` |
  | 执行者尝试 | 执行方（内部 LLM 由平台代写） | `helloai/t{taskId}-s{subId}-a{n}` | `master/subtask1127001/#1-llm-deepseek` |

  **两条映射纪律**：①「谁做的」不进分支名（放 `Agent-Id` trailer），分支名只编码「哪个任务 / 哪个子任务 / 第几次执行」；②`-s{subId}-a{n}` 里的 `n` 是**该子任务第 n 次执行**，不是「第 n 个 agent」——同一 agent 返工也会进 `a2`。
- **★ref 字符集（2026-11-27 新增，与「禁嵌套」并列的硬约束）**：分支名只允许 `[A-Za-z0-9._{}()-]`，且 **`helloai/` 之后不得再出现 `/`**。明确禁用的字符与理由：

  | 字符 | 为什么禁 |
  |---|---|
  | `/` | ref 目录段分隔 ⇒ 与父分支 `cannot lock ref`（本段上一条实测） |
  | `#` | 在 URL 里是 fragment 分隔符 ⇒ `repoUrl#branch` 拼接会被截断；某些 shell / CI 的 `-b` 也在此截断。**原方案 `#1-llm-deepseek` 里的 `#` 正是要避开的** |
  | 空格、`~`、`^`、`:`、`?`、`*`、`[`、`\` | git 本身拒绝（`check-ref-format` 规则） |
  | `..`、`@{`、以 `.` 开头、以 `/` 结尾、以 `.lock` 结尾 | 同上，git 拒绝 |

  ⇒ 身份信息**不进 branch 名**：谁执行的放 commit trailer `Agent-Id`（见 `GT-11`），分支名保持纯机器可解析。
- **★守卫规格（2026-11-27 新增；脚本与建分支代码同批交付）**：断言「拼接出的 ref 满足上表字符集，且 `helloai/` 之后零个额外 `/`」。**可直接照抄的判据**——全名必须匹配
  ```text
  ^helloai/t[0-9]+(?:-s[0-9]+-a[0-9]+)?$
  ```
  即「`helloai/t` + 纯数字 taskId」为任务分支，「再接 `-s{数字}-a{数字}`」为执行者分支；**其余一切形态非法**（含嵌套、含 `#`、含字母后缀）。`taskId` 若将来改成非纯数字，须同批改正则——这正是把它写成一条正则而非「人工心算」的原因：规则只有一处表达。**为什么现在不建脚本**：`GT-7` 尚未开工，此刻建一个没有代码可查的守卫会**恒绿**——零条目守卫是最典型的假绿（判据 32），比没有守卫更危险，因为它会让人以为已经有保护。⇒ 规格写死在此，脚本随 `helloai/` 系列 ref 拼接代码一起落，并且**必须带一条反证**（临时拼一个 `helloai/t1/sub` 断言守卫报红，否则无法区分「规则对」与「脚本没扫到」）。
  **★口径订正（2026-11-27）**：上一句「为什么现在不建脚本」是当时的判断，现已兑现——`scripts/shell/verify-git-ref-naming.sh` 与建分支代码**同批交付**并接入 `ci-gate.sh` 门禁 3，8 断言全绿、3 条反证成立。反证里值得记的一处：**第一版守卫被自己的反证打红**——语料只有字母嵌套（`helloai/t1/sub`），把实现改成允许**数字**嵌套（`helloai/t1/2`）后守卫仍全绿；据此把语料改为按**放宽维度**组织（D/F 冲突 → 字母嵌套 / 数字嵌套 / 多段嵌套 / 尾斜杠；缺段或多段；字符集；前缀），并补断言 ⑤「校验器自检」——用 `^helloai/t.*$` 这种必然放宽的规则去跑语料，**必须被打红**。没有断言 ⑤，「规则与语料同时写错」时仍会全绿（判据 32）。另修一处判据本身的错误：断言 ④ 原先要求「源码正则 POSIX 化后与规格逐字相等」，但源码需要捕获组供 `parse` 取值，**不可能相等**；改为「文档里存在规格字面量」+「规格与实现在全部语料上判定一致」两条各自量一件事的断言。
  **★序号事实源的真机覆盖度（2026-11-29 订正）**：`ExecutorBranchService#nextAttempt` 是「本地 `refs/heads` ∪ 远端 `ls-remote` 的 max+1」，**两侧每次都算**——`remoteBranchNames` 读 `remote.origin.url`，非空即调 `GitLsRemoteBranchLister#listBranchNames`（`setHeads(true)` + 共用 `GitCredentialsProvider`），抓不到就抛 `BranchSequenceUnavailableException`，**不返回空集**。平台仓的 `origin` 由 `GitRepoProvisioner#clone` 的 `setURI(decl.repoUrl())` 落进 `.git/config`，而 `GitDeterministicConfig.apply()` 只写确定性配置、**不动 remote** ⇒ `GT-7` 真机那轮派发时 `ls-remote` **确实连过真远端**。**但这不足以结案**：那次远端分支集合为空，`a1` 在「本地空 + 远端空」下算出，任何实现都会返回 1，**没有判别力**（判据 32：断言必须落在「缺这条逻辑就会变」的分支上）。⇒ 唯一有效的反证是**造出 `a2`**：先让 `a1` 落到远端（`GT-7` 发布或手工推），再打回重派，新序号必须从**远端集合**取到 2；若实现把远端不可达当空集，则会重发 `a1` 并 `setForce(false)` 撞车。这条同时覆盖「本地∪远端 max+1」与「不重号」两件事，单造 `a2` 一个场景即可。
- **★创建时机改为「`confirmPlan` 后异步建」（2026-11-24 续研二订正，research §7.9.4）**：原表述「lazy ensure，首次需要工作区时建」在**纯外部 agent 任务上永不触发**——外部 agent 不从平台工作区取代码，只按派发载荷里的 `repoUrl`/`branchName` 自行 clone，分支在远端不存在时它只能自建 ⇒ 分叉。正解：`confirmPlan` 落「待建分支」意图（复用现有 outbox / job 触发机制），由 `helloai-job` 异步建分支并发布；**lazy ensure 保留为兜底**（覆盖草案期派生等未走 confirmPlan 的路径）。可照搬范式：`helloai-job/.../task/PlanAttemptDispatchTask.java`、`ReviewerRecheckTask.java`（定时巡检 + fail-open）。
- **★不得内联进 `confirmPlan`**：clone / push 是网络 IO，挂在同步 HTTP 请求路径上会让确认操作耗时不可控；且 `ADR-008` §18.2「派生 = 同库单事务」与 §13.5④ 已否掉「git IO 混入单事务」。另注意 `PlannerAnalysisServiceImpl` 类上只有 `@Service` + `@RequiredArgsConstructor`（无类级 `@Transactional`），但「无事务」不等于「可以慢」。
- **★建分支失败不得空等**：分支建不出来时**不得**让子任务停在无原因 `PENDING`，须置 `BLOCKED` 带原因（远端不可达 / 凭证无效 / 基线 sha 不存在）——与 `GT-5` 同源缺陷同批修。
- **验收判据**：分支隔离（agent 间互不可见变更）；凭证短时有效；主干无 agent 直推；**派生 Task 的分支与父分支命名形态一致、互不冲突**（父 `helloai/t{X}` 与派生 `helloai/t{Y}` 可共存）；**纯外部 agent 任务在派发前远端已存在 `helloai/t{taskId}`**（不需 agent 自建）；建分支失败时子任务为 `BLOCKED` 且原因可读。

### GT-8 独立 clone 隔离 + 合并队列

> **状态**：部分完成 ｜ **剩余动作**：**已落**——合并串行化（`GitMergeCoordinator` 按 `taskId` 进程内锁，含并发用例）；`touchedPaths` 产出与交集只读消费；**每 agent 一份独立工作区（丙形态，2026-11-27 晚·十五）**：clone 落点改为 `{root}/task-{T}/exec/s{sid}/repo`，`SL-1` 与 `ADR-005` 一条不改，并连带补齐三处必然伴随项（跨仓 `fetch`、载荷可选 `workDir`、交付物排除 `exec/` 子树），三条反证均已实测变红（见「★订正六」）；**合并后重跑验收机（2026-11-27 晚·十六）**——`sub_task.context.acceptanceCommand` 已定形并接线到「合并 → 验收 → 通过才发布」，见「★订正二（定案）」。**仅剩真机**（真实远端 + 真实镜像跑一次 `mvn test`，本地全为桩）；**沙箱层真机已验（2026-11-28）**——java 规格镜像 / 卷双向可见 / 退出码三档 / `mvn test` 端到端四条全通，并实测出**管道吞退出码**这条会让验收假通过的陷阱（见「★订正七」）；剩余仅「真实 git 子任务走完整审批链」这一条；**管道吞码已在闸门侧封死（2026-11-28）**——`AcceptanceVerifier` 拼命令时无条件前置 `set -o pipefail`（不支持则留痕降级），见「★订正八」；**执行段真机已跑通（2026-11-29 批次 11）**——「派发 → 沙箱执行 → 产出 → 代提交 → 评审 → 驳回 → 返工 → 通过」首次完整走通（子任务 1：`DONE`、`rework_count=1`、评审 2 分驳回真实乱码「瀹炴祴」后 4 分通过）；**同轮抓出丙形态两处真缺陷**：①`gitDispatch.workDir` **从未进执行者提示词**（执行者写 `/workspace/repo`、平台去 `exec/s{sid}/repo` 提交 ⇒ 静默 `UNCHANGED`，已修：注入 + 代提交侧守卫），②沙箱内 git **无技术拦截**（执行者真跑了 `git status`，现仅补提示词约束）。**★代提交段已真机验通（2026-11-29 批次 13，第 9 轮）**——三条判据全绿：`status=COMMITTED`、`sha=dce45ba3` **≠** 基线 `ce02f81e`、平台仓 `git status --porcelain` **0 条**；提交内容 `2 files changed, 286 insertions(+)`（`EnvUtils.java` 99 + `EnvUtilsTest.java` 187），落在 `helloai/t2126884607122427905-s2126885759822024706-a1`，未推远端（符合「未过审不发布」）。**拦路的是一条浅克隆三重缺陷**（`Missing commit 93785dc5`，三次复现）：平台仓 `cloneDepth=1` 带 `.git/shallow`，而 JGit 从浅克隆源再 clone **不继承**该文件 ⇒ 执行方仓 `is-shallow-repository` 自报 `false`（「自称完整、实际残缺」），失败点在最末端 `RefUpdate.update()` 的 `isMergedInto` 沿 parent 链遍历时。三层根因：①`GitRepoProvisioner#ensureExecutorClone` **只有 clone 分支补边界**，复用分支 `isRepository()` 命中即 `ALREADY_PRESENT` 返回 ⇒ 沙箱按 `subTask` 复用（`ADR-005`）时修复永远执行不到（判据 40 第二形态）；②**驳回重跑绕过派发链**——`ensureExecutorClone` 只在 `SubTaskDispatchServiceImpl#prepareGitDispatch` 被调用，而人工驳回走 `ReviewServiceImpl#createReview → reworkFresh → createAssignedCommand` 直接建命令；③我自己在守卫里把 `ensureShallowBoundary(repoDir, commitRepo)` 写在 `commitRepo = exec` **之前**，两参数同值 ⇒ 被当「共享形态」跳过（症状像载荷解析失败，实为赋值顺序）。修法两处：`GitRepoProvisioner` 复用分支也补边界（`inheritShallowBoundary` 改包内可见、**无条件覆盖**——目标仓可能带过期边界，跳过会让新旧并存）＋ `ExecutorCommitCoordinator` 建提交前守卫（守卫下沉到提交侧才覆盖驳回链）。**`GT-8` 剩余仅两条未决，按用户指示继续推迟**：沙箱内 git 的技术拦截、`/workspace/repo` 的 `.git` 去留

- **做什么**：每 agent 一份隔离工作区；合并队列每合并一支重跑验收机（命令退出码权威）；多 agent 按 touchedPaths 交集判串行。
- **★订正一：`batch_key` 锁是错的，实际按 `taskId`（2026-11-27 晚·十四，实测已落）**：本段原写「合并入口按 `batch_key` 加进程内锁」。`batch_key` 是**拆解事件**的幂等键（`task.decompose_attempt_id`）——同一任务两次拆解拿到两个不同的 `batch_key`，但它们合并的是**同一个** `t{taskId}` 仓库目录。按 `batch_key` 加锁会漏掉「上一代拆解与这一代拆解的合并同时发生」，而两者抢的是同一份 `.git/MERGE_MSG`。**代码按 `taskId` 是对的，文字错了**：`GitMergeCoordinator#taskLocks` 以 `taskId` 为键，并有 `concurrentMergesIntoSameTaskBothSucceed` 钉住。本项无需改代码。
- **★订正二（原「缺承载点」诊断，2026-11-27 晚·十六已定案）**：`AcceptanceKind.AUTOMATED` 只约束 `acceptance` **文本**里要给出可执行命令或断言，那是写给 reviewer / agent 看的**自然语言**；平台侧从未把这段文字变成命令去跑。`GitBoundarySyncService#onSubTaskApproved` 的实际顺序曾是「合并 → 发布」，中间没有执行环节。⇒ 要做「每合并一支重跑验收机」，前提是先有**结构化**的验收命令字段，否则只能从自由文本里抠命令——那等于让 LLM 在关键闸门上做解释，比不做更危险（判据 9：闸门必须 fail-close 且判据同源）。
  - **★定案：承载位置 = `sub_task.context.acceptanceCommand`，不加列。** 理由是已有现成通路：`PlanDraft.context`(JSONB) → `PlannerAnalysisServiceImpl#toSubTaskDraft(v)` 构造 `SubTaskDraft(..., v.context(), ...)` → `SubTask.context`；加列则草案表与执行表各加一处，而草案期还没有 `sub_task` 行。**来源 = 人工/API 显式声明**（不开 planner 自动产出、不从仓库配置推断）。
  - **五字段**（唯一解析实现 `AcceptanceCommand.parse`，永不抛异常）：`cmd` 键内必填，空白 ⇒ 整键视为**未声明**（不是失败）；`cwd` 缺省 `/workspace/repo`；`spec` 缺省全局规格；`timeoutSeconds` 缺省 300；`expectExitCode` 缺省 0。**脏字段回落默认而不整键丢弃**——一个拼错的 `timeoutSeconds` 不该让整条验收静默变成「未声明」。`toMap()` **只写非缺省字段**（缺省只有「键缺失」一种表示，否则读侧比对指纹必分叉）。
  - **★三档结论不许合并**（`AcceptanceVerifier.Status`）：`NOT_APPLICABLE`（未声明，既不是通过也不是失败，`exitCode` 必须 `null` 而非 0）/ `ENVIRONMENT_UNAVAILABLE`（平台侧问题，命令一次都没真正跑起来）/ `FAILED`（命令真跑了，退出码不符）。合成一档会让「镜像缺 mvn」被记成「代码不合格」，噪声淹掉真问题。两档各自的原因码 `git_acceptance_failed` / `git_acceptance_env_unavailable` 分开挂人工介入。
  - **★插入点「合并 → 验收 → 通过才发布」，不发布 + 挂人工介入**：已推送的远端 ref 收不回来，所以验收不过就**不推**，远端保持干净、无需回滚。`ok()` 刻意未改——验收失败确实要人工介入。
  - **★三处结构性问题已封死**：①**执行方写不了 `context`**——`McpToolService.submitResult(...)` 没有 `context` 参数，是**类型层面**的安全边界，不需要额外运行时闸门；②**规格名解析留在沙箱层**（`SandboxSpecMapper` 由包私有放开到 `public`），名字不存在返回 `EXIT_CODE_SPEC_NOT_FOUND(-3)` 而**绝不回落默认规格**——回落会让「声明 java 却跑在 node 镜像」以 `command not found` 退出，被读成代码不合格；③**`cwd` 失败自带退出码 125**（`cd 'X' || exit 125` 换行接命令），否则 cwd 不存在与「测试没过」同为普通非零码、完全同形。
  - **★不能用 `execute(subTaskId, ...)`**：那条通道经 `toRef` 的**身份分面**（`ToolInvocationContext` ThreadLocal）解析句柄，而平台编排层不在工具循环里、ThreadLocal 未绑定 ⇒ 落到另一容器/空工作区（`RV-15` 同一个坑）。故新增 `executeForTask(taskId, subTaskId, specName, command, timeoutSeconds)` 显式身份通道。
  - **★首期范围只做这一个点**：reviewer 侧（`GT-6`②「三问」）后续接同一结构，不并批做。
  - **★反证与基线（2026-11-27 晚·十六）**：注入「验收恒 PASSED」⇒ `AcceptanceGate` 4 例中 **3 例红**（`failedAcceptanceBlocksPublish` / `environmentFailureUsesItsOwnReason` / `undeclaredCommandStillPublishes`），唯一保持绿的是 `passedAcceptanceStillPublishes`——它的预期本就是「通过并发布」，不该红。基线：git 包 **295 例全绿**（上批 271 + `AcceptanceVerifierTest` 20 + `AcceptanceGate` 4）。
  - **★第一次反证是假绿，原因与本项「订正六」同类**：`run-gt8accept.sh` 的编译单元列表注释写着「含 `SandboxRuntimeAdapter`」，**参数里却没有它**，也没带 `GitBoundarySyncService.java` 与 `GitBoundarySyncServiceTest.java` ⇒ 运行时加载的是 `SUPPORT` 里的**旧测试快照**（无 `AcceptanceGate` 这个 `@Nested`），33 = 20 + 13 恰好遮掩了缺失的 4 例。**判据 32 的教科书版本**：只改「新增类」进编译单元不够，**被改动的既有类**同样必须列。修好后立即 37 例、注入即 3 红。
  - **★`AcceptanceVerifier` 首版有两处死代码（判据 39 第二形态，自抓）**：`probeWorkDir` 三个分支全 `return null`（改为 `exit 125` 方案后删除）；`writeArtifactForTask` 通道方法与适配器实现全仓零调用方（删）。这类「有实现、零调用方」的代码比缺失更隐蔽——测试全绿、日志齐全，只有反证或全量编译才抓得到。
- **★订正三：`touchedPaths` 判不了「并行」，只能事后归因（同上）**：「要改哪些文件」是执行**后**才知道的事实，派发时不存在。故「按 touchedPaths 交集判并行」这个说法本身站不住——能做到的是两件事：①合并前检测「两个 `a{n}` 改了同一文件」并提前告警（不阻止，因为合并不冲突也是合法情形）；②reviewer 判「是否碰了不该碰的文件」。**落点**：`touchedPaths` 从 `WorktreeSnapshot` 的树差算（与审计 / 提交同一棵树，确定性可重算，**不由 agent 自报**）。
- **★订正四：丙形态给的是「写隔离」，不是「读隔离」；且它必然引出跨仓 fetch（2026-11-27 晚·十五，落地前勘察）**：上一条把丙形态描述成「只改 clone 落点、`SL-1`/`ADR-005` 一条不改」，这个描述**漏了三件事**，逐条记下免得后面按错误的成本去排：
  1. **同一容器 + 一个挂载点 ⇒ 各 clone 目录互相可见**。挂载在容器创建那一刻定死，而槽键是任务级（`WorkspaceRef` 的 `contextId` 不进键）⇒ 子任务 B 复用的就是 A 那个容器、那个 `{root}/task-{T}`。把 clone 放进 `{root}/task-{T}/exec/{leaf}/repo` 之后，A 与 B 都能看到对方目录。**故丙形态能兑现的是「变更不互覆」（各自只写自己的 clone，平台按 clone 提交），兑现不了「互不可见」**——要「互不可见」必须让容器按子任务分开，那就是甲形态（动 `SL-1`）。验收判据因此按**写隔离**读：「并行 agent 变更不互覆」成立即算达标，**不要**再把它读成「读不到对方文件」。
  2. **clone 一旦分开，代提交与合并就必须跨仓搬运**。当前 `ExecutorCommitService` 在 `{root}/task-{T}/repo` 里同时做三件事：算工作区快照（执行方写的）→ 造提交 → 推进 `a{n}`。clone 挪走之后这三件事被劈成两处：快照与提交发生在**执行方 clone** 内（只有那里有它的工作区），而 `a{n}` 的合并点仍在**平台仓**。两者是**两个独立仓库、两套 ref** ⇒ 必须显式 `fetch(执行方 clone, a{n})` 把提交搬进平台仓，`GitMergeCoordinator` 才看得见它。**这不是可省的胶水**：省掉它的症状是 `SOURCE_MISSING`（「执行方没提交」），而归因完全错——它明明提交了，只是提交在另一个仓库里。
  3. **不能给 `GitDispatchPayload` 加「必填」字段**。`missingFields()` 是 `GT-5` 阻塞判据的唯一来源，新增一项就会让**所有在飞的旧任务**（库里 `sub_task.context.gitDispatch` 只有四项）被判「载荷残缺」→ 全部 `BLOCKED`。新增的执行目录字段只能**可选**（不进 `missingFields`），缺省即回落旧行为。
- **★订正五：「本地 bare 仓为源、每 agent clone」里的 clone 源必须是本地路径，不是远端**：从远端再 clone 一次是 6.5s/次（`GT-0` ③ 实测），且要重复认证；本地 clone（`file://` 或直接目录）只做对象库复制。**前提**是平台仓里已经有该执行方的 `a{n}` 分支——它由 `GitDispatchPreparer` 建，故顺序必须是「先建分支 → 再 clone」，反过来 clone 出来的仓库里没有 `a{n}`，代提交会命中「执行者分支不存在」。
- **★订正七：沙箱层真机已验（2026-11-28，`local` profile + IDEA 启动后端），四条前提全部实测成立，并抓出两条新陷阱**：
  - **前置配置**（只改 `application-local.yml`，环境无关项入库、机器路径走 env）：新增 `spec-presets.java`（`maven:3.9-eclipse-temurin-17`）+ `volume-enabled: true` + `volume.workspace-root: ${SANDBOX_VOLUME_WORKSPACE_ROOT:}` + `helloai.git.enabled/allowed-repositories`。**四件事用真实 Spring Binder 验证过**（不是肉眼看 YAML）：`presets=[node, java]`（`node` 未被覆盖）、`java.image` 生效、`volumeEnabled=true`、`git.isAllowed(repo)=true`。
  - **①「不声明 `spec` 会回落 `node`」是错的，实测回落 `python:3.12`**：`application.yml` 从未覆盖 `Spec#image` 的字段默认值，故缺省取的是字段初始化器里的 `python:3.12`。**结论更硬：验收命令必须显式写 `spec: java`**，漏了既不是 node 也不是 java。
  - **②java 规格镜像真机可用**：容器内 `git 2.43` / `mvn 3.9.16` / `java 17.0.20.1` 全部在 PATH，`/workspace` 已挂载且 `drwxrwxrwx`。
  - **③卷双向可见（真机实测，非桩）**：容器内写 `/workspace/x` → 宿主 `{root}/x` 立刻可读；宿主写 → 容器内 `cat` 可读。这条是 `GT-8`「验收脚本写进沙箱再跑」与「验收在合并后的仓库上跑」的地基。
  - **④退出码三档可取回（验收机判据成立）**：`echo hello` ⇒ `0`；`cd /workspace/不存在 || exit 125` ⇒ **`125`**；`exit 7` ⇒ `7`。退出码经 `execd` 的 `/command/status/{id}` 取 `exit_code`，SSE 的 `execution_complete` 事件**不带**退出码——只能查状态，这一点代码里若按 SSE 事件取值会恒为 `null`。
  - **★⑤新陷阱：管道会吞掉退出码（会让验收假通过，必记）**。实测同一条「必然失败的 `mvn test`」：
    | 写法 | 容器 `exit_code` | 验收判定 |
    |---|---|---|
    | `mvn -B test -DskipTests=false`（裸命令） | **1** | FAILED（正确） |
    | `mvn ... 2>&1 \| tail -5` | **0** | **PASSED（假通过）** |
    | `set -o pipefail; mvn ... \| tail -5` | **1** | FAILED（正确） |
    ⇒ **验收命令里不能出现未经 `pipefail` 保护的管道**。这比 `skipTests` 更隐蔽：`skipTests` 至少在日志里印 `Tests are skipped`，管道吞码只留下一条看起来正常的 `BUILD FAILURE` 日志而退出码是 0。**已在闸门侧收口（2026-11-28，见「★订正八」）**：由 `AcceptanceVerifier` 拼命令时无条件前置，不靠声明侧自律。
  - **★⑥`skipTests` 陷阱在真机沙箱中同样成立**：POM 里 `skipTests=true` 时裸 `mvn test` ⇒ `Tests are skipped` + `BUILD SUCCESS` + `exit_code=0`，一个必然失败的用例被判通过。**验收命令必须显式 `-DskipTests=false`**（根 POM 就有 `skipTests=true`，这是本仓的默认值，不是可选项）。
  - **⑦egress 白名单真机可用**：`curl https://repo.maven.apache.org/maven2/` ⇒ `200`；`mvn` 首次拉 surefire/junit 依赖成功（约 2min，与「`timeoutSeconds` 建议 1800」吻合）。
  - **仍未验的一条**：「真实 git 子任务走完整审批链」——本轮验的是沙箱执行层（`GT-8` 验收机的执行前提），`GitBoundarySyncService#onSubTaskApproved` 里的接线仍只有桩用例覆盖。
- **★订正六：丙形态已落地（2026-11-27 晚·十五），落点与三条判据**：
  - **落点**：`{root}/{kind}-{ownerId}/exec/s{subTaskId}/repo`（`WorkspaceLayout.execRepoDir` 是唯一实现，`GitWorkspaceLocator.execRepoDir` 转宿主路径）。容器内即 `/workspace/exec/s{id}/repo`——与平台仓 `/workspace/repo` 只差中间两段，排障时一眼能对上。`subTaskId <= 0` 直接抛异常（否则 `exec/s0` 会让所有异常调用共用一份工作区）。
  - **三处必然伴随项（缺一条就是「半成品」而不是「小改动」）**：①`ExecutorCommitCoordinator` 在**执行方 clone** 里算快照/造提交（留在平台仓算会得到「工作区与父提交相同」的 `UNCHANGED`，被读成「这次没改动」，与事实相反且不报错）；②`GitBoundarySyncService#onSubTaskApproved` 合并前 `GitMergeCoordinator#fetchFrom(平台仓, 执行方 clone, a{n})`；③`DeliverableReader` 排除**整棵** `exec/` 子树（每份 clone 都带 `README.md`，只排到 `exec/s{id}/repo` 这一层不够——`exec/` 下还有别的文件）。
  - **★JGit `clone` 只建 `refs/remotes/origin/*`，不建本地分支（本项目探针实测）**：clone 后本地 heads 只有 `master`，`resolve(Constants.R_HEADS + branch)` 为 `null`，`checkout().setName(branch)` 必抛 `RefNotFoundException`。必须 `setCreateBranch(true).setStartPoint(Constants.R_REMOTES + "origin/" + branch)`，且先判该远端跟踪引用可解析、否则抛可读的 `IOException`（否则报的是「分支不存在」，把人送去查执行方有没有提交）。
  - **★`workDir` 只能可选**：兼容构造 `GitDispatchPayload(4 参)` 保留、`missingFields()`/`complete()` 一行未动——理由见「订正四」第 3 条。
  - **★三条反证均已实测变红**（判据 19，2026-11-27 晚·十五）：①把 `execRepoDir` 注入成「回落平台仓」⇒ `49/5`（5 例红：路径隔离 + 交付物排除）；②删掉 `onSubTaskApproved` 里的跨仓 `fetchFrom` ⇒ `65/2`（恰好新增的 `ExecutorClone` 两例红）；③`DeliverableReader.inRepoSubtree` 只排 `repo/`、漏掉 `exec/` ⇒ `66/1`（`pickShouldIgnoreExecutorCloneSubtree` 红）。**④`ExecutorCommitCoordinator` 的 `if (payload.workDir() != null)` 短路**（提交永落平台仓）⇒ `269/2`（`shouldCommitInExecutorCloneWhenWorkDirDeclared` 与其配对例红）。基线：git 包 **271 例全绿**。
  - **★反证②第一次是「假绿」，原因值得记**：首轮注入（跳过跨仓 fetch）跑出 **67→54 全绿**，因为 `GitBoundarySyncServiceTest` 里所有载荷都用**四参构造**⇒ `workDir` 恒 `null` ⇒ 新分支一次没进过。这正是**判据 39 第二形态**（有实现、零调用方）：代码在、方法在、日志也在，只有把它删掉才知道没有断言依赖它。补的 `ExecutorClone` 两条（搬运成功 ⇒ 远端任务分支真含该提交 / clone 不存在 ⇒ 必须是 `MERGE_FAILED` 而非 `NOTHING_TO_SYNC`）之后反证才成立。**同一形态在同一批里出现三次**（`onSubTaskApproved` 的跨仓 fetch、`ExecutorCommitCoordinator` 的提交目录、`DeliverableReader` 的 `exec/` 排除），只有第一个被首轮反证抓到——另两处是顺着「同一形态复查」逐个补出来的。**教训**：反证必须跑在**能到达那段代码**的用例上，「改了代码 + 用例全绿」不等于「有用例覆盖」；且每加一个「可选字段 + 默认回落旧行为」的分支，就要专门给它造一条**带该字段**的用例，否则默认路径会把新分支整条遮住。同理该用例的夹具也必须 `setCreateBranch(true).setStartPoint("origin/…")`——实现与夹具同时踩同一个坑时，测出来的是同一个错。
- **★订正八：`pipefail` 已在闸门侧收口（2026-11-28，替代「靠声明侧自律」）**：
  - **落点**：`AcceptanceVerifier#verify` 拼 shell 时，把 `PIPE_FAIL_PREFIX` 前置到**第一行**、`cd ... || exit 125` 之前。前置到第一行而不是命令本身，是因为管道吞码的判据是「整条命令的退出码」，只有把它包在同一段 shell 里才生效；写在 `cmd` 里就变成要求声明方每次记得写（判据 40：退出码类闸门必须防「管道吞码」，收口落点应在**闸门拼命令处统一加**，不靠调用方自律）。
  - **降级而不是阻断**：前缀是 `set -o pipefail || echo '[helloai] 警告…' >&2`。镜像若是 `dash`（不支持 `pipefail`，`set -o pipefail` 返回非零）⇒ 记一条警告进输出后**照常执行命令**。若写成 `|| exit 126`，所有带管道的验收会整片变成 `ENVIRONMENT_UNAVAILABLE`，比原缺陷更糟——那是把「判据失效」换成「闸门全停」。
  - **★已知代价（必须让声明方知道，否则会被当成新 bug 报回来）**：`... | head -n` 这类「读几行就关管道」的写法，上游会拿到 SIGPIPE ⇒ 退出码 `141` ⇒ 在 `pipefail` 下判 `FAILED`。而它此前「通过」只是因为退出码被 `head` 覆盖了，**本来就没验过任何东西**（判据 26 反向：把假的绿变红不是退化）。正解是改用 `| tail`（读到底），或在 `expectExitCode` 里显式写 `141`；**不得为了让它变绿而关掉 `pipefail`**。
  - **反证（判据 19）**：把 `PIPE_FAIL_PREFIX` 注入成 `""` ⇒ `AcceptanceVerifierTest` **37 绿 / 2 红**，红的正是 `alwaysPrefixesPipeFail` 与 `pipeFailDegradesWithoutBlocking`；恢复后 39 例全绿。同一批另加了一条「不支持 pipefail 时只留痕」的断言（`firstLine` 含 `|| echo` 且**不含** `|| exit`），否则把降级误写成阻断仍然全绿。
  - **首期边界**：只封这一处（`git acceptanceCommand` 通道）。沙箱里 `internal_*` 工具直调 `exec` 不走这里，它们的退出码语义由工具调用方解释，不属本次范围。
- **★订正九：验收命令不能要求「容器内跑 `mvn test`」——执行沙箱无 JDK / Maven / 网络（2026-11-29 批次 13 实测），已改判据口径**：
  - **先分清两个对象，否则与本项「订正七」直接矛盾**：订正七验的是**验收机**（`AcceptanceVerifier` 显式传 `command.spec()` ⇒ 可拿到 `maven:3.9-eclipse-temurin-17`，`mvn`/`java`/`git` 齐备）；本批实测的是**执行者容器**（`internal_*` 工具走的默认规格）⇒ 两者规格不同，不是同一件事。把「验收机能跑 mvn」当「执行者也能跑」正是这次踩的坑。
  - **实测结果**（`env=local-process`）：`ExecutionPolicy[filesystem=NONE, network=NONE, process=NONE, resource=NONE, credential=NONE]`；`java` / `javac` / `mvn` / `gradle` **全部 not found**；全盘 `find / -name "*.jar"` 计数为 **0**；`repo.maven.apache.org` **DNS 不可解析**；`curl` 全部 `HTTP 000`。
  - **⇒ 结论**：「容器内跑 `mvn test`」类验收标准**在当前执行镜像下是恒 `BLOCKED` 的死结，不是代码问题**（这条也是对「沙箱能不能验 Java」的直接回答：**执行沙箱不能，验收机可以**——定位不同，别混用）。
  - **改判据口径（已落地）**：`GT-8` 的验收标准从「容器内跑两条 `mvn test`」改为**静态一致性判定 + 平台侧承担编译**——校验文件存在、`@Test` 计数 ≥ 3、目标 API 名出现、`pom.xml` 零改动，最后 `echo ACCEPTANCE_OK tests=$n`；编译正确性由平台侧 `mvn -pl <module> -am test-compile` 承担（不带 `-am` 会因本地旧 `common` jar 缺类而报「找不到符号」）。
  - **同批发现并绕过的能力位缺陷（★已于 2026-11-29 补齐写入方）**：`sub_task.context.acceptanceCommand` 的**写入方原先不存在**——`AcceptanceCommand` 的 `parse` / `toMap` 齐全，但全仓 `toMap()` **零调用点**（`grep` 只命中定义行）⇒ 验收机恒读不到命令、一律判 `NOT_APPLICABLE`（判据 40 第二形态：有实现、零调用方）。**修法**（走拆解域主通道，与 `uncertainties` / `attachmentRefs` 同一范式）：`PlanDraftItem` 增 `acceptanceCommand`（`JsonNode` 防御式接收）→ `PlannerDecomposeAsyncServiceImpl#resolveAcceptanceCommand` 归一 → `context.put(SubTaskContextKeys.ACCEPTANCE_COMMAND, ...)`；`planner-decompose.md` 第 11.1 条 + JSON 示例同步。**两条设计取舍**：①**不替模型猜**——只给字符串（如 `"npm test"`）判「未声明」而非补默认 `cwd`/超时/shell 前缀，猜错不报错、只让验收恒过或恒不过，那正是本缺陷的成因；②**测试用读侧真实入口 `AcceptanceCommand.parse()` 回读**，不断言 Map 字面量（断言字面量只能证明「我写了我以为的东西」）。`PlannerDecomposeAsyncServiceImplTest` 70 例全绿（新增 2 例：往返 + 4 种脏形态反例）。
  - **★一个必须分清的严重性分层**：`NOT_APPLICABLE.publishable() == true`（见 `AcceptanceVerifier#publishable`）⇒ 命令未声明时验收闸**是放行的**。所以「通道断了」的后果不是「挡住流程」，而是**该拦的没拦**——劣质代码照样推远端，且不报错。放行未声明本身是合理设计（不是每个子任务都有可执行验收命令，硬拦会卡死），问题只在「想声明却声明不了」这条路是断的。
  - **附属口径**：`cwd` 必须写**执行方真实目录** `/workspace/exec/s{sid}/repo`，不能写 `/workspace/repo`；并对 `/workspace/repo` 追加「必须为空」的显式禁止断言——执行者写错目录这件事，靠提示词约束不住，得让验收机替它兜住。
- **★并发 merge 必须自己串行化，不能靠 JGit 抛「锁被占」（`GT-0` ⑤ 实测，2026-11-26）**：两线程同时 `MergeCommand` 同一 feature→main，T1 成功 `status=Merged`，T2 抛 `JGitInternalException: FileNotFoundException: .git/MERGE_MSG（拒绝访问）`，事后 `.git/index.lock` **不存在**、仓库状态正常。⇒
  - **根因是 Windows 文件句柄独占**（`MERGE_MSG` 写冲突），**不是 git 的锁语义**——所以不能期待「重试就好了」。
  - **该异常跨平台形态不一致**（Linux 上大概率不是 `FileNotFoundException` 而可能是别的），⇒ **绝不能用它作为「可重试」判据**：按它做重试分类，会在服务器（Linux）上直接失效。
  - **正解**：合并入口按 **`taskId`**（不是 `batch_key`，见「订正一」）加**进程内锁**，把「读状态 → merge → 写结果」串成一段。这与 `G-053` 的教训同向（判据 26 反向：能在入口串行化的事，不要指望下游设施替你做）。
- **★订正（research §7.2 jar 级实测）**：**JGit 7.8.1 不支持 linked worktree**——jar 内无 `WorktreeAdd/List/RemoveCommand`，无 `worktrees/` 目录串，`commondir` 不参与仓库打开路径解析。原「JGit worktree 隔离」不可实现。
- **替代形态（A 独立 clone，已定）**：平台建一个本地 bare 仓为源，每 agent `JGit.clone` 一份完整工作区。隔离最彻底、天然规避「同一分支不能两处 checkout」；代价是磁盘 O(repo×agent)，任务内 2~5 agent 量级完全够。**不选** B（JGit+宿主 CLI，引入 git binary 部署前置）与 C（libgit2/JNI，native 多平台分发）。
- **★写者切分（2026-11-24 续研二新增，research §7.9.2；2026-11-27 补一处豁免）**：本地 bare 仓是**缓存 + 合并执行点，不是第二事实源**；每个 ref 只有一个写者——`master` 归人、`helloai/t{taskId}` 归平台、`helloai/t{taskId}-s{subId}-a{n}` 归执行 agent 本人。平台的本地↔远端动作必须叫**「发布」**（单向、只推自有 ref、写前必 fetch、禁 force、ref 白名单限 `helloai/` 命名空间），**禁止**叫「同步」或做双向写同名 ref——实测双向写会静默覆盖提交（research §7.9.1 三条佐证，强推后 `push` 退出码仍为 0）。
  - **★豁免（否则这条切分自相矛盾）**：内部 LLM 在沙箱内**不执行 git**（镜像无 git + 默认禁网，`GT-3` 已收窄）⇒ 它的 `-s{subId}-a{n}` **由平台代 commit**。「`a{n}` 归执行 agent 本人」应读作「归**执行方**——执行方自己写，或执行方不执行 git 时由平台代写」。**唯一不可让渡的一条**是 `t{taskId}`：无论内部还是外部，执行方都不得直推它（那等于绕过合并闸门）。
- **★合并触发点 = 子任务 `DONE` 且审核通过（2026-11-27 明确，此前只写了「合并队列」没写触发事件）**：`-s{subId}-a{n}` → `t{taskId}` 的合并**只在审核通过之后**发起，不由「执行方说做完了」触发。与 `GT-12` 的发布时机同源（`GT-12` 第 2 条「未通过审核不发布」）——**同一个闸门，两个出口**：合进任务分支 + 发布到远端。**失败形态提醒**：若把它做成「子任务 DONE 就合」，未过审代码会立刻进 `t{taskId}`，下游 agent clone 即得，审核等于不存在；且这一错误**不会报错**，只会让「审核」变成事后追认。
- **★合并方向（已定，research §7.6.3）**：合并**只沿派生边单向**——`a{n}` → `t{task}` → 父 `t{X}` → … → `master`；**仅 `depth=0` 根 Task 分支可直连 `master`**，派生分支永不直连。方向唯一 ⇒ 不存在「派生分支与 master 平级、先后不明确」的歧义。
- **★禁 squash**：必须用 `MergeCommand` 真实合并，**squash 会压掉 merge-base** ⇒ 层级不可回溯，回退从「revert 一次 merge」退化成「手工挑文件」。
- **★冲突即中止**：`MergeResult` 非 `MERGED`/`FAST_FORWARD` ⇒ 回 `BLOCKED` 带原因。**不做自动策略**（自动 reroute 会让「哪次合入引入了错误」不可归因）。
- **★执行期派生的 A2 是空位**：`ADR-008` §13.1 规定 A2 冻结、四要素不改、产出由派生任务承担 ⇒ 父分支上那次 merge 必须打 `A2 via Y` 标记，否则 reviewer 会判「A2 缺交付」。
- **重复派生不叠加**：`ADR-008` §13.3 允许同一子任务重复派生（`Y` 失败再派 `Z`）——每次是**新 Task 新分支**（`helloai/t{Y}` / `helloai/t{Z}`），旧分支按遗弃处理，**绝不在同一分支上继续叠 commit**。
- **验收判据**：并行 agent 变更不互覆；合并触发验收机重跑；touchedPaths 冲突串行化生效；隔离由独立 clone 提供而非 worktree；**合并冲突时子任务回 `BLOCKED` 且原因可读**；**派生链三层合并后 master 只看到一次根分支合入**；**平台发布失败（非快进 / 远端已前进）时不覆盖、不静默成功**。

### GT-9 分支集成测试（平台侧取回 → 挂沙箱，非沙箱内 clone）

> **状态**：部分完成 ｜ **剩余动作**：`GT-9` 的**前置缺口已补齐（2026-11-28）**——平台侧「把外部 agent 的远端分支取回本地 ref」这条链路此前**整段不存在**，现已落 `GitRemoteGateway#fetchBranch` + `GitBoundarySyncService#onSubTaskApproved` 的外部 agent 分支。剩：①**G-027 五项前置验证**（无头运行 / 凭证闭环 / 验收机计时 / touchedPaths 可用率 / worker 中断接续）逐项完成并回填；②~~真机（真实远端一次没连过，现只有 JGit 本地 bare 仓的端到端用例）~~ **取回链路已真机验证（2026-11-28）**——真实 Gitee 私有仓上模拟外部 agent 推送执行者分支（带 `Agent-Id`/`SubTask-Id` trailer），再从另一份干净克隆取回，**3/3 PASS**：`FETCHED`（并核对本地 ref 真的落下）/ `ALREADY_LOCAL`（不覆盖）/ `REMOTE_ABSENT`（**没有**被归成 `FAILED`，两者处置相反）。剩：③上层编排（子任务过审 → `onSubTaskApproved` → 取回 → 合并 → 发布）仍未真跑

- **做什么**：对外部 agent 提交后的分支做集成测试 / 调试；G-027 前置待验证项（外部 Agent 无头运行能力 / 代建分支 + 短期凭证闭环 / 验收机容器计时 / touchedPaths 产出可用率 / worker 中断接续）逐项完成并回填。
- **★「谁拉」必须说清（2026-11-27 订正，原表述与 `GT-3` 收窄口径冲突）**：原文写「**沙箱内**拉取 agent 分支」，与 `GT-3` 已收窄的「工具必须是平台侧 JGit，不得假设沙箱内有 git」直接矛盾——预设镜像 `node:20-bookworm-slim` 不带 git，`network-policy` 默认 deny 也拉不到远端。正解是两步：**平台侧 `fetch`（`GT-12A`）→ 目录挂进沙箱**，沙箱内看到的是一份已就位的普通目录。**这不是「换个说法」**：若照原文实现，会在沙箱里 `ProcessBuilder("git", ...)`，直接触发 `G-005` ②（平台代跑第三方脚本）且必然失败在「command not found」。
- **★此前登记的「待开始」是错的（2026-11-28 订正）**：本项按原表述读起来像「补一批集成测试」，实际动手后发现是**缺一段生产代码**——`GitMergeCoordinator#doMerge` 只读本地 `refs/heads/{执行者分支}`，而外部 agent 的提交**从来只在远端**、平台仓里连那条本地 ref 都没有，全仓也无任何代码把它取回来。后果是 `onSubTaskApproved` 对**每一个**外部 agent 子任务都返回 `SOURCE_MISSING`，而该状态的含义是「执行方没提交」——**与事实完全相反**，且报告会把它记成「这条没交代码」。故本项真正的第一笔是补齐取回链路，不是写测试。
- **★取回链路的三条口径（2026-11-28 交付）**：
  1. **`fetchInto` 只刷 `refs/remotes/origin/*`，不建 `refs/heads/*`** ⇒ 合并前必须显式落本地 ref。`fetchBranch` 在 `fetch` 之后用 `RefUpdate` 写 `refs/heads/{branch}` 并逐条判 `Result`（只接受 `NEW`/`FORCED`/`NO_CHANGE`）。**本地已存在就返回 `ALREADY_LOCAL` 且不覆盖**——平台自己可能已经往这条 ref 写过东西，覆盖等于丢提交。
  2. **「远端没这条分支」与「取回过程失败」必须分开**。前者是执行方真的没提交 ⇒ `NOTHING_TO_SYNC`（不是失败、不挂人工标记）；后者是网络/凭证/权限 ⇒ `MERGE_FAILED` + 人工介入。**判据必须用状态位而非匹配异常文案**：JGit 在远端缺 ref 时抛 `TransportException("Remote does not have <ref> available for fetch")`，与「fetch 成功但无跟踪 ref」那条路径的文案完全不同，靠 `message.contains(...)` 永不命中（实测第一版就是这么写的，`fetchBranchReportsAbsentBranch` 首跑红）。
  3. **形态判据必须早于取回**。取回动作会真的写 `refs/heads/{branchName}`：若载荷里的分支名是**任务分支形态**（`helloai/t42`），取回就会在「任务分支恒由平台独占写」的位置造出一条本地 ref，把下游那道形态校验的前提从「不存在且非法」改成「存在但非法」，还白跑一次网络 IO。故 `GitPublishPolicy.isExecutorBranch` 的**位置**前移到取回之前（判据本体仍只有一份，不新写字符串规则）。

- **验收判据**：集成测试基于 agent 最新分支代码（**该代码由平台侧取回，沙箱内不执行 git**）；G-027 V1~V5 各项验证结论回填差距表。
- **证据（2026-11-28）**：`GitRemoteGatewayTest` 新增 `@Nested SingleBranchCloneShape` 5 例（`fetchInto` 在单分支 clone 形态下仍看得见新远端分支 / `fetchBranch` 建本地 ref / 永不覆盖本地 / 报告远端缺分支 / 端到端：不取回 ⇒ `SOURCE_MISSING`，取回后 ⇒ 能合上）；`GitBoundarySyncServiceTest` 新增 `@Nested RemoteExecutor` **3 例**（外部 agent 真 push 到远端 ⇒ 合成并发布且任务分支祖先链含那个 sha / 远端也无该分支 ⇒ `NOTHING_TO_SYNC` 且**不挂**人工标记 / 反向自证：同一夹具不取回必 `SOURCE_MISSING`，走服务后必 `MERGED_AND_PUBLISHED`）。git 包全量 **305 例零失败**（修掉因引入取回而暴露的 1 例回归，见订正二）。**反证五条**（39 例子集）：M1 删「落本地 ref」⇒ **4 红**、M3 把 `REMOTE_ABSENT` 归回笼统 `FAILED` ⇒ **3 红**、M4 去掉形态判据前移 ⇒ **1 红**（红在 `doesNotPublishWhenMergeFails` 的 `ok()==false`：判据晚于取回时非法名会走到 `REMOTE_ABSENT` ⇒ 返回 `NOTHING_TO_SYNC` ⇒ `ok()==true`，即「载荷分支名坏了」被报成「执行方没提交」）、**M5 把远端取回整段短路**（回到 `GT-9` 之前的现场）⇒ **2 红**、M2 去掉 `fetchInto` 的显式 refspec ⇒ **全绿**（见订正二）。★M5 第一次跑只红 1 例，暴露出我写的两条新用例都用 `ok()` 判结果——而 `ok()` 对 `NOTHING_TO_SYNC` 同样返回 `true`，取回被短路时得到的恰恰是它 ⇒ 两条用例在「取回没做」时依然全绿（判据 32 的典型：断言没落在会因该条件改变的那个值上）。改成断言 `outcome == MERGED_AND_PUBLISHED` 后才红 2 例。
- **★两处必须记住的订正（都推翻了我原先的结论）**：
  1. **JGit 的 `setCloneAllBranches(false)` 不会收窄 fetch refspec**。我原先用纯 git CLI `--single-branch` 实验得出「平台仓连对象都取不到、必须改 refspec」，据此在 `fetchInto` 里加了显式 `setRefSpecs(...)`。实测 JGit 下它**仍写 `+refs/heads/*:refs/remotes/origin/*`**（`fetchIntoSeesNewRemoteBranchUnderSingleBranchClone` 首跑红，断言的是「只含 `refs/heads/master`」）。故那行代码**是防御性的、不是缺陷修复**（反证 M2 全绿即证），注释已按此改写——把防御性代码说成修好了某个 bug，比不写注释更坏（判据 26 反向）。
  2. **引入取回会让一条既有用例的前提被改掉**。`GitBoundarySyncServiceTest#doesNotPublishWhenMergeFails` 用「源分支写成任务分支形态」造非法场景，而取回动作把远端那条 `helloai/t42` 取回了本地 ⇒ 合并侧看到「源分支存在但形态非法」。这不是用例写错（它钉的正是「非法源分支不得被当作可合并对象」，判据 35），是**取回步骤越过了判据**——按上面第 3 条口径修正，判据位置前移，用例一行断言未改即恢复绿。

---

## 第 5 步：单向发布（GT-12，承接混合协作；「工作区前进」已提前至第 3 步）

### GT-12 单向发布与工作区前进（拆 `A 前进` / `B 发布`，分两处落地）

> **状态**：部分完成 ｜ **剩余动作**：`A 前进` **代码侧与判据已收口（2026-11-27 晚·十三）**——`fetch` + 仅快进、脏即拒绝（不 stash）、**先 checkout 到目标分支再 FF**（否则 FF 作用在 `master` 上，见下「★A 的两处静默缺陷」）、`headSha` 取工作区 HEAD；三条判据（正常前进 / 幂等 / 不得移动 master）已单测钉住并做过反证。剩**真机**（真实远端一次没连过）。`B 发布`——写前必 fetch、仅快进、`setForceUpdate(false)`、ref 白名单、**显式遍历 `getRemoteUpdates()` 判 `status == OK`** 五条**均已落代码**（`GitRemoteGateway#publish`），剩真机与「远端已前进」的真机反例——**`B 发布` 已真机验证（2026-11-28）**：真实 Gitee 私有仓 **4/4 PASS**（`PUBLISHED` 且 `ls-remote` 核对远端真有该 ref / `UP_TO_DATE` 幂等 / 拒发 `master` 得 `REJECTED_NOT_ALLOWED_NAMESPACE` / 本地无该分支明确失败），错 token 反证为 `not authorized`（排除「发布恒成功」假绿）；`A 前进` 仍只有本地 bare 仓验证；**真机首次触达但被拒（2026-11-29 批次 11）**——时间线 `git_workspace_advance_failed`：`outcome=MERGE_FAILED`、`reason=平台工作区有未提交改动，拒绝快进（不自动 stash——那会让「上次执行的产物去哪了」不可归因）: dir=.../task-2126884607122427905/repo`。**拒绝本身是对的**（这条守卫按设计生效了），但**被拒的原因是上游缺陷**：平台仓里躺着的正是执行者写错目录的那两个文件（`?? secmis-common/src/main/java/com/secmis/common/util/EnvUtils.java` + `?? .../util/`），也就是说 `GT-4⑤` 那条「执行者写 `/workspace/repo`」的缺陷**还会连带把 `A 前进` 一起卡住**——修 `workDir` 注入后平台仓自然保持干净，这段才会通，故本轮不重复修 `A`

- **★落位拆分（2026-11-27，本次排期重排的第三处改动）**：本项原本是「发布 + 前进」打包在第 5 步，但两者方向相反、依赖也相反，打包导致「审外部代码」这条主诉求被排到最后：

  | 半边 | 方向 | 谁需要它 | 新落位 | 理由 |
  |---|---|---|---|---|
  | `A 前进` | 远端 → 平台 | `GT-6` reviewer 验证 | **第 3 步，`GT-6` 前置** | 外部 agent 的提交只在远端，不先取回工作区，reviewer 审的是旧代码且**不报错** |
  | `B 发布` | 平台 → 远端 | 外部 agent clone | 仍第 5 步 | 内部产出必须先过审；发布是「下游 agent 拉得到」的前提，不是「本任务能审」的前提 |

  - **编号不变**：`GT-12` 仍是这一项，只是内部分成 A/B 两段、分两处落地。**不新开 `GT-13`**（新编号要重登记差距表 §0，而语义上本就是同一件事的两面）。
  - **A 向 B 提出的一条要求**：A 已经在做「写前 fetch + 仅快进」，B 的「写前必 fetch」应复用同一段代码——**两处各写一遍必然分叉**（一处判 `getStatus()`、一处只 catch 异常，就是 `GT-0` ⑥ 那个坑）。

- **问题来源**（`research` §7.9）：混合协作时 S1 由内部 LLM 完成、S2 派给外部 agent，而外部 agent 在**另一台机器**上执行、只能从远端取代码。若平台不把内部产出推到远端，外部 agent 拿到的是分叉前的旧基线；反过来若两边都写同名 ref，则静默互相覆盖（§7.9.1 实测：强推后 `push` 退出码仍为 0，被覆盖的提交变为不可达）。
- **做什么**：
  1. **A 前进（先做，落第 3 步）**：子任务边界对平台工作区 `{root}/task-{taskId}/repo`（**目录形态以 `GT-2` 已交付的 `{root}/{kind}-{ownerId}` 为准**；原本文写作 `{root}/{taskId}/repo`，缺 `kind-` 段，两处口径已统一）执行 `fetch` + 仅快进更新（`PullCommand#setFastForwardMode(ONLY)` 或 `MergeCommand` 结果必须 `FAST_FORWARD`）。工作区有未提交改动 ⇒ `BLOCKED` 带原因，**不自动 stash、不丢弃**（stash 会让「上次执行的产物去哪了」不可归因）。
  2. **B 发布（后做，留本步）**：`helloai/t{taskId}` 由平台 push 到远端。**写前必 fetch**（与 A 复用同一段代码）；只接受 `FAST_FORWARD`；`RefSpec.setForceUpdate(false)`；目标 ref 必须在 `helloai/` 命名空间内（ref 白名单，防越权推 `master`）。发布失败（非快进 / 远端已前进）⇒ 重取远端后重算，仍非快进则 `BLOCKED`，**不覆盖、不静默成功**。
  3. **发布时机 = 子任务边界（`DONE` 且审核通过）**，不是每次 commit。未通过审核不发布——外部 agent 拿不到半成品。与 `GT-8` 的合并触发点**同一个闸门、两个出口**（合进任务分支 / 推到远端）。
  4. **写者切分**：`master` 归人、`helloai/t{taskId}` 归平台、`helloai/t{taskId}-s{subId}-a{n}` 归**执行方**（自己写，或执行方不执行 git 时由平台代写——内部 LLM 属后者，见 `GT-8` 豁免）。平台**永不**主动写 `-s*-a*`（代内部 LLM 提交是唯一例外，且落的是它自己的 `a{n}`，不是别人的），执行方**永不**写 `t{taskId}`。
- **★★成功判定不能靠「没抛异常」——这是本任务最大的坑（`GT-0` ⑥ 实测，2026-11-26）**：本地与远端各自在 main 上前进（真分叉，`merge-base` 已确认）后，`RefSpec.setForceUpdate(false)` 下 **`PushCommand.call()` 正常返回、不抛任何异常**，只有逐个检查 `RemoteRefUpdate.getStatus()` 才能看到 `REJECTED_NONFASTFORWARD`（此时 `msg` 为空、`expectedOld` / `new` 都有值，远端 ref 未被改动）。对照实验：原生 `git push` 同样打印 `! [rejected] ... (non-fast-forward)` 而 **`RC=0`**。
  - **后果**：`try { push() } catch (Exception e) { ... }` 这种写法会把「推失败了」当成「推成功了」——**静默失败，以为发布完成实际远端一点没动**，`GT-8` 的合并队列会基于过时的远端状态继续做决策。
  - **正解**：`call()` 之后**必须** `for (RemoteRefUpdate u : result.getRemoteUpdates())` 逐条判 `u.getStatus() == RemoteRefUpdate.Status.OK`，任一非 `OK` 即视为发布失败并带上 `status` 原文；`UP_TO_DATE` 是成功（幂等重投的正常形态），`REJECTED_*` / `NON_EXISTING` 一律失败。
  - **反证已做**：`setForce(true)` 后 `status=OK`、远端被覆盖、被覆盖提交变为不可达（远端 `cat-file -e` RC=128）⇒ 说明 `status` 字段确实反映真实结果，不是摆设。
  - **架构守卫建议**：`setForceUpdate(true)` 全仓零命中（静态检查），防止以后有人为了「让 push 别再失败」顺手打开。**光靠这条不够**——`setForceUpdate` 默认就是 false，真正会漏的是「忘了判定 status」，而那是静态检查抓不到的，只能在评审时盯 `PushResult` 的处理。
- **★`A 前进` 的两处静默缺陷（2026-11-27 晚·十三 修）**——补 `GT-12A` 正向主路径用例时一次暴露两个，都不报错：
  - **缺陷一：FF 合并作用在 `HEAD` 而非目标分支**。后果两条——`master` 被平台推进（违反写者切分「`master` 归人，平台永不写」）；**本地任务分支 ref 纹丝不动** ⇒ 调用方回读拿旧值、reviewer 仍看旧代码并判「这条没做」。根因：`MergeCommand` 永远合并到「当前 HEAD」，不看 `include()` 入参；而平台工作区 HEAD 停在 clone 那条分支，`ExecutorCommitService` 又**刻意永不 checkout**。
  - **缺陷二：`headSha` 取分支 ref 而非工作区 HEAD**。「分支前进了、工作区没跟上」这种半成品状态被掩盖——`GT-12A` 的产物是工作区内容，审计也比工作区快照，两者必须同源。
  - **正解**：先 `checkout` 到目标分支 → 再 FF（与 `GitMergeCoordinator#doMerge` 同一条结论，那处早已留了同样注释）；`headSha` 取 `HEAD`。**「本地原本没有该分支、按远端 tip 新建」算一次生效的前进**，返回 `PUBLISHED` 而非 `UP_TO_DATE`；`ALREADY_UP_TO_DATE` 明确判失败（那是「本地领先远端」，前进等于后退）。
  - **既有用例曾把缺陷写成规格**：`GitRemoteGatewayTest#fastForwardMovesHead` 只断言「HEAD 落在远端提交上」，旧实现恰好满足它（因为就在 master 上 FF）⇒ 绿覆盖缺陷。现已补「master 一位都不能动 / 任务分支 ref 必须前进 / 工作区切到任务分支」三条并列断言，反证注入旧写法 ⇒ 2 例红。
  - **`GT-12A` 原先只有两条「拒绝」用例**（分支不存在 / 工作区脏）——**恒失败的实现同样能让它们全绿**。正向主路径与幂等各补一条。

- **★术语纪律**：平台侧本地↔远端动作一律称**「发布」（publish，单向）**，**禁用「同步」（sync）**——「同步」暗示双向，双向写同名 ref 正是 §7.9.1 分叉的成因。代码命名同此（`GitGateway#publish` 而非 `sync`）。
- **不做什么（边界）**：
  - 不做外部 agent 分支到 `t{taskId}` 的合并（归 `GT-8` 合并队列）；
  - 不做冲突自动解（`GT-8` 已定「冲突即中止」）；
  - 不实现凭证签发（归 `GT-7`；本任务只消费凭证）。
- **前置**：`A 前进` 只需 `GT-2`（工作区存在）+ `GT-7`（远端已有分支）；`B 发布` 另需 `GT-8`（合并方向唯一，否则不知道往哪条发）。**原表述「`GT-1`~`GT-3` 完成后即可开发」只对 `A` 成立**——这是拆两半之后必须跟着改的一句。
- **验收判据**：
  - **`A 前进`**：外部 agent 提交后 `fetch` + 仅快进成功，工作区 HEAD 前进到该提交；**工作区有未提交改动时子任务 `BLOCKED` 且原因可读**；**前进后 diff 基线已重算**（用旧基线会把别人的提交算成这个 agent 的改动）；**构造「远端已前进但本地有未提交改动」的反例，断言 `BLOCKED` 而非静默 stash**。
  - **`B 发布`**：内部 LLM 完成并审核通过后，远端 `helloai/t{taskId}` 前进且含其提交；外部 agent 随后 clone 得到该提交（**无需 agent 自建分支**）；**远端已前进时发布被拒而非覆盖，且这一判定由 `RemoteRefUpdate.getStatus()` 逐条给出、不依赖异常**；`--force` 路径在代码中不存在（静态检查 `setForceUpdate(true)` 零命中）；**构造「远端已前进」的反例，断言发布返回失败而非静默成功**（判据 35：反例必须落在你要禁的那条路径上——不能只测「正常快进能推上去」）。
  - **★两半共用的那条**：`A` 与 `B` 的「写前 fetch」必须是**同一段代码**。若各写一遍，最可能的形态是「A 判了 `getStatus()`、B 只 catch 异常」——`B` 就会静默失败，而 `A` 的测试全绿，掩盖问题。

## 并行轨：部署形态能力（GT-10，不阻塞主链）

### GT-10 app 容器工作区可见性（同路径 bind mount）

> **状态**：部分完成 ｜ **剩余动作**：真机容器验证——`SANDBOX_VOLUME_ENABLED=true` 起栈后 `docker exec helloai-app test -d "$SANDBOX_VOLUME_HOST_PATH"` 为真（判据②）；判据③（`GT-3` 的 diff 在该形态下有内容）随 `GT-3` 就绪后补测

**已交付（2026-11-27）**：`deploy/app/docker-compose.volume.yml` + `deploy/quickstart/docker-compose.volume.yml`（同路径 bind、`${V:?}` fail-fast、刻意不加 `:ro`）；两套 compose 的 app 服务增 `SANDBOX_VOLUME_WORKSPACE_ROOT` 透传；`start.sh`/`stop.sh`/`start.ps1`/`stop.ps1` 在 `SANDBOX_VOLUME_ENABLED=true` 时自动追加 `-f docker-compose.volume.yml`。**实测四条**（`docker compose config`）：①开启后两套部署均展开为 `type: bind` 且 source/target 同路径；②关闭（默认）时 `target: ':'` 命中数为 **0**，即主文件里确实没有那行；③加载 override 但缺 `SANDBOX_VOLUME_HOST_PATH` ⇒ **RC=1** 且点名变量与文件（不是静默降级）；④`start.sh`/`stop.sh` 的 `dc()` 用桩 docker 逐档核对（`true` ⇒ 两文件；`false` / 空 / `.env` 不存在 ⇒ 仅主文件）。**一个踩过的坑**：`docker compose config` 默认**不渲染非活动 profile 的服务**，quickstart 的 `opensandbox-server` 在 `profiles: ["sandbox"]` 下 ⇒ 核白名单必须带 `--profile sandbox`，否则表现为「配置里根本没有 `allowed_host_paths`」，会误判成插值失败。**同日修正（2026-11-27 晚）**：override 原先只认 `SANDBOX_VOLUME_HOST_PATH`，而 GT-2 的推荐形态是 `SANDBOX_VOLUME_WORKSPACE_ROOT` ⇒ 两条链路一分叉，GT-10 就服务不了 GT-2（沙箱挂 `{root}/{kind}-{ownerId}`、app 容器却挂旧 host-path，读到的永远是空目录）。改为**嵌套默认 `${ROOT:-${HOST_PATH:?…}}`（ROOT 胜）**，三档实测：只设 ROOT ⇒ `/data/root:/data/root`、只设 HOST ⇒ `/data/host:/data/host`、都不设 ⇒ **RC=1** 点名变量。

- **问题**：容器部署形态下 **app 进程看不见沙箱工作区**——`deploy/app` 的 app 服务只挂 `helloai-start.jar` + `./logs`，quickstart 的 app 无 volumes（jar 打进镜像）。`SANDBOX_VOLUME_HOST_PATH` 仅作为**字符串**传给沙箱服务（沙箱服务在宿主 daemon 上，能看见），app 容器自身不可见 ⇒ 平台侧 JGit `readFile` / `diff` 全部 `NoSuchFileException`。
- **影响面（已订正，勿再扩大）**：**仅容器部署形态**受影响。
  - 本地 IDEA 直跑 / 本地 docker（app 仍 IDEA 跑）→ **不受影响**，进程即宿主。
  - `deploy/app`（云服务器）、`deploy/quickstart`（一键包）→ **受影响**。
- **解法（已实现）**：`- "${SANDBOX_VOLUME_HOST_PATH:?…}:${SANDBOX_VOLUME_HOST_PATH}"`（**容器内外同一路径** —— 一个变量同时服务 app 与沙箱服务，不引入 `SANDBOX_WORKSPACE_IN_CONTAINER` 第二个键）。**写成 `:?` 而不是 `:-`**：加载了 override 却没配路径属于用法错误，必须当场失败并点名变量；`:-` 会把它变成一个空值的合法挂载。**刻意不加 `:ro`**：`GT-12` 要在这个目录里发布 ref、暂存产物，只读挂载会在发布时才失败（那时部署早就「看着正常」了）。
- **★空值陷阱 [实测]**：该写法**不得**无条件写入主 compose。`V` 为空或未定义时 `docker compose config` **RC=0 不报错**，而是静默退化为：
  ```yaml
  volumes:
    - type: volume
      target: ':'        # 匿名卷挂非法路径
  ```
  ⇒ 必须用**独立 override 文件**（`docker-compose.volume.yml`）承载，`SANDBOX_VOLUME_ENABLED=true` 时才 `-f` 追加：不启用时主文件零影响；启用时正确合并为 `type: bind`（两种情形均已实测）。
- **与主链关系**：**不阻塞** `GT-1`~`GT-3` 的开发（本地形态可完整开发与验收），只阻塞**容器形态的验收**。故列为并行轨，不占第 1~3 步的位置。
- **验收判据**：`deploy/app` 与 quickstart 在 `SANDBOX_VOLUME_ENABLED=true` 下 `docker compose config` 展开为 `type: bind` 且 source/target 同路径（**已实测**）；app 容器内 `test -d $SANDBOX_VOLUME_HOST_PATH` 为真（**待真机**）；GT-3 的 diff 在该形态下均有内容（**待 `GT-3`**）。`SANDBOX_VOLUME_ENABLED=false`（默认）时 compose 展开与升级前**完全一致**（零迁移；**已实测** `target: ':'` 命中 0）。

---

# 4. 验收判据（一行）

> 白名单仓库经 JGit 代 clone 进沙箱 `/workspace/repo`（commit 锁定）→ 执行器经平台侧工具做 git status/diff 审计、约束走 `repoPath` 读取 → 代码文件渐进提交 + 前置校验阻塞缺项 → reviewer 沙箱按提交代码 + 同一规范验证并引用 diff → agent 分支可被拉取做集成测试、独立 clone 隔离、合并触发验收机重跑 → 同一子任务的多次尝试各有分支且旧分支保留为审计证据 → **内部产出在子任务边界单向发布到远端，外部 agent 与后续内部子任务都基于同一最新基线**。**`GT-0` 实测六项出结论 + 五小步全通 + G-027 前置待验证项有结论**，即验收通过。
>
> **形态口径（`GT-10` 限定）**：主链（`GT-0`~`GT-9` + `GT-11`~`GT-12`）在**本地 IDEA 直跑形态**验收即可成立；「云服务器容器形态可用」需在 `GT-10` 收口后补一轮容器形态验收（`deploy/app` 与 quickstart 各一次）。**两种形态的结论分开记，不用本地结论替代容器结论。**
>
> **证据范围口径（`GT-6` 限定，2026-11-26）**：本章判据里的「验证」在后端与前端**不是同一组证据**——后端 = 编译 + `check-arch-freeze` / `verify-*.sh` 规范守卫 + 单测（`ci-gate.sh` 门禁 1~3 真实执行）；前端 = `type-check` + `build` 两项 + **3 个跨端 parity 守卫**（事件码 / 供应商 / 技能词表三源，只覆盖特定词表、非通用规范；`eslint` 不在门禁内）。**前端无测试基建**（无 `test` 脚本、0 个测试文件）⇒ 前端任务评审须显式记「测试：不适用」，**空集不得判通过**；且 **`GT-6` 全绿也不等于「页面正常」**——运行时证据不在本计划范围内（`VU-4` 已裁定排除，改由外部 CLI Agent 标配截图或人工验收承担）。

> **排期口径（2026-11-24 裁定，与视觉验收轴的关系）**：
> 1. **两轴并行、互不为前置**。本计划（`GT-x`，代码配置类证据轴）与 `plan/HelloAI 视觉验收与沙箱浏览器实施计划（2026-11-24）.md`（`VU-x`，界面游戏网页类证据轴）**同时可开工**，两者不共享代码落点（`GT-1` 动 `helloai-execution`/`helloai-shared` 的 git 依赖与仓库白名单；`VU-1` 动 `helloai-core` 的 `AgentTask`/`AgentLoopInput`/`ChatModelToolLoop`）。
> 2. **唯一交叉点在「前端代码任务」**：~~一个前端代码任务的验收 = `GT-6`（静态 + 构建）+ `VU-4`/`VU-5`（运行时与截图），**缺一不可**。~~ **2026-11-26 订正**：`VU-4` 已裁定排除、`VU-5` 不做（平台不做自持浏览器）⇒ 「运行时与截图」不再由平台提供。现口径：`GT-6` 只能回答「改了哪个组件」与「能否构建通过」两项，**「页面是否还正常」平台永远无法自动回答**——须由**外部 CLI Agent 自带浏览器截图 → `uploadArtifact` → reviewer 带图核验**或**人工验收**承接。**禁止把 `GT-6` 通过当作「页面正常」的证据**（属 fail-open）。其余任务形态各走一条轴：纯后端代码任务只需 `GT-6`；纯界面 / 游戏网页任务的运行时证据走外部 Agent 产物。交叉点排期时以「谁先收口谁先跑」为准，不互相阻塞。
> 3. **视觉直读先行不改本计划**：`ATT-2` / `VU-1` 打通后，reviewer 可直读截图，但本计划的 `GT-6` 验收（编译 / 规范命中 / 测试）**不依赖视觉通道**，不得因视觉通道未通而缓办。

# 5. 引用材料

- 调研（形态定案来源）：`research/HelloAI git 能力集成与外部代码任务调研（2026-11-24）.md`
- 并行轴（同一结论的证据轴之一）：`plan/HelloAI 视觉验收与沙箱浏览器实施计划（2026-11-24）.md`（`VU-1`~`VU-10`；**`VU-4` 已裁定排除、`VU-5` 不做、`VU-7` 收缩为仅 image token**——平台不做自持浏览器，运行时界面证据改由外部 CLI Agent 自带截图 → `uploadArtifact` → reviewer 带图核验承担，见 §4 排期口径第 2 条）；事实待核清单 `plan/运行时 UI 验收能力待核清单（2026-11-05）.md`（`RUI-1`~`RUI-10`，其中 `RUI-4`/`RUI-5`/`RUI-6`/`RUI-10` 已随 `VU-4` 撤销失去消费方）
- 差距表：`G-033`（承载体，待办①结论已回填）、`G-027`（Git 线⑤⑥实施承载体）、`G-037`（第 3 项② `repoPath` 为 GT-3 前置）
- 设计：`design/HelloAI 交付编排能力设计.md`、`design/HelloAI 任务约束类型化设计（正式引入）.md`（§4 末行）、`design/adr/ADR-008-task-decomposition-derivation.md`（§13.5 派生链的 git 拓扑）
- 代码落点（`GT-12` 前置勘察）：`PlannerAnalysisServiceImpl#confirmPlan`（`confirmPlan` 唯一放行口，类上仅 `@Service` + `@RequiredArgsConstructor`，无类级 `@Transactional`）、`helloai-job/src/main/java/com/helloai/job/task/PlanAttemptDispatchTask.java`、`ReviewerRecheckTask.java`（异步任务范式）
- 报告：`review/HelloAI G-037 任务约束真机验证报告（内外组对比，2026-11-24）.md`（§5）