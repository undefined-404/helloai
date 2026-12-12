<template>
  <el-dialog
    v-model="visible"
    title="添加模型"
    width="640px"
    append-to-body
    @close="emit('update:modelValue', false)"
  >
    <div
      v-loading="loading"
      class="picker-body"
    >
      <div
        v-if="!loading"
        class="picker-grid"
        role="listbox"
        aria-label="选择 LLM 供应商"
      >
        <button
          v-for="p in entries"
          :key="p.providerCode"
          type="button"
          class="picker-card"
          :class="{ disabled: isConfigured(p.providerCode) }"
          :disabled="isConfigured(p.providerCode)"
          :aria-disabled="isConfigured(p.providerCode)"
          :aria-label="isConfigured(p.providerCode)
            ? p.providerName + '（已配置，可在列表页调整 Key 与模型）'
            : '选择 ' + p.providerName"
          @click="pick(p)"
        >
          <span
            class="picker-badge"
            :style="{ background: p.brandColor }"
          >{{ p.monogram }}</span>
          <span class="picker-info">
            <span class="picker-name">{{ p.providerName }}</span>
            <span class="picker-tagline">
              {{ isConfigured(p.providerCode) ? '已配置 · 请在列表页调整 Key 与模型' : p.tagline }}
            </span>
          </span>
          <span
            v-if="isConfigured(p.providerCode)"
            class="picker-configured-tag"
          >
            已配置
          </span>
          <el-icon
            v-else
            class="picker-arrow"
          >
            <ArrowRight />
          </el-icon>
        </button>
      </div>
      <div class="picker-footer-hint">
        选择预置供应商后仅需填写 API 密钥，模型下拉会自动发现导入；也可选择「自定义模型」手工接入任意 OpenAI / Anthropic 兼容端点。
      </div>
    </div>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ArrowRight } from '@element-plus/icons-vue'
import { settingsApi } from '@/api/settings'
import {
  CUSTOM_PROVIDER_CODE,
  type PickerEntry
} from './providerCatalog'

const props = defineProps<{
  modelValue: boolean
  /** 已配置 Key 的供应商 code 集合：这些厂商在九宫格中置灰不可选（改 Key 走详情页「配置 Key」覆盖）。 */
  configuredCodes?: string[]
}>()
const emit = defineEmits<{
  'update:modelValue': [v: boolean]
  pick: [entry: PickerEntry]
}>()

const configuredSet = computed(() => new Set(props.configuredCodes ?? []))
function isConfigured(code: string) {
  return configuredSet.value.has(code)
}

const visible = ref(props.modelValue)
watch(() => props.modelValue, v => { visible.value = v })
watch(visible, v => emit('update:modelValue', v))

const loading = ref(false)
const entries = ref<PickerEntry[]>([])

/** 自定义模型卡片：协议默认 OpenAI 兼容，进入 AddModelFormDialog 走手工 baseUrl 流程。 */
const CUSTOM_ENTRY: PickerEntry = {
  providerCode: CUSTOM_PROVIDER_CODE,
  providerName: '自定义模型',
  monogram: '＋',
  brandColor: '#8A94A6',
  tagline: '手工配置任意 OpenAI / Anthropic 兼容端点',
  protocolType: 'OPENAI_COMPATIBLE',
  baseUrl: '',
  defaultModel: '',
  catalogId: ''
}

async function loadPresets() {
  loading.value = true
  try {
    // 后端 provider-preset.json 单源下发；预设已带展示元数据，结构与 PickerEntry 对齐。
    const presets = (await settingsApi.listProviderPresets()) || []
    // 发现驱动预置（如小米 MiMo）在「填 key → 发现下拉 → 勾选导入」链路上同样支持，
    // 与有种子预置一并入格；自定义模型卡片恒在末尾。
    entries.value = [...(presets as PickerEntry[]), CUSTOM_ENTRY]
  } catch {
    // 预设目录端点不可用时降级为仅「自定义模型」入口，避免九宫格空窗。
    entries.value = [CUSTOM_ENTRY]
  } finally {
    loading.value = false
  }
}

// 每次打开弹窗重新拉取目录（后端 preset 单源，可能随版本演进）。
watch(visible, (v) => {
  if (v) loadPresets()
})

function pick(entry: PickerEntry) {
  // 已配置厂商不允许二次配置：Key 覆盖与模型调整走列表页详情（配置 Key / 模型配置）。
  if (isConfigured(entry.providerCode)) return
  visible.value = false
  emit('pick', entry)
}
</script>

<style scoped>
/* 供应商双列网格：卡片式按钮，monogram 徽标 + 名称 + 右箭头 */
.picker-body {
  min-height: 96px;
}
.picker-grid {
  display: grid;
  /* minmax(0, 1fr)：轨道下限取 0 而非内容自动最小值，
     否则卡片内 nowrap 文案会把列撑宽超出弹窗（列内容已由 ellipsis 截断兼容） */
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 12px;
}
.picker-card {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px 14px;
  background: var(--ha-surface);
  border: 1px solid var(--ha-border-light);
  border-radius: var(--ha-radius-md);
  cursor: pointer;
  text-align: left;
  font: inherit;
  color: inherit;
  transition: border-color 0.15s ease, background 0.15s ease, transform 0.15s ease;
}
.picker-card:hover,
.picker-card:focus-visible {
  border-color: var(--ha-primary);
  background: var(--ha-surface-hover);
  outline: none;
}
.picker-card:active {
  transform: scale(0.985);
}
.picker-badge {
  flex: 0 0 auto;
  width: 38px;
  height: 38px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--ha-radius-sm);
  border: 1px solid rgba(255, 255, 255, 0.10);
  color: #fff;
  font-size: 14px;
  font-weight: 700;
  letter-spacing: 0.5px;
}
.picker-info {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.picker-name {
  font-size: 14px;
  font-weight: 600;
  color: var(--ha-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.picker-tagline {
  font-size: 12px;
  color: var(--ha-ink-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.picker-arrow {
  flex: 0 0 auto;
  color: var(--ha-ink-secondary);
  font-size: 14px;
}
.picker-card:hover .picker-arrow {
  color: var(--ha-primary);
}
/* 已配置厂商：置灰不可选，Key 调整走列表页详情 */
.picker-card.disabled {
  cursor: not-allowed;
  opacity: 0.55;
}
.picker-card.disabled:hover,
.picker-card.disabled:active {
  border-color: var(--ha-border-light);
  background: var(--ha-surface);
  transform: none;
}
.picker-configured-tag {
  flex: 0 0 auto;
  font-size: 11px;
  line-height: 1;
  padding: 4px 8px;
  border-radius: 999px;
  color: var(--ha-ink-secondary);
  background: var(--ha-surface-hover, var(--ha-border-light));
}
.picker-footer-hint {
  margin-top: 14px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--ha-ink-secondary);
}
</style>