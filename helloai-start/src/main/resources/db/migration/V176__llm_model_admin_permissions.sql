-- ============================================================
-- V176：ADMIN 可进入 LLM 供应商 / 模型管理，不得取得平台其它配置权限
--
-- 背景：模型管理（发现/列表/新增/批量保存/启停/设默认/删除）已加
--   @SaCheckRole(SUPER_ADMIN|ADMIN) + 动作权限码。ADMIN 原先没有任何
--   llm-provider:* 权限且不可见 Settings 菜单，导致角色闸通过后仍被权限码/菜单拒绝。
--   本迁移只给 ADMIN 打开：平台设置入口（进入后前端按权限仅展示 LLM 区块）
--   与供应商查看/新增/编辑/Key/模型配置权限，不授予供应商删除；
--   不授予 config:view/edit、platform-provider:* 等平台配置类权限。
--
-- 幂等：按权限 code + role_id 关联，ON CONFLICT DO NOTHING。
-- 回滚：DELETE FROM sys_role_permission WHERE role_id = 2 AND permission_id IN
--        (SELECT id FROM sys_permission WHERE code IN (...V176 中的 code...));
-- ============================================================

INSERT INTO sys_role_permission (id, role_id, permission_id, create_by, update_by)
SELECT 9000000000000400000 + p.id, r.id, p.id, 'system', 'system'
FROM sys_permission p
JOIN sys_role r ON r.code = 'ADMIN' AND r.deleted = 0
WHERE p.deleted = 0
  AND p.code IN (
      'platform-config:view',
      'llm-provider:view',
      'llm-provider:add',
      'llm-provider:edit',
      'llm-provider:key',
      'llm-provider:model'
  )
ON CONFLICT DO NOTHING;

-- 落地断言：权限码与角色必须存在，且 ADMIN 实际拿到 6 个绑定；缺项立即失败，不静默放行。
DO $$
DECLARE
    granted INTEGER;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM sys_role WHERE code = 'ADMIN' AND deleted = 0) THEN
        RAISE EXCEPTION 'V176: ADMIN role missing';
    END IF;
    IF (SELECT count(*) FROM sys_permission
        WHERE deleted = 0 AND code IN (
            'platform-config:view', 'llm-provider:view', 'llm-provider:add',
            'llm-provider:edit', 'llm-provider:key', 'llm-provider:model')) <> 6 THEN
        RAISE EXCEPTION 'V176: required permissions missing';
    END IF;
    SELECT count(*) INTO granted
    FROM sys_role_permission rp
    JOIN sys_role r ON r.id = rp.role_id AND r.deleted = 0 AND r.code = 'ADMIN'
    JOIN sys_permission p ON p.id = rp.permission_id AND p.deleted = 0
    WHERE rp.deleted = 0
      AND p.code IN ('platform-config:view', 'llm-provider:view', 'llm-provider:add',
                     'llm-provider:edit', 'llm-provider:key', 'llm-provider:model');
    IF granted <> 6 THEN
        RAISE EXCEPTION 'V176: ADMIN bound permissions = %, expected 6', granted;
    END IF;
END $$;
