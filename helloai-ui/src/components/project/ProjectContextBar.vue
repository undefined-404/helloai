<template>
  <button
    type="button"
    class="proj-ctx-bar"
    :class="{ 'is-empty': !project, 'is-retired': project?.retired }"
    :disabled="disabled"
    :title="barTitle"
    @click="emit('open')"
  >
    <span class="proj-ctx-name">{{ project ? project.name : '选择项目' }}</span>
    <span
      v-if="project?.baseBranch"
      class="proj-ctx-branch"
      title="分支由工作区决定，本期只读"
    >⑂ {{ project.baseBranch }}</span>
    <span class="proj-ctx-caret">▾</span>
  </button>
</template>

<script setup lang="ts">
import { computed } from 'vue'

interface ProjectChip {
  name: string
  baseBranch?: string
  /** 所属项目已下架（F15）：chip 显示可操作态，不当作未选择 */
  retired?: boolean
}

const props = defineProps<{
  project: ProjectChip | null
  disabled?: boolean
}>()

const emit = defineEmits<{
  (e: 'open'): void
}>()

const barTitle = computed(() => {
  if (props.project?.retired) return '所属项目已下架，请点击重新选择项目'
  return props.project ? '点击切换项目' : '点击选择项目'
})
</script>

<style scoped>
.proj-ctx-bar {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 320px;
  padding: 4px 8px;
  border: 1px solid var(--el-border-color);
  border-radius: 14px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-regular);
  font-size: 12px;
  line-height: 18px;
  cursor: pointer;
  transition: border-color 0.15s, background-color 0.15s;
}
.proj-ctx-bar:hover:not(:disabled) {
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}
.proj-ctx-bar:disabled {
  cursor: not-allowed;
  opacity: 0.6;
}
.proj-ctx-bar.is-empty {
  color: var(--el-text-color-secondary);
  border-style: dashed;
}
.proj-ctx-bar.is-retired {
  color: var(--el-color-warning);
  border-color: var(--el-color-warning-light-5);
  background: var(--el-color-warning-light-9);
}
.proj-ctx-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 180px;
}
.proj-ctx-branch {
  flex: 0 0 auto;
  font-size: 11px;
  color: var(--el-text-color-secondary);
  white-space: nowrap;
}
.proj-ctx-caret {
  flex: 0 0 auto;
  font-size: 10px;
  color: var(--el-text-color-secondary);
}
</style>
