<template>
  <div
    v-loading="loading"
    class="page"
  >
    <!-- 返回 -->
    <div class="back-bar">
      <el-button
        text
        :icon="ArrowLeft"
        @click="$router.push('/agents')"
      >
        返回列表
      </el-button>
    </div>

    <template v-if="agent">
      <!-- 基本信息卡片 -->
      <div class="detail-card header-card">
        <div class="header-top">
          <div class="header-info">
            <h2 class="detail-name">
              {{ agent.name }}
            </h2>
            <p class="detail-desc">
              {{ agent.description || agent.remark || '暂无描述' }}
            </p>
            <div class="detail-tags">
              <span
                class="tag-role"
                :style="roleStyle"
              >{{ roleLabel(agent.role) }}</span>
              <el-tag
                size="small"
                effect="plain"
              >
                {{ accessTypeLabel }}
              </el-tag>
              <el-tag
                :type="agent.status === 'ACTIVE' ? 'success' : 'info'"
                size="small"
              >
                {{ agent.status === 'ACTIVE' ? '已注册' : '已注销' }}
              </el-tag>
              <el-tag
                v-if="agent.onlineStatus"
                :type="onlineTagType"
                size="small"
              >
                {{ onlineLabel }}
              </el-tag>
            </div>
            <p
              v-if="offlineHint"
              class="offline-hint"
            >
              {{ offlineHint }}
            </p>
          </div>
        </div>
      </div>

      <!-- 统计 -->
      <div class="stats-row">
        <div class="stat-mini">
          <span class="stat-mini-label">总积分</span>
          <span class="stat-mini-value">{{ agent.totalScore || 0 }}</span>
        </div>
        <div class="stat-mini">
          <span class="stat-mini-label">排名</span>
          <span class="stat-mini-value">#{{ agent.rank || '-' }} / {{ agent.totalAgents || 0 }}</span>
        </div>
        <div class="stat-mini">
          <span class="stat-mini-label">奖励 / 惩罚</span>
          <span class="stat-mini-value">
            <span style="color:var(--ha-success)">+{{ agent.rewardCount || 0 }}</span>
            <span style="margin:0 4px;color:var(--ha-muted)">/</span>
            <span style="color:var(--ha-danger)">-{{ agent.penaltyCount || 0 }}</span>
          </span>
        </div>
      </div>

      <!-- 运行健康与调度容量 + 质量画像 -->
      <div class="two-col">
        <AgentRuntimeCard
          :agent="agent"
          :runtime="agent.runtime"
        />
        <AgentQualityCard :quality="agent.quality" />
      </div>

      <!-- 能力、模型与 Team 归属 -->
      <AgentCapabilitiesCard :agent="agent" />

      <!-- 最近执行 -->
      <AgentRecentExecutionsCard
        :executions="agent.recentExecutions"
        :limit="10"
      />

      <!-- 工作量 + 时间线 -->
      <div class="two-col">
        <div class="detail-card">
          <div class="card-subtitle">
            工作量
            <el-button
              size="small"
              text
              style="margin-left:auto"
              @click="$router.push(`/sub-tasks?assignedAgent=${agent.id}`)"
            >
              查看子任务 →
            </el-button>
          </div>
          <div class="workload-grid">
            <div class="wl-item">
              <span class="wl-num">{{ agent.assignedCount || 0 }}</span><span class="wl-label">待办</span>
            </div>
            <div class="wl-item">
              <span class="wl-num">{{ agent.inProgressCount || 0 }}</span><span
                class="wl-label"
                title="仅统计 sub_task.status=IN_PROGRESS 的子任务，与上方在飞占用（ASSIGNED / IN_PROGRESS / REWORK）口径不同"
              >执行中</span>
            </div>
            <div class="wl-item">
              <span class="wl-num">{{ agent.doneCount || 0 }}</span><span class="wl-label">已完成</span>
            </div>
            <div class="wl-item">
              <span class="wl-num">{{ agent.blockedCount || 0 }}</span><span class="wl-label">阻塞</span>
            </div>
            <div class="wl-item">
              <span class="wl-num">{{ agent.reviewCount || 0 }}</span><span class="wl-label">待审查</span>
            </div>
          </div>
        </div>

        <div class="detail-card">
          <div class="card-subtitle">
            时间线
          </div>
          <div class="timeline-list">
            <div class="tl-row">
              <span class="tl-label">注册时间</span><span>{{ agent.createdAt || '-' }}</span>
            </div>
            <div class="tl-row">
              <span class="tl-label">最后活动</span><span>{{ agent.lastActivityAt || '-' }}</span>
            </div>
            <div class="tl-row">
              <span class="tl-label">Agent ID</span><code style="font-size:11px">{{ agent.id }}</code>
            </div>
            <div class="tl-row">
              <span class="tl-label">API Key 指纹</span><code style="font-size:11px">{{ agent.apiKeyFingerprint || '-' }}</code>
            </div>
          </div>
        </div>
      </div>

      <!-- 操作 -->
      <div class="detail-card">
        <div class="card-subtitle">
          操作
        </div>
        <div class="ops-row">
          <el-button
            v-auth="'agent:edit'"
            @click="openEdit"
          >
            编辑信息
          </el-button>
          <el-button
            v-auth="'agent:edit'"
            :type="agent.status === 'ACTIVE' ? 'warning' : 'success'"
            @click="openToggleStatus"
          >
            {{ agent.status === 'ACTIVE' ? '注销' : '恢复注册' }}
          </el-button>
          <!-- 内部 LLM Agent 无 CLI 接入流程，不展示接入内容入口 -->
          <el-button
            v-if="agent.accessType !== 'API_KEY_LLM'"
            type="primary"
            plain
            @click="openOnboarding"
          >
            生成接入内容
          </el-button>
          <el-button
            v-auth="'agent:key'"
            type="primary"
            @click="handleResetKey"
          >
            重置 API Key
          </el-button>
          <el-button
            v-auth="'agent:delete'"
            type="danger"
            @click="openDelete"
          >
            删除 Agent
          </el-button>
        </div>
      </div>

      <!-- 积分明细 -->
      <div class="detail-card">
        <div class="card-subtitle">
          积分明细
        </div>
        <!-- 评分口径（2026-10-18）：此前只有等级字母和加减分，没有任何说明，
             用户看不懂 S/A/B/C/D 意味着什么、分是怎么算出来的。此处与服务端
             ImplicitScoreCalculator 的权重/阈值保持一致（改常量时同改这里）。 -->
        <el-collapse class="score-rubric">
          <el-collapse-item
            name="rubric"
            title="评分口径说明（子任务完成时自动计算）"
          >
            <div class="rubric-body">
              <p class="rubric-line">
                <b>五维加权</b>：时间 25% · 质量 30% · 协作 25% · 稳定性 15% · 效率 5%
              </p>
              <p class="rubric-line">
                <b>维度取分</b>：时间＝按时完成得 75~100，超时按超时比例扣减；
                质量＝核验评分（1~5 分）线性映射到 0~100，无核验记 75；
                协作＝100 − 返工次数×20；稳定性＝100 − 阻塞×15 − 超时×10；效率＝100。
              </p>
              <p class="rubric-line">
                <b>等级与积分</b>：S ≥90（+5）· A ≥80（+3）· B ≥60（0）· C ≥40（−3）· D &lt;40（−5）
              </p>
              <p class="rubric-line rubric-note">
                说明：评分只在子任务进入 DONE 时写入，因此进行中／已取消的子任务评分为空属预期；
                未指派执行者的子任务不评分。
              </p>
            </div>
          </el-collapse-item>
        </el-collapse>
        <el-table
          v-loading="scoreLoading"
          :data="scoreList"
          border
          stripe
          style="width:100%"
        >
          <el-table-column
            prop="reason"
            label="原因"
            min-width="200"
            show-overflow-tooltip
          />
          <el-table-column
            label="变动"
            width="100"
          >
            <template #default="{ row }">
              <span :style="{ color: row.delta > 0 ? 'var(--ha-success)' : 'var(--ha-danger)', fontWeight:'600' }">
                {{ row.delta > 0 ? '+' : '' }}{{ row.delta }}
              </span>
            </template>
          </el-table-column>
          <el-table-column
            prop="balance"
            label="余额"
            width="80"
          />
          <el-table-column
            prop="createTime"
            label="时间"
            width="170"
          />
        </el-table>
        <el-pagination
          v-if="scoreTotal > scorePageSize"
          layout="prev, pager, next"
          background
          size="small"
          :total="scoreTotal"
          :page-size="scorePageSize"
          style="margin-top:12px;justify-content:center"
          @current-change="loadScoreLogs"
        />
        <el-empty
          v-if="!scoreLoading && scoreList.length === 0"
          description="暂无积分记录"
          :image-size="60"
        />
      </div>

      <!-- 活动日志 -->
      <div class="detail-card">
        <div class="card-subtitle">
          活动日志
        </div>
        <el-table
          v-loading="activityLoading"
          :data="activityList"
          border
          stripe
          style="width:100%"
        >
          <el-table-column
            prop="action"
            label="动作"
            min-width="160"
            show-overflow-tooltip
          />
          <el-table-column
            prop="level"
            label="级别"
            width="80"
          >
            <template #default="{ row }">
              <el-tag
                v-if="row.level === 'ERROR'"
                size="small"
                type="danger"
              >
                ERROR
              </el-tag>
              <el-tag
                v-else-if="row.level === 'WARN'"
                size="small"
                type="warning"
              >
                WARN
              </el-tag>
              <span v-else>-</span>
            </template>
          </el-table-column>
          <el-table-column
            prop="createTime"
            label="时间"
            width="170"
          />
        </el-table>
        <el-pagination
          v-if="activityTotal > activityPageSize"
          layout="prev, pager, next"
          background
          size="small"
          :total="activityTotal"
          :page-size="activityPageSize"
          style="margin-top:12px;justify-content:center"
          @current-change="loadActivityLogs"
        />
        <el-empty
          v-if="!activityLoading && activityList.length === 0"
          description="暂无活动记录"
          :image-size="60"
        />
      </div>
    </template>

    <!-- 编辑弹窗 -->
    <AgentEditDialog
      v-model="editDialog"
      :agent="editAgentData"
      @saved="loadDetail"
    />

    <!-- 状态切换 -->
    <AgentStatusDialog
      v-model="statusDialog"
      :agent="statusAgentData"
      @done="loadDetail"
    />

    <!-- 删除确认 -->
    <AgentDeleteDialog
      v-model="deleteDialog"
      :agent="deleteAgentData"
      @done="handleDeleted"
    />

    <!-- 重置 Key 结果 -->
    <el-dialog
      v-model="keyDialog"
      title="新 API Key"
      width="480px"
      top="10vh"
      append-to-body
    >
      <p style="font-size:13px;color:var(--ha-warning);margin:0 0 8px">
        此 Key 仅显示一次，请立即复制保存。
      </p>
      <el-input
        v-model="newApiKey"
        readonly
      >
        <template #append>
          <el-button @click="copyKey">
            复制
          </el-button>
        </template>
      </el-input>
    </el-dialog>

    <!-- 接入内容生成弹窗 -->
    <AgentOnboardingDialog
      v-model="onboardingDialog"
      :agent-id="agent?.id || null"
    />
  </div>
