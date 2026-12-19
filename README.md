# HelloAI

> **说一次需求，交一支 AI 团队。**

<p align="center">
  <img src="https://img.shields.io/badge/License-MIT-7C3AED" alt="License MIT">
  <img src="https://img.shields.io/badge/JDK-17-orange" alt="JDK 17">
  <img src="https://img.shields.io/badge/Spring%20Boot-3.4.10-6DB33F" alt="Spring Boot 3.4.10">
  <img src="https://img.shields.io/badge/Vue-3.x-4FC08D" alt="Vue 3">
  <img src="https://img.shields.io/badge/协议-MCP-blue" alt="MCP">
</p>

你的电脑上可能已经装了好几个 AI：Trae 写代码、Qoder 改 Bug、Claude Code 跑命令……但它们彼此不认识。拆任务、派活、催进度、验收，全得你自己来。

HelloAI 来替你当这个「项目经理」：

**你在个人工作台说一次需求，它把任务拆开，派给你各台电脑上的 AI 并行去做；做得不合格的，带着具体修改意见打回重做；代码任务走 Git 分支交付、真实 diff 审计；最后整合成一份完整交付，交到你手上。**

全程，你只管说清需求、确认一次方案。

<p align="center">
  <img src="doc/images/gif/full-cycle.gif" alt="HelloAI 全周期：工作台对话 → 转任务 → 细节确认 → AI 拆解草案 → 草案确认分发 → 任务完成 → Git 交付" width="960">
</p>

<p align="center"><sub>一张 GIF 走完全周期：工作台对话 → 转为任务 → 细节确认 → AI 拆解草案 → 草案确认分发 → 任务完成 → Git 交付（真实界面分段录制）</sub></p>

**它和别的 AI 平台有什么不同？**

- **不只用自家的 AI** —— 除了内置模型，它还能调动你其他电脑上的 AI 软件（Trae / Qoder / Claude Code……）同场协作。跨终端、跨厂商，接入不用改它们一行代码
- **不是跑完就算** —— 每件交付都有 AI 质检员逐项验收：不合格就带着具体意见打回返工；反复不过关会主动停下来等你处理，而不是糊弄着交差
- **代码任务走 Git 闭环** —— 每个执行者独立分支，平台取回真实提交做 diff 审计，逐项验收后合并发布；交付面板一眼看清工作区、改动与验收结论
- **只对结果负责** —— 你不用管它怎么拆、怎么派。你要的是结果，它交的也是结果

> 📖 完整定位、行业分工与主流方案对比 → [`doc/产品定位与对比.md`](doc/产品定位与对比.md)

---

## 🎬 快速上手：从一句话到一份交付

### ① 工作台：聊需求，也可以直接贴仓库和分支

- 登录即进**个人工作台**（`/workbench`）：像聊天一样说需求，可以多轮补充、反复修改；输入框旁可带项目上下文（如 `sport-test ⑂ main`）。
- 需求也可以直接带上 **Gitee 开源仓库 + 分支**一起说（例如「`https://gitee.com/xxxx` 的 `master` 分支，帮我……」），AI 会结合仓库代码与项目上下文来澄清。

<p align="center">
  <img src="doc/images/2026-12-19-workbench.png" alt="个人工作台：多轮对话、项目上下文与最近任务" width="860">
</p>

### ② 勾选消息、一键转任务：借鉴微信「转发消息」的多选思路

- 聊清楚后，在任意助手消息下点「**转为任务**」→ 进入**多选模式**：像微信勾选多条消息转发一样，勾选几轮关键对话。
- 底部实时显示「已选 N 条消息 · 合并为 1 个任务」；点「**转为任务**」，这几轮讨论自动合成**一条任务描述**（不是复制粘贴，多轮上下文自动串起来）。

<p align="center">
  <img src="doc/images/gif/workbench-to-task.gif" alt="个人工作台：点转为任务 → 勾选多轮消息 → 合并为一个任务" width="960">
</p>

### ③ 对话新建：细节确认 + Git 意图识别与任务级分支

