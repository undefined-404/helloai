import axios from 'axios'
import type { AxiosInstance, AxiosResponse, InternalAxiosRequestConfig } from 'axios'
import { ElMessage } from 'element-plus'
import type { R } from '@/types'
import { useAuthStore } from '@/stores/auth'
import { warnUnsafeIds } from './unsafeIdGuard'

/**
 * 错误放行白名单：这些接口即便 code !== 200，也由调用方自行处理错误（弹错/解析），
 * 不走拦截器统一 ElMessage.error。
 * 匹配规则：URL 以 prefix 开头；条目限定 method 时仅该 HTTP 方法放行。
 * 之前用 url.includes('/auth/') 太宽，未来业务路径里只要含 "/auth/" 就会被绕过 toast，
 * 改用精确路径前缀白名单。
 */
type ErrorBypassRule = { prefix: string; method?: string }
const ERROR_BY_CALLER_RULES: ErrorBypassRule[] = [
  { prefix: '/auth/login' },
  { prefix: '/auth/logout' },
  { prefix: '/auth/changePassword' },
  { prefix: '/auth/me' },
  // 技能目录（REF-1.2c）：由 skillCatalog store 懒加载并静默降级（未命中回退原始标签），
  // 失败不弹错——否则每打开一次含技能下拉的弹窗就会弹一次红条。
  { prefix: '/skills/catalog' },
  // 对话「＋→技能」产出型技能清单：随菜单懒加载，失败静默降级为空菜单，
  // 不能因为一次拉取失败在用户正在输入时弹红条。
  { prefix: '/skills/chat-options' },
  // 事件码目录（REF-6.8）：由 eventCatalog store 懒加载并静默降级（未命中回退原始码），
  // 失败不弹错——否则每个事件时间线渲染都会弹错。baseURL 已含 /api，此处用相对路径（对齐 skills/catalog）。
  { prefix: '/events/catalog' },
  // 工具名目录：由 toolCatalog store 懒加载并静默降级（未命中回退原始工具名），
  // 失败不弹错——否则每次渲染含工具调用的时间线都会弹错。
  { prefix: '/tools/catalog' },
  // 枚举字典：由 enumCatalog store 懒加载并静默降级（未命中回退原码），
  // 失败不弹错。
  { prefix: '/enums/catalog' },
  // 博查 Key 状态探针（设置页脱敏回显）：旧后端无此 GET（405）时由调用方回退到
  // 配置批量读取的 ******** 掩码展示，不弹红条。
  // 仅放行 GET：同路径的 PUT（保存 Key）失败必须弹后端 msg，不能一并静默。
  { prefix: '/admin/config/webSearchApiKey', method: 'get' },
  // LLM 模型发现探针（LP-1/LP-7 添加模型三段式）：发现失败是预期内的降级路径——
  // Key 无效（上游 401）/协议不支持/网络不通都由弹窗内部落「手工录入」兜底并给
  // 定向文案。不放行的话全局拦截器会把上游 JSON 原文整段弹红，与组件的兜底
  // 提示重复且吓人（LOG-20261212：deepseek 无效 Key 实测弹两条矛盾提示）。
  // 仅放行 POST：本路径只有发现这一种 POST。
  { prefix: '/admin/llm-providers/discoverModels', method: 'post' }
]

function shouldLetCallerHandleError(url: string | undefined, method?: string): boolean {
  if (!url) return false
  const m = (method || '').toLowerCase()
  return ERROR_BY_CALLER_RULES.some(
    (rule) => url.startsWith(rule.prefix) && (!rule.method || rule.method === m)
  )
}

/**
 * PageResult 数值字段兜底（防御性保留）。
 *
 * 历史背景：后端全局 LongId-to-string 序列化器按「Java 类型」一刀切，把 PageResult 的
 * total / pages / current 也写成了 JSON 字符串，导致 Element Plus <el-pagination :total>
 * 校验失败、组件 DOM 不挂载、整片分页按钮消失。
 *
 * 该问题已从后端根除：JacksonConfig 收窄为「按 ID 语义判定」——只有 ID 字段写字符串，
 * 非 ID 的 Long 数值（分页计数、仪表盘计数、耗时、字节数等）写 JSON 数字，
 * 契约由 JacksonConfigLongSerializationTest 守护。
 *
 * 此处仍保留一层防御性 Number 归一化：前端与后端可独立发布，滚动升级期间可能出现
 * 「旧后端 + 新前端」的窗口，兜底可保证分页组件不因契约错位而整体消失。
 * 仅识别有 list 数组 + total 字段的对象结构（即 PageResult 形状），原地转 Number，
 * 避免每个调用方各自打补丁。
 */
type PageResultLike = {
  list: unknown[]
  total?: unknown
  pages?: unknown
  current?: unknown
}