</template>

<script setup lang="ts">
import { errorMessage } from '@/utils/errors'
import { fmtTime } from '@/utils/tableConfig'
import { ref, computed, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowLeft } from '@element-plus/icons-vue'
import { agentApi } from '@/api/agent'
import { ROLE_COLOR_MAP } from '@/types'
import type { AgentDetail, AgentListItem, ScoreLogItem, ActivityLogItem, AgentRole } from '@/types'
import AgentEditDialog from './components/AgentEditDialog.vue'
import AgentStatusDialog from './components/AgentStatusDialog.vue'
import AgentDeleteDialog from './components/AgentDeleteDialog.vue'
import AgentOnboardingDialog from './components/AgentOnboardingDialog.vue'
import AgentRuntimeCard from './components/AgentRuntimeCard.vue'
import AgentQualityCard from './components/AgentQualityCard.vue'
import AgentCapabilitiesCard from './components/AgentCapabilitiesCard.vue'
import AgentRecentExecutionsCard from './components/AgentRecentExecutionsCard.vue'

const route = useRoute()
const router = useRouter()
const loading = ref(false)
const agent = ref<AgentDetail | null>(null)

function getAgentId() {
  return String(route.params.id || '')
}

const roleLabels: Record<AgentRole, string> = {
  PLANNER: '规划者', EXECUTOR: '执行者', REVIEWER: '审查者'
}
function roleLabel(r: AgentRole) { return roleLabels[r] || r }

