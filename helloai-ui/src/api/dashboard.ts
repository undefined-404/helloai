import request from './request'
import { paths } from './paths'
import type { DashboardStats } from '@/types'

export const dashboardApi = {
  stats() {
    return request.get<unknown, DashboardStats>(paths.dashboard.stats)
  }
}