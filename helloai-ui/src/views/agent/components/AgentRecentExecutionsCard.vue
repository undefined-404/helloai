<template>
  <div class="detail-card">
    <div class="card-subtitle">
      最近执行
      <span class="subtitle-note">最近 {{ limit }} 条执行记录（由新到旧）</span>
    </div>

    <el-table
      v-if="rows.length"
      :data="rows"
      border
      stripe
      style="width:100%"
    >
      <el-table-column
        label="子任务"
        min-width="220"
        show-overflow-tooltip
      >
        <template #default="{ row }">
          <el-button
            v-if="row.subTaskId"
            link
            type="primary"
            @click="goSubTask(row.subTaskId)"
          >
            {{ row.subTaskTitle || ('子任务 ' + row.subTaskId) }}
          </el-button>
          <span v-else>-</span>
        </template>
      </el-table-column>
      <el-table-column
        label="状态"
        width="96"
      >
        <template #default="{ row }">
          <el-tag
            size="small"
            :type="statusType(row.status)"
          >
            {{ statusLabel(row.status) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column
        label="触发"
        width="120"
        show-overflow-tooltip
      >
        <template #default="{ row }">
          {{ row.triggerType || '-' }}
        </template>
      </el-table-column>
      <el-table-column
        label="Token"
        width="90"
      >
        <template #default="{ row }">
          {{ row.tokenUsage ?? '-' }}
        </template>
      </el-table-column>
      <el-table-column
        label="开始"
        width="168"
      >
        <template #default="{ row }">
          {{ fmtTime(row.startTime || row.createTime) }}
        </template>
      </el-table-column>
      <el-table-column
        label="结束"
        width="168"
      >
        <template #default="{ row }">
          {{ fmtTime(row.endTime) }}
        </template>
      </el-table-column>
      <el-table-column
        label="失败原因"
        min-width="180"
        show-overflow-tooltip
      >
        <template #default="{ row }">
          {{ row.errorMsg || '-' }}
        </template>
      </el-table-column>
    </el-table>
    <span
      v-else
      class="hint"
    >暂无执行记录。</span>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import type { AgentRecentExecution } from '@/types'
import { fmtTime } from '@/utils/tableConfig'

const props = defineProps<{
  executions: AgentRecentExecution[] | null | undefined
  limit?: number
}>()

const router = useRouter()
const rows = computed(() => props.executions || [])

function goSubTask(id: string) {
  router.push('/sub-tasks/' + String(id))
}

const statusLabels: Record<string, string> = {
  PENDING: '待执行', RUNNING: '执行中', SUCCESS: '成功', FAILED: '失败', TIMEOUT: '超时'
}
const statusTypes: Record<string, 'success' | 'warning' | 'danger' | 'info' | 'primary'> = {
  PENDING: 'info', RUNNING: 'primary', SUCCESS: 'success', FAILED: 'danger', TIMEOUT: 'warning'
}
function statusLabel(status: string): string {
  return statusLabels[status] || status
}
function statusType(status: string): 'success' | 'warning' | 'danger' | 'info' | 'primary' {
  return statusTypes[status] || 'info'
}
</script>

<style scoped>
.subtitle-note {
  margin-left: 8px;
  font-size: 12px;
  font-weight: 400;
  color: var(--ha-muted);
}
.hint { font-size: 13px; color: var(--ha-muted); }
</style>
