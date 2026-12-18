/**
 * 预置 LLM 供应商目录（「添加模型」弹窗第一步·有种子预置的静态九宫格）。
 *
 * providerCode 为唯一关联键：选中预置项 = 为既有内置供应商写入/覆盖 API Key；
 * 目录之外选择「自定义供应商」才走 createLlmProvider 新建流程。
 *
 * <p><b>★取值口径（LP-6 起唯一事实来源 = {@code provider-preset.json}）</b>：
 * {@code protocolType / baseUrl / defaultModel / catalogId} 是**平台内置供应商的规范注册信息**，
 * 单源定于 {@code helloai-core/src/main/resources/provider-preset.json}（后端
 * {@code LlmProviderCatalogService.listPresets()} 经 {@code GET /api/admin/llm-providers/presets}
 * 下发）。本目录<b>仅保留展示元数据 + 有种子预置的九宫格供第一步勾选</b>；仍携带的
 * 结构字段是 preset 的<b>镜像</b>（新供应商走 const 前端静态目录 → 后端 preset 端点渲染为演进目标）。
 * 一致性由 {@code scripts/shell/verify-provider-catalog-parity.sh} 守卫（接入门禁 3），
 * 该脚本以 preset 为源、对本目录做「镜像比对」（存在即比、缺失不拦）。
 *
 * <p><b>发现驱动预置</b>（LP-6：小米 MiMo，seeded=false）：不进本静态九宫格，由后端 preset
 * 端点渲染并在「填 key → 发现下拉 → 勾选导入」链路上展示（LP-7 落地）。
 *
 * <p><b>{@code catalogId}</b> 是该厂商在 <b>models.dev</b> 目录中的键（⇐ magpie {@code PresetDef.Catalog}），
 * 为 {@code defaultModel} 的归属锚点；{@code M-3}（模型目录种子）据此拉取模型清单落 {@code llm_provider_model}。
 * <b>教训</b>：本目录曾长期留存 {@code deepseek-chat} / {@code moonshot-v1-8k} /
 * {@code qwen-turbo} / {@code MiniMax-Text-01} 四个陈旧值——其中 {@code moonshot-v1-8k} 已下线（调用 404，
 * 见 V61 注释）为「验证失败」直接根因，{@code deepseek-chat} 已不在模型目录内（见 V101 注释）导致注册被拒。
 * {@code baseUrl} 同理：OpenAI 兼容模式实际端点为 {@code {baseUrl}/v1/chat/completions}
 * （见 {@code application.yml} 的 dashscope 段注释），故 {@code baseUrl} <b>不得</b>自带 {@code /v1} 后缀。
 * </p>
 */
import type { ProtocolType } from '@/api/settings'

/** 目录条目：展示元数据 + 新建自定义供应商时的缺省端点配置。 */
export interface CatalogProvider {
  providerCode: string
  providerName: string
  /** 徽标文字（品牌首字母，monogram 风格，不引外部 logo）。 */
  monogram: string
  /** 品牌主色（徽标底色）。 */
  brandColor: string
  /** 卡片副标题（一句话说明）。 */
  tagline: string
  protocolType: ProtocolType
  baseUrl: string
  defaultModel: string
  /**
   * models.dev 目录 id（⇐ magpie `PresetDef.Catalog`）：该厂商在 models.dev 目录中的键。
   * `defaultModel` 必须落在该目录下；`M-3`（模型目录种子）据此拉取模型清单。
   */
  catalogId: string
  /** 官方 API Key 获取页（表单「获取 API 密钥」链接）⇐ magpie `KeysURL`；本地 / 免 Key 供应商可缺省。 */
  apiKeyUrl?: string
  /** 该厂商模型列表 / API 文档（自动发现失败时供管理员手工填写模型）。 */
  modelDocsUrl?: string
  /**
   * 是否支持「发现模型」（拉取 `{baseUrl}/v1/models`）。镜像 `provider-preset.json` 的
   * `discoverable`：预设是否声明可自动发现模型（当前 OpenAI 兼容为 true）。
 * UI 对所有受支持协议都允许尝试加载，失败按 `modelDocsUrl` 手工录入兜底。
   */
  discoverable?: boolean
}

