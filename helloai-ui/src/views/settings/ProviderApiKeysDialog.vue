<template>
  <el-dialog
    v-model="visible"
    title="管理 API Key"
    width="860px"
    append-to-body
    @close="emit('update:modelValue', false)"
  >
    <div
      v-loading="loading"
      class="keys-panel"
    >
      <el-alert
        type="info"
        :closable="false"
        show-icon
        class="keys-alert"
      >
        <template #title>
          每个供应商只保留一把生效 Key，保存新 Key 会原地覆盖当前 Key（不保留历史）。
        </template>
        <div class="keys-alert-body">
          需要更换 Key 时直接在该供应商处「配置 Key」重新保存即可；删除当前 Key 后供应商会回到
          「未配置」，可再保存一把。
        </div>
      </el-alert>

      <el-table
        :data="rows"
        size="small"
        border
        class="keys-table"
        empty-text="该供应商尚未配置 API Key"
      >
        <el-table-column
          label="状态"
          width="100"
        >
          <template #default="{ row }">
            <el-tag
              :type="statusTagType(row)"
              size="small"
              effect="light"
            >
              {{ statusLabel(row) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column
          label="Key"
          min-width="150"
        >
          <template #default="{ row }">
            <span
              v-if="row.masked"
              class="key-mono"
            >{{ row.masked }}</span>
            <span
              v-else
              class="key-absent"
            >—（无明文可脱敏）</span>
          </template>
        </el-table-column>
        <el-table-column
          label="指纹"
          min-width="230"
        >
          <template #default="{ row }">
            <span
              class="key-mono key-fingerprint"
              :title="row.fingerprint || ''"
            >{{ row.fingerprint || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column
          label="创建时间"
          width="150"
        >
          <template #default="{ row }">
            {{ formatTime(row.createTime) }}
          </template>
        </el-table-column>
        <el-table-column
          label="操作"
          width="100"
          fixed="right"
        >
          <template #default="{ row }">
            <el-button
              size="small"
              type="danger"
              plain
              @click="handleDelete(row)"
            >
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div class="keys-hint">
        指纹 = 明文的 SHA-256 前缀（24 字符，不可逆），用于确认当前生效的是哪一把 Key；
        它不会暴露明文，也不能由指纹反推 Key。
      </div>
    </div>

    <template #footer>
      <el-button
        :loading="loading"
        @click="load"
      >
        刷新
      </el-button>
      <el-button
        type="primary"
        @click="visible = false"
      >
        完成
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  settingsApi,
  type LlmProviderApiKeyItem,
  type LlmProviderApiKeyChange,
  type LlmProviderResponse
} from '@/api/settings'

const props = defineProps<{
  modelValue: boolean
  provider: LlmProviderResponse | null
}>()
const emit = defineEmits<{
  'update:modelValue': [v: boolean]
  /** Key 有变化时通知父级（父级据此刷新 Provider 列表上的脱敏值 / 是否已配置）。 */
  changed: []
}>()

const visible = ref(props.modelValue)
watch(() => props.modelValue, v => { visible.value = v })
watch(visible, v => emit('update:modelValue', v))

const rows = ref<LlmProviderApiKeyItem[]>([])
const loading = ref(false)

// 打开即加载；provider 变化时（弹窗复用）也重载
watch(visible, v => { if (v) load() })

async function load() {
  if (!props.provider) {
    rows.value = []
    return
  }
  loading.value = true
  try {
    rows.value = await settingsApi.listLlmProviderApiKeys(props.provider.id) || []
  } catch {
    ElMessage.error('加载 Key 列表失败')
    rows.value = []
  } finally {
    loading.value = false
  }
}

function statusLabel(row: LlmProviderApiKeyItem): string {
  if (row.status === 'ACTIVE') return '当前生效'
  if (row.status === 'DISABLED') return '已停用'
  return '历史遗留'
}

function statusTagType(row: LlmProviderApiKeyItem): 'success' | 'info' | 'warning' {
  if (row.status === 'ACTIVE') return 'success'
  if (row.status === 'DISABLED') return 'info'
  return 'warning'
}

async function handleDelete(row: LlmProviderApiKeyItem) {
  const consequence = row.status === 'ACTIVE'
    ? '\n\n删除后该供应商将回到「未配置」，需要重新保存一把 Key 才能继续调用。'
    : ''
  try {
    await ElMessageBox.confirm(
      `删除后该 Key 不再出现在列表中（软删，审计记录仍保留）。${row.masked ? `\n\n目标：${row.masked}` : ''}${consequence}`,
      '删除 Key',
      { type: 'warning', confirmButtonText: '删除' }
    )
  } catch {
    return
  }
  await run(() => settingsApi.deleteLlmProviderApiKey(props.provider!.id, row.id),
    () => '已删除')
}

/** 统一执行：成功后刷新列表 + 通知父级 + 提示；失败由请求层弹错，这里兜底一句。 */
async function run(
  action: () => Promise<LlmProviderApiKeyChange>,
  successText: (r: LlmProviderApiKeyChange) => string
) {
  if (!props.provider) return
  try {
    const result = await action()
    ElMessage.success(successText(result))
    await load()
    emit('changed')
  } catch {
    await load()
  }
}

function formatTime(value?: string): string {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} `
    + `${pad(d.getHours())}:${pad(d.getMinutes())}`
}
</script>

<style scoped>
.keys-panel {
  min-height: 160px;
}
.keys-alert {
  margin-bottom: 12px;
}
.keys-alert-body {
  font-size: 12px;
  line-height: 1.6;
}
.keys-table {
  width: 100%;
}
.key-mono {
  font-family: var(--ha-font-mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
  font-size: 13px;
  word-break: break-all;
}
.key-fingerprint {
  font-size: 12px;
  color: var(--ha-ink-secondary);
}
.key-absent {
  font-size: 12px;
  color: var(--ha-muted);
}
.keys-hint {
  margin-top: 10px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--ha-muted);
}
</style>