- 转为任务后，平台把这段对话派生到「**对话新建**」页，继续和 AI 确认任务细节（可以附图说明）；待定项会做成卡片逐条确认（方案、依据、反目标），定下来再出终稿。
- **Git 任务有 AI 意图识别**：识别到可能是「修改仓库代码」时，会二次询问「这是修改仓库代码的任务吗？」。选「是」后按提示补上**仓库凭证**做预检（只用于拉取代码和提交任务结果）；平台会在仓库里新建任务级分支 `helloai/t{taskId}`（如 `helloai/t2133032037943418881`）。


<p align="center">
  <img src="doc/images/2026-12-19-requirement-detail.png" alt="对话新建页：AI 逐项确认细节与取舍" width="860">
</p>

<p align="center">
  <img src="doc/images/2026-12-19-requirement-final.png" alt="需求对话页：方案澄清终稿与已建任务" width="860">
</p>

### ④ AI 任务拆解：确认方案，拆成带依赖的子任务草案

- Planner 先追问边界、范围与取舍，产出「**方案**」终稿（含方案要点、用户选择、反目标）；你确认后点「**创建任务并自动拆解**」，也可以按「直接拆解」一步建任务。
- 拆解在后台进行，完成后任务进入「待确认草案」；点「**审阅草案**」能看到 AI 拆出的子任务草案、优先级与**依赖关系**（如 `#1 → #2 / #3 → #4`）。逐条展开核对，自检通过后再「确认并分发」；拆得不合适可以编辑、细拆、重生成或「拒绝并重拆」；执行中干不完还能二次拆解派生。

<p align="center">
  <img src="doc/images/gif/ai-task-decompose.gif" alt="任务管理 → 审阅草案：AI 拆解出 4 条带依赖的子任务草案并展开核对" width="960">
</p>



### ⑤ 任务分发：内部 LLM、混合协作

- 确认分发后，外部 AI Agent（你终端上的 Trae / Qoder / Claude Code 等，经 MCP 接入）**打卡上班**，在岗等待平台派活；任务也可以交给平台**内置 LLM** 执行，或者两者**混合协作**完成同一任务。
- 任务管理支持**状态筛选**（待规划 / 拆解中 / 待确认草案 / 排队中 / 进行中 / 已完成 / 已取消）与金色 **GIT** 徽标；点描述打开任务详情，「概览 / Git 交付」两个页签一屏只看一件事，弹窗可最大化。

<p align="center">
  <img src="doc/images/gif/task-status-filter.gif" alt="任务管理：按状态筛选，Git 任务带 GIT 徽标" width="960">
</p>

### ⑥ Git 交付闭环：独立分支、真实 diff、逐项验收

<p align="center">
  <img src="doc/images/gif/git-delivery-panel.gif" alt="任务详情 Git 交付：工作区、子任务交付、改动 diff 与验收" width="960">
</p>

### Gitee 交付闭环：独立分支

<p align="center">
  <img src="doc/images/2026-12-19-gitee-task-branch.png" alt="Gitee 仓库：任务交付完成，平台创建的任务级分支 helloai/t2133032037943418881" width="860">
</p>

任务详情 →「Git 交付」页签，四块事实一次看全：

| 区块 | 你看得到什么 |
|---|---|
| **工作区** | 项目 / 仓库、检出分支 `helloai/t{taskId}`、项目主线、HEAD 与 HEAD 提交、队列状态、云端路径 |
| **子任务交付** | 每条子任务按自己的验收 / 审核独立聚合（`verifiedSha → publishedSha`），互不覆盖 |
| **改动** | 提交归属到具体子任务、文件列表 `+新增 / −删除`、绿色 / 红色逐行 diff（按需现算，不落库） |
| **验收** | 机器判：验收类型（自动化 / 结构 / 文档…）、退出码、验收命令、验过的提交 |


> 完整流程文字版 → 见下文「🧬 代码类任务的 Git 闭环」。

---

## 🧱 平台到底管了什么？五个概念

平台不替你写代码，它管的是这五样东西：

