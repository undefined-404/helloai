<template>
  <div class="page list-page ha-entrance-up">
    <!-- 页头：与子任务列表 / 审查中心等同构（design-system.css → List Page Template） -->
    <div class="page-head">
      <div class="page-head-title">
        <div class="dash-icon-block primary">
          <el-icon><Tickets /></el-icon>
        </div>
        <div>
          <h2 class="page-heading">
            任务管理
            <span
              v-if="filteredList.length"
              class="query-stats"
            >共 {{ filteredList.length }} 条</span>
          </h2>
          <p class="page-subheading">
            任务生命周期：拆解、执行、核验与最终交付
          </p>
        </div>
      </div>
      <div class="page-head-actions">
        <!-- 状态筛选（与子任务列表同款页头下拉）：客户端过滤 + 分页，不新增接口参数 -->
        <el-select
          v-model="statusFilter"
          placeholder="状态筛选"
          clearable
          class="filter-select"
          @change="onStatusFilterChange"
        >
          <el-option
            v-for="[k, v] in Object.entries(TASK_STATUS_MAP)"
            :key="k"
            :label="v.label"
            :value="k"
          />
        </el-select>
        <el-button
          size="small"
          @click="load"
        >
          刷新
        </el-button>
        <!-- A1: 表单直建入口（含 V47 执行策略） -->
        <el-button
          v-auth="'task:add'"
          size="small"
          @click="router.push('/requirement-chat')"
        >
          对话新建
        </el-button>
        <el-button
          v-auth="'task:add'"
          size="small"
          type="primary"
          @click="openCreate"
        >
          新建任务
        </el-button>
      </div>
    </div>
    <el-card class="list-card">
      <el-table
        v-loading="loading"
        :data="pagedList"
        border
        stripe
        style="width:100%"
      >
        <el-table-column
          label="标题"
          min-width="200"
        >
          <template #default="{ row }">
            <!-- 标题 + 尾随上钻手柄成一格：不用列的 show-overflow-tooltip，理由见
                 design-system.css `.cell-title`（它会让长标题把尾随手柄一起裁掉）。
                 上钻与子任务列表的下钻是同一组动作、同一套外观，故尺寸同为 24、
                 位置同为「标题之后」——不在页面里另开一列，动作跟着对象走。 -->
            <div class="cell-title">
              <!-- Git 任务徽标（仿 Gitee GVP 描边小标）：前置不占标题省略位——
                   标题是 flex:1 可省略文本，徽标放后面会被 flex 推到列右缘而非紧跟标题；
                   放前面则徽标定宽、标题自然截断，与 GVP「标在标题前」的展示一致。
                   判定同详情弹窗 Git 交付页签：deliveryState 有值且 ≠ NOT_REQUIRED（缺失 fail-close）。 -->
              <span
                v-if="isGitTask(row)"
                class="git-badge"
                title="Git 交付任务（关联仓库，走分支交付）"
              >GIT</span>
              <span
                class="link-cell cell-title-text"
                :title="row.title"
                @click="goSubTasks(row)"
              >{{ row.title }}</span>
              <DrillHandle
                v-if="row.parentSubTaskId"
                direction="up"
                :size="24"
                title="上钻：返回二次拆分的来源子任务"
                @click.stop="goParentSubTask(row)"
              />
            </div>
          </template>
        </el-table-column>
        <el-table-column
          label="描述"
          min-width="200"
          show-overflow-tooltip
        >
          <template #default="{ row }">
            <span
              class="link-cell"
              title="点击查看任务详情与参与成员"
              @click="openDesc(row)"
            >{{ stripMarkdown(row.description) || '-' }}</span>
          </template>
        </el-table-column>
        <el-table-column
          label="状态"
          width="140"
        >
          <template #default="{ row }">
            <!-- V41/V12.2: 报告生成/审查中覆盖主状态显示（任务本体仍是 DONE） -->
            <el-tag
              v-if="reportInFlight(row.finalReportStatus)"
              type="primary"
              size="small"
            >
              {{ row.finalReportStatus === 'REVIEWING' ? '报告审查中' : '报告生成中' }}
            </el-tag>
            <el-tag
              v-else
              :type="TASK_STATUS_MAP[row.status as TaskStatus]?.type || 'info'"
              size="small"
            >
              {{ TASK_STATUS_MAP[row.status as TaskStatus]?.label || row.status }}
            </el-tag>
            <!-- 待确认草案是「只进不出」的状态：不超时、不提醒就永远停在这。
                 这里只做可见性（不自动作废草案——草案是 AI 成果，作废等于白烧十几分钟模型）。 -->
            <div
              v-if="waitingHint(row)"
              class="waiting-hint"
              :title="`进入待确认状态已 ${waitingHint(row)}；请尽快审阅，否则任务一直停在这一步`"
            >
              {{ waitingHint(row) }}
            </div>
          </template>
        </el-table-column>
        <el-table-column
          label="创建时间"
          width="170"
        >
          <template #default="{ row }">
            {{ fmtTime(row.createTime) }}
          </template>
        </el-table-column>
        <el-table-column
          label="操作"
          width="184"
          fixed="right"
        >
          <template #default="{ row }">
            <div class="action-cell">
              <!-- 主操作：按状态驱动，每行至多一个内联主按钮 -->
              <el-button
                v-if="row.status === 'PENDING'"
                v-auth="'task:plan'"
                size="small"
                type="primary"
                plain
                :loading="planningId === row.id"
                @click="handlePlan(row)"
              >
                AI 拆解
              </el-button>
              <!-- 拆解中与待确认都要能进：前者看进度（弹窗内轮询），后者做审阅 -->
              <el-button
                v-else-if="row.status === 'PLANNING' || row.status === 'AWAITING_PLAN_CONFIRM'"
                v-auth="['task:confirm-plan', 'task:reject-plan']"
                size="small"
                type="warning"
                @click="openPlanReview(row)"
              >
                {{ row.status === 'PLANNING' ? '查看进度' : '审阅草案' }}
              </el-button>
              <el-button
                v-else-if="row.status === 'DONE'"
                v-auth="'task:report'"
                size="small"
                type="primary"
                plain
                :loading="reportInFlight(row.finalReportStatus)"
                :disabled="reportInFlight(row.finalReportStatus)"
                @click="openReport(row)"
              >
                {{ reportInFlight(row.finalReportStatus) ? (row.finalReportStatus === 'REVIEWING' ? '审查中' : '生成中') : '报告' }}
              </el-button>
              <!-- 次要操作：统一收进更多下拉 -->
              <el-dropdown
                trigger="click"
                @command="(cmd: string) => handleCommand(cmd, row)"
              >
                <el-button
                  size="small"
                  :aria-label="`任务「${row.title}」更多操作`"
                >
                  更多
                  <el-icon class="el-icon--right">
                    <ArrowDown />
                  </el-icon>
                </el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <!-- 注意：这里不能用 v-auth。ElDropdownItem 根节点是 el-roving-focus-item 的
                         slot（fragment，非单一元素），Vue 会忽略挂在它上面的自定义指令，
                         v-auth 会静默失效（实测游客仍能看到编辑/重新发布/停止/删除）。
                         故下拉项一律用 v-if + hasPermission 过滤。 -->
                    <el-dropdown-item
                      v-if="auth.hasPermission('task:edit')"
                      command="edit"
                      :disabled="row.status === 'DONE'"
                    >
                      编辑
                    </el-dropdown-item>
                    <el-dropdown-item command="events">
                      事件流
                    </el-dropdown-item>
                    <el-dropdown-item
                      v-if="auth.hasPermission('task:republish')"
                      command="republish"
                    >
                      重新发布
                    </el-dropdown-item>
                    <el-dropdown-item
                      v-if="auth.hasPermission('task:edit') && row.status !== 'DONE' && row.status !== 'CANCELLED'"
                      command="stop"
                    >
                      停止
                    </el-dropdown-item>
                    <el-dropdown-item
                      v-if="auth.hasPermission('task:delete')"
                      command="delete"
                      divided
                    >
                      <span class="dropdown-danger">删除</span>
                    </el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </template>
        </el-table-column>
      </el-table>
      <el-empty
        v-if="!filteredList.length && !loading"
        :description="statusFilter ? '该状态下暂无任务' : '暂无任务'"
      />
      <el-pagination
        v-if="filteredList.length > 0"
        class="list-pager"
        background
        layout="total, sizes, prev, pager, next, jumper"
        :total="filteredList.length"
        :page-sizes="[10, 20, 50, 100]"
        :page-size="pageSize"
        :current-page="currentPage"
        @current-change="onPageChange"
        @size-change="onSizeChange"
      />
    </el-card>

    <TaskDeleteDialog
      v-model="deleteVisible"
      :task="deletingTask"
      @done="load"
    />
    <PlanReviewDialog
      v-model="planReviewVisible"
      :task="reviewingTask"
      @done="load"
    />
    <FinalReportDialog
      v-model="reportVisible"
      :task="reportTask"
      @status-change="onReportStatusChange"
    />
    <!-- A1: 新建/编辑任务（含 V47 执行策略与 SLA） -->
    <TaskFormDialog
      v-model="formVisible"
      :task="editingTask"
      @done="load"
    />

    <!-- 任务详情弹窗（2026-12-17 调整）：
         ① 头部加「最大化/还原」按钮（el-dialog fullscreen），内容多时可铺满窗口；
         ② 内容拆成「概览 / Git 交付」两个页签 —— 原来四块（成员/描述/需求包/Git 交付）纵向堆在
            一起，最长的「Git 交付」把上面三块顶出视口，读起来像一团；拆页签后一屏只看一件事。
         概览页签 = 参与成员 + 任务描述 + 需求包（需求包无内容时整块隐藏，存量任务零变化）。 -->
    <el-dialog
      v-model="descVisible"
      :title="descTitle"
      :fullscreen="descFullscreen"
      width="880px"
      top="5vh"
      append-to-body
      :show-close="false"
      :close-on-click-modal="false"
    >
      <template #header>
        <div class="desc-dialog-head">
          <span class="desc-dialog-title">{{ descTitle }}</span>
          <div class="desc-dialog-actions">
            <el-button
              text
              :icon="FullScreen"
              class="desc-max-btn"
              :class="{ 'is-max': descFullscreen }"
              :title="descFullscreen ? '还原窗口' : '最大化'"
              :aria-label="descFullscreen ? '还原窗口' : '最大化'"
              @click="descFullscreen = !descFullscreen"
            />
            <el-button
              text
              :icon="Close"
              title="关闭"
              aria-label="关闭"
              @click="descVisible = false"
            />
          </div>
        </div>
      </template>
      <el-tabs
        v-model="descTab"
        class="desc-tabs"
      >
        <el-tab-pane
          label="概览"
          name="overview"
        >
          <div class="detail-block">
            <div class="detail-caption">
              参与成员（{{ descMembers.length }}）
            </div>
            <div
              v-if="membersLoading"
              class="detail-empty"
            >
              加载中…
            </div>
            <p
              v-else-if="!descMembers.length"
              class="detail-empty"
            >
              暂无参与成员（该任务可能创建于成员表启用之前，或尚未派发执行者）
            </p>
            <div
              v-else
              class="member-chips"
            >
              <span
                v-for="m in descMembers"
                :key="String(m.agentId)"
                class="member-chip"
                :title="memberTip(m)"
              >
                <span class="member-name">{{ m.name || shortAgentId(m.agentId) }}</span>
                <span
                  v-if="m.role"
                  class="member-role"
                >{{ roleLabel(m.role) }}</span>
                <span
                  v-if="m.onlineStatus"
                  class="member-dot"
                  :class="'is-' + m.onlineStatus.toLowerCase()"
                />
              </span>
            </div>
          </div>
          <div class="detail-block">
            <div class="detail-caption">
              任务描述
            </div>
            <MarkdownView
              v-if="descContent"
              :content="descContent"
              class="desc-md"
            />
            <p
              v-else
              class="detail-empty"
            >
              —
            </p>
          </div>
          <div
            v-if="descPackage"
            class="detail-block"
          >
            <div class="detail-caption">
              需求包
            </div>
            <!-- 需求包排版（2026-10-18 二次调整）：与「任务描述」里的 Markdown 小节同一视觉语言
                 —— 小标题 + 项目符号，纵向堆叠。原「定宽标签列 132px + 省略号」在
                 「任务级验收标准（acceptanceCriteria）」这类长标签上必然被截成「任务级验收标准（ac…」，
                 用户读不到字段名；而中文名本身足够表意，英文契约字段名降级到 title 悬浮提示。 -->
            <div
              v-if="descPackage.goal"
              class="pkg-sec"
            >
              <div class="pkg-label">
                目标
              </div>
              <p class="pkg-text">
                {{ descPackage.goal }}
              </p>
            </div>
            <div
              v-for="group in descPackageGroups"
              :key="group.zh"
              class="pkg-sec"
            >
              <div
                class="pkg-label"
                :title="group.key"
              >
                {{ group.zh }}
              </div>
              <ul class="pkg-list">
                <li
                  v-for="(item, idx) in group.items"
                  :key="idx"
                >
                  {{ item }}
                </li>
              </ul>
            </div>
          </div>
        </el-tab-pane>
        <!-- Git 交付：lazy —— 不点开就不拉交付数据（弹窗打开即请求是纯浪费）。
             仅 Git 任务显示（deliveryState 有值且 ≠ NOT_REQUIRED；建档时无 repoUrl 的
             文档/无仓库任务恒 NOT_REQUIRED）。deliveryState 缺失按 fail-close 不显示，
             宁可少一个页签也不给非 Git 任务一个全是「—」的空面板。 -->
        <el-tab-pane
          v-if="descTaskIsGit"
          label="Git 交付"
          name="delivery"
          lazy
        >
          <TaskGitDeliveryPanel :task-id="descTaskId" />
        </el-tab-pane>
      </el-tabs>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, onBeforeUnmount, onActivated, onDeactivated, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowDown, Tickets, FullScreen, Close } from '@element-plus/icons-vue'
