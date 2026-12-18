/**
 * 统一错误文案提取（HRD-11：catch 用 unknown 而非 any，减少 no-explicit-any 警告）。
 *
 * <p>后端 axios 业务错误在 `response.data.msg`，前端抛出的 `Error` 用 `message`；
 * 两者都没有时回落调用方给的默认文案。兼容字符串 throw。</p>
 */
type ErrorLike = {
  message?: unknown
  response?: { data?: { msg?: unknown } }
}

export function errorMessage(error: unknown, fallback: string): string {
  if (error && typeof error === 'object') {
    const e = error as ErrorLike
    const serverMsg = e.response?.data?.msg
    if (typeof serverMsg === 'string' && serverMsg) return serverMsg
    if (typeof e.message === 'string' && e.message) return e.message
  }
  if (typeof error === 'string' && error) return error
  return fallback
}

/** 调试日志用：优先 message，其次 String(error)。 */
export function errorDetail(error: unknown): string {
  if (error && typeof error === 'object') {
    const message = (error as ErrorLike).message
    if (typeof message === 'string' && message) return message
  }
  return String(error)
}
