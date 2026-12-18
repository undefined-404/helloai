<template>
  <el-dialog
    :model-value="modelValue"
    :title="data?.title || '生成接入内容'"
    width="880px"
    top="3vh"
    append-to-body
    :close-on-click-modal="false"
    @update:model-value="$emit('update:modelValue', $event)"
    @opened="handleOpened"
  >
    <div v-loading="loading">
      <!-- Agent 摘要 -->
      <el-descriptions
        v-if="data"
        :column="2"
        border
        size="small"
        style="margin-bottom:16px"
      >
        <el-descriptions-item label="Agent">
          {{ data.agentName }}
        </el-descriptions-item>
        <el-descriptions-item label="角色">
          {{ data.role }}
        </el-descriptions-item>
        <el-descriptions-item label="API Key">
          <code>{{ data.apiKey && data.apiKey.length > 12 ? data.apiKey.substring(0, 12) + '...' : data.apiKey }}</code>
        </el-descriptions-item>
        <el-descriptions-item label="服务地址">
          {{ data.baseUrl }}
        </el-descriptions-item>
      </el-descriptions>

      <!-- 内容区 -->
      <div
        v-if="data"
        style="margin-bottom:8px;font-size:12px;color:var(--ha-muted)"
      >
        以下是 HelloAI 平台为该 Agent 生成的接入内容。请按需使用底部按钮：
        <strong>复制全部</strong> 用于人工交接；
        <strong style="color:var(--el-color-success)">下载技能包(.zip)</strong> 用于整体交付（SKILL.md + scripts/ 脚本，需整体解压到 IDE 的 skills 目录，勿只拿单个 md）；
        <strong style="color:var(--el-color-warning)">一键上班口令</strong> 用于在新会话第一句话里激活 AI Agent。
      </div>
      <el-input
        v-if="data"
        type="textarea"
        :rows="18"
        :model-value="data.content"
        readonly
        style="font-family: monospace; font-size:12px; line-height:1.7"
      />
    </div>

    <template #footer>
      <el-button
        type="primary"
        @click="copyContent"
      >
        📋 复制全部
      </el-button>
      <el-button
        type="success"
        plain
        :loading="skillZipLoading"
        @click="downloadSkillZip"
      >
        ⬇️ 下载技能包(.zip)
      </el-button>
      <el-button
        type="warning"
        @click="copyActivation"
      >
        🚀 一键上班口令
      </el-button>
      <el-button @click="close">
        关闭
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { errorMessage } from '@/utils/errors'
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { agentApi } from '@/api/agent'
import { copyTextWithToast } from '@/composables/useClipboardWithFallback'
import type { AgentOnboardingResponse } from '@/types'

const props = defineProps<{
  modelValue: boolean
  agentId: string | number | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
}>()

const loading = ref(false)
const skillZipLoading = ref(false)
const data = ref<AgentOnboardingResponse | null>(null)

async function fetchData() {
  if (!props.agentId) return
  loading.value = true
  try {
    data.value = await agentApi.getOnboardingContent(String(props.agentId))
  } catch (e: unknown) {
    const msg = errorMessage(e, '获取接入内容失败')
    ElMessage.error(msg)
    data.value = null
  } finally {
    loading.value = false
  }
}

function handleOpened() {
  fetchData()
}

// 当外部 agentId 变化且弹窗已打开时重新拉取
watch(() => props.agentId, (newVal) => {
  if (props.modelValue && newVal) {
    fetchData()
  }
})

async function copyContent() {
  if (!data.value) return
  // 使用带降级的剪贴板写入，兼容 HTTP 公网部署下 navigator.clipboard 不可用的情况
  await copyTextWithToast(data.value.content, '已复制全部接入内容到剪贴板')
}

// 文件名净化：仅保留 ASCII 字母/数字/短横线/下划线，中文名降级为 _
// 避免 Windows/Linux 下文件名出现跨平台兼容问题
function sanitizeFilename(name: string): string {
  const safe = (name || 'agent').replace(/[^a-zA-Z0-9_-]/g, '_').slice(0, 64)
  return safe || 'agent'
}

// 下载技能包(.zip)：SKILL.md（已渲染）+ scripts/ 全量脚本整体打包；
// 解压后把 <role>-skill 目录整体复制到 IDE 的 skills 目录（勿只拿单个 md，脚本随包交付）
// 文件名带 Agent 名称（TeleAgent-executor -> hello_ai_TeleAgent_executor-skill.zip，连字符转下划线）
async function downloadSkillZip() {
  if (!data.value || !props.agentId) return
  skillZipLoading.value = true
  try {
    const resp = await agentApi.getSkillZip(String(props.agentId))
    const blob = resp.data
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    const namePart = sanitizeFilename(String(data.value.agentName || data.value.role || 'agent')).replace(/-/g, '_')
    a.download = `hello_ai_${namePart}-skill.zip`
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
    ElMessage.success('已下载技能包(.zip)，请整体解压到 IDE 的 skills 目录')
  } catch (e: unknown) {
    const msg = errorMessage(e, '下载技能包失败')
    ElMessage.error(msg)
  } finally {
    skillZipLoading.value = false
  }
}

// 复制一键上班口令：粘到 IDE 对话框第一句话即可触发 AI Agent 自检接入
// 口令尾部带上服务地址（本地/服务器 IP 不同，由后端 AgentBaseUrlResolver 动态解析）
// 追加「必须在当前对话内逐轮执行」：防止部分 AI 把这套打卡→接任务流程写成 python 脚本后台轮询——
// 后台脚本只接单不执行（脱离当前对话不会触发对应 skills / prompt 提示词），任务完成质量会很差
async function copyActivation() {
  if (!data.value) return
  const cmd = `你是 HelloAI 平台的 ${data.value.agentName}（ID=${data.value.agentId}），请按平台 SKILL 接入并开始工作。服务地址:${data.value.baseUrl} 注意：「打卡 → 拉取 → 执行 → 提交」全流程必须在当前对话内逐轮执行，禁止写成 Python 脚本后台轮询。`
  // 使用带降级的剪贴板写入，兼容 HTTP 公网部署下 navigator.clipboard 不可用的情况
  await copyTextWithToast(cmd, '已复制激活口令，粘到 IDE 对话框即可触发接入')
}

function close() {
  emit('update:modelValue', false)
}
</script>
