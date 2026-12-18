import request from './request'
import { paths } from './paths'
import type { AxiosResponse } from 'axios'
import type { ArtifactItem, AssistantConversationPage, AssistantProfile, ChatAttachmentItem, ClarifyConversationDetail, ClarifySelection, CompactResult, ContextUsage, GitIntentAssessment, GitPreflightResult, LlmModelOption, PlannerOption, RequirementConversation, SkillRunStatus, Task, LongId, Workbench } from '@/types'

// V29 对话式需求澄清: 每轮走一次 LLM，耗时远超全局 30s，create/send/retry 单请求覆盖 timeout
// v1.1 修复: 澄清会话 ID 为 Snowflake 长整型，URL/比较一律按 string 处理防 JS Number 精度丢失
// V39: create 支持 initialMode（'CHAT' 自由对话缺省 / 'CLARIFY' 方案澄清快捷直达）
// V46: initialMode 已废弃，新会话始终 CHAT 模式

/**
 * 单轮「走 LLM」请求的超时。
 *
 * <p>2026-10-27 由 120s 提到 300s：选技能的请求会同步跑完整条渲染链
 * （建沙箱 → 注入技能包 → node 渲染 → 回读产物）。布局门失败时后端会
 * 重新生成 spec 再渲染、仍失败再降档 standard 重渲（见 ConversationSkillRunner），
 * 最坏 85~170s。继续用 120s 会在重试中途 abort —— 后端成功落库、前端却报超时，
 * 用户看不到结果，比直接失败更糟。</p>
 *
 * <p>为什么抽成常量：此前 5 个接口各写一个 120_000，改一处漏一处必然分叉。
 * 上限约束在 nginx（nginx.server.conf 对对话类接口配了 proxy_read_timeout
 * 300s / 3600s），所以 300s 不会先被网关掐断。</p>
 */
const LLM_TIMEOUT_MS = 300_000

/** 上传不涉及 LLM，维持短超时（大文件另由后端限制）。 */
const UPLOAD_TIMEOUT_MS = 120_000

/**
 * 助理单轮的可选能力（R4）。
 *
 * <p>与需求澄清链路同名字段同语义：{@code webSearchEnabled} 为会话级联网搜索开关，
 * {@code skill} 取 {@code planner}/{@code task}/{@code pkg:<技能包名>}，
 * {@code attachmentIds} 为本轮参与的附件 id（不传 = 交给后端按提问判定）。</p>
 */
export interface AssistantRoundOptions {
  webSearchEnabled?: boolean | null
  skill?: string | null
  attachmentIds?: string[] | null
  clientToken?: string | null
  /**
   * 本轮钉住的 LLM 模型（`provider:model`，无角色）。
   *
   * <p>与 {@code plannerAgentId} 分工：Planner 决定「谁扮演助理」，modelType 只决定
   * 「用哪个模型答」。为 null 时沿用 Planner Agent 绑定的模型（老会话口径）。</p>
   */
  modelType?: string | null
  /** GT-14-F2：新会话绑定的工作区（项目上下文随首条消息落库）；已有会话追加时忽略 */
  workspaceId?: LongId | null
}

