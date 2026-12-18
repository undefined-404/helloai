import request from './request'
import { paths } from './paths'
import type { PromptTemplate, LongId } from '@/types'

export const promptApi = {
  list(params?: { role?: string; category?: string }) {
    return request.get<unknown, PromptTemplate[]>(paths.admin.prompts, { params })
  },
  getById(id: LongId) {
    return request.get<unknown, PromptTemplate>(paths.admin.promptById(id))
  },
  getDefault(role: string) {
    return request.get<unknown, PromptTemplate>(paths.admin.promptDefault, { params: { role } })
  },
  create(data: Partial<PromptTemplate>) {
    return request.post<unknown, PromptTemplate>(paths.admin.prompts, data)
  },
  update(id: LongId, data: Partial<PromptTemplate>) {
    return request.put<unknown, PromptTemplate>(paths.admin.promptUpdate(id), data)
  },
  remove(id: LongId) {
    return request.delete(paths.admin.promptDelete(id))
  },
  compose(role: string, agentContent?: string) {
    return request.post<unknown, { content: string }>(paths.admin.promptCompose, { role, agentContent: agentContent || '' })
  }
}