import { taskApi, taskMemberApi, type TaskMemberView } from '@/api/task'
import { fmtTime } from '@/utils/tableConfig'
import { stripMarkdown } from '@/utils/markdown'
import { queryString } from '@/utils/queryParam'
import { nextPollDelay } from '@/utils/pollBackoff'
import MarkdownView from '@/components/MarkdownView.vue'
import DrillHandle from '@/components/DrillHandle.vue'
import TaskDeleteDialog from './components/TaskDeleteDialog.vue'
import PlanReviewDialog from './components/PlanReviewDialog.vue'
import FinalReportDialog from './components/FinalReportDialog.vue'
import TaskFormDialog from './components/TaskFormDialog.vue'
import TaskGitDeliveryPanel from './components/TaskGitDeliveryPanel.vue'
import { TASK_STATUS_MAP } from '@/types'
import type { Task, TaskStatus, LongId } from '@/types'
import { useAuthStore } from '@/stores/auth'
import { sameId } from '@/utils/id'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const list = ref<Task[]>([])
const loading = ref(false)

// §12.2: GENERATING/REVIEWING 均视为报告处理中（生成/审查中）——按钮禁用 + 状态列覆盖展示
function reportInFlight(status?: string) {
  return status === 'GENERATING' || status === 'REVIEWING'
}