const roleStyle = computed(() => {
  if (!agent.value) return {}
  const c = ROLE_COLOR_MAP[agent.value.role]
  return c ? { background: c.bg, color: c.text, borderColor: c.border } : {}
})

const accessTypeLabel = computed(() => {
  if (agent.value?.accessType === 'API_KEY_LLM') return '平台内 LLM'
  if (agent.value?.accessType === 'CLI_CLIENT') return '外部 CLI 客户端'
  return agent.value?.accessType || '未知接入类型'
})

const onlineLabels: Record<string, string> = {
  ONLINE: '在线', IDLE: '空闲', OFFLINE: '离线', SLEEPING: '已暂停'
}
const onlineLabel = computed(() => {
  const status = agent.value?.onlineStatus
  return status ? (onlineLabels[status] || status) : ''
})
const onlineTagType = computed<'success' | 'warning' | 'info' | 'primary' | ''>(() => {
  switch (agent.value?.onlineStatus) {
  case 'ONLINE': return 'success'
  case 'IDLE': return 'primary'
  case 'OFFLINE': return 'info'
  case 'SLEEPING': return 'warning'
  default: return ''
  }
})
const offlineHint = computed(() => {
  const a = agent.value
  if (!a) return ''
  if (a.onlineStatus === 'OFFLINE') {
    const parts: string[] = []
    if (a.offlineReason) parts.push(a.offlineReason)
    if (a.offlineAt) parts.push('离线时间 ' + fmtTime(a.offlineAt))
    if (a.accessType === 'API_KEY_LLM') {
      parts.push('API_KEY_LLM 由平台侧触发，不依赖运行时心跳；该在线态不阻止平台内派发')
    }
    return parts.join(' · ')
  }
  if (a.onlineStatus === 'SLEEPING') {
    return '管理员已手动暂停，调度器会跳过该 Agent'
  }
  return ''
})

