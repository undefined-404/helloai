# HelloAI 平台 Key 单行覆盖轮换实施计划（2026-12-12）

> **状态：Done** — `PK-1`~`PK-5` 全部完成（目标单测 45 例 / API 编译 / `vue-tsc` / 三方守卫 / 后端重启后真机复验 / 前端弹窗实测）；2026-12-13 归档。
> **范围**：平台级（PLATFORM）API Key 轮换由「旧行转 EXPIRED + 插入新 ACTIVE 行」改为「原地覆盖同一行」；随之退役多 Key 主备（`M-7` 批量入库的备位 / `M-8` 手动切换、停用、顶替）与同 Key 指纹判重。Agent 级凭证轮换语义不变。
> **差距锚点**：`G-064`（平台 Key 单行覆盖轮换）；结构性替代 `G-063` 的判重放行解法。
> **最后更新**：2026-12-12
> **提交**：`0a54d974`（推送由用户手动执行）。
> **本文约定**：逐项定义、状态与剩余动作**以 §3 任务表为唯一事实源**。

---

# 0. 目标与范围

## 0.1 要解决的问题

2026-12-12 用户裁定：平台 Key 只需保留**一把**；轮换多少次都只覆盖当前行、不累积历史行。现实现每次保存都把旧 ACTIVE 转 EXPIRED 再插新行，既产生历史行，也与「EXPIRED 不可启用 + 判重含 EXPIRED」组合出 `G-063` 的恢复互锁。

## 0.2 步骤

| 步骤 | 任务 | 出口 |
|---|---|---|
| 第 1 步 | `PK-1` 轮换原地覆盖 | 同一 provider 永远一行 ACTIVE，保存多次不增行 |
| 第 2 步 | `PK-2` 批量保存收敛为最后一把 + 判重退役 | 批量文本以最后一把为准；服务内无 `existsFingerprint`/`backfillFingerprints` |
| 第 3 步 | `PK-3` 退役多 Key 主备后端 | `activate`/`deactivate`/备位写入/继任顶替删除；删除保留软删；平台 revoke 明确拒绝 |
| 第 4 步 | `PK-4` 前端管理 Key 单行化 | 管理弹窗只剩当前行 + 删除；切换/停用/备位提示移除 |
| 第 5 步 | `PK-5` 单测、守卫与存量清理 | 目标单测全绿；三方守卫全绿；`s` 测试行软删 |

## 0.3 边界（不做）

- 不做 Agent 级凭证轮换调整（仍为 EXPIRED 历史语义）。
- 不做 Key 有效性保存前探测（误存无效 Key 仍会覆盖当前 Key，靠重新保存恢复）。
- 不做 `credential_vault` 表结构变更。

---

# 1. 当前进度总览

| 编号 | 项 | 状态 | 剩余动作 |
|---|---|---|---|
| `PK-1` | 轮换原地覆盖（后端） | 已完成 | — |
| `PK-2` | 批量最后一把 + 判重退役 | 已完成 | — |
| `PK-3` | 退役多 Key 主备后端 | 已完成 | — |
| `PK-4` | 前端管理 Key 单行化 | 已完成 | — |
| `PK-5` | 单测、守卫与存量清理 | 已完成 | — |

---

# 2. 剩余工作清单

见 §3 各任务「剩余动作」列。

---

# 3. 分步实施与验收

## `PK-1` 轮换原地覆盖

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：`CredentialVaultServiceImpl.rotatePlatformApiKey` 改为：存在 ACTIVE 行 ⇒ 用 `lambdaUpdate` 原地更新 `encrypted_value / secret_ref / fingerprint / remark`（CAS 锁 ACTIVE），返回同一行；无 ACTIVE ⇒ 插入新行。`rotateAgentApiKey` 保持原「旧行转 EXPIRED + 新行」不变。
- **验收判据**：连续保存 N 把只保留一行；行 id 不变；审计记 ROTATE；旧密文不再留存。

## `PK-2` 批量保存收敛为最后一把 + 判重退役

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：`PlatformProviderConfigServiceImpl.saveApiKey` 去掉 `backfillFingerprints` + `existsFingerprint` 判重，直接轮换；`saveApiKeys` 取拆分结果最后一把调用 `saveApiKey`。删除 `CredentialVaultService.existsFingerprint` / `backfillFingerprints` 及其单测。
- **验收判据**：批量输入以最后一把为准；重复保存同一把仍成功（覆盖为同值）；无判重调用残留。

## `PK-3` 退役多 Key 主备后端

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：
  - 删除 `activatePlatformApiKeyCredential` / `deactivatePlatformApiKeyCredential` / `saveDisabledPlatformApiKeyCredential` 及 `requireStandbyForSuccession` / `demoteActive` / `promoteStandby`。
  - `deletePlatformApiKeyCredential` 简化为直接软删（不再顶替）。
  - 删除控制器 `activateApiKeyByProviderIdAndCredentialId` / `deactivateApiKeyByProviderIdAndCredentialId` 端点与 `PlatformProviderConfigService.activateApiKey/deactivateApiKey`。
  - `revokeCredential` 平台级 ACTIVE 分支改为明确拒绝，提示走删除或覆盖（旧通用端点不再可绕过）。
- **验收判据**：仓库内无上述方法引用；删除唯一行后 provider 变为未配置且可重新保存。

## `PK-4` 前端管理 Key 单行化

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：`ProviderApiKeysDialog.vue` 去掉「设为启用 / 停用」按钮、备位统计与顶替提示，仅保留当前行信息 + 删除；`paths.ts` / `api/settings.ts` 删除 activate/deactivate。
- **验收判据**：`vue-tsc` 通过；弹窗仅显示当前 Key 与删除。

## `PK-5` 单测、守卫与存量清理

> **状态**：已完成 ｜ **剩余动作**：—

- **做什么**：重写受影响单测（轮换原地覆盖、批量最后一把、删除无顶替、平台 revoke 拒绝）；`s` 测试行（`2131410309177413634`）走管理端删除接口软删；跑目标单测与三方文档守卫。
- **验收判据**：目标单测全绿；`verify-plan-status` / `verify-doc-gap-table` / `verify-provider-catalog-parity` 全绿。