/** Git 交付任务判定（与详情弹窗 `descTaskIsGit` 同口径）：deliveryState 有值且 ≠ NOT_REQUIRED；
 *  缺失按 fail-close 不显示徽标（文档/无仓库任务恒 NOT_REQUIRED）。 */
function isGitTask(row: Task): boolean {
  const state = row.deliveryState
  return typeof state === 'string' && state !== 'NOT_REQUIRED'
}

/**
 * 「待确认草案」已等待时长。
 *
 * `AWAITING_PLAN_CONFIRM` 是**只进不出**的状态：无超时、无自动回收（设计如此——草案是
 * 十几分钟模型调用的成果，自动作废等于白烧）。代价是「人一直不管」这件事**不可见**：
 * 任务列表里它和刚拆完的看起来一模一样。这里补上可见性。
 *
 * 起点用 `updateTime`：进入该状态的 CAS 更新（`beginDecompose` / `advanceAfterDecompose`）
 * 会刷新它，之后该行不再被写，故它等价于「进入待确认的时刻」。
 *
 * **只做展示，不做任何自动处置**——不做超时清退，也不改状态。
 */
function waitingHint(row: Task): string {
  if (row.status !== 'AWAITING_PLAN_CONFIRM') return ''
  const at = row.updateTime || row.createTime
  if (!at) return ''
  const ts = new Date(at).getTime()
  if (!Number.isFinite(ts)) return ''
  const minutes = Math.floor((Date.now() - ts) / 60000)
  if (minutes < 60) return `已等待 ${Math.max(minutes, 0)} 分钟`
  const hours = Math.floor(minutes / 60)
  if (hours < 24) return `已等待 ${hours} 小时`
  return `已等待 ${Math.floor(hours / 24)} 天`
}
// 分页：前端按 pageSize 切片（任务量小，列表全量加载后再分页，避免每次翻页都重新拉接口）
const pageSize = ref(20)
const currentPage = ref(1)

