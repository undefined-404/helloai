# HelloAI Gitee 凭证预检对照调研（2026-12-01）

> **状态：Analysis**
> 最后更新：2026-12-01
>
> **结论先行**：
> 1. **Coding Agent 侧基本不做平台级凭证预检**：Codex CLI / OpenHands / Trae / Qoder 依赖运行环境自带的 git 凭据（`gh`、credential helper、环境变量或 IDE 托管），它们不是凭证持有方，出 401 属用户环境问题。Trae / Qoder 闭源，无法看实现；本仓 GT-9 真机观察与之一致。
> 2. **GitOps/CD 侧把「测试仓库连接」做成了一等公民**：Argo CD 有独立的 `TestRepository` RPC，实现就是 `ls-remote HEAD`（不 clone、15s 超时、只对瞬态错误重试）；Flux 用类型化错误（`ErrRepositoryNotFound`）+ 上游 `transport.ErrAuthenticationRequired` 做归因，并在发请求前做本地配置校验。
> 3. **HelloAI 的缺口位置与此对齐**：平台既持有 Gitee token（`sys_config` + AES），又向外部 agent 签发短期凭证，因此需要 Argo/Flux 式的「预检 + 可归因失败」，而不是 Coding Agent 式的「交给环境」。
> 4. **落地形态**：保存凭证时「测试连接」（`POST /api/admin/config/gitCredential/verify`，对齐既有 `verifyWebSearchApiKey` 范式）+ 建分支失败按 `errorKind` 分型（AUTH / 不存在类一次即 BLOCKED，网络类仍走 3 次阈值）。confirmPlan 同步路径保持零网络 IO（GT-7 红线）。

> **Scope**：为 `G-027` V2「凭证闭环」补强「早发现 / 可归因」两件事；不含 SSH 密钥形态、不含 per-repo 多凭证池、不含前端页面（接口先行）。
> **调研口径**：外部结论基于 2026-12-01 直接抓取的开源仓库源码（链接见各节）；Trae / Qoder 为闭源，只能按行为与官方文档描述，不作源码断言。
> **差距锚点**：`G-027`（V2 补强）；关联 `plan/HelloAI git 能力集成实施计划（2026-11-24）.md` §`GT-7`（平台代建分支 + 短期凭证）。

---

# 1. 问题与内部现状

## 1.1 缺口

当前凭证错误只在**业务动作发生时**才暴露：