export const clarifyApi = {
  // 显式「整理成方案」：直接以 CLARIFY 模式建会话并跑首轮，不产生 CHAT 确认卡
  createClarify(message: string, plannerAgentId?: LongId | null, webSearchEnabled?: boolean | null,
                clientToken?: string | null, workspaceId?: LongId | null) {
    return request.post<unknown, ClarifyConversationDetail>(
      paths.clarifications.createClarify,
      { message, plannerAgentId: plannerAgentId ?? null, webSearchEnabled: webSearchEnabled ?? null,
        clientToken: clientToken ?? null, workspaceId: workspaceId ?? null },
      { timeout: LLM_TIMEOUT_MS })
  },
  // 新建会话（首条用户消息触发一轮 LLM；plannerAgentId 空=系统自动选择；新会话始终 CHAT 模式）
  create(message: string, plannerAgentId?: LongId | null, webSearchEnabled?: boolean | null,
         clientToken?: string | null, workspaceId?: LongId | null) {
    return request.post<unknown, ClarifyConversationDetail>(
      paths.clarifications.create,
      // clientToken：新会话首句前上传的附件临时归属，建会时后端按 token 认领（可空）
      { message, plannerAgentId: plannerAgentId ?? null, webSearchEnabled: webSearchEnabled ?? null,
        clientToken: clientToken ?? null, workspaceId: workspaceId ?? null },
      { timeout: LLM_TIMEOUT_MS })
  },
  // 追加用户消息并走一轮 LLM 澄清（可附 V33 结构化选项回答快照）
  send(id: LongId, message: string, selectedOptions?: ClarifySelection[] | null) {
    return request.post<unknown, ClarifyConversationDetail>(
      paths.clarifications.send(id),
      { message, selectedOptions: selectedOptions?.length ? selectedOptions : null },
      { timeout: LLM_TIMEOUT_MS })
  },
  // PA-11 助理对话：新建并跑首轮（检索增强，同步返回）
  // R4：补齐「联网搜索 / 技能 / 附件」三项能力——此前助理链路只收 message + plannerAgentId
  assistantCreate(message: string, plannerAgentId?: LongId | null, options?: AssistantRoundOptions) {
    return request.post<unknown, ClarifyConversationDetail>(
      paths.clarifications.assistantCreate,
      {
        message,
        plannerAgentId: plannerAgentId ?? null,
        webSearchEnabled: options?.webSearchEnabled ?? null,
        skill: options?.skill ?? null,
        attachmentIds: options?.attachmentIds ?? null,
        clientToken: options?.clientToken ?? null,
        modelType: options?.modelType ?? null,
        workspaceId: options?.workspaceId ?? null
      },
      { timeout: LLM_TIMEOUT_MS })
  },
  // PA-11 助理对话：追加一轮（检索增强，同步返回）
  assistantSend(id: LongId, message: string, options?: AssistantRoundOptions) {
    return request.post<unknown, ClarifyConversationDetail>(
      paths.clarifications.assistantSend(id),
      {
        message,
        webSearchEnabled: options?.webSearchEnabled ?? null,
        skill: options?.skill ?? null,
        attachmentIds: options?.attachmentIds ?? null,
        modelType: options?.modelType ?? null
      },
      { timeout: LLM_TIMEOUT_MS })
  },
  // PA-11 从助理对话显式创建需求会话（返回新会话 id 字符串，防精度丢失）
  assistantCreateTaskFromContext(id: LongId, forkedFromMessageId?: LongId | null,
                                 selectedMessageIds?: Array<string | number>) {
    const query = forkedFromMessageId != null && forkedFromMessageId !== ''
      ? `?forkedFromMessageId=${encodeURIComponent(String(forkedFromMessageId))}`
      : ''
    return request.post<unknown, string>(
      paths.clarifications.assistantCreateTaskFromContext(id) + query,
      selectedMessageIds ? { selectedMessageIds } : undefined)
  },
  // PA-12 上下文窗口占用
  contextWindow(id: LongId) {
    return request.get<unknown, ContextUsage>(paths.clarifications.contextWindow(id))
  },
  // PA-12 手动压缩上下文
  compact(id: LongId) {
    return request.post<unknown, CompactResult>(paths.clarifications.compact(id), null,
      { timeout: LLM_TIMEOUT_MS })
  },
  // 重试上一轮 LLM（仅当最后一条是用户消息，即上轮 LLM 失败时可用）
  retry(id: LongId) {
    return request.post<unknown, ClarifyConversationDetail>(
      paths.clarifications.retry(id), null, { timeout: LLM_TIMEOUT_MS })
  },
  // V50 编辑已发送的用户消息并重跑（对齐 ChatGPT/DeepSeek/Kimi：编辑 → 截断 → 从该点重答）
  editMessage(id: LongId, messageId: LongId, newContent: string) {
    return request.post<unknown, ClarifyConversationDetail>(
      paths.clarifications.editMessage(id, messageId),
      { message: newContent }, { timeout: LLM_TIMEOUT_MS })
  },
  // V39 切换到方案澄清模式：置位 + 一轮 LLM 基于全量历史产终稿草案/结构化追问（V40 起前端无按钮入口，保留供内部/测试）
  // V40.2 /planner 斜杠命令入口：message 为命令后附加文本（落库进上下文后再切，不传则为纯切换）
  toClarify(id: LongId, message?: string | null) {
    return request.post<unknown, ClarifyConversationDetail>(
      paths.clarifications.toClarify(id),
      { message: message ?? null }, { timeout: LLM_TIMEOUT_MS })
  },
  // V39 切回自由对话模式：仅置位，不调用 LLM（V40 起前端无按钮入口，保留供内部/测试）
  toChat(id: LongId) {
    return request.post<unknown, ClarifyConversationDetail>(
      paths.clarifications.toChat(id))
  },
  // Planner 下拉选数据源（平台内 PLANNER 可选 + 在班外部 Agent 置灰）
  plannerOptions() {
    return request.get<unknown, PlannerOption[]>(paths.clarifications.plannerOptions)
  },
  /**
   * 工作台 Composer「选模型」候选：已注册的**纯 LLM 模型**（无角色）+ 有效性标记。
   *
   * <p>不走 {@link plannerOptions}：工作台选模型、需求对话选带角色的 Planner，
   * 两者候选集来源不同（{@code llm_provider_model} vs Agent 名册），合并会两头都不准。</p>
   */
  llmModelOptions() {
    return request.get<unknown, LlmModelOption[]>(paths.clarifications.listLlmModelOptions)
  },
  // PA-3 当前用户活跃的助理身份（读取面；后端按用户置顶→…→默认兜底）
  assistantProfile() {
    return request.get<unknown, AssistantProfile>(paths.clarifications.assistantProfile)
  },
  // PA-5 我的产物聚合读取（会话附件 + 子任务执行产物两源归一，按时间倒序）
  myArtifacts(limit?: number) {
    return request.get<unknown, ArtifactItem[]>(paths.clarifications.myArtifacts, {
      params: limit ? { limit } : undefined
    })
  },
  // PA-4 个人工作台聚合读取（身份卡 + 最近任务 + 产物 + 项目历史，一次拉齐）
  workbench() {
    return request.get<unknown, Workbench>(paths.clarifications.workbench)
  },
  // 会话列表（按创建时间倒序，LIMIT 50）
  // kind：需求会话 / 助理会话共用存储，读取侧分流；缺省由后端按 REQUIREMENT 兜底
  list(kind?: 'REQUIREMENT' | 'ASSISTANT') {
    return request.get<unknown, RequirementConversation[]>(paths.clarifications.list, {
      params: kind ? { kind } : undefined
    })
  },
  /**
   * PA-18 工作台历史对话检索（按会话，游标分页）。
   * q 空白 = 最近列表；cursor 由上一页 nextCursor 原样回传。
   */
  assistantSearch(params: { q?: string; cursor?: string | null; limit?: number }) {
    return request.get<unknown, AssistantConversationPage>(paths.clarifications.assistantSearch, {
      params: {
        q: params.q || undefined,
        cursor: params.cursor || undefined,
        limit: params.limit
      }
    })
  },
  /**
   * PA-18 删除助理会话：附件与知识库解析内容物理删除，会话/消息逻辑删除；
   * 活跃技能运行返回 409，失败文案由全局拦截器展示。
   */
  deleteAssistantConversation(id: LongId) {
    return request.post<unknown, void>(paths.clarifications.assistantDelete(id))
  },

  // ── 技能执行状态（SKX-13）────────────────────────────────────────────
  /**
   * 轮询一次技能执行的状态与阶段。
   *
   * <p>技能执行已改为「提交即返回 + 后台跑」（实测一次 377s，挂在 HTTP 线程上会
   * 前端超时 + 服务端刷 Broken pipe），所以前端拿到 {@code skillRunId} 后靠本接口看进度。
   * 短超时即可：本接口只读一行状态，不涉及 LLM。</p>
   */
  skillRun(runId: LongId) {
    return request.get<unknown, SkillRunStatus>(paths.clarifications.skillRun(runId),
      { timeout: 20_000 })
  },
  /** 取消技能执行（协作式：worker 在下一个阶段边界自查到就停）。 */
  cancelSkillRun(runId: LongId) {
    return request.post<unknown, boolean>(paths.clarifications.cancelSkillRun(runId))
  },
  /**
   * 该会话当前有没有活跃的技能执行（PENDING/RUNNING）。
   *
   * <p>用于「刷新页面后恢复进度」：runId 只在提交响应里，刷新即丢，
   * 但后台仍在跑 —— 打开会话时靠本接口把轮询接回来。没有活跃执行时返回 null。</p>
   */
  activeSkillRun(conversationId: LongId) {
    return request.get<unknown, SkillRunStatus | null>(
      paths.clarifications.activeSkillRun(conversationId), { timeout: 20_000 })
  },

  // ── 会话附件（V121，需求对话「添加文件」）─────────────────────────────
  /** 上传附件（1~5 个）；新会话首句前不传 conversationId，改传前端生成的 clientToken。 */
  uploadAttachments(form: FormData) {
    return request.post<unknown, ChatAttachmentItem[]>(
      paths.chatAttachments.upload, form,
      { timeout: UPLOAD_TIMEOUT_MS, headers: { 'Content-Type': 'multipart/form-data' } })
  },
  /** 会话附件清单（解析状态轮询用；新会话首句前按 clientToken 查临时批次）。 */
  listAttachments(conversationId?: LongId | null, clientToken?: string | null) {
    const params: Record<string, string> = {}
    if (conversationId != null) params.conversationId = String(conversationId)
    else if (clientToken) params.clientToken = clientToken
    return request.get<unknown, ChatAttachmentItem[]>(paths.chatAttachments.list, { params })
  },
  /** 删除附件（软删，幂等）。 */
  deleteAttachment(id: LongId) {
    return request.post<unknown, void>(paths.chatAttachments.deleteById(id))
  },
  /**
   * ⚠️ 裸直链地址：浏览器导航请求不带 X-Admin-Token → 一律 401。
   * 仅保留给「确需分享 URL」等极少数场景；产物打开/下载一律走下方 blob 通道
   * （经 request 拦截器补鉴权头）。
   * @deprecated 产物交互请用 attachmentDownloadBlob / attachmentPreviewBlob / attachmentPreviewText
   */
  attachmentPreviewUrl(id: LongId) {
    return `${import.meta.env.VITE_API_BASE ?? '/api'}${paths.chatAttachments.previewById(id)}`
  },
  /** @deprecated 产物交互请用 attachmentDownloadBlob（裸直链带不了鉴权头，会 401）。 */
  attachmentDownloadUrl(id: LongId) {
    return `${import.meta.env.VITE_API_BASE ?? '/api'}${paths.chatAttachments.downloadById(id)}`
  },
  /** 下载 blob 通道（attachment 语义）：经 request 拦截器带鉴权头拉取，
   *  文件名从 Content-Disposition（RFC 5987）解析，落盘前生成临时 <a download>。 */
  attachmentDownloadBlob(id: LongId) {
    return request.get<unknown, AxiosResponse<Blob>>(paths.chatAttachments.downloadById(id), { responseType: 'blob' })
  },
  /** 内嵌预览二进制通道（图片 / PDF → blob URL 交给 iframe；token 在请求头，不能裸 <a href> 直链）。 */
  attachmentPreviewBlob(id: LongId) {
    return request.get<unknown, AxiosResponse<Blob>>(paths.chatAttachments.previewById(id), { responseType: 'blob' })
  },
  /** 内嵌预览文本通道（md / 源码 / html 等 → 项目 MarkdownView / <pre> 渲染；超限或不可预览由后端 413 兜底）。 */
  attachmentPreviewText(id: LongId) {
    return request.get<unknown, AxiosResponse<string>>(paths.chatAttachments.previewById(id), { responseType: 'text' })
  },
  // ── 执行产物（子任务 attachment 语义）：独立表与端点，不能复用 chat-attachments 的 id ──
  executionArtifactDownloadBlob(id: LongId) {
    return request.get<unknown, AxiosResponse<Blob>>(paths.attachments.download(id), { responseType: 'blob' })
  },
  executionArtifactPreviewBlob(id: LongId) {
    return request.get<unknown, AxiosResponse<Blob>>(paths.attachments.preview(id), { responseType: 'blob' })
  },
  executionArtifactPreviewText(id: LongId) {
    return request.get<unknown, AxiosResponse<string>>(paths.attachments.preview(id), { responseType: 'text' })
  },
  // 会话详情（含全部消息按 seq 升序）
  detail(id: LongId) {
    return request.get<unknown, ClarifyConversationDetail>(paths.clarifications.detail(id))
  },
  // 终稿确认: 创建任务（PENDING）并回填会话 FINALIZED
  // selectedMessageIds：转任务时勾选的会话消息（仅记录与回溯，不改变终稿组装来源）
  finalize(id: LongId, selectedMessageIds?: Array<string | number>) {
    return request.post<unknown, Task>(paths.clarifications.finalize(id),
      selectedMessageIds ? { selectedMessageIds } : undefined)
  },
  // G-059：仓库修改意图分析（只提示，不创建任务；失败降级 AMBIGUOUS）
  gitIntent(id: LongId, selectedMessageIds?: Array<string | number>) {
    return request.post<unknown, GitIntentAssessment>(paths.clarifications.gitIntent(id),
      selectedMessageIds ? { selectedMessageIds } : undefined,
      { timeout: LLM_TIMEOUT_MS })
  },
  // G-059：需求会话级仓库预检（ls-remote；白名单外本地拒绝）
  gitPreflight(id: LongId, repoUrl?: string) {
    return request.post<unknown, GitPreflightResult>(paths.clarifications.gitPreflight(id),
      { repoUrl })
  },
  // G-059：确认是否为「修改仓库代码」任务（YES 时 finalize 要求预检成功）
  gitIntentDecision(id: LongId, decision: 'YES' | 'NO', repoUrl?: string) {
    return request.post<unknown, void>(paths.clarifications.gitIntentDecision(id),
      { decision, repoUrl })
  },
  // G-060：绑定会话级 Git 凭证（token 只走请求体，不落消息、不回显）
  gitCredentialBind(id: LongId, body: {
    repoUrl: string
    username?: string
    token: string
    saveAsDefault?: boolean
  }) {
    return request.post<unknown, { ok: boolean; authMode: string; username: string }>(
      paths.clarifications.gitCredentialBind(id), body)
  },
  // GT-14-F2：会话绑定项目工作区（owner / workspace / project 三条校验在服务端）
  /** 绑定 / 改绑项目工作区；workspaceId = null 为解除绑定（批 1 A1 后端语义） */
  bindWorkspace(id: LongId, workspaceId: LongId | null) {
    return request.put<unknown, void>(paths.clarifications.bindWorkspace(id), { workspaceId })
  },
  // 重新生成: FINALIZED 会话原任务已删除时，复用终稿重建任务
  regenerate(id: LongId) {
    return request.post<unknown, Task>(paths.clarifications.regenerate(id))
  },
  // 放弃会话: ACTIVE → ABANDONED
  abandon(id: LongId) {
    return request.post<unknown, void>(paths.clarifications.abandon(id))
  },
  // 删除已放弃会话: 仅 ABANDONED 可删（软删，列表自动隐藏; ACTIVE/FINALIZED 后端拒绝）
  deleteConversation(id: LongId) {
    return request.post<unknown, void>(paths.clarifications.deleteById(id))
  }
}