// taskId query 参数支持：筛选展示对应主任务（来源：子任务页"所属任务"、对话页"查看任务"等）
const taskIdQuery = ref(queryString(route.query, 'taskId') || '')
watch(
  () => route.query.taskId,
  () => { taskIdQuery.value = queryString(route.query, 'taskId') || ''; currentPage.value = 1; load() }
)

// 状态筛选（与子任务列表同款页头下拉）：与 taskId query 叠加，前端过滤，不新增接口参数
const statusFilter = ref<TaskStatus | ''>('')
const filteredList = computed(() => statusFilter.value
  ? list.value.filter((t) => t.status === statusFilter.value)
  : list.value)
/** 切状态筛选：回到第一页（保留旧页码可能越界到空页） */
function onStatusFilterChange() {
  currentPage.value = 1
}

// 客户端分页切片：filter 后总数较小，前端切片减少接口往返
const pagedList = computed(() => {
  const start = (currentPage.value - 1) * pageSize.value
  return filteredList.value.slice(start, start + pageSize.value)
})

// 切页：仅切当前页码，重新从 list 切片
function onPageChange(p: number) {
  currentPage.value = p
}
// 切每页条数：回到第一页避免越界
function onSizeChange(s: number) {
  pageSize.value = s
  currentPage.value = 1
}

async function load() {
  loading.value = true
  try {
    // 不传 page：后端按旧契约返回全量数组，前端做切片分页（与 ReviewList 同构）
    // 这样维持对话新建跳转全量匹配 review query 的旧契约，同时给用户分页体验
    const all = await taskApi.list()
    // 不传 page 时后端返回全量数组（旧契约）；兼容包装成 PageResult 的滚动升级形态
    const rows = Array.isArray(all) ? all : all.list
    list.value = taskIdQuery.value ? rows.filter((t) => sameId(t.id, taskIdQuery.value)) : rows
    // 防御边界：当前页越界（taskId / 状态筛选后总数缩小）时回退到末页
    const totalPages = Math.max(1, Math.ceil(filteredList.value.length / pageSize.value))
    if (currentPage.value > totalPages) currentPage.value = totalPages
    // 列表刷新后若存在在途报告行（GENERATING/REVIEWING），启动列表级兜底轮询
    ensureReportPolling()
  } catch {
    // 网络/后端异常：拦截器已弹通用错误，这里清空列表避免展示脏数据
    list.value = []
    ElMessage.error('任务列表加载失败，请稍后重试')
  } finally { loading.value = false }
}

// 标题点击 → 跳转子任务列表
function goSubTasks(row: Task) { router.push('/sub-tasks?taskId=' + String(row.id)) }

