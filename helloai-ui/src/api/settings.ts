import request from './request'
import type { LongId } from '@/types'
import { paths } from './paths'

/** 平台级 LLM Provider 配置项（旧 /api/admin/platform/providers/list 响应，向后兼容）。 */
export interface ProviderConfigItem {
  name: string
  defaultModel?: string
  baseUrl?: string
  apiKeyConfigured: boolean
  apiKeyMasked?: string
  available: boolean
  apiKeyFromVault: boolean
}

/** 协议类型枚举（方案B）。 */
export type ProtocolType = 'OPENAI_COMPATIBLE' | 'ANTHROPIC_COMPATIBLE'

/** 接入/计费类型：当前仅支持 API Key（按量付费）。 */
export type BillingType = 'API_KEY'

/** 平台级 LLM Provider 详情 / 列表项（方案B，对应 /api/admin/llm-providers/*）。 */
export interface LlmProviderResponse {
  id: LongId
  providerCode: string
  providerName: string
  protocolType: ProtocolType
  baseUrl?: string
  defaultModel?: string
  enabled: number
  builtin: number
  sortOrder: number
  /** 接入/计费类型：固定为 API_KEY（按量付费）。 */
  billingType?: BillingType
  extraConfig?: Record<string, unknown>
  apiKeyConfigured: boolean
  apiKeyMasked?: string
  apiKeyFromVault: boolean
}

/** 新增 LLM Provider 请求体。 */
export interface CreateLlmProviderRequest {
  providerCode: string
  providerName: string
  protocolType: ProtocolType
  baseUrl: string
  defaultModel?: string
  enabled?: number
  sortOrder?: number
  /** 接入/计费类型（仅 API_KEY；不传后端兜底为 API_KEY）。 */
  billingType?: BillingType
  extraConfig?: Record<string, unknown>
}

/** 修改 LLM Provider 请求体（局部更新）。 */
export interface UpdateLlmProviderRequest {
  providerName?: string
  protocolType?: ProtocolType
  baseUrl?: string
  defaultModel?: string
  enabled?: number
  sortOrder?: number
  billingType?: BillingType
  extraConfig?: Record<string, unknown>
}

/** LLM Provider 模型项（V49，对应 /api/admin/llm-providers/{id}/models/list）。 */
export interface LlmProviderModelResponse {
  id: LongId
  modelName: string
  isDefault: number
  enabled: number
  sortOrder: number
  /** G-061/LP-3：上下文窗口 token 上限（provider 未公开时为 null）。 */
  contextWindowTokens?: number | null
  /** G-061/LP-3：最大输出 token 上限（provider 未公开时为 null）。 */
  maxOutputTokens?: number | null
}

/** 批量保存 Provider 模型配置请求体（saveAll）。 */
export interface SaveProviderModelsRequest {
  modelNames: string[]
  defaultModel: string
  /** G-061/LP-3：模型名 → token 上限（发现驱动导入时透传，缺省不传则不落 token 列）。 */
  tokenLimits?: Record<string, TokenLimits>
}

/** 单个模型的 token 上限（LP-1 发现 / LP-3 落库透传）。 */
export interface TokenLimits {
  contextWindowTokens?: number | null
  maxOutputTokens?: number | null
}

/** 厂商预设目录项（LP-6：`GET /admin/llm-providers/presets` 单源下发，九宫格第一步数据源）。 */
export interface LlmProviderPreset {
  providerCode: string
  providerName: string
  monogram: string
  brandColor: string
  tagline: string
  protocolType: ProtocolType
  baseUrl: string
  defaultModel: string
  catalogId: string
  apiKeyUrl?: string
  /** 是否有迁移种子（内置 9 家 true；新版发现驱动型如小米 false）。 */
  seeded: boolean
  /** 是否支持「发现模型」。 */
  discoverable: boolean
  /** 该厂商模型列表 / API 文档链接；自动发现失败时供管理员手工配置模型。 */
  modelDocsUrl?: string
}

/** 「发现模型」候选（LP-1：`POST /admin/llm-providers/discoverModels/{id}` 返回，不落库）。 */
export interface DiscoveredModel {
  name: string
  contextWindowTokens?: number | null
  maxOutputTokens?: number | null
}

/** 协议类型选项（前端下拉）。 */
export const PROTOCOL_OPTIONS: { label: string; value: ProtocolType }[] = [
  { label: 'OpenAI 兼容', value: 'OPENAI_COMPATIBLE' },
  { label: 'Anthropic 兼容', value: 'ANTHROPIC_COMPATIBLE' }
]

/** 接入/计费类型选项：仅 API Key（按量付费）。 */
export const BILLING_TYPE_OPTIONS: { label: string; value: BillingType; description: string }[] = [
  {
    label: 'API Key（按量付费）',
    value: 'API_KEY',
    description: '按实际用量扣账户余额，平台仅支持此接入/计费方式。'
  }
]

