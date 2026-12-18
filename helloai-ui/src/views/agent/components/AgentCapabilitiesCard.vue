<template>
  <div class="detail-card">
    <div class="card-subtitle">
      能力与团队归属
    </div>

    <div class="meta-grid">
      <span class="meta-label">接入类型</span>
      <span class="meta-value">{{ accessTypeLabel }}</span>
      <span class="meta-label">模型</span>
      <span class="meta-value">{{ agent.modelType || '未绑定（外部 Agent）' }}</span>
    </div>

    <div class="section-label">
      技能声明
    </div>
    <div
      v-if="skills.length"
      class="tag-wrap"
    >
      <el-tag
        v-for="skill in skills"
        :key="skill"
        size="small"
        effect="plain"
      >
        {{ skill }}
      </el-tag>
    </div>
    <span
      v-else
      class="muted"
    >未声明技能</span>

    <template v-if="capabilityEntries.length">
      <div class="section-label">
        能力声明（capabilities）
      </div>
      <div class="kv-wrap">
        <span
          v-for="[key, value] in capabilityEntries"
          :key="key"
          class="kv-chip"
        >
          <span class="kv-key">{{ key }}</span>
          <span class="kv-value">{{ formatValue(value) }}</span>
        </span>
      </div>
    </template>

    <template v-if="labelEntries.length">
      <div class="section-label">
        标签（labels）
      </div>
      <div class="kv-wrap">
        <span
          v-for="[key, value] in labelEntries"
          :key="key"
          class="kv-chip"
        >
          <span class="kv-key">{{ key }}</span>
          <span class="kv-value">{{ formatValue(value) }}</span>
        </span>
      </div>
    </template>

    <div class="section-label">
      所属 Team
    </div>
    <div
      v-if="teams.length"
      class="team-list"
    >
      <div
        v-for="(team, idx) in teams"
        :key="team.teamId + '-' + team.slotRole + '-' + idx"
        class="team-row"
      >
        <span class="team-name">{{ team.teamName || team.teamId }}</span>
        <el-tag
          size="small"
          effect="plain"
        >
          {{ slotRoleLabel(team.slotRole) }}
        </el-tag>
        <el-tag
          size="small"
          :type="teamStatusType(team.teamStatus)"
        >
          {{ teamStatusLabel(team.teamStatus) }}
        </el-tag>
      </div>
    </div>
    <span
      v-else
      class="muted"
    >未加入任何 Team</span>
    <p class="footnote">
      Team 归属只描述 Agent 在哪个 Team 中占据哪个槽位，不代表运行时优先派发。
    </p>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { AgentDetail, AgentTeamMembership, AgentRole } from '@/types'

const props = defineProps<{
  agent: AgentDetail
}>()

const skills = computed<string[]>(() => {
  const raw = props.agent.skills
  return Array.isArray(raw) ? raw : []
})

const capabilityEntries = computed(() =>
  Object.entries(props.agent.runtime?.capabilities || {}))

const labelEntries = computed(() =>
  Object.entries(props.agent.runtime?.labels || {}))

const teams = computed<AgentTeamMembership[]>(() =>
  Array.isArray(props.agent.teams) ? props.agent.teams : [])

const accessTypeLabel = computed(() => {
  if (props.agent.accessType === 'API_KEY_LLM') return '平台内 LLM'
  if (props.agent.accessType === 'CLI_CLIENT') return '外部 CLI 客户端'
  return props.agent.accessType || '未知'
})

const slotRoleLabels: Record<string, string> = {
  PLANNER: '规划者', EXECUTOR: '执行者', REVIEWER: '审查者'
}
function slotRoleLabel(role: AgentRole | string): string {
  return slotRoleLabels[role] || role
}

const teamStatusLabels: Record<string, string> = {
  DRAFT: '草稿', ACTIVE: '已发布', ARCHIVED: '已归档'
}
function teamStatusLabel(status: string): string {
  return teamStatusLabels[status] || status
}
function teamStatusType(status: string): 'success' | 'warning' | 'info' {
  if (status === 'ACTIVE') return 'success'
  if (status === 'DRAFT') return 'warning'
  return 'info'
}

function formatValue(value: unknown): string {
  if (value === true) return '是'
  if (value === false) return '否'
  if (value === null || value === undefined) return '-'
  if (typeof value === 'object') {
    try {
      return JSON.stringify(value)
    } catch {
      return String(value)
    }
  }
  return String(value)
}
</script>

<style scoped>
.meta-grid {
  display: grid;
  grid-template-columns: 84px 1fr;
  gap: 8px 12px;
  font-size: 13px;
  margin-bottom: 14px;
}
.meta-label { color: var(--ha-muted); }
.meta-value { color: var(--ha-ink); word-break: break-all; }
.section-label {
  font-size: 12px;
  color: var(--ha-muted);
  margin: 12px 0 6px;
}
.tag-wrap, .kv-wrap {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.kv-chip {
  display: inline-flex;
  border: 1px solid var(--ha-border-light);
  border-radius: 6px;
  font-size: 12px;
  overflow: hidden;
}
.kv-key {
  background: var(--ha-surface);
  color: var(--ha-muted);
  padding: 2px 7px;
}
.kv-value {
  color: var(--ha-ink-secondary);
  padding: 2px 7px;
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.muted { font-size: 13px; color: var(--ha-muted); }
.team-list { display: flex; flex-direction: column; gap: 6px; }
.team-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 13px;
}
.team-name { color: var(--ha-ink); font-weight: 500; }
.footnote {
  margin: 10px 0 0;
  font-size: 12px;
  color: var(--ha-muted);
}
</style>