async function loadDetail() {
  loading.value = true
  try {
    const id = getAgentId()
    agent.value = await agentApi.adminDetail(id)
    await Promise.all([loadScoreLogs(1), loadActivityLogs(1)])
  } catch (e: unknown) {
    const message = errorMessage(e, 'Agent 详情加载失败')
    ElMessage.error(message)
    router.replace('/agents')
  } finally {
    loading.value = false
  }
}

// ── 积分明细 ──
const scoreList = ref<ScoreLogItem[]>([])
const scoreTotal = ref(0)
const scorePageSize = 10
const scoreLoading = ref(false)
async function loadScoreLogs(page = 1) {
  scoreLoading.value = true
  try {
    const id = getAgentId()
    const res = await agentApi.scoreLogs(id, { page, pageSize: scorePageSize })
    scoreList.value = res.list || []
    scoreTotal.value = res.total
  } finally { scoreLoading.value = false }
}

// ── 活动日志 ──
const activityList = ref<ActivityLogItem[]>([])
const activityTotal = ref(0)
const activityPageSize = 10
const activityLoading = ref(false)
async function loadActivityLogs(page = 1) {
  activityLoading.value = true
  try {
    const id = getAgentId()
    const res = await agentApi.activityLogs(id, { page, pageSize: activityPageSize })
    activityList.value = res.list || []
    activityTotal.value = res.total
  } finally { activityLoading.value = false }
}

// ── 弹窗操作 ──
const editDialog = ref(false)
const editAgentData = computed<AgentListItem | null>(() => agent.value ? agent.value : null)
function openEdit() { editDialog.value = true }

const statusDialog = ref(false)
const statusAgentData = computed<AgentListItem | null>(() => agent.value ? agent.value : null)
function openToggleStatus() { statusDialog.value = true }

const deleteDialog = ref(false)
const deleteAgentData = computed<AgentListItem | null>(() => agent.value ? agent.value : null)
function openDelete() { deleteDialog.value = true }
function handleDeleted() { router.push('/agents') }

