<!--
  TaskGitDeliveryPanel — 任务 Git 交付面板（四区骨架）

  四区：① 工作区 ② 改动 ③ 验收 ④ 操作
  数据：api/gitDelivery.ts（GET /api/tasks/{taskId}/git-delivery），字段语义见 types/gitDelivery.ts

  ★ 刻意没做的三样（不是漏了）：
    - 行内评论：要先定锚点策略（按行内容哈希而非行号），否则返工一次评论全错位
    - 多提交对比：一个任务 N 个子任务提交，全量应放「迭代视图」，不是这个面板
    - 大 diff 折叠：>200 文件或单文件 >1000 行时的降级，等真撞上再做

  ★ diff 不落库：打开面板时按 baseSha..mergedSha 现算。
    落库会产生「存的 diff 与分支现状不符」的第二事实源。
-->
<template>
  <div
    v-loading="loading"
    class="gdp"
    element-loading-text="读取交付数据…"
  >
    <el-empty
      v-if="!loading && !delivery"
      description="未选择任务"
    />

    <template v-else-if="delivery">
      <!-- ═══ 头部：任务 + 交付状态 ═══ -->
      <header class="gdp-head">
        <div class="gdp-head-main">
          <div class="gdp-head-title">
            <span class="gdp-task-id">任务 #{{ delivery.taskId }}</span>
            <span
              v-if="subTaskView"
              class="gdp-task-id"
            >子任务 #{{ subTaskView.subTaskId }} · {{ subTaskView.subTaskTitle }}</span>
            <span class="gdp-title-text">{{ delivery.taskTitle }}</span>
          </div>
          <div class="gdp-head-badges">
            <el-tag
              :type="stateMeta.type"
              effect="light"
              size="small"
            >
              {{ stateMeta.label }}
            </el-tag>
            <el-tag
              v-if="!delivery.required"
              type="info"
              effect="plain"
              size="small"
            >
              非代码任务
            </el-tag>
            <span class="gdp-mono gdp-head-sha">{{ short(delivery.workspace?.headSha) }}</span>
          </div>
        </div>
        <div class="gdp-head-actions">
          <el-button
            size="small"
            :icon="Refresh"
            @click="reload"
          >
            刷新
          </el-button>
          <el-button
            size="small"
            type="primary"
            plain
            :icon="CopyDocument"
            @click="copyCheckout"
          >
            复制 checkout
          </el-button>
        </div>
      </header>

      <!-- 告警带：把「为什么不能交付」直接摆在最上面，不让用户自己推 -->
      <ul
        v-if="delivery.warnings.length"
        class="gdp-warnings"
      >
        <li
          v-for="w in delivery.warnings"
          :key="w"
        >
          <el-icon class="gdp-warn-icon">
            <WarningFilled />
          </el-icon>
          <span>{{ w }}</span>
        </li>
      </ul>

      <!-- ═══ ① 工作区 ═══ -->
      <section class="gdp-sec">
        <div class="gdp-sec-head">
          <span class="gdp-sec-no">1</span>
          <h4 class="gdp-sec-title">
            工作区
          </h4>
          <span class="gdp-sec-hint">云端只有这一份代码，任务串行持有租约</span>
        </div>
        <div
          v-if="!delivery.workspace"
          class="gdp-ws-empty"
        >
          该任务未绑定可用的项目工作区，无法读取云端仓库信息（原因见上方告警）。
        </div>
        <div
          v-else
          class="gdp-kv"
        >
          <div class="gdp-kv-item">
            <span class="k">项目</span>
            <span class="v">{{ delivery.workspace.projectName || '—' }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">仓库</span>
            <span class="v gdp-mono gdp-ellipsis">{{ delivery.workspace.repoUrl || '—' }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">工作区</span>
            <span class="v gdp-mono">workspace-{{ delivery.workspace.workspaceId ?? '—' }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">检出分支</span>
            <span class="v gdp-mono">{{ delivery.workspace.branch || '—' }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">项目主线</span>
            <span class="v gdp-mono">{{ delivery.workspace.baseBranch || '—' }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">HEAD</span>
            <span class="v gdp-mono">{{ short(delivery.workspace.headSha) }}</span>
          </div>
          <div class="gdp-kv-item gdp-kv-wide">
            <span class="k">HEAD 提交</span>
            <span class="v">{{ delivery.workspace.headSubject || '—' }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">队列</span>
            <span class="v">
              <template v-if="delivery.workspace.queuePosition">
                第 {{ delivery.workspace.queuePosition }} / {{ delivery.workspace.queueTotal ?? '—' }}
                <em
                  v-if="delivery.workspace.queuePosition === 1"
                  class="gdp-running"
                >执行中</em>
              </template>
              <span
                v-else
                class="gdp-muted"
              >不在队列</span>
            </span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">云端路径</span>
            <span class="v gdp-mono gdp-ellipsis">{{ delivery.workspace.workspacePath || '—' }}</span>
          </div>
        </div>
      </section>

      <!-- FIX-1：任务级子任务交付概览，避免最后完成的文档子任务覆盖代码验收 -->
      <section
        v-if="subTasks.length"
        class="gdp-sec"
      >
        <div class="gdp-sec-head">
          <h4 class="gdp-sec-title">
            子任务交付
          </h4>
          <span class="gdp-sec-hint">每条按自己的 boundary / acceptance / review 聚合，不互相覆盖</span>
        </div>
        <div class="gdp-subtasks">
          <div
            v-for="s in subTasks"
            :key="s.subTaskId"
            class="gdp-subtask-row"
          >
            <span class="gdp-mono">s{{ s.subTaskId }}</span>
            <span class="gdp-subtask-title">{{ s.title }}</span>
            <span>{{ s.acceptanceKind || '—' }}</span>
            <el-tag
              size="small"
              :type="ACCEPTANCE_META[s.acceptanceStatus]?.type ?? 'info'"
            >
              {{ ACCEPTANCE_META[s.acceptanceStatus]?.label ?? s.acceptanceStatus }}
            </el-tag>
            <span>审核：{{ REVIEWER_META[s.reviewerVerdict]?.label ?? s.reviewerVerdict }}</span>
            <span class="gdp-mono">{{ short(s.verifiedSha) }} → {{ short(s.publishedSha) }}</span>
          </div>
        </div>
      </section>

      <!-- ═══ ② 改动 ═══ -->
      <section class="gdp-sec">
        <div class="gdp-sec-head">
          <span class="gdp-sec-no">2</span>
          <h4 class="gdp-sec-title">
            改动
          </h4>
          <span class="gdp-sec-hint gdp-mono">
            {{ short(delivery.changes.baseSha) }} → {{ short(delivery.changes.mergedSha) }}
          </span>
        </div>

        <div class="gdp-commits">
          <span class="gdp-commits-label">{{ delivery.changes.commitCount }} 个提交来自</span>
          <span
            v-for="c in delivery.changes.commits"
            :key="c.sha"
            class="gdp-commit"
          >
            <code class="gdp-mono">{{ short(c.sha) }}</code>
            <em>s{{ c.subTaskId ?? '—' }}</em>
          </span>
          <span class="gdp-commits-total">
            <b class="add">+{{ totalAdditions }}</b>
            <b class="del">−{{ totalDeletions }}</b>
          </span>
        </div>

        <div class="gdp-diff-wrap">
          <!-- 文件列表 -->
          <ul class="gdp-files">
            <li
              v-for="f in delivery.changes.files"
              :key="f.path"
              :class="['gdp-file', { 'is-active': f.path === selectedPath }]"
              @click="selectedPath = f.path"
            >
              <span
                class="gdp-ft"
                :class="'gdp-ft-' + f.changeType"
              >{{ f.changeType }}</span>
              <span class="gdp-fp">
                <span class="gdp-fp-dir">{{ dirOf(f.path) }}</span>
                <span class="gdp-fp-base">{{ baseOf(f.path) }}</span>
              </span>
              <span class="gdp-fstat">
                <i class="add">+{{ f.additions }}</i>
                <i class="del">−{{ f.deletions }}</i>
              </span>
            </li>
          </ul>

          <!-- diff 视图 -->
          <div class="gdp-diff">
            <div class="gdp-diff-head">
              <span class="gdp-mono gdp-ellipsis">{{ selectedFile?.path || '—' }}</span>
            </div>
            <pre
              v-if="diffLines.length"
              class="gdp-diff-body"
            ><code><span
              v-for="(l, i) in diffLines"
              :key="i"
              class="gdp-dl"
              :class="'gdp-dl-' + l.kind"
            >{{ l.text === '' ? ' ' : l.text }}</span></code></pre>
            <div
              v-else
              class="gdp-diff-empty"
            >
              {{ selectedFile?.binary ? '二进制文件，不展开 diff' : '该文件无可展示的 diff（新增/删除整文件时按文件列表统计）' }}
            </div>
          </div>
        </div>
      </section>

      <!-- ═══ ③ 验收 ═══ -->
      <section class="gdp-sec">
        <div class="gdp-sec-head">
          <span class="gdp-sec-no">3</span>
          <h4 class="gdp-sec-title">
            {{ acceptanceTitle }}
          </h4>
          <el-tag
            :type="acceptanceMeta.type"
            effect="light"
            size="small"
          >
            {{ acceptanceMeta.label }}
          </el-tag>
          <span class="gdp-sec-hint">机器判，不看审核意见</span>
        </div>

        <div class="gdp-kv">
          <div class="gdp-kv-item">
            <span class="k">验收类型</span>
            <span class="v">{{ acceptanceKindLabel(delivery.acceptance.kind) }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">退出码</span>
            <span
              class="v gdp-mono"
              :class="exitCodeClass"
            >{{ delivery.acceptance.exitCode ?? '—' }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">用时</span>
            <span class="v">{{ durationLabel }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">执行环境</span>
            <span class="v gdp-mono gdp-ellipsis">{{ delivery.acceptance.environment ?? '—' }}</span>
          </div>
          <div class="gdp-kv-item gdp-kv-wide">
            <span class="k">验收命令</span>
            <span
              class="v gdp-mono"
              :class="{ 'gdp-missing': !delivery.acceptance.command }"
            >{{ delivery.acceptance.command || (delivery.acceptance.kind === 'AUTOMATED'
              ? '未声明（AUTOMATED 任务缺命令 ⇒ 不可发布）'
              : `无验收命令（${delivery.acceptance.kind}）`) }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">验过的提交</span>
            <span class="v gdp-mono">{{ delivery.acceptance.verifiedSha ? short(delivery.acceptance.verifiedSha) : '—' }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">已发布提交</span>
            <span class="v gdp-mono">{{ delivery.acceptance.publishedSha ? short(delivery.acceptance.publishedSha) : '未发布' }}</span>
          </div>
          <div class="gdp-kv-item">
            <span class="k">提交一致性</span>
            <span class="v">
              <el-tag
                :type="consistencyMeta.type"
                effect="plain"
                size="small"
              >
                {{ consistencyMeta.label }}
              </el-tag>
            </span>
          </div>
          <div class="gdp-kv-item gdp-kv-wide">
            <span class="k">审核</span>
            <span class="v">
              <el-tag
                :type="reviewerMeta.type"
                effect="plain"
                size="small"
              >
                {{ reviewerMeta.label }}
              </el-tag>
              <span class="gdp-muted"> {{ delivery.acceptance.reviewer.agentName }}</span>
              <span v-if="delivery.acceptance.reviewer.comment"> — {{ delivery.acceptance.reviewer.comment }}</span>
            </span>
          </div>
        </div>

        <div
          v-if="delivery.acceptance.outputSummary"
          class="gdp-output"
        >
          <div class="gdp-output-head">
            输出摘要
          </div>
          <pre class="gdp-output-body">{{ delivery.acceptance.outputSummary }}</pre>
        </div>
        <div
          v-else
          class="gdp-output gdp-output-empty"
        >
          没有命令执行输出 —— 这条验收压根没跑过。
        </div>
      </section>

      <!-- ═══ ④ 操作 ═══ -->
      <footer class="gdp-actions">
        <div class="gdp-actions-note">
          <template v-if="delivery.actions.canApprove">
            <el-tag
              type="success"
              effect="plain"
              size="small"
            >
              等待人工验收
            </el-tag>
            <span>平台永不自动合并主线，最终合并由你完成。</span>
          </template>
          <template v-else-if="delivery.state === 'HUMAN_ACCEPTED'">
            <el-tag
              type="success"
              effect="plain"
              size="small"
            >
              已人工验收
            </el-tag>
            <span>交付流程已结束，最终合并由你完成。</span>
          </template>
          <template v-else-if="delivery.actions.taskTerminal">
            <el-tag
              type="info"
              effect="plain"
              size="small"
            >
              只读
            </el-tag>
            <span>{{ delivery.actions.blockedReason || '任务已结束，交付信息只读' }}</span>
          </template>
          <template v-else-if="delivery.actions.blockedReason">
            <el-tag
              type="danger"
              effect="plain"
              size="small"
            >
              不可交付
            </el-tag>
            <span>{{ delivery.actions.blockedReason }}</span>
          </template>
          <template v-else>
            <el-tag
              type="success"
              effect="plain"
              size="small"
            >
              等待人工验收
            </el-tag>
            <span>平台永不自动合并主线，最终合并由你完成。</span>
          </template>
        </div>
        <div class="gdp-actions-btns">
          <el-button
            size="small"
            :disabled="!delivery.acceptance.publishedSha"
            @click="emit('viewCommit')"
          >
            查看提交
          </el-button>
          <template v-if="!delivery.actions.taskTerminal">
            <el-button
              size="small"
              :disabled="acting || !delivery.actions.canRerun"
              :loading="acting"
              @click="handleRerun"
            >
              重跑验收
            </el-button>
            <el-button
              size="small"
              type="danger"
              plain
              :disabled="acting || !delivery.actions.canReject"
              @click="handleReject"
            >
              驳回并返工
            </el-button>
            <el-button
              size="small"
              type="success"
              :loading="acting"
              :disabled="acting || !delivery.actions.canApprove"
              @click="handleApprove"
            >
              通过验收
            </el-button>
          </template>
        </div>
      </footer>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CopyDocument, Refresh, WarningFilled } from '@element-plus/icons-vue'
import { gitDeliveryApi } from '@/api/gitDelivery'
import type { AcceptanceKind, AcceptanceStatus, DeliveryState, GitDelivery, SubTaskGitDelivery } from '@/types'

const props = defineProps<{
  taskId?: number | string | null
  subTaskId?: number | string | null
}>()

const emit = defineEmits<{
  (e: 'approve'): void
  (e: 'reject'): void
  (e: 'rerun'): void
  (e: 'viewCommit'): void
}>()

/** 交付状态 → 文案 + el-tag 类型（对齐后端 DeliveryState） */
const STATE_META: Record<DeliveryState, { label: string; type: 'primary' | 'success' | 'warning' | 'danger' | 'info' }> = {
  NOT_REQUIRED: { label: '无需交付', type: 'info' },
  PREPARING: { label: '准备工作区', type: 'info' },
  EXECUTING: { label: '执行中', type: 'primary' },
  VERIFYING: { label: '验收中', type: 'primary' },
  REVIEWING: { label: '审核中', type: 'primary' },
  INTEGRATING: { label: '集成中', type: 'primary' },
  READY_FOR_HUMAN: { label: '等待人工验收', type: 'success' },
  HUMAN_ACCEPTED: { label: '已人工验收', type: 'success' },
  DELIVERY_BLOCKED: { label: '交付受阻', type: 'danger' }
}

/** 验收结论 → 文案 + 颜色（NOT_DECLARED / NOT_EXECUTED 由 `GT-13` 发布闸门判定；后端已产出） */
const ACCEPTANCE_META: Record<AcceptanceStatus, { label: string; type: 'success' | 'warning' | 'danger' | 'info' }> = {
  PASSED: { label: '通过', type: 'success' },
  FAILED: { label: '未通过', type: 'danger' },
  ENVIRONMENT_UNAVAILABLE: { label: '环境不可用', type: 'warning' },
  INCONCLUSIVE: { label: '结论不确定', type: 'warning' },
  NOT_APPLICABLE: { label: '不适用（文档类）', type: 'info' },
  NOT_EXECUTED: { label: '未执行', type: 'warning' },
  NOT_DECLARED: { label: '未声明命令', type: 'danger' }
}

const CONSISTENCY_META = {
  MATCH: { label: '验过即发布', type: 'success' as const },
  MISMATCH: { label: '验 A 发 B', type: 'danger' as const },
  NOT_PUBLISHED: { label: '未发布', type: 'info' as const },
  NOT_VERIFIED: { label: '未验收', type: 'warning' as const }
}

const REVIEWER_META = {
  APPROVED: { label: '审核通过', type: 'success' as const },
  CHANGES_REQUESTED: { label: '要求修改', type: 'warning' as const },
  PENDING: { label: '待审核', type: 'info' as const }
}

const ACCEPTANCE_KIND_LABEL: Record<AcceptanceKind, string> = {
  AUTOMATED: 'AUTOMATED（机器命令）',
  STRUCTURAL: 'STRUCTURAL（结构断言）',
  REVIEWED: 'REVIEWED（审查清单）',
  ATTESTED: 'ATTESTED（人工背书）'
}

const loading = ref(false)
const acting = ref(false)
const delivery = ref<GitDelivery | SubTaskGitDelivery | null>(null)
const selectedPath = ref('')

const stateMeta = computed(() => STATE_META[delivery.value?.state ?? 'NOT_REQUIRED'])
const acceptanceMeta = computed(() => ACCEPTANCE_META[delivery.value?.acceptance.status ?? 'NOT_EXECUTED'])
const consistencyMeta = computed(() => CONSISTENCY_META[delivery.value?.acceptance.consistency ?? 'NOT_VERIFIED'])
const reviewerMeta = computed(() => REVIEWER_META[delivery.value?.acceptance.reviewer.verdict ?? 'PENDING'])

const selectedFile = computed(() => delivery.value?.changes.files.find((f) => f.path === selectedPath.value) ?? null)
const isSubTaskScope = computed(() => Boolean(props.subTaskId))
const subTaskView = computed<SubTaskGitDelivery | null>(() => {
  const d = delivery.value
  return d && 'subTaskId' in d ? d : null
})
const subTasks = computed(() => {
  const d = delivery.value
  return d && 'subTasks' in d ? d.subTasks : []
})
const acceptanceTitle = computed(() => {
  if (isSubTaskScope.value) return '本子任务验收'
  return subTasks.value.some((s) => s.acceptanceKind && s.acceptanceKind !== 'STRUCTURAL')
    ? '最新代码子任务验收'
    : '最新子任务验收'
})

const totalAdditions = computed(() => delivery.value?.changes.files.reduce((s, f) => s + f.additions, 0) ?? 0)
const totalDeletions = computed(() => delivery.value?.changes.files.reduce((s, f) => s + f.deletions, 0) ?? 0)

const durationLabel = computed(() => {
  const ms = delivery.value?.acceptance.durationMs
  if (ms === null || ms === undefined) return '—'
  return ms >= 1000 ? `${(ms / 1000).toFixed(1)} s` : `${ms} ms`
})

const exitCodeClass = computed(() => {
  const code = delivery.value?.acceptance.exitCode
  if (code === null || code === undefined) return 'gdp-muted'
  return code === 0 ? 'gdp-ok' : 'gdp-bad'
})

interface DiffLine {
  text: string
  kind: 'add' | 'del' | 'ctx' | 'hunk' | 'meta'
}

/**
 * 把 unified diff 文本切成行并分类。
 *
 * 顺序不能调：`+++ / --- / diff --git / index ` 必须先判，
 * 否则 `+++ b/xxx` 会被当成新增行（它确实以 + 开头）。
 */
const diffLines = computed<DiffLine[]>(() => {
  const raw = selectedFile.value?.diff ?? ''
  if (!raw) return []
  return raw.split('\n').map((text): DiffLine => {
    if (text.startsWith('diff --git') || text.startsWith('index ') || text.startsWith('+++') || text.startsWith('---')) {
      return { text, kind: 'meta' }
    }
    if (text.startsWith('@@')) return { text, kind: 'hunk' }
    if (text.startsWith('+')) return { text, kind: 'add' }
    if (text.startsWith('-')) return { text, kind: 'del' }
    return { text, kind: 'ctx' }
  })
})

function short(sha?: string | null): string {
  if (!sha) return '—'
  return sha.slice(0, 10)
}

function dirOf(path: string): string {
  const i = path.lastIndexOf('/')
  return i < 0 ? '' : path.slice(0, i + 1)
}

function baseOf(path: string): string {
  const i = path.lastIndexOf('/')
  return i < 0 ? path : path.slice(i + 1)
}

function acceptanceKindLabel(kind: AcceptanceKind): string {
  return ACCEPTANCE_KIND_LABEL[kind] ?? kind
}

async function reload(): Promise<void> {
  if (!props.taskId && !props.subTaskId) {
    delivery.value = null
    return
  }
  loading.value = true
  try {
    const data = props.subTaskId
      ? await gitDeliveryApi.getBySubTask(props.subTaskId)
      : await gitDeliveryApi.getByTask(props.taskId!)
    delivery.value = data
    // 默认选中第一个「有 diff 的」文件：新增整文件常常没有 diff 文本，
    // 落在它上面会让右侧一片空，容易误判成「组件坏了」
    selectedPath.value = data.changes.files.find((f) => f.diff)?.path ?? data.changes.files[0]?.path ?? ''
  } catch (e) {
    delivery.value = null
    ElMessage.error('交付数据加载失败')
    console.error('[TaskGitDeliveryPanel] load failed', e)
  } finally {
    loading.value = false
  }
}

async function copyCheckout(): Promise<void> {
  const cmd = delivery.value?.checkoutCommand
  if (!cmd) return
  try {
    await navigator.clipboard.writeText(cmd)
    ElMessage.success('checkout 命令已复制')
  } catch {
    // 非 https / 无剪贴板权限时退回选中提示，不假装成功
    ElMessage.warning('剪贴板不可用，请手动复制')
  }
}

/** 人工通过验收：改 delivery_state 为 HUMAN_ACCEPTED；后端随后重放任务收尾判据（全部子任务终态 ⇒ DONE）。 */
async function handleApprove(): Promise<void> {
  if (!props.taskId || acting.value) return
  acting.value = true
  try {
    await gitDeliveryApi.accept(props.taskId)
    ElMessage.success('已通过验收')
    emit('approve')
    await reload()
  } catch (e) {
    // 非 200 已由 request 拦截器统一 ElMessage.error，这里不重复提示
    console.error('[TaskGitDeliveryPanel] accept failed', e)
  } finally {
    acting.value = false
  }
}

/** 受控重跑/恢复：仅交付受阻且最新发布晚于阻断事件时，后端恢复为待人工验收。 */
async function handleRerun(): Promise<void> {
  if (!props.taskId || acting.value) return
  acting.value = true
  try {
    await gitDeliveryApi.rerun(props.taskId)
    ElMessage.success('已重跑验收，交付状态已刷新')
    emit('rerun')
    await reload()
  } catch (e) {
    console.error('[TaskGitDeliveryPanel] rerun failed', e)
  } finally {
    acting.value = false
  }
}

/** 人工驳回：原因必填（空白不允许提交，后端同样 400 且不写库）。 */
async function handleReject(): Promise<void> {
  if (!props.taskId || acting.value) return
  let reason = ''
  try {
    const result = await ElMessageBox.prompt('驳回原因将记录在交付状态变更中，不能为空：', '驳回并返工', {
      confirmButtonText: '确认驳回',
      cancelButtonText: '取消',
      inputType: 'textarea',
      inputPlaceholder: '填写驳回原因',
      inputValidator: (value: string) => (value && value.trim().length > 0 ? true : '驳回原因不能为空')
    })
    reason = (result.value ?? '').trim()
  } catch {
    return
  }
  if (!reason) return
  acting.value = true
  try {
    await gitDeliveryApi.reject(props.taskId, reason)
    ElMessage.success('已驳回，交付状态已置为受阻')
    emit('reject')
    await reload()
  } catch (e) {
    console.error('[TaskGitDeliveryPanel] reject failed', e)
  } finally {
    acting.value = false
  }
}

watch(() => [props.taskId, props.subTaskId], reload, { immediate: true })
</script>

<style scoped>
.gdp {
  display: flex;
  flex-direction: column;
  gap: var(--ha-space-md, 16px);
  min-height: 320px;
}

/* ---------- 头部 ---------- */
.gdp-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--ha-space-md, 16px);
  padding-bottom: var(--ha-space-sm, 8px);
  border-bottom: 1px solid var(--ha-border-light, #EBEEF5);
}

.gdp-head-main {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}

.gdp-head-title {
  display: flex;
  align-items: baseline;
  gap: var(--ha-space-sm, 8px);
  min-width: 0;
}

.gdp-task-id {
  font-size: 12px;
  font-weight: 600;
  color: var(--ha-muted, #8B96AB);
  white-space: nowrap;
}

.gdp-title-text {
  font-size: 15px;
  font-weight: 600;
  color: var(--ha-ink, #1A2233);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.gdp-head-badges {
  display: flex;
  align-items: center;
  gap: var(--ha-space-sm, 8px);
  flex-wrap: wrap;
}

.gdp-head-sha {
  font-size: 12px;
  color: var(--ha-muted, #8B96AB);
}

.gdp-head-actions {
  display: flex;
  gap: var(--ha-space-sm, 8px);
  flex-shrink: 0;
}

/* ---------- 告警带 ---------- */
.gdp-warnings {
  margin: 0;
  padding: 10px 12px;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 6px;
  border-radius: var(--ha-radius-md, 8px);
  background: var(--ha-warning-bg, rgba(245, 158, 11, 0.10));
  border: 1px solid var(--ha-warning, #F59E0B);
  border-color: color-mix(in srgb, var(--ha-warning, #F59E0B) 35%, transparent);
}

.gdp-warnings li {
  display: flex;
  gap: 6px;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--ha-warning-text, #B45309);
}

.gdp-warn-icon {
  flex-shrink: 0;
  margin-top: 3px;
}

/* ---------- 区块通用 ---------- */
.gdp-ws-empty {
  padding: 14px;
  font-size: 12.5px;
  color: var(--ha-muted, #8B96AB);
  border: 1px dashed var(--ha-border, #E2E6F0);
  border-radius: var(--ha-radius-md, 8px);
  text-align: center;
}

.gdp-sec {
  display: flex;
  flex-direction: column;
  gap: var(--ha-space-sm, 8px);
  padding: 12px 14px;
  border: 1px solid var(--ha-border, #E2E6F0);
  border-radius: var(--ha-radius-lg, 12px);
  background: var(--ha-surface, #FFFFFF);
}

.gdp-subtasks {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.gdp-subtask-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 8px;
  border-radius: var(--ha-radius-md, 8px);
  background: var(--ha-surface-hover, #F1F3F9);
  font-size: 12px;
}

.gdp-subtask-title {
  flex: 1;
  min-width: 160px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.gdp-sec-head {
  display: flex;
  align-items: center;
  gap: var(--ha-space-sm, 8px);
  flex-wrap: wrap;
}

.gdp-sec-no {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: 50%;
  font-size: 11px;
  font-weight: 700;
  color: var(--ha-primary, #7C3AED);
  background: var(--ha-primary-muted, rgba(124, 58, 237, 0.12));
  flex-shrink: 0;
}

.gdp-sec-title {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--ha-ink, #1A2233);
}

.gdp-sec-hint {
  font-size: 12px;
  color: var(--ha-muted, #8B96AB);
}

/* ---------- 键值网格 ---------- */
.gdp-kv {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 8px 20px;
}

.gdp-kv-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.gdp-kv-wide {
  grid-column: 1 / -1;
}

.gdp-kv-item .k {
  font-size: 11.5px;
  color: var(--ha-muted, #8B96AB);
}

.gdp-kv-item .v {
  font-size: 13px;
  color: var(--ha-ink-secondary, #4A5568);
  line-height: 1.5;
  min-width: 0;
}

/* ---------- 提交来源 ---------- */
.gdp-commits {
  display: flex;
  align-items: center;
  gap: var(--ha-space-sm, 8px);
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--ha-muted, #8B96AB);
}

.gdp-commits-label {
  white-space: nowrap;
}

.gdp-commit {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--ha-surface-hover, #F1F3F9);
}

.gdp-commit code {
  font-size: 11.5px;
  color: var(--ha-ink-secondary, #4A5568);
}

.gdp-commit em {
  font-style: normal;
  font-size: 11px;
  color: var(--ha-primary, #7C3AED);
}

.gdp-commits-total {
  margin-left: auto;
  display: inline-flex;
  gap: 8px;
  font-family: var(--ha-font-mono, monospace);
  font-size: 12px;
}

/* ---------- 改动：文件列表 + diff ---------- */
.gdp-diff-wrap {
  display: grid;
  grid-template-columns: minmax(220px, 340px) minmax(0, 1fr);
  gap: var(--ha-space-md, 16px);
  min-height: 260px;
}

.gdp-files {
  margin: 0;
  padding: 0;
  list-style: none;
  border: 1px solid var(--ha-border-light, #EBEEF5);
  border-radius: var(--ha-radius-md, 8px);
  overflow: auto;
  max-height: 420px;
}

.gdp-file {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 8px;
  cursor: pointer;
  border-left: 2px solid transparent;
  transition: background var(--ha-duration-fast, 150ms) var(--ha-ease-out, ease);
}

.gdp-file:hover {
  background: var(--ha-surface-hover, #F1F3F9);
}

.gdp-file.is-active {
  background: var(--ha-primary-light, rgba(124, 58, 237, 0.08));
  border-left-color: var(--ha-primary, #7C3AED);
}

.gdp-ft {
  flex-shrink: 0;
  width: 16px;
  height: 16px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 3px;
  font-size: 10px;
  font-weight: 700;
  color: #fff;
}

.gdp-ft-A { background: var(--ha-success, #10B981); }
.gdp-ft-M { background: var(--ha-warning, #F59E0B); }
.gdp-ft-D { background: var(--ha-danger, #EF4444); }
.gdp-ft-R { background: var(--ha-info, #3B82F6); }

.gdp-fp {
  display: flex;
  flex-direction: column;
  min-width: 0;
  line-height: 1.3;
}

.gdp-fp-dir {
  font-size: 10.5px;
  color: var(--ha-muted, #8B96AB);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.gdp-fp-base {
  font-size: 12.5px;
  color: var(--ha-ink-secondary, #4A5568);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.gdp-fstat {
  margin-left: auto;
  flex-shrink: 0;
  display: inline-flex;
  gap: 4px;
  font-family: var(--ha-font-mono, monospace);
  font-size: 11px;
}

.gdp-diff {
  display: flex;
  flex-direction: column;
  min-width: 0;
  border: 1px solid var(--ha-border-light, #EBEEF5);
  border-radius: var(--ha-radius-md, 8px);
  overflow: hidden;
  background: var(--ha-surface, #FFFFFF);
}

.gdp-diff-head {
  padding: 6px 10px;
  border-bottom: 1px solid var(--ha-border-light, #EBEEF5);
  font-size: 12px;
  color: var(--ha-ink-secondary, #4A5568);
  background: var(--ha-surface-hover, #F1F3F9);
}

.gdp-diff-body {
  margin: 0;
  padding: 8px 0;
  overflow: auto;
  max-height: 380px;
  font-family: var(--ha-font-mono, monospace);
  font-size: 12px;
  line-height: 1.65;
}

/* 行背景必须铺满「整个横向滚动宽度」，不能只铺到可视宽为止。
   原因：pre 是滚动容器（自身宽度 = 可视宽），行块 width:auto 只取到可视宽，
   横向拖动时新增行的绿色在行尾断掉 —— 右半边露出白底（用户反馈的「一半绿一半白」）。
   做法：内层 code 用 width:max-content 撑出滚动宽度，再用 min-width:100% 保证
   不产生横向溢出时也铺满可视区；行块是 code 的块级子元素，width:auto 即等于 code 宽度 ⇒ 背景通铺。 */
.gdp-diff-body code {
  display: block;
  width: max-content;
  min-width: 100%;
}

.gdp-dl {
  display: block;
  padding: 0 10px;
  white-space: pre;
}

.gdp-dl-add {
  background: var(--ha-success-bg, rgba(16, 185, 129, 0.10));
  color: var(--ha-success-text, #047857);
}

.gdp-dl-del {
  background: var(--ha-danger-bg, rgba(239, 68, 68, 0.10));
  color: var(--ha-danger-text, #B91C1C);
}

.gdp-dl-hunk {
  color: var(--ha-primary, #7C3AED);
  background: var(--ha-primary-light, rgba(124, 58, 237, 0.08));
}

.gdp-dl-meta {
  color: var(--ha-muted, #8B96AB);
}

.gdp-dl-ctx {
  color: var(--ha-ink-secondary, #4A5568);
}

.gdp-diff-empty {
  padding: 24px 14px;
  font-size: 12.5px;
  color: var(--ha-muted, #8B96AB);
  text-align: center;
}

/* ---------- 验收输出 ---------- */
.gdp-output {
  border: 1px solid var(--ha-border-light, #EBEEF5);
  border-radius: var(--ha-radius-md, 8px);
  overflow: hidden;
}

.gdp-output-head {
  padding: 5px 10px;
  font-size: 11.5px;
  color: var(--ha-muted, #8B96AB);
  background: var(--ha-surface-hover, #F1F3F9);
  border-bottom: 1px solid var(--ha-border-light, #EBEEF5);
}

.gdp-output-body {
  margin: 0;
  padding: 8px 10px;
  max-height: 220px;
  overflow: auto;
  font-family: var(--ha-font-mono, monospace);
  font-size: 12px;
  line-height: 1.6;
  color: var(--ha-ink-secondary, #4A5568);
  white-space: pre-wrap;
  word-break: break-word;
}

.gdp-output-empty {
  padding: 10px 12px;
  font-size: 12.5px;
  color: var(--ha-warning-text, #B45309);
  background: var(--ha-warning-bg, rgba(245, 158, 11, 0.10));
  border-color: color-mix(in srgb, var(--ha-warning, #F59E0B) 35%, transparent);
}

/* ---------- 操作区 ---------- */
.gdp-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--ha-space-md, 16px);
  flex-wrap: wrap;
  padding: 12px 14px;
  border: 1px solid var(--ha-border, #E2E6F0);
  border-radius: var(--ha-radius-lg, 12px);
  background: var(--ha-surface, #FFFFFF);
}

.gdp-actions-note {
  display: flex;
  align-items: center;
  gap: var(--ha-space-sm, 8px);
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--ha-ink-secondary, #4A5568);
}

.gdp-actions-btns {
  display: flex;
  gap: var(--ha-space-sm, 8px);
  flex-wrap: wrap;
}

/* ---------- 通用小工具 ---------- */
.gdp-mono {
  font-family: var(--ha-font-mono, monospace);
}

.gdp-muted {
  color: var(--ha-muted, #8B96AB);
}

.gdp-ok {
  color: var(--ha-success-text, #047857);
}

.gdp-bad {
  color: var(--ha-danger-text, #B91C1C);
}

.gdp-missing {
  color: var(--ha-danger-text, #B91C1C);
}

.gdp-ellipsis {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  display: block;
}

.gdp-running {
  margin-left: 6px;
  font-style: normal;
  font-size: 11px;
  color: var(--ha-primary, #7C3AED);
}

.add {
  color: var(--ha-success-text, #047857);
  font-style: normal;
}

.del {
  color: var(--ha-danger-text, #B91C1C);
  font-style: normal;
}

/* ---------- 窄屏：文件列表与 diff 上下叠 ---------- */
@media (max-width: 1100px) {
  .gdp-diff-wrap {
    grid-template-columns: minmax(0, 1fr);
  }

  .gdp-files {
    max-height: 200px;
  }
}
</style>