/**
 * 上钻：本任务是某个子任务二次拆分出来的 ⇒ 回到那个来源子任务的详情。
 *
 * <p>指针只看 `parentSubTaskId`（V148）：草案期派生写在 `parent_task_id` + `parent_draft_code`，
 * 父任务确认、子任务物化时回填 `parent_sub_task_id` 并清空那两列，故两者互斥不重叠。</p>
 */
function goParentSubTask(row: Task) {
  const id = row.parentSubTaskId
  if (id == null || String(id) === '') return
  router.push('/sub-tasks/' + String(id))
}

// 事件流工作台：按任务维度回放 / 审计（深链自动带入 taskId 并查询）
function goEvents(row: Task) { router.push('/event-stream?taskId=' + String(row.id)) }

// 描述点击 → 「任务详情」弹窗（任务描述 + 需求包；上下文字段缺失/为空时需求包整块隐藏）
const descVisible = ref(false)
const descTitle = ref('')
const descTaskId = ref<string | number | null>(null)
const descContent = ref('')
const descPackage = ref<DescRequirementPackage | null>(null)
/** 最大化开关：对应 el-dialog 的 fullscreen（铺满窗口，内容多时用） */
const descFullscreen = ref(false)
/** 页签：概览（成员/描述/需求包）| Git 交付 */
const descTab = ref<'overview' | 'delivery'>('overview')
/** 当前详情任务的交付状态（Git 任务判定源：建档时 context.repoUrl 有值 ⇒ 非 NOT_REQUIRED） */
const descDeliveryState = ref<string | null>(null)
/** 当前详情任务是否 Git 交付任务（页签可见性；判定标准=deliveryState，不另立标记） */
const descTaskIsGit = computed(() => {
  const state = descDeliveryState.value
  return state != null && state !== 'NOT_REQUIRED'
})

interface DescRequirementPackage {
  goal: string
  scope: string[]
  outOfScope: string[]
  acceptanceCriteria: string[]
  assumptions: string[]
  openQuestions: string[]
}

/** 数组字段防御式归一：非数组 / 非字符串元素 / 空白项一律丢弃（与后端解析同口径）。 */
function stringList(raw: unknown): string[] {
  if (!Array.isArray(raw)) return []
  return raw
    .filter((v): v is string => typeof v === 'string' && v.trim() !== '')
    .map(v => v.trim())
}

/** context.requirementPackage 归一：非法形态或六字段全空回落 null（整块隐藏，存量任务零变化）。 */
function normalizeRequirementPackage(raw: unknown): DescRequirementPackage | null {
  if (!raw || typeof raw !== 'object') return null
  const src = raw as Record<string, unknown>
  const pkg: DescRequirementPackage = {
    goal: typeof src.goal === 'string' ? src.goal.trim() : '',
    scope: stringList(src.scope),
    outOfScope: stringList(src.outOfScope),
    acceptanceCriteria: stringList(src.acceptanceCriteria),
    assumptions: stringList(src.assumptions),
    openQuestions: stringList(src.openQuestions),
  }
  const empty = !pkg.goal
    && !pkg.scope.length && !pkg.outOfScope.length && !pkg.acceptanceCriteria.length
    && !pkg.assumptions.length && !pkg.openQuestions.length
  return empty ? null : pkg
}

// 需求包分组：只渲染有条目的组（字段顺序与后端 RequirementPackageParser.render 一致）。
// zh = 展示用中文名（不截断、不折行）；key = 契约字段名，仅作 title 悬浮提示，不占版面。
const descPackageGroups = computed((): { zh: string; key?: string; items: string[] }[] => {
  const pkg = descPackage.value
  if (!pkg) return []
  return [
    { zh: '范围', key: 'scope', items: pkg.scope },
    { zh: '明确不做', key: 'outOfScope', items: pkg.outOfScope },
    { zh: '任务级验收标准', key: 'acceptanceCriteria', items: pkg.acceptanceCriteria },
    { zh: '关键假设（推断项）', key: 'assumptions', items: pkg.assumptions },
    { zh: '待确认事项', key: 'openQuestions', items: pkg.openQuestions },
  ].filter(group => group.items.length > 0)
})

function openDesc(row: Task) {
  descTitle.value = row.title ? `${row.title} · 任务详情` : '任务详情'
  descTaskId.value = row.id ?? null
  descDeliveryState.value = typeof row.deliveryState === 'string' ? row.deliveryState : null
  descContent.value = row.description || ''
  descPackage.value = normalizeRequirementPackage(row.context?.requirementPackage)
  // 每次打开回到「概览」页签 + 常规窗口大小：最大化状态不跨弹窗残留（避免下次开出来是一屏铺满的意外）
  descTab.value = 'overview'
  descFullscreen.value = false
  descVisible.value = true
  void loadDescMembers(row.id)
}

// ── 参与成员：只取 task_agent_member「实际参与」，不含团队编制 ──
const descMembers = ref<TaskMemberView[]>([])
const membersLoading = ref(false)