| 概念 | 是什么 | 为什么重要 |
|---|---|---|
| **Agent** | 可调度的执行者（内置模型，或你电脑上的外部 AI 软件） | 身份、能力、在线状态、并发与授权都由平台登记，不是一句「模型名」 |
| **Task** | 独立于任何会话的任务资产 | 目标、依赖、验收标准、状态全部落库，换执行者也能接着做 |
| **Team** | 围绕任务临时组织的协作关系 | 开任务时组队、结束即解散，不用长期维护固定编制 |
| **Artifact** | 可传递、可审查的交付物 | 下游按引用取用上游产出，不靠人肉复制聊天记录 |
| **Delivery** | 有验收门槛的交付过程（不是独立领域对象） | 跑完 ≠ 交付完；过质检、过合并、过发布才算数 |

> **上下文可以重新组装，任务状态不能依赖某个 AI 的聊天记录才能恢复。**

<sub>上表是给人看的概念视图；真实领域对象（`Task` / `SubTask` / `Agent` / `Team` / `Artifact` / `Review` …）以 [`doc/HelloAI 项目基线文档.md`](doc/HelloAI%20项目基线文档.md) §4 为准。</sub>

---

## 🚀 快速开始

两种方式，按「你想干什么」选：

| | **一键安装（推荐）** | 源码部署 |
|---|---|---|
| 适合 | 直接跑起来、部署到自己的服务器 | 二次开发 / 调试 / 改代码 |
| 需要 JDK / Maven / Node | ❌ 都不需要 | ✅ 全要 |
| 需要 Docker + Compose | ✅ | ✅（只跑中间件） |
| 需要源码 | ❌ 不用 `git clone` | ✅ 全量 |
| 起步动作 | 一行命令（脚本管道给 bash） | `git clone` → `mvn package` → `npm run dev` |
| 首次耗时 | 5~10 分钟（拉镜像） | 10~20 分钟 |

### 方式 A：一键安装（推荐）

**不需要 JDK / Maven / Node，也不需要先 `git clone`。** 只要 Docker + Docker Compose（v2）。

```bash
curl -fsSL https://gitee.com/undefined_404/helloai/raw/master/deploy/install.sh | bash
```

