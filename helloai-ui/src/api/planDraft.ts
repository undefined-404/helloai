import request from './request'
import { paths } from './paths'
import type { PlanDraft, PlanReview, LongId } from '@/types'

/** 草案暂存区读接口（`AD-5a-3`）。 */
export const planDraftApi = {
  /** 当前轮 ACTIVE 草案，按 code 升序；空列表 = 暂存区无行（用方回落旧读法） */
  listByTask(taskId: LongId) {
    return request.get<unknown, PlanDraft[]>(paths.planDrafts.listByTask(taskId))
  },

  /** `RT-8`：Plan / 需求覆盖 / PlanCheck findings 只读摘要（不触发拆解） */
  review(taskId: LongId) {
    return request.get<unknown, PlanReview>(paths.planDrafts.review(taskId))
  },

  /** 方案审阅待拍板：把用户决策 / 显式假设写回规划输入并返回重新自检后的审阅摘要 */
  resolvePlanDecisions(
    taskId: LongId,
    decisions: Array<{ requirementRef: string; mode: string; answer: string; reason?: string }>
  ) {
    return request.post<unknown, PlanReview>(paths.tasks.planDecisions(taskId), { decisions })
  }
}