/** 拉成员：失败静默为空（不阻断详情弹窗主体，与目录类降级口径一致）。 */
async function loadDescMembers(taskId: string | number | null | undefined) {
  descMembers.value = []
  if (taskId == null) return
  membersLoading.value = true
  try {
    descMembers.value = await taskMemberApi.list(taskId)
  } catch {
    descMembers.value = []
  } finally {
    membersLoading.value = false
  }
}

/** Agent 已删除时后端 name 为 null：回退显示 ID 短尾，绝不显示「未知」。 */
function shortAgentId(id: string | number | null | undefined): string {
  const s = String(id ?? '')
  return s.length > 6 ? '…' + s.slice(-6) : s
}

const ROLE_LABEL: Record<string, string> = {
  PLANNER: '规划',
  EXECUTOR: '执行',
  REVIEWER: '核验',
  SYSTEM: '系统'
}
function roleLabel(role: string): string {
  return ROLE_LABEL[role] || role
}

const JOIN_SOURCE_LABEL: Record<string, string> = {
  ASSIGNED: '拆解分配',
  CLAIMED: '自主认领',
  REASSIGNED: '改派加入',
  MANUAL: '人工登记',
  REBUILT: '对账补齐'
}

/** 成员 chip 悬浮说明：入队来源 + 加入时间（「加入过即成员」，时间帮助判断先后）。 */
function memberTip(m: TaskMemberView): string {
  const parts: string[] = []
  if (m.joinSource) parts.push('来源：' + (JOIN_SOURCE_LABEL[m.joinSource] || m.joinSource))
  if (m.joinTime) parts.push('加入：' + new Date(m.joinTime).toLocaleString())
  if (m.accessType) parts.push('接入：' + m.accessType)
  return parts.join(' · ')
}
// V29 对话新建跳转带 ?review=taskId 时，按状态分流：
// - AWAITING_PLAN_CONFIRM / PLANNING → 打开草案审阅（前者待确认，后者看进度）
// - 其他状态 → 直接跳到主任务页（筛选展示该任务）
onMounted(async () => {
  await load()
  // 雪花 ID 走字符串；route.query 可能是数组（?review=1&review=2），非字符串一律忽略
  const review = typeof route.query.review === 'string' ? route.query.review : null
  if (review) {
    const row = list.value.find(t => sameId(t.id, review))
    if (row) {
      if (row.status === 'PLANNING' || row.status === 'AWAITING_PLAN_CONFIRM') {
        openPlanReview(row)
      } else {
        router.push('/tasks?taskId=' + String(row.id))
      }
    }
  }
})

// ── 重新发布 ──
async function handleRepublish(row: Task) {
  try {
    await ElMessageBox.confirm(
      `将任务「${row.title}」重置为 PENDING 并重新通知全部 PLANNER，已有子任务不受影响。是否继续？`,
      '重新发布',
      { type: 'warning', confirmButtonText: '重新发布', cancelButtonText: '取消' }
    )
  } catch { return }
  try {
    await taskApi.republish(String(row.id))
    ElMessage.success('已重新发布并通知 PLANNER')
    load()
  } catch { /* 拦截器已弹错 */ }
}

// ── V48 停止任务（软终止）：任务置 CANCELLED + 级联取消全部未完成子任务，数据保留可回溯 ──
const stoppingId = ref<string | null>(null)
async function handleStop(row: Task) {
  try {
    await ElMessageBox.confirm(
      `停止后任务「${row.title}」及全部未完成子任务将置为已取消（数据保留，可回溯）。是否继续？`,
      '停止任务',
      { type: 'warning', confirmButtonText: '停止', cancelButtonText: '取消' }
    )
  } catch { return }
  stoppingId.value = String(row.id)
  try {
    await taskApi.stopTask(String(row.id))
    ElMessage.success(`已停止任务「${row.title}」`)
    load()
  } catch { /* 拦截器已弹错 */ }
  finally { stoppingId.value = null }
}

// ── A1 新建/编辑任务（task=null 新建，否则编辑；编辑态回显 SLA/执行策略/技能）──
const formVisible = ref(false)
const editingTask = ref<Task | null>(null)
function openCreate() { editingTask.value = null; formVisible.value = true }
function openEdit(row: Task) { editingTask.value = row; formVisible.value = true }

// ── 更多下拉：次要操作统一分派（编辑/事件流/重新发布/停止/删除） ──
function handleCommand(command: string, row: Task) {
  if (command === 'edit') openEdit(row)
  else if (command === 'events') goEvents(row)
  else if (command === 'republish') handleRepublish(row)
  else if (command === 'stop') handleStop(row)
  else if (command === 'delete') openDelete(row)
}

// ── 删除 ──
const deleteVisible = ref(false)
const deletingTask = ref<Task | null>(null)
function openDelete(row: Task) { deletingTask.value = row; deleteVisible.value = true }

