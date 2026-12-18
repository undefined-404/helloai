import request from './request'
import { paths } from './paths'
import type { SelectableProject } from '@/types'

export const projectApi = {
  /** GT-14-F2：当前用户可选择的项目（按用户 Git 凭证绑定仓库过滤，只读）。 */
  selectable() {
    return request.get<unknown, SelectableProject[]>(paths.projects.selectable)
  }
}
