import request from './request'
import type { LongId, RewardLog } from '@/types'
import type { PageRecords } from '@/types'

import { paths } from './paths'

export const rewardApi = {
  getMyScore(agentId: LongId) {
    return request.get<unknown, Record<string, unknown>>(paths.scores.me, { params: { agentId } })
  },
  leaderboard() {
    return request.get<unknown, Record<string, unknown>[]>(paths.scores.leaderboard)
  },
  logs(params?: { page?: number; pageSize?: number }) {
    return request.get<unknown, PageRecords<RewardLog>>(paths.scores.logs, { params })
  },
  adjust(data: { agentId: LongId; scoreDelta: number; reason: string; subTaskId?: LongId | null }) {
    return request.post(paths.scores.adjust, data)
  }
}