// ── 重置 Key ──
const keyDialog = ref(false)
const newApiKey = ref('')
async function handleResetKey() {
  if (!agent.value) return
  try {
    const res = await agentApi.resetKey(agent.value.id)
    newApiKey.value = res.apiKey
    keyDialog.value = true
  } catch {}
}
function copyKey() {
  navigator.clipboard.writeText(newApiKey.value)
  ElMessage.success('已复制到剪贴板')
}

// ── 接入内容生成 ──
const onboardingDialog = ref(false)
function openOnboarding() {
  onboardingDialog.value = true
}

onMounted(() => loadDetail())
</script>

<style scoped>
.back-bar {
  margin-bottom: 16px;
}

.detail-card {
  background: var(--ha-surface-elevated);
  border-radius: var(--ha-radius-lg);
  box-shadow: var(--ha-shadow-sm);
  padding: 20px;
  margin-bottom: 16px;
}

/* ── 头部 ── */
.header-top {
  display: flex;
  gap: 16px;
}

.detail-name {
  font-size: 22px;
  font-weight: 600;
  color: var(--ha-ink);
  margin: 0;
  letter-spacing: -0.02em;
}

.detail-desc {
  margin: 6px 0 10px;
  font-size: 14px;
  color: var(--ha-ink-secondary);
  max-width: 65ch;
}

.detail-tags {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
}

.offline-hint {
  margin: 10px 0 0;
  font-size: 12px;
  line-height: 1.7;
  color: var(--ha-muted);
}

.tag-role {
  display: inline-block;
  font-size: 12px;
  font-weight: 600;
  padding: 2px 10px;
  border-radius: 999px;
  border: 1px solid;
  line-height: 1.5;
}

/* ── 统计 ── */
.stats-row {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 16px;
  margin-bottom: 16px;
}

.stat-mini {
  background: var(--ha-surface-elevated);
  border-radius: var(--ha-radius-lg);
  box-shadow: var(--ha-shadow-sm);
  padding: 16px 20px;
  text-align: center;
}

.stat-mini-label {
  display: block;
  font-size: 12px;
  color: var(--ha-muted);
  margin-bottom: 4px;
}

.stat-mini-value {
  font-size: 24px;
  font-weight: 700;
  color: var(--ha-ink);
  letter-spacing: -0.02em;
}

/* ── 两栏 ── */
.two-col {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
  margin-bottom: 16px;
}

.card-subtitle {
  font-size: 15px;
  font-weight: 600;
  color: var(--ha-ink);
  margin-bottom: 12px;
  display: flex;
  align-items: center;
}

/* ── 工作量 ── */
.workload-grid {
  display: grid;
  grid-template-columns: repeat(5, 1fr);
  gap: 8px;
}

.wl-item {
  text-align: center;
  padding: 8px 4px;
  background: var(--ha-surface);
  border-radius: var(--ha-radius-md);
}

.wl-num {
  display: block;
  font-size: 22px;
  font-weight: 700;
  color: var(--ha-primary);
}

.wl-label {
  font-size: 11px;
  color: var(--ha-muted);
  margin-top: 2px;
}

/* ── 时间线 ── */
.timeline-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.tl-row {
  display: flex;
  justify-content: space-between;
  font-size: 13px;
  color: var(--ha-ink-secondary);
}

.tl-label {
  color: var(--ha-muted);
}

/* ── 操作 ── */
.ops-row {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

/* ── 响应式 ── */
@media (max-width: 768px) {
  .stats-row { grid-template-columns: 1fr; }
  .two-col { grid-template-columns: 1fr; }
  .workload-grid { grid-template-columns: repeat(3, 1fr); }
  .ops-row { flex-direction: column; }
}
.score-rubric { margin-bottom: 12px; }
.score-rubric :deep(.el-collapse-item__header) {
  font-size: 12.5px;
  color: var(--ha-muted);
  height: 34px;
}
.rubric-body { padding: 2px 4px 6px; }
.rubric-line {
  margin: 4px 0;
  font-size: 12.5px;
  line-height: 1.75;
  color: var(--el-text-color-regular);
}
.rubric-note { color: var(--ha-muted); }
</style>
