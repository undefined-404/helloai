import request from './request'
import { paths } from './paths'
import type {
  DataRule,
  DataRuleSaveRequest,
  PageRecords,
  SysDepart,
  SysDepartSaveRequest,
  SysPermission,
  SysPermissionSaveRequest,
  SysRole,
  SysRoleSaveRequest,
  SysUserItem,
  SysUserUpdateRequest
} from '@/types'

/**
 * RBAC 管理端 API（G-012：角色/权限/用户/菜单树）。
 * 位于 /api/admin/** 下，AdminOnlyInterceptor 强制 admin 身份，
 * 细粒度权限码由后端 @SaCheckPermission 校验（role:manage / user:manage）。
 */
export const rbacApi = {
  // ── 角色 CRUD + 权限绑定 ──
  roles() {
    return request.get<unknown, SysRole[]>(paths.rbac.roles)
  },
  createRole(data: SysRoleSaveRequest) {
    return request.post<unknown, SysRole>(paths.rbac.roles, data)
  },
  updateRole(id: string | number, data: SysRoleSaveRequest) {
    return request.put<unknown, SysRole>(paths.rbac.roleById(id), data)
  },
  deleteRole(id: string | number) {
    return request.delete(paths.rbac.roleById(id))
  },
  rolePermissionIds(id: string | number) {
    return request.get<unknown, Array<string | number>>(paths.rbac.rolePermissions(id))
  },
  assignRolePermissions(id: string | number, permissionIds: Array<string | number>) {
    return request.put(paths.rbac.rolePermissions(id), { permissionIds })
  },

  // ── 权限码全量列表 ──
  permissions() {
    return request.get<unknown, SysPermission[]>(paths.rbac.permissions)
  },
  /** 角色授权候选（排除菜单分组目录，勾选分组不产生授权效果） */
  assignablePermissions() {
    return request.get<unknown, SysPermission[]>(paths.rbac.assignablePermissions)
  },

  // ── BASE-2.1 菜单/权限管理：全量权限树 + CRUD ──
  permissionTree() {
    return request.get<unknown, SysPermission[]>(paths.rbac.permissionTree)
  },
  createPermission(data: SysPermissionSaveRequest) {
    return request.post<unknown, SysPermission>(paths.rbac.permissionCreate, data)
  },
  updatePermission(id: string | number, data: SysPermissionSaveRequest) {
    return request.put<unknown, SysPermission>(paths.rbac.permissionUpdate(id), data)
  },
  deletePermission(id: string | number) {
    return request.delete(paths.rbac.permissionDelete(id))
  },
  dataRule(permissionId: string | number) {
    return request.get<unknown, DataRule>(paths.rbac.permissionDataRule(permissionId))
  },
  saveDataRule(permissionId: string | number, data: DataRuleSaveRequest) {
    return request.put(paths.rbac.permissionDataRule(permissionId), data)
  },

  // ── 用户分页 + 角色分配 ──
  userPage(params: { page?: number; size?: number; keyword?: string; departId?: string | number }) {
    return request.get<unknown, PageRecords<SysUserItem>>(paths.rbac.userPage, { params })
  },
  /** 新增用户（BASE-4.5，需 user:add；roleCode 为空时后端取默认 ADMIN） */
  createUser(data: { username: string; password: string; nickname?: string; roleCode?: string; remark?: string }) {
    return request.post<unknown, void>(paths.rbac.userCreate, data)
  },
  userRoleIds(userId: string | number) {
    return request.get<unknown, Array<string | number>>(paths.rbac.userRoles(userId))
  },
  assignUserRoles(userId: string | number, roleIds: Array<string | number>) {
    return request.put(paths.rbac.userRoles(userId), { roleIds })
  },
  updateUser(userId: string | number, data: SysUserUpdateRequest) {
    return request.put(paths.rbac.userById(userId), data)
  },
  resetUserPassword(userId: string | number, newPassword: string) {
    return request.put(paths.rbac.userPassword(userId), { newPassword })
  },
  userDepartIds(userId: string | number) {
    return request.get<unknown, Array<string | number>>(paths.rbac.userDeparts(userId))
  },
  assignUserDeparts(userId: string | number, departIds: Array<string | number>) {
    return request.put(paths.rbac.userDeparts(userId), { departIds })
  },

  // ── BASE-3.2 部门（组织架构树）──
  departTree() {
    return request.get<unknown, SysDepart[]>(paths.rbac.departTree)
  },
  createDepart(data: SysDepartSaveRequest) {
    return request.post<unknown, SysDepart>(paths.rbac.departs, data)
  },
  updateDepart(id: string | number, data: SysDepartSaveRequest) {
    return request.put<unknown, SysDepart>(paths.rbac.departById(id), data)
  },
  deleteDepart(id: string | number) {
    return request.delete(paths.rbac.departById(id))
  },

  // ── 菜单树（RBAC 菜单 DB 化读侧）──
  menuTree() {
    return request.get<unknown, SysPermission[]>(paths.rbac.menuTree)
  }
}