它会从 [Gitee 发行版](https://gitee.com/undefined_404/helloai/releases) 取 **37 KB** 的 quickstart 包，
铺到 `./helloai`，然后拉起整套栈。`app` / `web` 用**公开 ACR** 上的预构建镜像，匿名可拉、不用登录。
安装脚本默认固定到最新 release（当前 `v0.3.0`），不会跟着 `master` 漂移；要重装某个版本时再显式传 `HELLOAI_REF=v0.3.0`。

> 🔁 **已装旧版本**：先 `cd` 到原安装目录，再执行同一条命令（如 `cd /opt/helloai && curl -fsSL … | bash`）。安装器会就地覆盖脚本与 compose、只同步 `.env` 的两行镜像标签，数据卷与密钥保留。

打开 <http://localhost:8080>（服务器上是 `http://<公网IP>:8080`），默认管理员 **admin / admin123**（仅空库首次启动创建）。**首次登录会强制要求修改默认口令**；部署到可被他人访问的环境前请立即完成改密，并把安全组 / 防火墙来源收紧到你自己的 IP。

> 📌 `v0.3.0`（2026-12-19）是目前最近发布版，**预构建镜像只随 release 发布**。相对 `v0.2.2` 主要新增：首次登录强制改密与安全可靠性整改、LLM 计费收敛为 API Key 按量付费与模型自动发现、需求转任务质量闸（需求规格 / 证据包 / 方案自检）、工作台云项目上下文、Git 交付面板与分支生命周期收口等。

常用参数（都是环境变量，**必须放在管道右侧 `bash` 前面**）：

```bash
# 装到指定目录（默认 ./helloai）
curl -fsSL https://gitee.com/undefined_404/helloai/raw/master/deploy/install.sh \
  | HELLOAI_INSTALL_DIR=$HOME/helloai bash

# 带沙箱（画图 / 技能执行 / Git 交付工作区）；`--` 之后的一切原样传给 start.sh
curl -fsSL https://gitee.com/undefined_404/helloai/raw/master/deploy/install.sh \
  | bash -s -- --with-sandbox

# 可选：校验下载归档的 SHA-256（与发行版 SHA256SUMS 对比）
curl -fsSL https://gitee.com/undefined_404/helloai/raw/master/deploy/install.sh \
  | HELLOAI_SHA256=<sha256> bash
```

> ⚠️ `HELLOAI_REF=v0.3.0 curl … | bash` **是错的**——变量只作用于 `curl`，不会传给管道的接收端，结果会静默按默认固定版本安装（忽略你指定的 tag）。
>
> 🌐 **服务器部署**：容器 80 映射到宿主 **8080**（改 `.env` 的 `HELLOAI_HTTP_PORT` 可换），记得放行该端口。只想自己用就走 SSH 隧道 `ssh -N -L 8080:127.0.0.1:8080 root@<IP>`，防火墙一条都不用开。
>
> 💾 **内存**：核心模式建议 ≥ 3.5 GB；`--with-sandbox` 建议 ≥ 5.5 GB（4 GB 机器请只跑核心模式）。
>
> 🎨 **要画图 / 技能执行**：加 `--with-sandbox`（额外约 1.5 GB，7 个镜像解压后约 1.3 GB；离线归档 932 MB，含 maven 与本地构建的执行镜像）。
>
> 📦 **手动安装 / 断网**：从 [发行版](https://gitee.com/undefined_404/helloai/releases) 下载 `helloai-quickstart-*.tar.gz`，解压后 `./start.sh`（Windows：`.\start.ps1`）；离线镜像包走 `./start.sh --offline`。完整说明见包内 `README.md` 或 [`deploy/quickstart/README.md`](deploy/quickstart/README.md)。

> ⚠️ **前提**：中间件（postgres / redis / rabbitmq / minio）仍从 Docker Hub 拉。国内建议先配好 Docker 镜像加速（`registry-mirrors`），否则这一步可能较慢。

### 方式 B：源码部署（二次开发）

面向本地开发、二次开发。**必须先 `git clone`**，后端构建（Maven）和前端开发服务器（Node）都依赖源码树。

```bash
# 1. 克隆
git clone https://gitee.com/undefined_404/helloai.git && cd helloai

# 2. 启动中间件（PostgreSQL / Redis / RabbitMQ / MinIO / OpenSandbox server）
docker compose up -d

# 3. 启动后端（Flyway 自动建表；本地开发请用 local profile，见下方警告）
mvn clean package -DskipTests
java -jar helloai-start/target/helloai-start-1.0.0-SNAPSHOT.jar --spring.profiles.active=local

# 4. 启动前端
cd helloai-ui && npm install && npm run dev
```

> OpenSandbox 的 server 配置内联在 `docker-compose.yml` 的 `configs.opensandbox-config`，不需要额外准备文件。默认不启用 `/workspace` 卷（沙箱工作区即容器可写层）；要用带卷沙箱时设 `SANDBOX_VOLUME_WORKSPACE_ROOT`，白名单自动取同一个值，改完 `docker compose up -d --force-recreate opensandbox-server`。

访问 `http://localhost:6565/swagger-ui.html` 查看 API 文档。

> ⚠️ **后端默认激活 `local` profile（本地 Docker 开发）**：云服务器联调请在启动参数显式传 `--spring.profiles.active=dev`；不传时不会自动连云上数据源。
>
> 只是想让服务跑起来（不改代码）的话，**用方式 A 就够了**——它连源码都不需要。想把本地构建产物部署到服务器，用 [`deploy/app/docker-compose.yml`](deploy/app/docker-compose.yml)。

> 🩺 **老库升级**：应用启动时会校验 Flyway 历史迁移 checksum；旧库若存在历史漂移（如改过已 apply 迁移），会自动 `repair` 对齐后继续迁移，并在日志留一条 `WARN` 供核对；严格环境可把 `helloai.flyway.auto-repair-on-validate-failure` 置 `false`。

---

## 📸 界面预览

<div align="center">

| 需求澄清终稿 | 任务详情 · 概览 | 任务详情 · Git 交付 |
|:---:|:---:|:---:|
| ![方案终稿](doc/images/2026-12-19-requirement-final.png) | ![任务详情概览](doc/images/2026-12-19-task-detail-overview.png) | ![Git 交付](doc/images/2026-12-19-git-panel.png) |

| 依赖 DAG | 执行迭代 | 子任务详情 |
|:---:|:---:|:---:|
| ![依赖 DAG](doc/images/dag-view.png) | ![执行迭代](doc/images/iteration-view.png) | ![子任务详情](doc/images/subtask-detail.png) |

| 概览 | 任务管理（新版） | Agent 管理 |
|:---:|:---:|:---:|
| ![概览](doc/images/overview.png) | ![任务管理](doc/images/2026-12-19-task-list.png) | ![Agent 管理](doc/images/agents.png) |

</div>

<details>
<summary><b>展开看细节：执行对话流 / 质量看板 / 审查中心</b></summary>

<table>
<tr>
<td width="33%" valign="top"><img src="doc/images/subtask-conversation.png" alt="执行对话流"><br><sub>执行对话流 —— 任务上下文 / 思考 / 产出 / 核验全过程</sub></td>
<td width="33%" valign="top"><img src="doc/images/quality-dashboard.png" alt="质量看板"><br><sub>质量看板 —— 一次通过率 / 返工轮次 / 驳回原因</sub></td>
<td width="33%" valign="top"><img src="doc/images/reviews.png" alt="审查中心"><br><sub>审查中心 —— Reviewer 逐项验收与评分</sub></td>
</tr>
</table>

</details>

<details>
<summary><b>展开：外部 Agent 接入三件套（事件流回放 / 收件箱 / 打卡值班）</b></summary>

<table>
<tr>
<td width="33%" valign="top"><img src="doc/images/event-stream.png" alt="事件流工作台"><br><sub>事件流工作台 —— Agent 事件回放与审计追溯</sub></td>
<td width="33%" valign="top"><img src="doc/images/inbox.png" alt="Agent 收件箱"><br><sub>Agent 收件箱 —— 派单 / 通知 / 返工消息投递</sub></td>
<td width="33%" valign="top"><img src="doc/images/duty-leases.png" alt="Agent 打卡上班"><br><sub>打卡上班 —— 在岗状态 / 会话租约 / 到期时间</sub></td>
</tr>
</table>

</details>

<details>
<summary><b>展开：企业级权限体系（角色 / 接口权限 / 菜单路由）</b></summary>

<table>
<tr>
<td width="33%" valign="top"><img src="doc/images/role-list.png" alt="角色管理"><br><sub>角色管理 —— 超管 / 管理员 / 普通用户 / 游客</sub></td>
<td width="33%" valign="top"><img src="doc/images/permission-list.png" alt="权限管理"><br><sub>权限管理 —— 接口级动作权限与行级数据规则</sub></td>
<td width="33%" valign="top"><img src="doc/images/menu-list.png" alt="菜单管理"><br><sub>菜单管理 —— 侧边栏 / 目录层级 / 路由注册</sub></td>
</tr>
</table>

</details>

更多截图见 [`doc/images/`](doc/images/)。

---

## 🧬 代码类任务的 Git 闭环

代码任务不是「AI 改完贴给你看」。平台把仓库、分支、提交、审核、合并、发布串成一条可审计的链：

```text
平台代 clone 到独立工作区
  → 建一条属于本次执行的分支（可追溯到执行者与任务）
  → 外部 AI 在授权范围内改代码并 push
  → 平台取回该分支，diff 审计落进事件流
  → Reviewer 基于真实提交代码验收（不看描述）
  → 过审后合并到集成分支，单向发布到远端
  → 工作区前进到新基线，任务才允许收尾
```

- **每个执行者独立 clone**，并行改代码互不踩踏（不用 JGit 不支持的 linked worktree）
- **项目级工作区 + 串行租约**：同一项目按队列串行持有工作区，任务状态带「排队中」；需要让位时人工释放（填原因）或等终态自动接续
- **派发前环境校验**：仓库声明 / 沙箱卷 / 执行环境不满足时显式阻塞，不硬派（`GT-5`）
- **凭证不进模型上下文、不进日志**，由平台凭证库短期下发，操作前可预检（`ls-remote`）/ 失败按类型归因
- **审核通过 ≠ 交付完成**：合并 / 验收 / 发布任一步失败，任务挂人工标记停在 `IN_PROGRESS` 等处置，不会假装收尾；详情弹窗「Git 交付」页签实时汇总工作区、子任务交付、改动与验收四块真值
- 该链路已于 **2026-12-01 真机闭环**（外部 AI push → 平台取回 → 审核 → 合并 → 发布）；隔离形态已定为「每执行者独立 clone」，不采用 JGit 不支持的 linked worktree

---

## 🗺️ 功能与路线图

**它已经能做什么**（完整迭代记录见 [`doc/log/`](doc/log/)）

- **个人工作台 → 任务**：多轮对话聊需求（可带项目上下文），勾选多轮消息一键「转为任务」，自动合并为任务描述并进入方案澄清 / 拆解
- **异构协作（核心能力）**：内置 LLM 与外部 AI Agent 同台执行同一个任务——外部 Agent 按「打卡 → 领任务 → 干活 → 提交」的异步模式工作，两边由平台统一派单、统一验收
- **任务编排**：Planner 先追问澄清你的真实意图，再按执行者的能力拆任务；草案支持人工评审与方案选择放行，拆得不合适可以退回重拆，执行中发现干不完还能二次拆解派生
- **质量闭环**：AI 质检员逐项核验，驳回必须给出具体修改意见；重大交付支持双人复核与抽检
- **代码交付**：代码类任务走 Git 闭环——平台代 clone、执行者分支、真实 diff 审计、基于提交代码验收、过审合并并单向发布；任务管理带 GIT 徽标与状态筛选，详情弹窗分「概览 / Git 交付」页签
- **管理能力**：个人工作台、Agent 详情（运行 / 质量 / 执行记录只读聚合）、任务状态筛选、模型配置与密钥管理（加密入库、实时生效）、站内消息中心、全局默认规则、权限体系（RBAC）、额度监控
- **出了问题能兜底**：执行者掉线自动回收重派、反复失败转人工兜底、每一步都有事件流可回放审计；旧库 Flyway checksum 漂移启动自愈
- **开箱即用**：管理端界面 + Docker 一键私有化部署 + 首次登录强制改密

**接下来要做什么**

部分落地、未完成：

- 验收标准自动化：静态判定校验器 + 三态结论（通过 / 不通过 / 无法判定）+ 交付物证据闸已落地；统一的「规则 + 测试 + LLM 评审」决策尚未启动（差距表 `G-007`）
- A2A 兼容层：A 档已落地（取消子任务、`submitResult.parts` 结构化交付、`contextId`、`sessionId` 解耦）；B 档出站 client 与 C 档入站 server 待推进（差距表 `G-036`）

计划中（未开工或条件触发）：

- [ ] 增强跨文档核验：上游产物按引用注入执行环境，不再靠在沙箱里翻文件系统（`G-029`；上游附件注入通道已于 2026-11-26 打通）
- [ ] 技能按场景自动选择：当前由任务 / 对话显式声明，尚无按上下文自动选择层（安装入口已具备）
- [ ] 更多 AI 软件开箱接入：CLI 适配器（命令契约 / 输出解析 / 会话续接），不限于 MCP
- [ ] 沙箱 Provider 真实隔离：Docker / 远程 / K8s；条件触发暂缓，当前未命中触发条件（`G-005`）
- [ ] 外部 Agent 工作详情快照：事后、经审批、可选提交（`G-020`）

> 完整路线图与历史迭代见 [`doc/log/`](doc/log/) 与 [项目基线](doc/HelloAI%20项目基线文档.md)。

---

## 🛠️ 技术细节（给想深入的人）

**Java 17 + Spring Boot 3.4 + Vue 3 + PostgreSQL / Redis / RabbitMQ / MinIO**，Docker Compose 完全私有化。

交互式架构与流程图（可缩放 / 深色模式 / 节点带源码锚点）：

| 主题 | 图 |
|---|---|
| 系统架构（部署视图） | [打开](doc/diagrams/html/helloai-system-architecture.html) |
| 平台任务调度总览 | [打开](doc/diagrams/html/platform-scheduling-flow.html) |
| 子任务状态机（12 态） | [主干](doc/diagrams/html/subtask-state-machine.html) · [派生与重构](doc/diagrams/html/derived-restructuring-branch.html) |
| 主任务与报告状态机 | [打开](doc/diagrams/html/task-report-state.html) |
| LLM 内部执行控制流 | [打开](doc/diagrams/html/llm-internal-execution.html) |
| 沙箱执行与证据审批 | [打开](doc/diagrams/html/sandbox-evidence-approval.html) |
| Planner / Executor / Reviewer | [Planner](doc/diagrams/html/planner-flow-and-state.html) · [Executor](doc/diagrams/html/executor-flow-and-state.html) · [Reviewer](doc/diagrams/html/reviewer-flow-and-state.html) |

> 模块结构与技术栈 → [`doc/技术概览.md`](doc/技术概览.md) · 目标架构 → [`doc/HelloAI 目标架构.md`](doc/HelloAI%20目标架构.md) · 全部文档 → [`doc/README.md`](doc/README.md)

---

## 📚 文档导航

| 你想做什么 | 去哪里 |
|---|---|
| **了解架构设计** | [文档地图](doc/README.md) → 项目基线 / 目标架构 / 设计文档 |
| **接入外部 AI Agent** | [值守手册](doc/manual/executor-duty/manual-assembled.md) — SKILL 生成 / MCP 连接 / 打卡 / 领任务 / 提交 / 心跳 / 排障 |
| **查看任务状态机** | [子任务状态机（12 态）](doc/diagrams/html/subtask-state-machine.html) · [主任务与报告状态机](doc/diagrams/html/task-report-state.html) |
| **浏览交互式架构图** | [doc/diagrams/html/](doc/diagrams/html/) |
| **录制宣传视频 / 做演示** | [宣传视频分镜与录制清单](doc/HelloAI%20宣传视频分镜与录制清单（2026-12-19）.md) |
| **了解适用边界** | [明确边界](doc/HelloAI%20项目基线文档.md)（§14） · [实现差距表](doc/HelloAI%20实现差距表.md) |
| **参与开发** | [代码规范](doc/HelloAI_CODE_STYLE.md) · [项目基线](doc/HelloAI%20项目基线文档.md) |
| **查看迭代记录** | [doc/log/](doc/log/) — 按月归档的功能线汇总 |
| **English** | [README.en.md](README.en.md) |

---

## 🎯 什么任务适合它，什么不适合

**适合**

- 任务能拆成多个有依赖的子任务，而不是一句话就能答完
- 你已经在用多个 AI（不同软件、不同电脑），希望它们协同完成一件事
- 需要过程可追踪、交付要过质量审核
- 代码交付要纳入统一的权限与审核流程

**不太适合**

- 单个 AI 几分钟就能做完的简单任务——拆解、派发与审核的开销大于收益
- 必须秒级响应、不能接受异步调度延迟的交互
- 第三方 AI 不提供可用接入方式，或不允许你授权
- 要求完全无人审核、同时又没有充分自动化测试和权限隔离的高风险交付

> 完整边界与已知限制见 [`doc/HelloAI 项目基线文档.md`](doc/HelloAI%20项目基线文档.md) §14「当前明确边界」，逐项差距见 [`doc/HelloAI 实现差距表.md`](doc/HelloAI%20实现差距表.md)。

---

## ❓ FAQ

**Q：怎么把一个想法最快变成任务？**

A：进「个人工作台」像聊天一样问；聊清楚后点助手消息下的「转为任务」，勾选几轮对话合并成一条任务描述，平台会派生到「对话新建」继续澄清并拆解。也可以在需求对话页点输入框左下角「＋」→「直接拆解」一步出方案并建任务。

**Q：A2A 是什么？HelloAI 和它是什么关系？**

A：MCP 让 Agent 会用工具，A2A 让不同厂商的 Agent 能互相协作。协议标准已经有了，但「谁拆活、派给谁、验收什么、失败怎么兜、事后怎么对账」这一层落地机制仍然缺——这正是 HelloAI 补的位置。目前 Agent 接入走 MCP，A2A 兼容层已在路线图上。

**Q：与 CrewAI / LangGraph / Dify 有什么区别？**

A：一句话：它们解决「如何写 Agent / 编排应用」，HelloAI 解决「**如何管 Agent**」——任务拆解、弹性调度、验收审计、全链路可视化，且基于 Java 企业级技术栈。

**Q：必须装 Java 环境吗？**

A：看你干什么。**一键安装不需要**——只要有 Docker 就行；JDK 17 只在你要二次开发源码时才需要。

**Q：支持哪些大模型？**

A：DeepSeek 实测可用，Moonshot / MiniMax / DashScope 预置。启动后在管理端「系统设置 → 模型配置」填写 API Key 即可，加密存储、实时生效、无需重启。

**Q：接入外部 AI（Qoder / Trae / Codex CLI / Claude Code）要改它的代码吗？**

A：不用。管理端创建 Agent 后一键生成 SKILL 说明，粘贴给外部 AI 执行，即可自动完成注册鉴权 → MCP 连接 → 值班打卡 → 轮询值守。

**Q：数据会离开我的服务器吗？**

A：支持完全私有化部署，任务、产出物、审计记录全部落在你自己的数据库；LLM API Key 经 AES-GCM 加密存入凭证库。任务内容仅会发送给你自行配置 API Key 的大模型服务。

**Q：默认管理员密码是多少？**

A：空库首次启动创建的是 **admin / admin123**；首次登录会被强制要求改密，改完用新口令重新登录。对外暴露前务必完成改密并收紧访问来源。

---

## 🤝 参与贡献

1. Fork → 新建 `feat_xxx` / `fix_xxx` 分支
2. 改代码前读 [`代码规范`](doc/HelloAI_CODE_STYLE.md)；动调度 / 执行链先读 [`Agent_Runtime`](doc/design/Agent_Runtime.md) 与 [`Agent_Event_Stream`](doc/design/Agent_Event_Stream.md)
3. 提交前跑门禁，PR 附输出：

```bash
bash scripts/ci/ci-gate.sh                    # 全量：构建 + 真实单测 + 架构冻结 + 前端
bash scripts/ci/ci-gate.sh --quick --skip-ui  # 快速自检
```

> 高频坑：`JAVA_HOME` 指向 `ms-17.0.19` 会触发 JVM 崩溃（换 17.0.20.1+）；根 POM 默认执行测试（`skipTests=false`），打包镜像时由 Dockerfile 显式 `-DskipTests`。细节见 [`scripts/README.md`](scripts/README.md) §六。

---

## 🙏 致谢

机制与设计参考了 OpenMOSS、AgentTeams、DeepSeek Harness、Vibe-Skills、Octop、Paperclip、OpenSandbox 等开源项目，产品形态对标 Dify / LangGraph / CrewAI 等；文档站由 [Archify](https://github.com/tt-a1i/archify) 生成。

> 完整来源、借鉴程度与落点 → [`doc/参考与致谢.md`](doc/参考与致谢.md)

---

## 📄 许可证

本项目采用 [MIT 许可证](https://opensource.org/licenses/MIT) 开源，详见 [LICENSE](LICENSE)。

---

**Let AI Agents Work as a Team.**

如果这个项目对你有启发，欢迎点个 **Star ⭐** 支持一下；也欢迎来 [Issues](https://gitee.com/undefined_404/helloai/issues) 聊聊你的想法——哪怕只是说说你想让它干什么。
