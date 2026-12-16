import { paths } from './paths'
import { useAuthStore } from '@/stores/auth'
import type { ClarifySelection, LongId } from '@/types'

// Chat SSE 流式发送（S1 最小闭环）：fetch + ReadableStream 逐帧消费，替代 axios（其拦截器面向
// JSON R 包裹体，对流不适用）。鉴权头与 request.ts 同源（X-Admin-Token / Bearer），手动携带。
//
// 事件协议（与服务端 RequirementConversationController.streamSendById 对齐）：
//   event: token     -> data: 增量正文文本块（服务端已按 ≥50 字符或 ≥100ms 聚合）
//   event: reasoning -> data: 增量思考过程块（推理模型，；只做展示，不并入正文）
//   event: done      -> data: [DONE]（主回复已落库，用方随后拉 detail 收敛）
//   event: error     -> data: 错误消息（user 消息已落库，可走 retry 重试链路）
// 流非正常结束（连接断开且未收到 done/error）由本层兜底转 error。

export interface ChatStreamHandlers {
  /** 会话首帧（仅 streamCreate 会触发）：新会话 id，调用方据此在 done 后拉 detail */
  onSession?: (conversationId: string) => void
  /** 增量文本块（按序拼接即完整回复，与落库全文一致） */
  onToken: (token: string) => void
  /** 增量思考过程块（可选；推理模型才有，非推理模型永不触发） */
  onReasoning?: (text: string) => void
  /** 过程步骤（可选；联网检索等平台动作，一行一条，与思考混排展示） */
  onProgress?: (text: string) => void
  /** 主回复生成完毕并落库（成功语义） */
  onDone: () => void
  /** 流失败（含服务端业务拒绝与连接中断），message 可直接提示 */
  onError: (message: string) => void
  /** 主动停止：AbortSignal 触发中断，静默结束（不弹错误），调用方据此刷新详情 */
  onAbort?: () => void
}

/**
 * 发送 CHAT 流式消息并消费 SSE 帧。Promise 在流收尾（done/error/主动停止/断开）后 resolve，
 * 不会 reject——所有失败路径都收敛到 onError，调用方 await 后统一清理发送态。
 * @param signal 可选 AbortSignal（用方主动中断，如「停止生成」按钮/切换会话）
 */
export async function streamSendConversation(
  id: LongId,
  message: string,
  selectedOptions: ClarifySelection[] | null,
  handlers: ChatStreamHandlers,
  signal?: AbortSignal,
  attachmentIds?: (string | number)[] | null
): Promise<void> {
  return consumeSse(
    `/api${paths.clarifications.streamSend(id)}`,
    {
      message,
      selectedOptions: selectedOptions?.length ? selectedOptions : null,
      // ATT-3：前端勾选的附件 id；null = 未指定，由后端按模型判定收窄
      attachmentIds: attachmentIds?.length ? attachmentIds : null
    },
    handlers,
    signal
  )
}

/**
 * 新建会话 + 首轮流式：与 {@link streamSendConversation} 共用同一 SSE 消费内核，
 * 仅端点与请求体不同。首帧 `session` 事件回传新会话 id（通过 {@code handlers.onSession}）。
 */
export async function streamCreateConversation(
  message: string,
  plannerAgentId: string | null,
  webSearchEnabled: boolean | null,
  handlers: ChatStreamHandlers,
  signal?: AbortSignal,
  clientToken?: string | null,
  attachmentIds?: (string | number)[] | null,
  /** GT-14-F2：新会话绑定的工作区（项目上下文随首条消息落库） */
  workspaceId?: LongId | null
): Promise<void> {
  return consumeSse(
    `/api${paths.clarifications.streamCreate}`,
    // clientToken：新会话首句前上传的附件临时归属，建会时由后端认领（可空）
    {
      message,
      plannerAgentId,
      webSearchEnabled,
      clientToken: clientToken ?? null,
      attachmentIds: attachmentIds?.length ? attachmentIds : null,
      workspaceId: workspaceId ?? null
    },
    handlers,
    signal
  )
}

/**
 * 助理对话：新建会话 + 首轮流式（PA-11）。
 *
 * <p>与需求对话共用同一 SSE 消费内核与事件协议，仅端点与请求体不同（多一个本轮技能
 * {@code skill}）。工作台此前只有同步端点，联网检索与整段生成期间无任何反馈、
 * 也无法停止；改走本入口后与 RequirementChat 的流式体验对齐。</p>
 */
export async function streamAssistantCreate(
  message: string,
  plannerAgentId: LongId | null,
  webSearchEnabled: boolean | null,
  skill: string | null,
  handlers: ChatStreamHandlers,
  signal?: AbortSignal,
  clientToken?: string | null,
  attachmentIds?: (string | number)[] | null,
  /** 本轮钉住的模型（`provider:model`）；null = 沿用 Planner Agent 绑定模型 */
  modelType?: string | null,
  /** GT-14-F2：新会话绑定的工作区（项目上下文随首条消息落库） */
  workspaceId?: LongId | null
): Promise<void> {
  return consumeSse(
    `/api${paths.clarifications.assistantStreamCreate}`,
    {
      message,
      plannerAgentId,
      webSearchEnabled,
      skill: skill ?? null,
      clientToken: clientToken ?? null,
      attachmentIds: attachmentIds?.length ? attachmentIds : null,
      modelType: modelType ?? null,
      workspaceId: workspaceId ?? null
    },
    handlers,
    signal
  )
}