export const PROVIDER_CATALOG: CatalogProvider[] = [
  {
    providerCode: 'deepseek',
    providerName: 'DeepSeek',
    monogram: 'DS',
    brandColor: '#4D6BFE',
    tagline: '深度求索 · 高性价比通用大模型',
    protocolType: 'OPENAI_COMPATIBLE',
    baseUrl: 'https://api.deepseek.com',
    // 目录默认位（llm_provider_model.is_default=1）：V155 对齐官方《模型细节》文档，
    // 官方现行名只有 deepseek-flash / deepseek-v4-pro；'deepseek-v4-flash' 为废弃别名（V109:17 留痕）
    defaultModel: 'deepseek-flash',
    catalogId: 'deepseek',
    apiKeyUrl: 'https://platform.deepseek.com/api_keys',
    modelDocsUrl: 'https://api-docs.deepseek.com/zh-cn/api/list-models',
    // 支持 /v1/models 发现（2026-12-12 实测该端点返回 401 为 Key 无效鉴权，非路径缺失）：
    // 与 preset `discoverable=true` 一致。
    discoverable: true
  },
  {
    providerCode: 'moonshot',
    providerName: 'Kimi（月之暗面）',
    monogram: 'K',
    brandColor: '#1F2430',
    tagline: 'Moonshot · 长上下文对话模型',
    protocolType: 'OPENAI_COMPATIBLE',
    // 不带 /v1：OpenAI 兼容模式实际端点为 {baseUrl}/v1/chat/completions
    baseUrl: 'https://api.moonshot.cn',
    // moonshot-v1 全系列 2026-08-31 已下线（404，V61 订正）：切目录默认位 kimi-k3
    defaultModel: 'kimi-k3',
    catalogId: 'moonshotai',
    apiKeyUrl: 'https://platform.moonshot.cn/console/api-keys',
    modelDocsUrl: 'https://platform.kimi.com/docs/api/list-models'
  },
  {
    providerCode: 'minimax',
    providerName: 'MiniMax',
    monogram: 'MM',
    brandColor: '#2F54EB',
    tagline: '稀宇 · 通用文本大模型',
    // MiniMax 走 Anthropic 兼容接口（application.yml 与 V46 种子同口径），非 OpenAI 兼容
    protocolType: 'ANTHROPIC_COMPATIBLE',
    baseUrl: 'https://api.minimaxi.com/anthropic',
    // M2.5 / M2.7 全系列即将下线（V108 订正）：切现役 MiniMax-M3（参考 magpie workbuddy.go:91 / factory.go:625）
    defaultModel: 'MiniMax-M3',
    catalogId: 'minimax',
    apiKeyUrl: 'https://platform.minimaxi.com/user-center/basic-information/interface-key',
    modelDocsUrl: 'https://platform.minimaxi.com/docs/faq/models'
  },
  {
    providerCode: 'dashscope',
    providerName: '通义千问',
    monogram: 'QW',
    brandColor: '#FF6A00',
    tagline: '阿里云百炼 · Qwen 系列模型',
    protocolType: 'OPENAI_COMPATIBLE',
    // 不带 /v1：OpenAI 兼容模式实际端点为 {baseUrl}/v1/chat/completions
    baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode',
    // 目录默认位（V101 订正）：旧值 'qwen-turbo' 已不在目录内
    defaultModel: 'qwen3.7-plus',
    catalogId: 'alibaba',
    apiKeyUrl: 'https://bailian.console.aliyun.com/?apiKey=1#/api-key',
    modelDocsUrl: 'https://help.aliyun.com/zh/model-studio/list-models'
  },
  {
    providerCode: 'openai',
    providerName: 'OpenAI',
    monogram: 'AI',
    brandColor: '#10A37F',
    tagline: 'OpenAI · GPT 系列对话模型',
    protocolType: 'OPENAI_COMPATIBLE',
    baseUrl: 'https://api.openai.com',
    defaultModel: 'gpt-4o',
    catalogId: 'openai',
    apiKeyUrl: 'https://platform.openai.com/api-keys',
    modelDocsUrl: 'https://platform.openai.com/docs/api-reference/models/list'
  },
  {
    providerCode: 'anthropic',
    providerName: 'Anthropic',
    monogram: 'C',
    brandColor: '#D97757',
    tagline: 'Anthropic · Claude 系列模型',
    protocolType: 'ANTHROPIC_COMPATIBLE',
    baseUrl: 'https://api.anthropic.com',
    defaultModel: 'claude-sonnet-4-5',
    catalogId: 'anthropic',
    apiKeyUrl: 'https://console.anthropic.com/settings/keys',
    modelDocsUrl: 'https://platform.claude.com/docs/en/api/models/list'
  },
  {
    providerCode: 'xai',
    providerName: 'xAI',
    monogram: 'G',
    brandColor: '#1A1A1A',
    tagline: 'xAI · Grok 系列模型',
    protocolType: 'OPENAI_COMPATIBLE',
    baseUrl: 'https://api.x.ai',
    defaultModel: 'grok-4.7',
    catalogId: 'xai',
    apiKeyUrl: 'https://console.x.ai',
    modelDocsUrl: 'https://docs.x.ai/developers/rest-api-reference/inference/models'
  },
  {
    providerCode: 'mistral',
    providerName: 'Mistral AI',
    monogram: 'M',
    brandColor: '#FF7000',
    tagline: 'Mistral · 轻量高效生成模型',
    protocolType: 'OPENAI_COMPATIBLE',
    baseUrl: 'https://api.mistral.ai',
    defaultModel: 'mistral-large-latest',
    catalogId: 'mistral',
    apiKeyUrl: 'https://console.mistral.ai/api-keys',
    modelDocsUrl: 'https://docs.mistral.ai/api/endpoint/models'
  },
  {
    providerCode: 'groq',
    providerName: 'Groq',
    monogram: 'GQ',
    brandColor: '#F55036',
    tagline: 'Groq · 极速推理芯片服务',
    protocolType: 'OPENAI_COMPATIBLE',
    baseUrl: 'https://api.groq.com/openai',
    defaultModel: 'llama-3.3-70b-versatile',
    catalogId: 'groq',
    apiKeyUrl: 'https://console.groq.com/keys',
    modelDocsUrl: 'https://console.groq.com/docs/models'
  }
]

