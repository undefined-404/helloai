<template>
  <el-dialog
    v-model="visible"
    title="添加模型"
    width="640px"
    append-to-body
    @close="emit('update:modelValue', false)"
  >
    <div class="single-body">
      <!-- 顶部提示 -->
      <el-alert
        v-if="isCustom"
        type="info"
        :closable="false"
        show-icon
        class="step-alert"
      >
        <template #title>
          自定义模型：手工接入任意 OpenAI / Anthropic 兼容端点
        </template>
      </el-alert>
      <el-alert
        v-else-if="existingProvider"
        type="warning"
        :closable="false"
        show-icon
        class="step-alert"
      >
        <template #title>
          该供应商已添加（{{ existingProvider.apiKeyMasked || '已脱敏' }}），新填 Key 将覆盖现有密钥
        </template>
      </el-alert>

      <!-- API 密钥 + 自定义端点 -->
      <el-form
        ref="keyFormRef"
        :model="draft"
        :rules="keyRules"
        label-width="110px"
      >
        <el-form-item label="接入方式">
          <el-tag
            type="primary"
            effect="plain"
          >
            API Key（按量付费）
          </el-tag>
          <div class="form-hint">
            平台仅支持 API Key（按量付费），使用对应供应商的 API Key 查询并按量计费。
          </div>
        </el-form-item>
        <el-form-item
          label="API 密钥"
          prop="apiKey"
        >
          <el-input
            v-model="draft.apiKey"
            type="password"
            show-password
            :placeholder="existingProvider ? '输入新 Key，将覆盖现有密钥' : '输入供应商 API Key'"
          />
        </el-form-item>
        <template v-if="isCustom">
          <el-form-item
            label="显示名称"
            prop="customName"
          >
            <el-input
              v-model="draft.customName"
              placeholder="如 我的 OpenAI"
            />
          </el-form-item>
          <el-form-item
            label="Provider Code"
            prop="customCode"
          >
            <el-input
              v-model="draft.customCode"
              placeholder="小写字母数字中划线，如 my-openai"
            />
          </el-form-item>
          <el-form-item
            label="协议类型"
            prop="customProtocol"
          >
            <el-select
              v-model="draft.customProtocol"
              style="width: 100%"
            >
              <el-option
                v-for="opt in PROTOCOL_OPTIONS"
                :key="opt.value"
                :label="opt.label"
                :value="opt.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item
            label="Base URL"
            prop="customBaseUrl"
          >
            <el-input
              v-model="draft.customBaseUrl"
              placeholder="如 https://api.openai.com/v1"
            />
          </el-form-item>
        </template>
      </el-form>

      <!-- 模型选择：先加载，再做多选勾选 / 手工录入 -->
      <div class="model-section">
        <div class="section-head">
          <span class="section-title">选择模型</span>
          <el-button
            v-if="!discoveryAttempted"
            type="primary"
            plain
            :loading="submitting"
            @click="loadModels"
          >
            加载模型列表
          </el-button>
        </div>

        <el-alert
          v-if="discovering"
          type="info"
          :closable="false"
          show-icon
          class="step-alert"
        >
          <template #title>
            正在拉取该供应商可供选择的模型列表…
          </template>
        </el-alert>
        <el-button
          v-else-if="discoveryAttempted && !discoveryOk"
          type="primary"
          plain
          :loading="submitting"
          @click="loadModels"
        >
          重新加载模型列表
        </el-button>
        <el-alert
          v-else-if="!canAutoDiscover && discoveryAttempted"
          type="info"
          :closable="false"
          show-icon
          class="step-alert"
        >
          <template #title>
            该供应商不支持自动发现模型，请手工录入模型名
          </template>
        </el-alert>

        <!-- 发现驱动：多选勾选 + 默认单选框 -->
        <template v-if="discoveryOk">
          <div class="import-title">
            拉取到 {{ candidates.length }} 个模型，勾选要启用的，并指定默认模型
          </div>
          <el-table
            :data="candidates"
            size="small"
            border
            max-height="280"
            class="candidate-table"
            @selection-change="handleSelectionChange"
          >
            <el-table-column
              type="selection"
              width="44"
            />
            <el-table-column
              label="模型名"
              prop="name"
              min-width="180"
            />
            <el-table-column
              label="默认"
              width="70"
              align="center"
            >
              <template #default="{ row }">
                <el-radio
                  v-model="selectedDefault"
                  :label="row.name"
                  name="model-default"
                />
              </template>
            </el-table-column>
            <el-table-column
              label="上下文 Tokens"
              width="130"
              align="right"
            >
              <template #default="{ row }">
                {{ row.contextWindowTokens ?? '—' }}
              </template>
            </el-table-column>
            <el-table-column
              label="输出 Tokens"
              width="130"
              align="right"
            >
              <template #default="{ row }">
                {{ row.maxOutputTokens ?? '—' }}
              </template>
            </el-table-column>
          </el-table>
        </template>

        <!-- 手工兜底：非发现供应商 / 发现失败 -->
        <template v-else-if="discoveryAttempted && !discovering">
          <div class="import-title">
            {{ discoveryFailed ? '模型列表加载失败，可查阅厂商 API 文档后手工录入模型名' : '该供应商不支持自动发现模型，请查阅厂商 API 文档后手工录入模型名' }}
          </div>
          <el-alert
            v-if="discoveryFailed"
            type="warning"
            :closable="false"
            show-icon
            class="step-alert"
          >
            <template #title>
              {{ discoveryError }}
            </template>
            <a
              v-if="modelDocsUrl"
              :href="modelDocsUrl"
              target="_blank"
              rel="noopener noreferrer"
              class="provider-doc-link"
            >
              {{ docsLinkLabel }}
            </a>
          </el-alert>
          <el-alert
            v-else-if="!canAutoDiscover"
            type="info"
            :closable="false"
            show-icon
            class="step-alert"
          >
            <template #title>
              该协议暂不支持自动获取模型列表，请按厂商文档填写模型 ID
            </template>
            <a
              v-if="modelDocsUrl"
              :href="modelDocsUrl"
              target="_blank"
              rel="noopener noreferrer"
              class="provider-doc-link"
            >
              {{ docsLinkLabel }}
            </a>
          </el-alert>
          <div class="manual-add">
            <el-input
              v-model="manualModelName"
              placeholder="输入模型名，如 Claude Sonnet 4"
              :disabled="manualAdding"
              @keyup.enter="addManualModel"
            />
            <el-button
              type="primary"
              :loading="manualAdding"
              @click="addManualModel"
            >
              添加
            </el-button>
          </div>
          <div
            v-if="manualModels.length"
            class="manual-list"
          >
            <el-tag
              v-for="m in manualModels"
              :key="m"
              closable
              :type="m === manualDefault ? 'primary' : 'info'"
              @close="removeManualModel(m)"
            >
              {{ m }}{{ m === manualDefault ? '（默认）' : '' }}
            </el-tag>
          </div>
          <el-select
            v-if="manualModels.length > 1"
            v-model="manualDefault"
            placeholder="选择默认模型"
            class="manual-default"
          >
            <el-option
              v-for="m in manualModels"
              :key="m"
              :label="m"
              :value="m"
            />
          </el-select>
        </template>
      </div>

      <!-- 保存完成摘要 -->
      <template v-if="completed">
        <el-alert
          :type="importMsg.type"
          :closable="false"
          show-icon
          class="step-alert"
        >
          <template #title>
            {{ importMsg.title }}
          </template>
          <div class="verify-message">
            {{ importMsg.detail }}
          </div>
        </el-alert>
        <el-alert
          v-if="verifyResult"
          :type="verifyResult.success ? 'success' : 'error'"
          :closable="false"
          show-icon
        >
          <template #title>
            {{ verifyResult.success ? 'API Key 验证通过' : 'API Key 验证未通过' }}
          </template>
          <div class="verify-message">
            {{ verifyResult.message }}
          </div>
        </el-alert>
        <div class="verify-hint">
          密钥已保存并实时生效。验证以最小请求（max_tokens=1）直探供应商端点，不产生实质用量。
        </div>
      </template>
    </div>

    <template #footer>
      <template v-if="!completed">
        <el-button @click="visible = false">
          取消
        </el-button>
        <el-button
          type="primary"
          :loading="importing"
          :disabled="!canImport"
          @click="handleImport"
        >
          保存模型
        </el-button>
      </template>
      <el-button
        v-else
        type="primary"
        @click="visible = false"
      >
        完成
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { errorDetail, errorMessage } from '@/utils/errors'
import { ref, reactive, computed, watch } from 'vue'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import {
  settingsApi,
  PROTOCOL_OPTIONS,
  type LlmProviderResponse,
  type ProtocolType,
  type ApiKeyVerifyResult,
  type DiscoveredModel,
  type TokenLimits
} from '@/api/settings'
import { findCatalogProvider, CUSTOM_PROVIDER_CODE, type CatalogProvider } from './providerCatalog'
import type { LongId } from '@/types'

