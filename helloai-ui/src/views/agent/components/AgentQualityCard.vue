<template>
  <div class="detail-card">
    <div class="card-subtitle">
      质量画像
      <span class="subtitle-note">来自累计评审结果</span>
    </div>

    <template v-if="quality && quality.available">
      <div class="metrics-row">
        <div class="metric">
          <span class="metric-num">{{ quality.qualityScore ?? '-' }}</span>
          <span class="metric-label">质量分（0~100）</span>
        </div>
        <div class="metric">
          <span class="metric-num">{{ quality.reviewedCount ?? 0 }}</span>
          <span class="metric-label">累计被评审</span>
        </div>
        <div class="metric">
          <span class="metric-num">{{ rateText }}</span>
          <span class="metric-label">首轮通过率</span>
        </div>
      </div>

      <div class="info-grid">
        <span class="label">通过次数</span>
        <span>{{ quality.approvedCount ?? 0 }} / {{ quality.reviewedCount ?? 0 }}</span>
        <span class="label">首轮通过</span>
        <span>{{ quality.firstPassCount ?? 0 }} / {{ quality.firstReviewedCount ?? 0 }}</span>
        <span class="label">返工轮次累计</span>
        <span>{{ quality.reworkRoundSum ?? 0 }}</span>
        <span class="label">作为 Reviewer</span>
        <span>{{ quality.reviewerReviewedCount ?? 0 }} 次核验 / {{ quality.reviewerDisagreementCount ?? 0 }} 次分歧</span>
        <span class="label">最近更新</span>
        <span>{{ fmtTime(quality.updatedAt) }}</span>
      </div>

      <template v-if="defectEntries.length">
        <div class="section-label">
          驳回问题（缺陷标签计数）
        </div>
        <div class="defect-wrap">
          <el-tag
            v-for="[label, count] in defectEntries"
            :key="label"
            size="small"
            type="warning"
            effect="plain"
          >
            {{ label }} × {{ count }}
          </el-tag>
        </div>
      </template>

      <p class="footnote">
        质量分 = 首轮通过率 × 50% + 平均分归一 × 50%；
        未评审过的 Agent 不显示质量分。画像只统计进入评审的记录，不代表全部执行成功率。
      </p>
    </template>
    <span
      v-else
      class="hint"
    >暂无质量画像：该 Agent 尚未进入评审统计，或尚未完成过被评审的执行。</span>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { AgentQualitySummary } from '@/types'
import { fmtTime } from '@/utils/tableConfig'

const props = defineProps<{
  quality: AgentQualitySummary | null | undefined
}>()

const rateText = computed(() => {
  const value = props.quality?.firstPassRate
  return value === null || value === undefined ? '-' : `${value}%`
})

const defectEntries = computed(() => {
  const stats = props.quality?.issueDefectStats
  if (!stats) return []
  return Object.entries(stats).sort((a, b) => b[1] - a[1])
})
</script>

<style scoped>
.subtitle-note {
  margin-left: 8px;
  font-size: 12px;
  font-weight: 400;
  color: var(--ha-muted);
}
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
  font-size: 22px;
  font-weight: 700;
  color: var(--ha-primary);
  line-height: 1.4;
}
.metric-label { font-size: 12px; color: var(--ha-muted); }
.info-grid {
  display: grid;
  grid-template-columns: 116px 1fr;
  gap: 8px 12px;
  font-size: 13px;
  line-height: 1.6;
}
.label { color: var(--ha-muted); }
.section-label {
  font-size: 12px;
  color: var(--ha-muted);
  margin: 12px 0 6px;
}
.defect-wrap { display: flex; flex-wrap: wrap; gap: 6px; }
.hint { font-size: 13px; color: var(--ha-muted); }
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
