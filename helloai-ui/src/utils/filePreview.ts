// ============================================================
// 附件预览可行性工具（前端估算）
// ============================================================
//
// 与后端 AttachmentService.isPreviewable 规则保持镜像同步：
// - 命中可预览后缀白名单
// - 文件大小未超 5 MiB
//
// 前端据此在按钮上做禁用 / 启用，避免点击后端才发现不可预览。
// 后端是权威源 — 前端判断为可预览但后端拒绝（413）时，
// 走 axios 拦截器弹错并提示走下载。

/**
 * 文本/源码预览扩展名（不含点号）。
 * 与后端 AttachmentContentPolicy.TEXTUAL_EXTENSIONS 对齐；新增格式时三处同步：
 * 本文件、AttachmentServiceImpl.detectContentTypeByName、ChatAttachmentServiceImpl。
 */
export const TEXT_SOURCE_EXTENSIONS: ReadonlySet<string> = new Set([
  'md', 'markdown', 'txt', 'log', 'json', 'jsonc', 'xml', 'yaml', 'yml', 'csv', 'tsv', 'sql',
  // JS / TS 家族
  'js', 'mjs', 'cjs', 'jsx', 'ts', 'tsx',
  // Java / 前端框架 / 脚本 / 系统语言
  'java', 'kt', 'kts', 'groovy', 'gradle', 'vue',
  'py', 'go', 'rs', 'rb', 'php', 'c', 'h', 'cpp', 'hpp', 'cc', 'cs', 'swift', 'dart', 'lua',
  'sh', 'bash', 'zsh', 'ps1', 'bat', 'cmd',
  // 样式/配置
  'html', 'htm', 'css', 'scss', 'sass', 'less', 'properties', 'ini', 'toml', 'conf', 'env',
  // 文本渲染的矢量图（源码视图；渲染视图见 richPreviewKindOf）
  'svg'
])

/**
 * 可预览扩展名白名单（不含点号）。
 * 与后端 AttachmentServiceImpl 的文本/MIME 预览白名单镜像同步。
 * 后端规则新增时这里同步追加。
 */
export const PREVIEWABLE_EXTENSIONS: ReadonlySet<string> = new Set([
  ...TEXT_SOURCE_EXTENSIONS,
  // 图片（非 SVG：SVG 按源码文本预览）
  'png', 'jpg', 'jpeg', 'gif',
  // 文档
  'pdf'
])

/**
 * 浏览器内联预览文件大小上限（5 MiB）。
 * 与后端 AttachmentServiceImpl.PREVIEW_MAX_SIZE_BYTES 镜像同步。
 */
export const PREVIEW_MAX_SIZE_BYTES = 5 * 1024 * 1024

export interface PreviewableInput {
  fileName?: string | null
  fileSize?: number | null
}

export type PreviewMode = 'iframe' | 'markdown' | 'text'

function extensionOf(fileName?: string | null): string {
  if (!fileName) return ''
  const dot = fileName.lastIndexOf('.')
  if (dot < 0 || dot === fileName.length - 1) return ''
  return fileName.slice(dot + 1).toLowerCase()
}

/**
 * 按后缀判定渲染通道：
 * - markdown（.md/.markdown）：项目 MarkdownView 渲染（深色主题、DOMPurify 安全清洗）
 * - text（txt/log/json/xml/svg/源码/配置等）：<pre> 等宽显示源码
 * - iframe（图片 / PDF）：浏览器原生渲染
 */
export function previewModeOf(fileName?: string | null): PreviewMode {
  const ext = extensionOf(fileName)
  if (ext === 'md' || ext === 'markdown') return 'markdown'
  if (TEXT_SOURCE_EXTENSIONS.has(ext)) return 'text'
  return 'iframe'
}

/** 可直接「渲染成页面/图」预览的富类型：SVG 用 <img>，HTML 用 sandbox iframe。 */
export type RichPreviewKind = 'svg' | 'html'

/**
 * 富预览类型判定（与 text 源码视图并存）：
 * - svg：渲染为图片（<img>，脚本不执行、不同源）
 * - html / htm：整页渲染（sandbox iframe，allow-scripts 但不带 allow-same-origin）
 * 其余返回 null，沿用文本 / Markdown / iframe(图片、PDF) 原通道。
 */
export function richPreviewKindOf(fileName?: string | null): RichPreviewKind | null {
  const ext = extensionOf(fileName)
  if (ext === 'svg') return 'svg'
  if (ext === 'html' || ext === 'htm') return 'html'
  return null
}

/** 兼容旧调用：判断文件是否属于文本类（以文本通道预览）。 */
export function isTextPreviewFile(fileName?: string | null): boolean {
  return previewModeOf(fileName) !== 'iframe'
}

/**
 * 前端估算附件是否可以浏览器内联预览。
 * 判定规则：后缀命中白名单 + 文件大小未超 5 MiB。
 */
export function isPreviewableAttachment(att: PreviewableInput | null | undefined): boolean {
  if (!att || !att.fileName) return false
  const ext = extensionOf(att.fileName)
  if (!ext || !PREVIEWABLE_EXTENSIONS.has(ext)) return false
  if (att.fileSize != null && att.fileSize > PREVIEW_MAX_SIZE_BYTES) return false
  return true
}