const props = defineProps<{
  modelValue: boolean
  providers: LlmProviderResponse[]
  initial: CatalogProvider | null
}>()
const emit = defineEmits<{
  'update:modelValue': [v: boolean]
  added: [providerId: LongId]
}>()

const visible = ref(props.modelValue)
watch(() => props.modelValue, v => { visible.value = v })
watch(visible, v => emit('update:modelValue', v))

const keyFormRef = ref<FormInstance>()
const submitting = ref(false)
const verifying = ref(false)
const importing = ref(false)

// ---- API 密钥字段 ----
const draft = reactive({
  providerCode: '',
  billingType: 'API_KEY' as const,
  apiKey: '',
  customName: '',
  customCode: '',
  customProtocol: 'OPENAI_COMPATIBLE' as ProtocolType,
  customBaseUrl: '',
  customDefaultModel: ''
})
const isCustom = computed(() => draft.providerCode === CUSTOM_PROVIDER_CODE)
const selectedEntry = computed(() =>
  findCatalogProvider(draft.providerCode) || (props.initial && props.initial.providerCode === draft.providerCode ? props.initial : null)
)
/**
 * 所有受支持的协议都允许尝试拉取模型列表（OpenAI 兼容 Bearer / Anthropic 兼容 x-api-key）。
 * 即使预设标注 discoverable=false 或自定义端点也允许尝试，失败再按厂商文档手工录入。
 */