/** API Key 验证结果（后端 verifyApiKeyById / verifyWebSearchApiKey 响应）。 */
export interface ApiKeyVerifyResult {
  success: boolean
  message: string
  model?: string
  supported?: boolean
  elapsedMs?: number
}

/**
 * API Key 保存结果（`G-064` 单行覆盖，后端 saveApiKeyById / saveApiKeyByProvider 响应）。
 * 保存即覆盖当前 Key，不再有「已存在、未落库」分支。
 */
export interface ApiKeySaveResult {
  /** Key 指纹（SHA-256 前缀，24 字符）；不可逆，不暴露明文。 */
  fingerprint?: string
  message?: string
}

/**
 * API Key **批量**粘贴结果（`G-064`，后端 saveApiKeysById 响应）。
 *
 * 拆分后只取**最后一把**覆盖当前 Key；`parsed` 仅用于告知忽略了几把。
 */
export interface ApiKeyBatchSaveResult {
  parsed: number
  /** 实际保存的那把 Key 的指纹（24 字符，不可逆）。 */
  fingerprint?: string
  message?: string
}

/** `G-064` Key 管理的一行（不含密文）。 */
export interface LlmProviderApiKeyItem {
  id: LongId
  /** `ACTIVE`（当前生效）| `DISABLED`（历史停用）| `EXPIRED`（升级前遗留的历史行）。 */
  status: 'ACTIVE' | 'DISABLED' | 'EXPIRED'
  /** 是否当前生效（后端由 status 推导）。 */
  primary: boolean
  /** 明文指纹（24 字符，不可逆）。 */
  fingerprint?: string
  /** 脱敏展示值（前 4 + … + 后 4）；secretRef 型或解密失败时为 null。 */
  masked?: string | null
  createTime?: string
  remark?: string
}

/** Key 管理操作结果（当前仅删除）。 */
export interface LlmProviderApiKeyChange {
  credentialId: LongId
  fingerprint?: string
  previousActiveId?: LongId | null
  activeId?: LongId | null
  /** 本次是否改变了「当前生效的那一把」（删除当前生效 Key 后为 true）。 */
  activeChanged: boolean
}

/** 博查 API Key 配置状态（GET /admin/config/webSearchApiKey，只返回脱敏值）。 */
export interface WebSearchApiKeyState {
  configured: boolean
  /** 前 4 + … + 后 4；未配置为空串 */
  masked: string
}

