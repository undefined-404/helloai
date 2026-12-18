<template>
  <!-- GT-14-F2：项目选择改为 composer 下拉面板（对齐「＋能力入口」交互），不再是居中弹窗。
       reference 由父级通过默认插槽传入（ProjectContextBar chip）。 -->
  <el-popover
    :model-value="modelValue"
    :placement="placement"
    :width="380"
    trigger="click"
    popper-class="proj-picker-popper"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <template #reference>
      <slot />
    </template>
    <div class="ppd-panel">
      <el-input
        v-model="keyword"
        class="ppd-search"
        size="small"
        placeholder="搜索项目"
        clearable
        :prefix-icon="Search"
      />
      <div
        v-loading="loading"
        class="ppd-list"
      >
        <template v-if="filtered.length">
          <button
            v-for="p in filtered"
            :key="p.id"
            type="button"
            class="ppd-row"
            :class="{ 'is-disabled': p.workspaceId == null, 'is-current': isCurrent(p) }"
            :disabled="p.workspaceId == null"
            @click="onSelect(p)"
          >
            <el-icon class="ppd-row-icon">
              <FolderOpened />
            </el-icon>
            <span class="ppd-row-main">
              <span class="ppd-row-name">{{ p.name }}</span>
              <span class="ppd-row-sub">{{ p.repoUrl }} · {{ p.defaultBranch || 'main' }}</span>
            </span>
            <span
              v-if="p.workspaceId == null"
              class="ppd-row-tag"
            >暂无工作区</span>
            <el-icon
              v-else-if="isCurrent(p)"
              class="ppd-row-check"
            >
              <Check />
            </el-icon>
          </button>
        </template>
        <div
          v-else-if="!loading"
          class="ppd-empty"
        >
          {{ keyword ? '没有匹配的项目' : '暂无可选项目（需先绑定仓库凭证）' }}
        </div>
      </div>
      <div class="ppd-actions">
        <button
          v-if="currentWorkspaceId != null"
          type="button"
          class="ppd-action"
          :disabled="loading"
          @click="emit('unbind')"
        >
          <el-icon><Close /></el-icon>
          <span class="ppd-action-name">不使用分组</span>
          <span class="ppd-action-desc">{{ mode === 'new' ? '清掉新话题已选的项目' : '解除当前对话的项目绑定' }}</span>
        </button>
        <button
          type="button"
          class="ppd-action"
          disabled
          title="新建云项目在后续版本提供"
        >
          <el-icon><FolderAdd /></el-icon>
          <span class="ppd-action-name">新建分组</span>
          <span class="ppd-action-desc">即将上线（新建云项目）</span>
        </button>
      </div>
      <p class="ppd-hint">
        {{ mode === 'new' ? '新对话将绑定所选项目；首条消息发送时生效。' : '切换项目会立即改绑当前对话。' }}
      </p>
    </div>
  </el-popover>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Check, Close, FolderAdd, FolderOpened, Search } from '@element-plus/icons-vue'
import { sameId } from '@/utils/id'
import type { LongId, SelectableProject } from '@/types'

const props = defineProps<{
  modelValue: boolean
  mode: 'new' | 'existing'
  currentWorkspaceId?: LongId | null
  /** 父级加载后传入（组件内不调 API，两页共用同一份列表） */
  projects: SelectableProject[]
  loading?: boolean
  /** 弹出方向：composer 内向上、页头向下 */
  placement?: 'top-start' | 'bottom-start'
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'select', project: SelectableProject): void
  (e: 'unbind'): void
}>()

const keyword = ref('')
/** 面板每次打开清空搜索词，避免下次打开仍停留在上次的过滤结果 */
watch(() => props.modelValue, (open) => {
  if (open) keyword.value = ''
})

const filtered = computed(() => {
  const k = keyword.value.trim().toLowerCase()
  if (!k) return props.projects
  return props.projects.filter(p =>
    p.name.toLowerCase().includes(k) || (p.repoUrl ?? '').toLowerCase().includes(k))
})

function isCurrent(p: SelectableProject): boolean {
  return p.workspaceId != null && sameId(p.workspaceId, props.currentWorkspaceId)
}

function onSelect(p: SelectableProject) {
  if (p.workspaceId == null) return
  emit('select', p)
}
</script>

<style scoped>
.ppd-panel {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.ppd-search {
  flex: 0 0 auto;
}
.ppd-list {
  max-height: 300px;
  min-height: 64px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.ppd-row {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 7px 8px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--el-text-color-primary);
  text-align: left;
  cursor: pointer;
  transition: background-color 0.15s;
}
.ppd-row:hover:not(.is-disabled) {
  background: var(--el-fill-color-light);
}
.ppd-row.is-current {
  background: var(--el-color-primary-light-9);
}
.ppd-row.is-disabled {
  cursor: not-allowed;
  opacity: 0.55;
}
.ppd-row-icon {
  flex: 0 0 auto;
  color: var(--el-text-color-secondary);
}
.ppd-row-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1;
}
.ppd-row-name {
  font-size: 13px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ppd-row-sub {
  font-size: 11px;
  color: var(--el-text-color-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ppd-row-tag {
  flex: 0 0 auto;
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
.ppd-row-check {
  flex: 0 0 auto;
  color: var(--el-color-primary);
}
.ppd-empty {
  padding: 16px 0;
  text-align: center;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.ppd-actions {
  display: flex;
  flex-direction: column;
  gap: 2px;
  border-top: 1px solid var(--el-border-color-lighter);
  padding-top: 6px;
}
.ppd-action {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 7px 8px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--el-text-color-primary);
  text-align: left;
  cursor: pointer;
  transition: background-color 0.15s;
}
.ppd-action:hover:not(:disabled) {
  background: var(--el-fill-color-light);
}
.ppd-action:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}
.ppd-action-name {
  flex: 0 0 auto;
  font-size: 13px;
}
.ppd-action-desc {
  font-size: 11px;
  color: var(--el-text-color-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ppd-hint {
  margin: 0;
  font-size: 11px;
  color: var(--el-text-color-secondary);
  border-top: 1px solid var(--el-border-color-lighter);
  padding-top: 6px;
}
</style>

<style>
/* popper 挂在 body 下，需要非 scoped 覆盖内边距 */
.el-popover.proj-picker-popper {
  padding: 10px;
}
</style>