const canAutoDiscover = computed(() => true)
const existingProvider = computed(() =>
  props.providers.find(p => p.providerCode === draft.providerCode) || null
)
/** 加载失败时展示厂商对应的模型 / API 文档；自定义供应商无预设目录时不提供。 */
const modelDocsUrl = computed(() => {
  if (isCustom.value) return ''
  return selectedEntry.value?.modelDocsUrl || ''
})
const docsLinkLabel = computed(() => `${selectedEntry.value?.providerName || '该厂商'} 模型 / API 文档`)
const discoveryFailed = ref(false)
const discoveryError = ref('')

const keyRules = computed<FormRules>(() => {
  const base: FormRules = {
    apiKey: [{ required: true, message: '请输入 API 密钥', trigger: 'blur' }]
  }
  if (!isCustom.value) return base
  return {
    ...base,
    customName: [{ required: true, message: '请输入显示名称', trigger: 'blur' }],
    customCode: [
      { required: true, message: '请输入 Provider Code', trigger: 'blur' },
      { pattern: /^[a-z0-9][a-z0-9-]{1,63}$/, message: '全小写字母数字中划线，长度 2-64', trigger: 'blur' }
    ],
    customProtocol: [{ required: true, message: '请选择协议类型', trigger: 'change' }],
    customBaseUrl: [{ required: true, message: '请输入 Base URL', trigger: 'blur' }]
  }
})

// ---- 模型选择字段 ----
const savedProviderId = ref<LongId | null>(null)
const discoveryAttempted = ref(false)
const discovering = ref(false)
const discoveryOk = ref(false)
const candidates = ref<DiscoveredModel[]>([])
const checkedModels = ref<string[]>([])
const selectedDefault = ref('')
const manualModelName = ref('')
const manualModels = ref<string[]>([])
const manualDefault = ref('')
const manualAdding = ref(false)

const canImport = computed(() =>
  discoveryOk.value
    ? checkedModels.value.length > 0 && !!selectedDefault.value && checkedModels.value.includes(selectedDefault.value)
    : manualModels.value.length > 0
)

// ---- 完成字段 ----
const completed = ref(false)
const importMsg = ref<{ type: 'success' | 'warning' | 'error'; title: string; detail: string }>({
  type: 'success', title: '', detail: ''
})
const verifyResult = ref<ApiKeyVerifyResult | null>(null)