/** 按 providerCode 查目录条目；未命中返回 null（自定义供应商）。 */
export function findCatalogProvider(providerCode: string): CatalogProvider | null {
  return PROVIDER_CATALOG.find(p => p.providerCode === providerCode) || null
}

/**
 * 「添加模型」弹窗第一步（厂商九宫格）选中项。
 *
 * <p>LP-7：九宫格数据源 = 后端 `GET /api/admin/llm-providers/presets`
 * （provider-preset.json 单源），故选中项是 {@link LlmProviderPreset} 的展示映射；
 * 其结构字段与 {@link CatalogProvider}（静态镜像）字段对齐，可直接复用该类型。</p>
 *
 * <p>「自定义模型」卡片则以 {@link CUSTOM_PROVIDER_CODE} 为 providerCode 表示，
 * 由 {@link isCustomPickerEntry} 判定，进入 AddModelFormDialog 后走手工 baseUrl 回退流程。</p>
 */
export type PickerEntry = CatalogProvider

/** 厂商九宫格中「自定义模型」卡片的 providerCode 占位值（非真实 provider）。 */
export const CUSTOM_PROVIDER_CODE = '__custom__'

/** 判定九宫格选中项是否为「自定义模型」卡片。 */
export function isCustomPickerEntry(entry: PickerEntry | null | undefined): boolean {
  return !!entry && entry.providerCode === CUSTOM_PROVIDER_CODE
}
