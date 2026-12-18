import request from './request'
import { paths } from './paths'
import type { GitDelivery, SubTaskGitDelivery } from '@/types'

/**
 * Git 交付面板数据源（`GT-15` / `B4-3` + `GT-16b`）。
 *
 * <p>读端点返回四区只读聚合视图；accept / reject 只改 {@code delivery_state}，
 * 不触发 merge / publish。任务 DONE 以交付签收为前置：待人工签收时任务保持执行中
 * 并交出执行资源；accept 成功后会触发任务收尾判据，满足条件即转 DONE（面板随即只读）。</p>
 */
export const gitDeliveryApi = {
  getByTask(taskId: number | string): Promise<GitDelivery> {
    return request.get<unknown, GitDelivery>(paths.tasks.gitDelivery(taskId))
  },
  getBySubTask(subTaskId: number | string): Promise<SubTaskGitDelivery> {
    return request.get<unknown, SubTaskGitDelivery>(paths.tasks.subTaskGitDelivery(subTaskId))
  },
  accept(taskId: number | string): Promise<void> {
    return request.post<unknown, void>(paths.tasks.deliveryAccept(taskId))
  },
  reject(taskId: number | string, reason: string): Promise<void> {
    return request.post<unknown, void>(paths.tasks.deliveryReject(taskId), { reason })
  },
  rerun(taskId: number | string): Promise<void> {
    return request.post<unknown, void>(paths.tasks.deliveryRerun(taskId))
  }
}