// ── V32 最终整合报告（仅 DONE 任务展示入口，生成/重生成/交付物下载在弹窗内）──
const reportVisible = ref(false)
const reportTask = ref<Task | null>(null)
function openReport(row: Task) { reportTask.value = row; reportVisible.value = true }
// FinalReportDialog 把报告生成状态广播出来，我们只 patch list 里对应行的 finalReportStatus，
// 不重拉整个列表（避免打断用户当前操作 / 滚动位置）。
function onReportStatusChange(status: string) {
  if (!reportTask.value) return
  const target = list.value.find(t => sameId(t.id, reportTask.value!.id))
  if (target) target.finalReportStatus = status as Task['finalReportStatus']
  // patch 后可能新增/消除在途行（如弹窗在 REVIEWING 期间关闭），重新校准兜底轮询
  ensureReportPolling()
}

// ── 报告在途行的列表级兜底轮询 ──
// FinalReportDialog 关闭后其内部轮询即停；若后端在弹窗关闭后才把 REVIEWING/GENERATING 收敛为
// DONE/FAILED，列表行会永久停在旧状态（显示「报告审查中」、按钮禁用），用户离开页面前无从刷新。
// 这里在列表层兜底：只要存在在途报告行，就每 5s 拉一次这些行的报告状态并 patch，全部收敛后自动停表。
// 只轮询在途行（通常 0~1 行），走轻量 GET，不重拉整个列表、不打断用户操作。
const REPORT_POLL_INTERVAL = 5000
let reportPollTimer: ReturnType<typeof setTimeout> | null = null
// 连续失败次数：整轮全部失败才累加，任一行拿到响应即复位（见 utils/pollBackoff）
let reportPollFailStreak = 0
// 起表开关：递归 setTimeout 时「本轮结束」与「被停表」可能交错（请求在飞时被 onDeactivated 停表），
// 仅有 timer 句柄不足以表达「要不要继续」——否则在飞请求回来后会把已停的表重新拉起。
let reportPollEnabled = false

function inFlightReportRows() {
  return list.value.filter((t) => reportInFlight(t.finalReportStatus))
}
function stopReportPolling() {
  reportPollEnabled = false
  if (reportPollTimer) { clearTimeout(reportPollTimer); reportPollTimer = null }
}
// 递归 setTimeout 排下一轮：固定间隔用不了退避（setInterval 改不了已排定的节奏）
function scheduleReportPoll() {
  if (!reportPollEnabled) return
  if (!inFlightReportRows().length) { stopReportPolling(); return }
  reportPollTimer = setTimeout(pollInFlightReports, nextPollDelay(REPORT_POLL_INTERVAL, reportPollFailStreak))
}
async function pollInFlightReports() {
  reportPollTimer = null
  if (!reportPollEnabled) return
  const rows = inFlightReportRows()
  if (!rows.length) { stopReportPolling(); return }
  let anyRowOk = false
  await Promise.all(rows.map(async (row) => {
    try {
      const r = await taskApi.getFinalReport(String(row.id))
      anyRowOk = true
      if (r.status && row.finalReportStatus !== r.status) row.finalReportStatus = r.status
    } catch { /* 单行异常不中断整体轮询，下轮按退避重试 */ }
  }))
  // 请求在飞期间可能已被停表（切走页面 / 在途行收敛）：此时不再续表
  if (!reportPollEnabled) return
  reportPollFailStreak = anyRowOk ? 0 : reportPollFailStreak + 1
  // 本轮拉取后若已全部收敛则停表
  if (!inFlightReportRows().length) { stopReportPolling(); return }
  scheduleReportPoll()
}
// 幂等起表：有在途行且未起表才新建；无在途行则确保停表
function ensureReportPolling() {
  if (inFlightReportRows().length) {
    if (!reportPollTimer) { reportPollEnabled = true; reportPollFailStreak = 0; scheduleReportPoll() }
  } else {
    stopReportPolling()
  }
}
onBeforeUnmount(stopReportPolling)
// keep-alive 缓存：页面被切走时组件不卸载（onBeforeUnmount 不触发），必须用 onDeactivated 停表，
// 否则后台页会持续按间隔打接口；切回时按当前在途行重新起表。
// 注意：菜单 keep_alive=0 时这两个钩子不会触发，属零成本的前置防御。
onDeactivated(stopReportPolling)
onActivated(() => { ensureReportPolling() })

// ── V26 AI 拆解 + 草案审阅 ──
const planningId = ref<LongId | null>(null)
const planReviewVisible = ref(false)
const reviewingTask = ref<Task | null>(null)
function openPlanReview(row: Task) { reviewingTask.value = row; planReviewVisible.value = true }

async function handlePlan(row: Task) {
  try {
    await ElMessageBox.confirm(
      `将对任务「${row.title}」发起 AI 拆解，提交后在后台生成草案（通常需要一段时间：几十秒到几分钟不等，由任务复杂程度而定），完成后即可审阅。`,
      'AI 拆解',
      { type: 'info', confirmButtonText: '开始拆解', cancelButtonText: '取消' }
    )
  } catch { return }
  planningId.value = row.id
  try {
    // 拆解异步化：plan 提交即返回（任务转 PLANNING），草案由后台生成，
    // 直接进入审阅弹窗轮询等待（不再原地等 LLM 结果，避免前端超时错乱）
    await taskApi.plan(row.id)
    ElMessage.success('拆解已提交，草案生成中')
    load()
    openPlanReview(row)
  } catch { /* 拦截器已弹错（已存在子任务/并发拆解中/排队已满等由后端 BizException 统一提示） */ }
  finally { planningId.value = null }
}
</script>