- 设置页保存 token 时只落库，不做任何校验（[AdminConfigController.java:119](file:///E:/yhzx/1027/helloai/helloai-api/src/main/java/com/helloai/api/controller/AdminConfigController.java#L119) 仅 `saveCredential`）；
- 真正连远端发生在「异步建任务分支」环节，失败只累加计数，第 3 次才 `REMOTE_BRANCH_UNAVAILABLE` ⇒ BLOCKED（[GitRemoteBranchIntent.java:57](file:///E:/yhzx/1027/helloai/helloai-core/src/main/java/com/helloai/core/agent/runtime/git/GitRemoteBranchIntent.java#L57)、[GitRemoteBranchPreparer.java:159](file:///E:/yhzx/1027/helloai/helloai-core/src/main/java/com/helloai/core/agent/runtime/git/GitRemoteBranchPreparer.java#L159)）；
- 失败原因对人不可分型：认证失败 / 仓库不存在或无权限 / 网络 / host 不匹配混在一条 message 里。

## 1.2 可复用设施

| 设施 | 位置 | 说明 |
|---|---|---|
| 凭证解析（设置页 → yml/env → 匿名） | [GitCredentialsProvider#resolve:78](file:///E:/yhzx/1027/helloai/helloai-core/src/main/java/com/helloai/core/agent/runtime/git/GitCredentialsProvider.java#L78) | 三处共用同一挂载点 `applyTo`（[:144](file:///E:/yhzx/1027/helloai/helloai-core/src/main/java/com/helloai/core/agent/runtime/git/GitCredentialsProvider.java#L144)） |
| 认证失败判定 | [GitCredentialsProvider#isAuthenticationFailure:163](file:///E:/yhzx/1027/helloai/helloai-core/src/main/java/com/helloai/core/agent/runtime/git/GitCredentialsProvider.java#L163) | 现有字符串兜底 |
| 白名单 / host 匹配 | `GitRepoConfigStore#isAllowed` / `#resolveCredential` | 设置页白名单非空即只认设置页，fail-close |
| `ls-remote`（已挂凭证） | [GitLsRemoteBranchLister.java:43](file:///E:/yhzx/1027/helloai/helloai-core/src/main/java/com/helloai/core/agent/runtime/git/GitLsRemoteBranchLister.java#L43) | 已有 `setHeads(true)/setTags(false)`，无超时 |
| 「验证不抛异常」接口范式 | [AdminConfigController#verifyWebSearchApiKey:135](file:///E:/yhzx/1027/helloai/helloai-api/src/main/java/com/helloai/api/controller/AdminConfigController.java#L135) | 返回 `success/message`，前端直接展示 |

---

# 2. 外部取证

## 2.1 Argo CD：独立的 `TestRepository` + `ls-remote HEAD`

**接口层**：`reposerver/repository/repository.go` 的 `TestRepository` 按仓库类型分派（git / oci / helm），返回 `VerifiedRepository=false` 并用 `error testing repository connectivity: %w` 包装失败原因。

- 源码：[reposerver/repository/repository.go#L3264](https://github.com/argoproj/argo-cd/blob/master/reposerver/repository/repository.go#L3264)

**实现层**：`util/git/git.go` 的 `TestRepo` 只做三件事——URL 归一化校验、建无工作区客户端、`ls-remote HEAD`：

```go
// ls-remote doesn't need a local checkout, so the client has no root directory.
client, err := NewClientExt(repo, "", creds, insecure, enableLfs, proxy, noProxy)
...
_, err = client.LsRemote("HEAD")
```

- 源码：[util/git/git.go TestRepo](https://github.com/argoproj/argo-cd/blob/master/util/git/git.go)

**可借鉴的四条工程口径**（`util/git/client.go`）：

1. **超时**：`ARGOCD_GIT_REQUEST_TIMEOUT` 默认 15s，统一加在 git 请求上下文上；
2. **只对瞬态错误重试**：internal/timeout/429/EOF/连接重置才退避重试，认证类不重试；
3. **日志脱敏**：`SanitizeRepoURL` 剥掉 URL 内嵌 userinfo 再落日志；
4. **畸形响应的认证提示**：`annotateInvalidPktLen` —— 某些托管方对未认证请求返回 200 + HTML 登录页，底层只报 `ErrInvalidPktLen`，Argo 特意追加提示 `check repository authentication`。Gitee 的私有库也可能返回「非 git 协议内容」，这条对我们是直接警示。

- 源码：[util/git/client.go](https://github.com/argoproj/argo-cd/blob/master/util/git/client.go)

## 2.2 Flux：类型化错误 + 发请求前配置校验

- **类型化错误**：`git.ErrRepositoryNotFound{Message, URL}`（[fluxcd/pkg git/git.go](https://github.com/fluxcd/pkg/blob/main/git/git.go)）；认证失败由 go-git 的 `transport.ErrAuthenticationRequired` 冒泡，上层映射为 `GitRepository` 的 condition。
- **本地预检**：`gogit.Client#validateUrlAndAuthOptions` 在发请求前拒绝「HTTP 上发 Basic Auth」「URL 内嵌凭据」「Basic 与 Bearer 同时给」等组合（[gogit/client.go](https://github.com/fluxcd/pkg/blob/main/git/gogit/client.go)）。
- **运维形态**：失败以 CRD condition + reason 持续可见，而不是一次性报错。

与 Argo 的差别：Argo 保留原始错误文本由 UI 展示；Flux 把「不存在」与「认证」做成不同类型。共同点是**都不让调用方去匹配文案**。

## 2.3 Coding Agent 侧（为何没有可比功能）

| 产品 | 行为 | 依据 |
|---|---|---|
| Codex CLI | 开源（Rust），在用户本地仓库工作，git 认证来自环境的 `git` / `gh`；自身只管理模型 API Key，无仓库凭证预检 | 官方文档（[codex-docs](https://www.codex-docs.com/using-codex/cli/)）、社区指南（[openagents](https://openagents.org/blog/posts/2026-10-12-how-to-install-codex-cli)） |
| OpenHands | 把 `git_provider_tokens` 作为环境变量密钥注入运行时（`ProviderHandler.set_event_stream_secrets`），未见独立连通性验证 | [仓库](https://github.com/OpenHands/OpenHands)、[源码解读](https://zhuanlan.zhihu.com/p/1940824548485347192) |
| Trae / Qoder | 闭源；真机观察：用自身环境凭据 clone/push，平台仅通过 `/api/agent/git-credential` 下发短期凭证 | 本仓 `plan/HelloAI git 能力集成实施计划` §GT-9 真机记录 |

**结论**：它们不做预检，是因为**不承担凭证保管责任**；HelloAI 是凭证持有方 + 签发方，必须补到 Argo/Flux 的水平。

---

# 3. 对照结论与设计修订

| 设计点 | 原方案 | 对照后修订 |
|---|---|---|
| 探针 | `ls-remote --heads` | 保留（可顺带返回 `branchCount`）；认证失败提示与「畸形响应」按 Argo 经验归到 `AUTH_FAILED` |
| 本地预检 | 白名单 / host 匹配 | 吸收 Flux：再拒绝 `http://` 与「URL 内嵌 userinfo」，**零网络失败**，不把凭据发到明文通道 |
| 错误分类 | 六档 `errorKind` | 优先用类型化异常（JGit `NotAuthorizedException` / `NoRemoteRepositoryException`）+ 现有 `isAuthenticationFailure` 兜底；字符串匹配只作最后手段 |
| 重试 | 未定 | 与 Argo 一致：`AUTH_FAILED` / `REPO_NOT_FOUND` / `NOT_ALLOWED` / `HOST_MISMATCH` 不重试；只有 `NETWORK` 走阈值 |
| 阻断策略 | 统一 3 次阈值 | `AUTH_FAILED` / `HOST_MISMATCH` / `REPO_NOT_FOUND` **一次即达阈值**（不自愈）；`NETWORK` 保持 3 次 |
| 日志脱敏 | 已有（provider description 不含密码） | 增加 repoUrl 的 userinfo 剥离；响应只回 `host` |
| 超时 | 10s | 配置化 `helloai.git.probe-timeout-seconds`，默认 10s（Argo 为 15s） |
| confirm 前预检 | 曾考虑同步 ls-remote | **不放入 confirmPlan**（GT-7 同步零网络 IO）；由前端在确认前调 verify 接口 |

---

# 4. 落地方案

## 4.1 接口（对齐 `verifyWebSearchApiKey` 范式）

`POST /api/admin/config/gitCredential/verify`（权限 `config:edit`，永不抛异常）

请求：`{"repoUrl": "https://gitee.com/owner/repo"}`（可省；缺省取白名单唯一一条，否则 `needUrl=true`）

响应：

```json
{
  "success": true,
  "errorKind": null,
  "message": "连接成功（12 个分支）",
  "repoUrl": "https://gitee.com/owner/repo",
  "host": "gitee.com",
  "authMode": "settings",
  "branchCount": 12,
  "elapsedMs": 843
}
```

`errorKind`：

| 值 | 触发 | 处置指向 |
|---|---|---|
| `NOT_ALLOWED` | 不在白名单 / 非 https / URL 内嵌凭据 | 改白名单或仓库地址（本地判，零网络） |
| `HOST_MISMATCH` | 已配 token 但 host 不匹配 | 检查令牌 host 与仓库 host |
| `AUTH_FAILED` | 401/403、认证失败、疑似登录页响应 | token 过期 / 无仓库权限 / Gitee 用户名不真实 |
| `REPO_NOT_FOUND` | 404 / 无权限的私有库 | 地址错误或账号无权限 |
| `NETWORK` | DNS / 连接 / 超时 | 平台出站网络 |
| `UNKNOWN` | 其它 | 附截断后的原始信息 |

## 4.2 组件

1. `GitTransportErrors`（纯函数）：`classify(Throwable)`，遍历 cause 链识别 JGit/go-git 类型异常，兜底 `isAuthenticationFailure`；
2. `GitCredentialProbeService`：本地预检 → `ls-remote`（超时）→ 计时 + 分支数 + `authMode`；永不抛异常；
3. `GitLsRemoteBranchLister` 增加带超时重载（预检用）；
4. `AdminConfigController#verifyGitCredential` 薄封装。

## 4.3 建分支链路的整合

- `GitRemoteGateway` 的 `FetchResult` / `PublishResult` / `CreateBranchResult` 携带 `Kind`（可空），在 catch 处填充；
- `GitRemoteBranchPreparer` 失败时：
  - 写 `task.context.gitRemoteBranchLastError = {kind, message, at}`；
  - `AUTH_FAILED` / `HOST_MISMATCH` / `REPO_NOT_FOUND` ⇒ 直接把失败计数置到阈值（一次即 BLOCKED，precheck 来源）；
  - `NETWORK` ⇒ 保持 +1 计数的 3 次阈值；
- 时间线 payload 增加 `errorKind`，`blockedReason` 按 kind 分型。

---

# 5. 测试与验收

**单测**
- `GitTransportErrorsTest`：认证 / 404 / DNS / 超时 / 未知 五类异常链；`isAuthenticationFailure` 兜底。
- `GitCredentialProbeServiceTest`：白名单拒绝与 host 不匹配（断言 0 次网络调用）；成功（分支数/耗时）；lister 抛认证类 → `AUTH_FAILED`。
- `GitRemoteBranchPreparerTest`：AUTH 类一次达阈值 + `lastError` 落库；NETWORK 类仍三次。
- `AdminConfigController` 薄封装无需单测（与 `verifyWebSearchApiKey` 同形）。

**真机验收**
1. 设置页/接口用错误 token → `AUTH_FAILED`，message 指向检查项；
2. 改对 token → `success=true`、`branchCount>0`、`elapsedMs` 合理；
3. 白名单外仓库 → `NOT_ALLOWED` 且无网络；
4. 建分支遇认证失败 → 首轮即 BLOCKED（不再等 90s），`blockedReason` 可读。

---

# 6. 与现有代码的差异与风险

- **不改** `GitCredentialsProvider` 的三处共用语义，预检只是新消费方；
- **不改** `confirmPlan` 同步路径（GT-7）；
- **风险**：Gitee 对无权限私有库可能返回 404 而非 403 —— `REPO_NOT_FOUND` 文案必须写「不存在或当前账号无权限」；
- **风险**：预检接口是管理员触发的出站请求，需限频与 10s 超时；白名单先判避免成为探测任意地址的通道（SSRF 面收敛到白名单）。

# 7. 开放问题

1. 缺省 `repoUrl` 取「白名单唯一一条」还是必须显式填？（当前方案：唯一一条则用之，否则 `needUrl=true`）
2. 设置页前端按钮是否本批实现？（当前方案：接口先行，前端后补）

---

# 8. 意图识别 vs 显式声明（2026-12-01 补：`/git-change` 设计输入）

> 触发：工作台转任务没有仓库入口，规划阶段无法判定「这条需求要不要动 git 仓库」，凭证预检也就没有触发点。用户提出两层方案（LLM 意图分析 + 显式命令保底），本节补外部取证。

## 8.1 取证

### 8.1.1 Aider：目录即仓库，缺仓库主动询问

官方 Git 集成文档原文：

> Aider works best with code that is part of a git repo.
> It asks to create a git repo if you launch it in a directory without one.

- 仓库来源 = **当前工作目录**；不是从需求文本推断。[实测·文档：aider.chat/docs/git.html]
- 缺仓库时是**交互询问**（创建/不创建），不是静默降级。
- 引用：[aider.chat/docs/git.html](https://aider.chat/docs/git.html)（文档原文，未跑源码）

### 8.1.2 Codex CLI：显式 environment selection + fail-close 校验

`codex-rs/core/src/environment_selection.rs` 里，仓库/执行环境通过 **显式 selection** 传入，并在边界处校验：

```rust
environment_manager
    .get_environment(environment_id)
    .ok_or_else(|| {
        CodexErr::InvalidRequest(format!("unknown turn environment id `{environment_id}`"))
    })?;
```

- 未知 environment id、重复 id、超长 cwd（>8KB）都直接 `InvalidRequest`；[实测：`codex-rs/core/src/environment_selection.rs:143/162`（2026-12-01 main）]
- 没有任何「根据 prompt 文本猜要不要用某个仓库」的逻辑；
- cwd / workspace roots 都是显式字段。

- 引用：[codex-rs/core/src/environment_selection.rs](https://github.com/openai/codex/blob/main/codex-rs/core/src/environment_selection.rs)

### 8.1.3 OpenHands Cloud：先 OAuth 绑账号，再显式选仓库

官方 Cloud 入门文档：先 `Log in with GitHub / GitLab / Bitbucket` 并授权 App，然后在 UI 中针对具体仓库开始会话。

- 仓库访问权来自**显式授权动作**；[实测·文档：docs.openhands.dev/usage/cloud/cloud-ui]
- 不会在对话中「推断用户想改哪个仓库」。[推断：基于文档行为，未读其协议代码]

- 文档：[docs.openhands.dev/usage/cloud/cloud-ui](https://docs.openhands.dev/usage/cloud/cloud-ui)

### 8.1.4 GitOps 侧（见 §2）

Argo CD `TestRepository`、Flux 类型化错误，同样是「仓库显式声明 + 校验可访问」，没有意图推断。

## 8.2 结论

1. **主流开源没有「LLM 判断需求是否要改 git 仓库」的成熟实现**。[推断：基于 Aider / Codex / OpenHands / Argo / Flux 的公开文档与源码取证，未穷举全网]它们把「哪个仓库」做成显式输入（cwd / environment id / repo picker / OAuth 授权），并做 fail-close 校验。
2. LLM 在 agent harness 里的用途是**任务类型路由**（plan/edit/web 等）与澄清提问，**不触发凭据类副作用**——凭据动作必须有确定性闸门。
3. 因此 HelloAI 的取法是：**显式 `/git-change` 为主路径（确定性），LLM 意图分析只做提示/预填/澄清，关键字预筛只做加速**。三者顺序不能反。

## 8.3 对设计的直接约束

- 意图分析输出必须**可回读、带证据片段**，低置信/多仓库时必须追问，不得静默选择；
- 未显式声明仓库时，平台不得凭意图结果自动创建「可派发的 git 任务」；
- 预检（`ls-remote`）发生在**显式仓库声明之后**，且对白名单外地址零网络拒绝。

