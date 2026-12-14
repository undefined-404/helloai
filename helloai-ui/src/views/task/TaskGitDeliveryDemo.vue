<!--
  TaskGitDeliveryDemo — Git 交付面板开发预览页（仅开发环境可达）

  用途：按任务 ID 直接预览真实接口 GET /api/tasks/{taskId}/git-delivery 的四区渲染，
  不依赖任务详情弹窗入口；写操作（通过/驳回）与面板内一致，走真实端点。

  ★ 路由在 router/index.ts 里以 import.meta.env.DEV 包裹，生产构建不存在此页。
-->
<template>
  <div class="page ha-entrance-up">
    <div class="page-head">
      <div class="page-head-title">
        <div class="dash-icon-block primary">
          <el-icon><Files /></el-icon>
        </div>
        <div>
          <h2 class="page-heading">
            Git 交付面板
            <span class="query-stats">开发预览 · 真实接口</span>
          </h2>
          <p class="page-subheading">
            四区：工作区 / 改动 / 验收 / 操作 —— 字段契约见 types/gitDelivery.ts
          </p>
        </div>
      </div>
      <div class="page-head-actions">
        <el-input
          v-model="taskIdInput"
          size="small"
          clearable
          placeholder="输入任务 ID"
          style="width: 200px"
        />
      </div>
    </div>

    <div class="demo-note">
      当前任务 ID：<b>{{ taskId ?? '—' }}</b>
      <span class="demo-sep">|</span>
      数据来自真实端点 <code>GET /api/tasks/{taskId}/git-delivery</code>
    </div>

    <TaskGitDeliveryPanel
      :task-id="taskId"
      @approve="onAction('通过验收')"
      @reject="onAction('驳回并返工')"
      @rerun="onAction('重跑验收')"
      @view-commit="onAction('查看提交')"
    />
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Files } from '@element-plus/icons-vue'
import TaskGitDeliveryPanel from './components/TaskGitDeliveryPanel.vue'

const taskIdInput = ref('')

const taskId = computed<string | null>(() => {
  const raw = taskIdInput.value.trim()
  return /^\d+$/.test(raw) ? raw : null
})

/** 面板自身已完成真实写调用；这里仅回显面板抛出的用户动作 */
function onAction(name: string): void {
  ElMessage.info(`已触发动作：${name}`)
}
</script>

<style scoped>
.demo-note {
  margin-top: calc(var(--ha-space-md, 16px) * -1);
  margin-bottom: var(--ha-space-md, 16px);
  font-size: 12.5px;
  color: var(--ha-muted, #8B96AB);
}

.demo-note code {
  font-family: var(--ha-font-mono, monospace);
  color: var(--ha-ink-secondary, #4A5568);
}

.demo-sep {
  margin: 0 8px;
  color: var(--ha-border, #E2E6F0);
}
</style>
