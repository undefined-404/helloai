// ============================================================
// Git 交付面板数据契约（TaskGitDeliveryPanel）
//
// 现状：后端**还没有** /api/task/{id}/git-delivery 这类聚合端点，
//   本文件按 GT-8 / GT-12 的实现口径 + doc/design/HelloAI 交付编排能力设计.md
//   先行定义字段，由 api/gitDelivery.ts 用 mock 填充。
//   接后端时只换数据来源，面板与类型不动。
//
// 字段注释里的「真值落点」说明接后端时该从哪里取；
// 标「★新增」的是后端目前没有、需随 P1 一起补的字段。
// ============================================================

// AcceptanceKind 复用 entities.ts 的既有定义（对齐后端 com.helloai AcceptanceKind），
// 这里不重复声明——同一事实两处写必分叉。
import type { AcceptanceKind } from './entities'

/**
 * 任务级交付状态（★新增，后端未落地）。
 *
 * 为什么要独立于 TaskStatus：`DONE` 表达「平台执行流程结束」，
 * 而「代码是否已发布、是否等人验收」是另一条轴。混用会让
 * 「任务 DONE 但分支没推出去」看起来像成功。
 *
 * mock 阶段由 api/gitDelivery.ts 直接给值。
 */
export type DeliveryState =
  | 'NOT_REQUIRED'
  | 'PREPARING'
  | 'EXECUTING'
  | 'VERIFYING'
  | 'REVIEWING'
  | 'INTEGRATING'
  | 'READY_FOR_HUMAN'
  | 'HUMAN_ACCEPTED'
  | 'DELIVERY_BLOCKED'

/** 工作区信息：这一份云端代码在哪、检出在什么位置 */
export interface GitDeliveryWorkspace {
  /** 项目名（P1 新增 project 实体后由 project.name 提供） */
  projectName: string
  /** 远端仓库地址（现落在 task.context.repoUrl） */
  repoUrl: string
  /** 项目 id（★新增） */
  projectId: number
  /** 工作区 id（★新增，UNIQUE(project_id, base_branch) 保证同项目同分支只有一份） */
  workspaceId: number
  /** 云端工作区路径（{workspace-root}/workspace-{W}/repo） */
  workspacePath: string
  /** 项目主线，平台自持、永不推远端（如 helloai/main） */
  baseBranch: string
  /** 本任务分支（helloai/t{taskId}） */
  branch: string
  /** 分支当前 HEAD sha（真值落点：JGit repoDir + RevWalk） */
  headSha: string
  /** HEAD 提交标题 */
  headSubject: string
  /** HEAD 提交时间（ISO 8601） */
  headAt: string
  /** 租约持有者（★新增；串行模型里同一 workspace 只有一个） */
  leaseOwner: string | null
  /** 队列位次：1 = 正在执行；null = 不在队列 */
  queuePosition: number | null
  /** 队列总长（位次文案用） */
  queueTotal: number | null
}

/** 单个文件的改动摘要 + 该文件的 unified diff 文本 */
export interface GitDeliveryFileChange {
  path: string
  /** A 新增 / M 修改 / D 删除 / R 重命名 */
  changeType: 'A' | 'M' | 'D' | 'R'
  additions: number
  deletions: number
  /** 二进制文件没有可展示的 diff */
  binary?: boolean
  /**
   * unified diff 文本。
   *
   * ★ 不要落库缓存：baseSha 与 mergedSha 都在库里，打开面板时用 JGit
   * DiffCommand 现算即可。落库会产生「存的 diff 与分支现状不符」的第二事实源。
   */
  diff?: string
}

/** 一段提交的来源归属（哪个子任务、哪个执行者产出的） */
export interface GitDeliveryCommit {
  sha: string
  subTaskId: number
  author: string
  subject: string
  at: string
}

/** 改动区：从基线到合并结果的净变化 */
export interface GitDeliveryChanges {
  /** 合并前基线 sha（真值落点：createRemoteBranch 时的 startSha） */
  baseSha: string
  /** 合并后结果 sha（真值落点：sub_task 上已落的 mergedSha） */
  mergedSha: string
  commitCount: number
  files: GitDeliveryFileChange[]
  commits: GitDeliveryCommit[]
}

/**
 * 验收结果状态。
 *
 * 为什么要拆 NOT_DECLARED / NOT_EXECUTED：
 * 「没声明命令」与「有命令但没跑成」在发布闸门上是两种结论——
 * 前者对代码任务必须拦（`GT-13`，D4），后者一律拦。合成一个
 * NOT_APPLICABLE 会让「没写测试」等于「测试通过」。
 */
export type AcceptanceStatus =
  | 'PASSED'
  | 'FAILED'
  | 'ENVIRONMENT_UNAVAILABLE'
  | 'INCONCLUSIVE'
  | 'NOT_APPLICABLE'
  | 'NOT_EXECUTED'
  | 'NOT_DECLARED'

/** 「验过的提交」与「发出去的提交」是否同一份 */
export type ShaConsistency = 'MATCH' | 'MISMATCH' | 'NOT_PUBLISHED' | 'NOT_VERIFIED'

export interface GitDeliveryReviewer {
  verdict: 'APPROVED' | 'CHANGES_REQUESTED' | 'PENDING'
  agentName: string
  at: string | null
  comment?: string | null
}

/** 验收区 */
export interface GitDeliveryAcceptance {
  kind: AcceptanceKind
  /** 验收命令；AUTOMATED 下为 null 即「该有却没有」 */
  command: string | null
  status: AcceptanceStatus
  /** 进程退出码：0 通过 / 1 失败 / 124 超时 / null 未执行 */
  exitCode: number | null
  durationMs: number | null
  /** 执行环境（镜像名 + 工具链版本） */
  environment: string
  executedAt: string | null
  /** ★新增：这条结论是针对哪个提交得出的 */
  verifiedSha: string | null
  /** 已推送的 sha；未发布为 null */
  publishedSha: string | null
  consistency: ShaConsistency
  /** 输出摘要（失败时是失败日志尾部） */
  outputSummary: string | null
  reviewer: GitDeliveryReviewer
}

export interface GitDeliveryActions {
  canApprove: boolean
  canReject: boolean
  canRerun: boolean
  /** 全部不可操作时的原因，直接展示给用户 */
  blockedReason: string | null
}

/** 面板的完整数据 */
export interface GitDelivery {
  taskId: number
  taskTitle: string
  state: DeliveryState
  /** 是否为代码任务（判据：派发载荷里有没有 git 信息，而非关键词白名单） */
  required: boolean
  workspace: GitDeliveryWorkspace
  changes: GitDeliveryChanges
  acceptance: GitDeliveryAcceptance
  checkoutCommand: string
  actions: GitDeliveryActions
  /** 需要用户知道但不算错误的事实（如「代码任务未声明验收命令」） */
  warnings: string[]
}
