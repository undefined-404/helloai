<!--
  TaskGitDeliveryDemo — Git 交付面板骨架预览页（仅开发环境可达）

  目的：在 project / workspace 表与 /git-delivery 端点都还没有的时候，
  先把「四区长什么样、每区有哪些字段」变成可点可看的东西，
  用它反向校验实体边界设计得对不对（面板显示不出来的字段，就是表没设计好）。

  ★ 数据全部来自 api/gitDelivery.ts 的 mock，不发任何请求。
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
            <span class="query-stats">骨架预览 · mock 数据</span>
          </h2>
          <p class="page-subheading">
            四区：工作区 / 改动 / 验收 / 操作 —— 字段与后端真值落点见 types/gitDelivery.ts
          </p>
        </div>
      </div>
      <div class="page-head-actions">
        <el-radio-group
          v-model="taskId"
          size="small"
        >
          <el-radio-button
            v-for="s in scenes"
            :key="s.taskId"
            :value="s.taskId"
          >
            {{ s.label }}
          </el-radio-button>
        </el-radio-group>
      </div>
    </div>

    <div class="demo-note">
      当前场景：<b>{{ currentScene?.label }}</b>
      <span class="demo-sep">|</span>
      交付状态：<code>{{ currentScene?.state }}</code>
      <span class="demo-sep">|</span>
      切换上方按钮可看「可交付 / 缺验收命令 / 验收失败已回退」三种终局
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
import { MOCK_SCENES } from '@/api/gitDelivery'
import TaskGitDeliveryPanel from './components/TaskGitDeliveryPanel.vue'

const scenes = MOCK_SCENES
const taskId = ref<number>(MOCK_SCENES[0]?.taskId ?? 0)

const currentScene = computed(() => scenes.find((s) => s.taskId === taskId.value) ?? null)

/** 骨架阶段：动作按钮只回显，不接后端 */
function onAction(name: string): void {
  ElMessage.info(`骨架阶段：${name} —— 接口未接，动作事件已抛出（emit）`)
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