<style scoped>
/* 列表页通用外观（页头/卡片/表格/分页/单元格）由 design-system.css 的
   List Page Template 统一提供，本页只保留任务详情弹窗的专属排版。 */
/* Git 任务徽标：参考 Gitee GVP 的「浅金底 + 金描边 + 粗体大写」小标 */
.git-badge {
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 18px;
  padding: 0 5px;
  border: 1px solid #F1D592;
  border-radius: 3px;
  background: #FFF8E6;
  color: #C89211;
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.4px;
  line-height: 1;
  cursor: default;
  user-select: none;
}
/* 暗色主题（项目默认）：金描边改半透明琥珀底，避免浅色块在深底上刺眼 */
:global(html.dark .git-badge) {
  border-color: #6B5620;
  background: rgba(245, 158, 11, 0.16);
  color: #F5C451;
}
/* 待确认草案的等待时长：次要信息，压在状态标签下方，不抢主状态色 */
.waiting-hint {
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.4;
  color: var(--ha-muted);
  white-space: nowrap;
}
/* 描述弹窗：标题仅保上方留白，去掉下方多余空行 */
.desc-md :deep(h2),
.desc-md :deep(h3),
.desc-md :deep(h4) { margin-bottom: 0; }
/* 参与成员 chips：一行内换行排列，不换行截断 */
.member-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.member-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 10px;
  border-radius: 12px;
  background: var(--el-fill-color-light);
  border: 1px solid var(--el-border-color-lighter);
  font-size: 12.5px;
  line-height: 1.6;
}
.member-name { font-weight: 500; }
.member-role {
  color: var(--ha-muted);
  font-size: 11.5px;
}
.member-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--el-color-info-light-3);
}
.member-dot.is-online { background: var(--ha-success); }
.member-dot.is-idle { background: var(--el-color-warning); }
.member-dot.is-offline, .member-dot.is-sleeping { background: var(--el-color-info-light-3); }

/* 弹窗头部（自绘：标题 + 最大化/关闭按钮）。
   走 `#header` 插槽 ⇒ el-dialog 自带的标题栏与关闭按钮被整体替换，
   所以这里必须自己补齐关闭按钮（并把 el-dialog 的 show-close 关掉）。 */
.desc-dialog-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.desc-dialog-title {
  font-size: 16px;
  font-weight: 600;
  color: var(--el-text-color-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.desc-dialog-actions {
  display: flex;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
}
/* 还原态：把「向外箭头」水平镜像成「向内箭头」，与最大化态形成方向对比 */
.desc-max-btn.is-max :deep(svg) {
  transform: scaleX(-1);
}
/* 页签（概览 / Git 交付） */
.desc-tabs :deep(.el-tabs__header) { margin-bottom: 14px; }
.desc-tabs :deep(.el-tabs__nav-wrap::after) { background-color: var(--el-border-color-lighter); }
.desc-tabs :deep(.el-tabs__item) { font-size: 13.5px; }
.desc-tabs :deep(.el-tabs__item.is-active) { font-weight: 600; }

/* 任务详情弹窗分区（两次调整合并）
   ① 分区之间靠「上间距 + 细分隔线」区分，长列表不再糊成一片；
   ② 需求包已从「定宽标签列」改为「小标题 + 列表」的纵向堆叠（见 `.pkg-*`），
      原 `min-width:72px → width:132px` 的两次放宽都在跟中文长标签较劲，属于方向问题。 */
.detail-block + .detail-block {
  margin-top: 18px;
  padding-top: 16px;
  border-top: 1px solid var(--el-border-color-lighter);
}
.detail-caption {
  margin-bottom: 10px;
  font-weight: 600;
  font-size: 13.5px;
  color: var(--el-text-color-primary);
}
/* 需求包：小标题 + 项目符号的纵向堆叠（与「任务描述」的 Markdown 小节同一语言）。
   弃用「定宽标签列」——中文长标签（任务级验收标准…）在 132px 里必然省略号截断，
   而加宽到能容纳长标签又会把正文压窄，两个目标无法同时满足（2026-10-18 用户反馈）。 */
.pkg-sec + .pkg-sec { margin-top: 14px; }
.pkg-label {
  margin-bottom: 4px;
  font-size: 13px;
  font-weight: 600;
  color: var(--el-text-color-regular);
}
.pkg-text {
  margin: 0;
  line-height: 1.75;
  word-break: break-word;
}
.pkg-list {
  margin: 0;
  padding-left: 20px;
}
.pkg-list li {
  line-height: 1.75;
  word-break: break-word;
}
.pkg-list li + li { margin-top: 3px; }
/* 长描述正文：限制阅读宽度并给足行距（Markdown 渲染块） */
.desc-md { line-height: 1.75; }
.detail-empty { margin: 0; color: var(--el-text-color-placeholder); }
</style>