/** 助理对话：已有会话追加消息并流式跑一轮（PA-11）。 */
export async function streamAssistantSend(
  id: LongId,
  message: string,
  webSearchEnabled: boolean | null,
  skill: string | null,
  handlers: ChatStreamHandlers,
  signal?: AbortSignal,
  attachmentIds?: (string | number)[] | null,
  /** 本轮钉住的模型（`provider:model`）；null = 沿用会话已钉模型 / Planner 绑定模型 */
  modelType?: string | null
): Promise<void> {
  return consumeSse(
    `/api${paths.clarifications.assistantStreamSend(id)}`,
    {
      message,
      webSearchEnabled,
      skill: skill ?? null,
      attachmentIds: attachmentIds?.length ? attachmentIds : null,
      modelType: modelType ?? null
    },
    handlers,
    signal
  )
}

/** 助理对话：重新生成最后一条回复（PA-16）；不新增 user 消息，成功后前端重拉详情即可。 */
export async function streamAssistantRegenerate(
  id: LongId,
  webSearchEnabled: boolean | null,
  handlers: ChatStreamHandlers,
  signal?: AbortSignal
): Promise<void> {
  return consumeSse(
    `/api${paths.clarifications.assistantStreamRegenerate(id)}`,
    { webSearchEnabled },
    handlers,
    signal
  )
}

/** SSE 消费内核（需求对话 / 助理对话共用）：建连 → 逐帧解析 → 分派到 handlers。 */
async function consumeSse(
  url: string,
  payload: unknown,
  handlers: ChatStreamHandlers,
  signal?: AbortSignal
): Promise<void> {
  const auth = useAuthStore()
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    // 显式声明 SSE 媒体类型：①语义正确（fetch 默认 */* 会被服务端按 produces 兜底协商）；
    // ②服务端 GlobalExceptionHandler 据此识别 SSE 场景，异常时写 event:error 帧而非 JSON R 体
    Accept: 'text/event-stream'
  }
  if (auth.adminToken) {
    headers['X-Admin-Token'] = auth.adminToken
  }
  if (auth.agentKey) {
    headers['Authorization'] = `Bearer ${auth.agentKey}`
  }

  let settled = false
  const finish = (kind: 'done' | 'error' | 'abort', message?: string) => {
    if (settled) return
    settled = true
    if (kind === 'done') {
      handlers.onDone()
    } else if (kind === 'abort') {
      handlers.onAbort?.()
    } else {
      handlers.onError(message || '回复连接中断，请重试')
    }
  }

  // 单帧解析（SSE 标准：event:/data: 行 + 空行分隔，数据行可能多行拼 data）
  const handleFrame = (frame: string) => {
    let event = 'message'
    let data = ''
    for (const line of frame.split('\n')) {
      if (!line) continue
      if (line.startsWith('event:')) {
        event = line.slice(6).trim()
      } else if (line.startsWith('data:')) {
        data = data ? `${data}\n${line.slice(5)}` : line.slice(5).trimStart()
      }
    }
    if (event === 'session' && data) {
      handlers.onSession?.(data)
    } else if (event === 'token' && data) {
      handlers.onToken(data)
    } else if (event === 'reasoning' && data) {
      handlers.onReasoning?.(data)
    } else if (event === 'progress' && data) {
      handlers.onProgress?.(data)
    } else if (event === 'done') {
      finish('done')
    } else if (event === 'error') {
      finish('error', data || '回复生成失败')
    }
  }

  try {
    const resp = await fetch(url, {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
      signal
    })
    if (!resp.ok) {
      // 后端业务拒绝（4xx/5xx）：优先取 R 包裹体里的中文 msg
      const text = await resp.text().catch(() => '')
      let msg = `请求失败（HTTP ${resp.status}）`
      try {
        const body = JSON.parse(text) as { msg?: string }
        if (body?.msg) msg = body.msg
      } catch { /* 非 JSON 错误体，保留兜底文案 */ }
      finish('error', msg)
      return
    }
    if (!resp.body) {
      finish('error', '当前浏览器不支持流式响应')
      return
    }

    const reader = resp.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''
    for (;;) {
      const { done, value } = await reader.read()
      if (done) {
        // 服务端 complete()：事件流天然结束；若始终未收到终帧，视为异常截断
        if (!settled) finish('error', '回复中断，请刷新后重试')
        return
      }
      buffer += decoder.decode(value, { stream: true })
      let sep = buffer.indexOf('\n\n')
      while (sep !== -1) {
        const frame = buffer.slice(0, sep)
        buffer = buffer.slice(sep + 2)
        handleFrame(frame)
        sep = buffer.indexOf('\n\n')
      }
    }
  } catch (e) {
    if (!settled) {
      // 主动停止（AbortController.abort）→ 静默结束，不当作网络错误弹给用户
      if (signal?.aborted || (e instanceof DOMException && e.name === 'AbortError')) {
        finish('abort')
      } else {
        finish('error', e instanceof Error ? e.message.replace(/^Failed to fetch[: ]*/i, '') : '网络错误')
      }
    }
  }
}