/**
 * 本地用户偏好读写（跨刷新 / 重登保留）。
 *
 * 只承载「新会话 / 新对话的初始值」类偏好（上次项目等）；已有会话仍以服务端详情为准。
 * 隐私模式 / 存储被禁时静默退化，不抛错、不阻塞业务。
 */
export function readPref(key: string): string | null {
  try { return localStorage.getItem(key) } catch { return null }
}

export function writePref(key: string, value: string | null): void {
  try {
    if (value) localStorage.setItem(key, value)
    else localStorage.removeItem(key)
  } catch { /* 隐私模式 / 存储被禁：忽略，退回不记忆 */ }
}