// 打开弹窗：重置为初始态
watch(visible, (v) => {
  if (!v) return
  submitting.value = false
  verifying.value = false
  importing.value = false
  discoveryAttempted.value = false
  discoveryFailed.value = false
  discoveryError.value = ''
  discovering.value = false
  discoveryOk.value = false
  candidates.value = []
  checkedModels.value = []
  selectedDefault.value = ''
  manualModels.value = []
  manualDefault.value = ''
  manualModelName.value = ''
  savedProviderId.value = null
  completed.value = false
  verifyResult.value = null
  importMsg.value = { type: 'success', title: '', detail: '' }
  const entry = props.initial
  draft.providerCode = entry?.providerCode || CUSTOM_PROVIDER_CODE
  draft.apiKey = ''
  draft.customName = ''
  draft.customCode = ''
  draft.customProtocol = 'OPENAI_COMPATIBLE'
  draft.customBaseUrl = ''
  draft.customDefaultModel = ''
  keyFormRef.value?.clearValidate()
})

/** 加载模型列表：校验 Key → 复用/创建 Provider + 落 Key → 发现候选（或落到手工兜底）。 */
async function loadModels() {
  if (!keyFormRef.value) return
  try {
    await keyFormRef.value.validate()
  } catch {
    return
  }
  submitting.value = true
  try {
    const providerId = await ensureProviderAndSaveKey()
    savedProviderId.value = providerId
    emit('added', providerId)
    await startDiscovery(providerId)
  } catch (e: unknown) {
    ElMessage.error(errorMessage(e, '保存失败'))
  } finally {
    submitting.value = false
  }
}

/** 复用或创建 Provider，并落 Key；返回 providerId。 */
async function ensureProviderAndSaveKey(): Promise<LongId> {
  let providerId: LongId
  if (existingProvider.value) {
    providerId = existingProvider.value.id
  } else if (isCustom.value) {
    const created = await settingsApi.createLlmProvider({
      providerCode: draft.customCode.trim(),
      providerName: draft.customName.trim(),
      protocolType: draft.customProtocol,
      baseUrl: draft.customBaseUrl.trim(),
      defaultModel: draft.customDefaultModel.trim() || undefined,
      billingType: draft.billingType,
      enabled: 1
    })
    providerId = created.id
    } else {
      const entry = selectedEntry.value!
    const created = await settingsApi.createLlmProvider({
      providerCode: entry.providerCode,
      providerName: entry.providerName,
      protocolType: entry.protocolType,
      baseUrl: entry.baseUrl,
      defaultModel: entry.defaultModel,
      billingType: draft.billingType,
      enabled: 1
    })
    providerId = created.id
  }
  await settingsApi.saveLlmProviderApiKey(providerId, draft.apiKey.trim())
  return providerId
}

/** 发现候选：仅「可自动发现」供应商（Anthropic 兼容 / discoverable=false 预置）落手工录入兜底。 */
async function startDiscovery(providerId: LongId) {
  discovering.value = true
  try {
    if (!canAutoDiscover.value) {
      discoveryOk.value = false
      discoveryFailed.value = false
      return
    }
    const list = (await settingsApi.discoverProviderModels(providerId)) || []
    if (list.length) {
      candidates.value = list
      checkedModels.value = list.map(m => m.name)
      selectedDefault.value = (list.find(m => m.name === draft.customDefaultModel.trim()) || list[0]).name
      discoveryOk.value = true
      discoveryFailed.value = false
      discoveryError.value = ''
    } else {
      discoveryOk.value = false
      discoveryFailed.value = true
      discoveryError.value = '该供应商没有返回可拉取的模型，可查阅下方厂商文档手工填写模型名'
      ElMessage.info('该供应商未返回可发现模型，请手工录入模型名')
    }
  } catch (e: unknown) {
    // 发现失败：不把上游报错原文（如 HTTP 401 的 JSON）上屏，统一落「手工录入」兜底。
    // 按错误类型给定向文案：401/403 ⇒ Key 无效（最常见）；其余 ⇒ 通用失败（LOG-20261212）。
    discoveryOk.value = false
    discoveryFailed.value = true
    const msg = errorDetail(e)
    discoveryError.value = /401|403|鉴权|Authentication|api ?key.*invalid/i.test(msg)
      ? '模型列表加载失败：供应商鉴权失败，请核对 API Key 后重试，或按下方文档手工填写模型名'
      : '模型列表加载失败：供应商暂不支持自动发现、接口不可用或返回格式不同，可按下方文档手工填写模型名'
    if (/401|403|鉴权|Authentication|api ?key.*invalid/i.test(msg)) {
      ElMessage.warning('供应商返回鉴权失败——通常是 Key 填错、已删除或欠费，核对后重试；急着用可先手工录入模型名')
    } else {
      ElMessage.info('自动发现模型失败，可手工录入模型名')
    }
  } finally {
    discovering.value = false
    discoveryAttempted.value = true
  }
}