export const settingsApi = {
  getStatus() {
    return request.get<unknown, { setupFinished: boolean; hasUsers: boolean; userCount: number; registerEnabled?: boolean }>(paths.setup.getStatus)
  },
  initialize(data: { adminPassword: string; systemName: string; systemDescription?: string; adminUsername?: string }) {
    return request.post(paths.setup.initialize, data)
  },
  getConfig() {
    return request.get<unknown, Record<string, string>>(paths.admin.config)
  },
  getConfigValue(key: string) {
    return request.get<unknown, string>(paths.admin.configByKey(key))
  },
  updateConfig(key: string, value: string) {
    return request.put(paths.admin.configUpdateByKey(key), { value })
  },
  /**
   * 批量更新配置（保存"基础配置"区域：平台名 + 外部访问地址）。
   * 后端 ConfigBatchRequest 期待 wrapper 结构 {config:{...}}，前端不能直接发 flat map，
   * 否则 SysConfigService.batchUpdate 拿到 null 会 NPE（500 复现）。
   */
  batchUpdateConfig(map: Record<string, string>) {
    return request.put(paths.admin.configBatch, { config: map })
  },
  /** 博查 API Key 配置状态（脱敏回显：前 4 + … + 后 4；与保存共用同一路径，GET/PUT 区分）。 */
  getWebSearchApiKeyState() {
    return request.get<unknown, WebSearchApiKeyState>(paths.admin.webSearchApiKey)
  },
  /** 保存博查联网搜索 API Key（后端加密落库，实时生效）。 */
  saveWebSearchApiKey(value: string) {
    return request.put(paths.admin.webSearchApiKey, { value })
  },
  /** 验证博查联网搜索 API Key（最小搜索请求探测）。 */
  verifyWebSearchApiKey() {
    return request.post<unknown, ApiKeyVerifyResult>(paths.admin.verifyWebSearchApiKey)
  },
  // ---- 旧端点（保留兼容）----
  listProviders() {
    return request.get<unknown, ProviderConfigItem[]>(paths.admin.platformProviders)
  },
  saveProviderApiKey(provider: string, apiKey: string) {
    return request.put(paths.admin.platformProviderApiKey(provider), { apiKey })
  },
  saveProviderSettings(provider: string, settings: { baseUrl?: string; defaultModel?: string }) {
    return request.put(paths.admin.platformProviderSettings(provider), settings)
  },
  // ---- 新端点（方案B 动态化 LLM Provider）----
  listLlmProviders() {
    return request.get<unknown, LlmProviderResponse[]>(paths.admin.llmProviders)
  },
  getLlmProvider(id: LongId) {
    return request.get<unknown, LlmProviderResponse>(paths.admin.llmProviderById(id))
  },
  createLlmProvider(data: CreateLlmProviderRequest) {
    return request.post<unknown, LlmProviderResponse>(paths.admin.llmProviderCreate, data)
  },
  updateLlmProvider(id: LongId, data: UpdateLlmProviderRequest) {
    return request.put(paths.admin.llmProviderUpdate(id), data)
  },
  deleteLlmProvider(id: LongId) {
    return request.delete(paths.admin.llmProviderDelete(id))
  },
  toggleLlmProvider(id: LongId) {
    return request.put(paths.admin.llmProviderToggle(id), {})
  },
  /**
   * 写入 API Key（请求体为纯字符串的 apiKey 明文）。
   *
   * `G-064` 单行覆盖：保存即覆盖当前 Key，重复保存同一把也成功。
   */
  saveLlmProviderApiKey(id: LongId, apiKey: string) {
    return request.put<unknown, ApiKeySaveResult>(paths.admin.llmProviderApiKey(id), apiKey, {
      headers: { 'Content-Type': 'text/plain' }
    })
  },
  /**
   * 批量粘贴 API Key：请求体为纯字符串，可一次粘贴多把
   * （换行 / 逗号 / 分号 / 空格分隔）；`G-064` 只取最后一把覆盖当前 Key。
   */
  saveLlmProviderApiKeys(id: LongId, rawText: string) {
    return request.put<unknown, ApiKeyBatchSaveResult>(paths.admin.llmProviderApiKeys(id), rawText, {
      headers: { 'Content-Type': 'text/plain' }
    })
  },
  // ---- `G-064` 平台级 Key 管理（单行覆盖：列表 / 删除）----
  /** Key 列表（正常只有当前生效的一把，不含密文；明文仅以 masked 脱敏形态出现）。 */
  listLlmProviderApiKeys(id: LongId) {
    return request.get<unknown, LlmProviderApiKeyItem[]>(paths.admin.llmProviderApiKeyList(id))
  },
  /** 删除（软删）；删除当前生效 Key 后供应商回到「未配置」。 */
  deleteLlmProviderApiKey(id: LongId, credentialId: LongId) {
    return request.delete<unknown, LlmProviderApiKeyChange>(paths.admin.llmProviderApiKeyDelete(id, credentialId))
  },
  /** 验证 Provider API Key（最小请求直探端点，耗时最长约 20s）。 */
  verifyLlmProviderApiKey(id: LongId) {
    return request.post<unknown, ApiKeyVerifyResult>(paths.admin.llmProviderVerifyApiKey(id), null, {
      timeout: 30000
    })
  },
  // ---- 模型管理（V49，模型多选配置）----
  /** LP-6：厂商预设目录（九宫格第一步数据源，provider-preset.json 单源）。 */
  listProviderPresets() {
    return request.get<unknown, LlmProviderPreset[]>(paths.admin.llmProviderPresets)
  },
  /** 发现 Provider 候选模型（GET {baseUrl}/v1/models，仅展示不落库）。 */
  discoverProviderModels(id: LongId) {
    return request.post<unknown, DiscoveredModel[]>(paths.admin.llmProviderDiscoverModels(id), null, {
      timeout: 15000
    })
  },
  listProviderModels(id: LongId) {
    return request.get<unknown, LlmProviderModelResponse[]>(paths.admin.llmProviderModels(id))
  },
  addProviderModel(id: LongId, modelName: string, isDefault: boolean, tokenLimits?: TokenLimits) {
    return request.post<unknown, LlmProviderModelResponse>(paths.admin.llmProviderModelCreate(id), {
      modelName,
      isDefault,
      contextWindowTokens: tokenLimits?.contextWindowTokens ?? null,
      maxOutputTokens: tokenLimits?.maxOutputTokens ?? null
    })
  },
  saveAllProviderModels(id: LongId, data: SaveProviderModelsRequest) {
    return request.put(paths.admin.llmProviderModelsSaveAll(id), data)
  },
  deleteProviderModel(id: LongId, modelName: string) {
    return request.delete(paths.admin.llmProviderModelDelete(id, modelName))
  },
  toggleProviderModel(id: LongId, modelName: string, enabled: boolean) {
    return request.put(paths.admin.llmProviderModelToggle(id, modelName), {
      enabled
    })
  },
  setDefaultProviderModel(id: LongId, modelName: string) {
    return request.put(paths.admin.llmProviderModelSetDefault(id, modelName), {})
  }
}
