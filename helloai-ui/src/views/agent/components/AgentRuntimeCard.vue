<template>
  <div class="detail-card">
    <div class="card-subtitle">
      运行健康与调度容量
    </div>

    <template v-if="runtime">
      <div class="metrics-row">
        <div class="metric">
          <span class="metric-num">{{ runtime.consecutiveFailureCount ?? 0 }}</span>
          <span class="metric-label">连续失败</span>
        </div>
        <div class="metric">
          <span class="metric-num">{{ runtime.inFlightCount ?? 0 }}</span>
          <span class="metric-label">在飞子任务</span>
        </div>
        <div class="metric">
          <span class="metric-num">{{ quotaText }}</span>
          <span class="metric-label">并发额度</span>
        </div>
      </div>

      <div class="progress-row">
        <el-progress
          v-if="!runtime.unlimited && quotaValue != null && quotaValue > 0"
          :percentage="usagePercent"
          :stroke-width="8"
          :show-text="false"
          :status="usagePercent >= 100 ? 'exception' : undefined"
        />
        <span class="hint">{{ quotaHint }}</span>
      </div>

      <div class="info-grid">
        <span class="label">失败回退阈值</span>
        <span>{{ runtime.failureThreshold ?? '-' }} 次（N11，连续失败达到后触发回退扫描）</span>
        <span class="label">回退开关 / 冷却</span>
        <span>{{ runtime.fallbackEnabled ? '已开启' : '已关闭' }} / {{ runtime.cooldownMinutes ?? '-' }} 分钟</span>
        <span class="label">失败计数</span>
        <span>
          retry {{ runtime.retryCount ?? 0 }} ·
          continuation {{ runtime.continuationCount ?? 0 }} ·
          recovery {{ runtime.recoveryCount ?? 0 }}
        </span>
        <span class="label">最近失败</span>
        <span>{{ fmtTime(runtime.lastFailureTime) }}</span>
        <span class="label">最近回退</span>
        <span>{{ fmtTime(runtime.lastFallbackTime) }}</span>
        <span class="label">额度来源</span>
        <span>{{ quotaSourceText }}</span>
        <span class="label">额度强制</span>
        <span>{{ runtime.quotaEnforced ? '已开启（满额时选人链跳过并拒派）' : '已关闭（声明额度不拦截派发）' }}</span>
        <template v-if="runtime.activeLease">
          <span class="label">值班租约</span>
          <span>
            {{ runtime.activeLease.workMode || '-' }} ·
            最大并发 {{ runtime.activeLease.maxConcurrent ?? '-' }} ·
            到期 {{ fmtTime(runtime.activeLease.expireTime) }}
          </span>
        </template>
        <span class="label">在线状态</span>
        <span>{{ onlineText }}</span>
      </div>

      <p class="footnote">
        额度按当前 ACTIVE 值班租约的 maxConcurrent、否则按 capabilities.maxConcurrentTasks 解析；
        在飞占用统计 ASSIGNED / IN_PROGRESS / REWORK 子任务。
        retry / continuation / recovery 是独立累计的失败计数，不是剩余配额。
      </p>
    </template>
    <span
      v-else
      class="hint"
    >暂无运行数据</span>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { AgentDetail, AgentRuntimeSummary } from '@/types'
import { fmtTime } from '@/utils/tableConfig'

const props = defineProps<{
  runtime: AgentRuntimeSummary | null | undefined
  agent: AgentDetail
}>()

const quotaValue = computed(() => props.runtime?.quota ?? null)
const quotaText = computed(() => {
  if (!props.runtime) return '-'
  if (props.runtime.unlimited) return '不限制'
  return `${props.runtime.inFlightCount ?? 0} / ${props.runtime.quota ?? '-'}`
})
const usagePercent = computed(() => {
  const quota = quotaValue.value
  if (!quota || quota <= 0) return 0
  return Math.min(100, Math.round((props.runtime?.inFlightCount ?? 0) * 100 / quota))
})
const quotaHint = computed(() => {
  if (!props.runtime) return '-'
  if (props.runtime.unlimited) return '未声明并发额度：平台不限制并发'
  const remaining = props.runtime.remainingQuota
  return remaining === null || remaining === undefined
    ? '剩余额度未知'
    : `剩余 ${remaining} 个并发位`
})
const quotaSourceText = computed(() => {
  switch (props.runtime?.quotaSource) {
  case 'LEASE': return '当前值班租约（maxConcurrent）'
  case 'CAPABILITY': return '能力声明（capabilities.maxConcurrentTasks）'
  case 'UNLIMITED': return '未声明（不限制）'
  default: return '-'
  }
})

const onlineLabels: Record<string, string> = {
  ONLINE: '在线', IDLE: '空闲', OFFLINE: '离线', SLEEPING: '已暂停（睡眠）'
}
const onlineText = computed(() => {
  const status = props.agent.onlineStatus
  const base = status ? (onlineLabels[status] || status) : '未知'
  if (props.agent.accessType === 'API_KEY_LLM') {
    return `${base}（平台内 LLM 由平台触发，不依赖运行时心跳）`
  }
  return base
})
</script>

<style scoped>
.metrics-row {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
  margin-bottom: 12px;
}
.metric {
  background: var(--ha-surface);
  border-radius: var(--ha-radius-md);
  padding: 10px 8px;
  text-align: center;
}
.metric-num {
  display: block;
  font-size: 20px;
  font-weight: 700;
  color: var(--ha-primary);
  line-height: 1.4;
}
.metric-label { font-size: 12px; color: var(--ha-muted); }
.progress-row { margin-bottom: 12px; }
.hint { font-size: 12px; color: var(--ha-muted); }
.info-grid {
  display: grid;
  grid-template-columns: 120px 1fr;
  gap: 8px 12px;
  font-size: 13px;
  line-height: 1.6;
}
.label { color: var(--ha-muted); }
.footnote {
  margin: 12px 0 0;
  font-size: 12px;
  line-height: 1.7;
  color: var(--ha-muted);
}
@media (max-width: 768px) {
  .info-grid { grid-template-columns: 96px 1fr; }
}
</style>