function normalizePageResult(data: unknown): unknown {
  if (
    data
    && typeof data === 'object'
    && !Array.isArray(data)
    && Array.isArray((data as PageResultLike).list)
    && 'total' in data
  ) {
    const page = data as PageResultLike
    // 字段清单与后端 PageResult（list / total / pages / current）保持一致
    if (page.total != null) page.total = Number(page.total) || 0
    if (page.pages != null) page.pages = Number(page.pages) || 1
    if (page.current != null) page.current = Number(page.current) || 1
  }
  return data
}

/**
 * 集中管理的超时档位：
 * - fast（默认 30s）：列表、详情、状态修改等普通 CRUD
 * - llm（120s）：LLM 拆解、模型目录加载、provider 校验等依赖上游 LLM/网络的接口
 * - longReport（240s）：最终整合报告生成等 LLM 长链路 + 多轮重试接口
 *
 * 业务侧按需把 timeout 作为第三个参数传入 request.get/post：
 *   request.post(url, data, withTimeout('llm'))
 */
export const TIMEOUT = {
  fast: 30_000,
  llm: 120_000,
  longReport: 240_000
} as const

export function withTimeout(level: keyof typeof TIMEOUT) {
  return { timeout: TIMEOUT[level] }
}

const instance: AxiosInstance = axios.create({
  baseURL: '/api',
  timeout: 30000,
  headers: { 'Content-Type': 'application/json' }
})

instance.interceptors.request.use((config: InternalAxiosRequestConfig) => {
  // 唯一读取源：store。store 会从 sessionStorage 同步最新值，避免缓存不一致。
  const auth = useAuthStore()
  if (auth.adminToken) {
    config.headers['X-Admin-Token'] = auth.adminToken
  }
  if (auth.agentKey) {
    config.headers['Authorization'] = `Bearer ${auth.agentKey}`
  }
  return config
})

instance.interceptors.response.use(
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- axios 拦截器的泛型无法用 unknown 收窄（返回 R<T> 而非 AxiosResponse）
  (response: AxiosResponse<R<any>>) => {
    // 非 JSON 通道（blob / text / arraybuffer / document / stream 等）原样放行，
    // 不做 R 包裹体解析；调用方直接读 response.data / response.headers。
    // 覆盖：download（blob）、previewById（blob）、previewTextById（text）。
    // 默认 responseType 缺失时按 'json' 走常规 R 解析路径。
    const rt = response.config.responseType
    if (rt && rt !== 'json') {
      // eslint-disable-next-line @typescript-eslint/no-explicit-any -- blob/text 透传分支必须返回 AxiosResponse，与 R<T> 的调用方类型不同
      return response as any
    }
    const res = response.data
    if (res.code === 200) {
      const payload = normalizePageResult(res.data)
      // 开发期哨兵：后端若有字段把 Long 当数字下发，精度在 JSON.parse 时就已经丢了，
      // 这里只能报出「哪个接口、哪个字段」，避免这类问题再次以「某页面查不到数据」的
      // 形式出现却无从定位。仅 DEV 生效。
      if (import.meta.env.DEV) warnUnsafeIds(payload, response.config.url)
      return payload
    }
    // 白名单内接口（登录/登出/改密/me 等）由页面自行处理错误提示
    if (shouldLetCallerHandleError(response.config.url, response.config.method)) {
      return Promise.reject(new Error(res.msg))
    }
    // 401 未认证/会话失效 → 清空登录态登出（§6.151 起 403 不再登出：
    // 403 是"已认证但无权限/功能未开启"，应只提示，避免质量看板门控等业务 403 误登出）
    if (res.code === 401) {
      ElMessage.error(res.msg || '认证失败')
      // 走 store 清空，避免业务代码再散落 sessionStorage.removeItem
      const auth = useAuthStore()
      auth.logout()
      return Promise.reject(new Error(res.msg))
    }
    if (res.code === 403) {
      ElMessage.error(res.msg || '无权限或功能未开启')
      return Promise.reject(new Error(res.msg))
    }
    ElMessage.error(res.msg || '请求失败')
    return Promise.reject(new Error(res.msg))
  },
  (error) => {
    // 后端业务异常（BizException）以 HTTP 4xx/5xx 返回时，优先展示 R 包裹体里的中文 msg（如注册模型唯一性校验）
    // AbortController 取消导致的 canceled 错误不再向用户提示。
    const data = error.response?.data
    const message = error.message || ''
    const canceled = axios.isCancel(error) || message === 'canceled'
    // 白名单接口（含 4xx/5xx 的 HTTP 通道）同样由调用方自行处理错误提示，
    // 与上面的 code !== 200 分支同一份清单，避免「白名单只挡业务码、挡不住 HTTP 状态码」。
    if (!canceled && !shouldLetCallerHandleError(error.config?.url, error.config?.method)) {
      ElMessage.error(data?.msg || message || '网络错误')
    }
    // HTTP 401（认证失败/会话失效）：统一清登录态并回登录页，避免残留无效 token
    // 导致后续请求循环 401、动态路由构建失败后页面落 404 的误导现象。
    if (error.response?.status === 401) {
      const auth = useAuthStore()
      auth.logout()
    }
    return Promise.reject(error)
  }
)

export default instance