function handleSelectionChange(rows: DiscoveredModel[]) {
  checkedModels.value = rows.map(r => r.name)
  if (selectedDefault.value && !checkedModels.value.includes(selectedDefault.value)) {
    selectedDefault.value = checkedModels.value[0] || ''
  }
}

function addManualModel() {
  const name = manualModelName.value.trim()
  if (!name) return
  if (manualModels.value.includes(name)) {
    ElMessage.warning('模型已添加')
    return
  }
  manualModels.value.push(name)
  if (!manualDefault.value) manualDefault.value = name
  manualModelName.value = ''
}

function removeManualModel(name: string) {
  manualModels.value = manualModels.value.filter(m => m !== name)
  if (manualDefault.value === name) {
    manualDefault.value = manualModels.value[0] || ''
  }
}

/** 保存模型：按勾选集合整表写库（模型名 + 默认 + token 透传）→ 自动验证 → 完成摘要。 */
async function handleImport() {
  if (!savedProviderId.value) return
  importing.value = true
  try {
    if (discoveryOk.value) {
      await importDiscovered()
    } else {
      await importManual()
    }
    await runAutoVerify(savedProviderId.value)
    completed.value = true
  } catch (e: unknown) {
    ElMessage.error(errorMessage(e, '导入失败'))
  } finally {
    importing.value = false
  }
}

async function importDiscovered() {
  const providerId = savedProviderId.value!
  const tokenLimits: Record<string, TokenLimits> = {}
  for (const m of candidates.value) {
    tokenLimits[m.name] = {
      contextWindowTokens: m.contextWindowTokens ?? null,
      maxOutputTokens: m.maxOutputTokens ?? null
    }
  }
  await settingsApi.saveAllProviderModels(providerId, {
    modelNames: checkedModels.value,
    defaultModel: selectedDefault.value,
    tokenLimits
  })
  importMsg.value = {
    type: 'success',
    title: `模型保存完成：共 ${checkedModels.value.length} 个`,
    detail: `默认模型：${selectedDefault.value}`
  }
}

async function importManual() {
  if (!manualModels.value.length) return
  const providerId = savedProviderId.value!
  const tokenLimits: Record<string, TokenLimits> = {}
  for (const m of manualModels.value) {
    tokenLimits[m] = { contextWindowTokens: null, maxOutputTokens: null }
  }
  await settingsApi.saveAllProviderModels(providerId, {
    modelNames: manualModels.value,
    defaultModel: manualDefault.value || manualModels.value[0],
    tokenLimits
  })
  importMsg.value = {
    type: 'success',
    title: `模型保存完成：共 ${manualModels.value.length} 个`,
    detail: (manualDefault.value || manualModels.value[0]) ? `默认模型：${manualDefault.value || manualModels.value[0]}` : '未设置默认模型，可在模型管理中配置'
  }
}

async function runAutoVerify(providerId: LongId) {
  verifying.value = true
  try {
    verifyResult.value = await settingsApi.verifyLlmProviderApiKey(providerId)
  } catch {
    verifyResult.value = { success: false, message: '验证请求发送失败，请稍后在供应商详情中重试' }
  } finally {
    verifying.value = false
  }
}

</script>

<style scoped>
.single-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
  padding: 4px 0;
}
.provider-doc-link {
  display: inline-block;
  margin-top: 6px;
  color: var(--ha-primary);
  text-decoration: underline;
}
.form-hint {
  margin-top: 6px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--ha-ink-secondary);
}
.step-alert {
  margin-bottom: 0;
}
.model-section {
  border-top: 1px solid var(--ha-border-light);
  padding-top: 12px;
}
.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}
.section-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--ha-ink);
}
.import-title {
  margin-bottom: 10px;
  font-size: 13px;
  color: var(--ha-ink-secondary);
}
.candidate-table {
  margin-bottom: 8px;
}
.manual-add {
  display: flex;
  gap: 8px;
  margin-bottom: 10px;
}
.manual-list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}
.manual-default {
  width: 100%;
  margin-bottom: 4px;
}
.verify-message {
  font-size: 13px;
  line-height: 1.6;
  word-break: break-all;
}
.verify-hint {
  font-size: 12px;
  line-height: 1.6;
  color: var(--ha-ink-secondary);
}
</style>
