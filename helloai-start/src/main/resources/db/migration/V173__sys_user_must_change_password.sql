-- V173: HRD-2 默认管理员首次登录强制改密
--
-- 口径（plan/HelloAI 安全与可靠性整改实施计划（2026-12-18）.md HRD-2）：
--   1. sys_user 增加 must_change_password 标记（0/1，默认 0 = 不强制）；
--   2. 仅当账号仍是 V1 种子默认凭据（admin / admin123 的既有 BCrypt 哈希）时置 1，
--      已经改过密码的环境不受影响；
--   3. 管理端重置他人密码（resetPassword）同样置 1，下次登录必须先改密；
--   4. 用户本人 changePassword 成功后清 0。
--   不修改 V1 迁移文件（checksum 冻结）；本迁移是纯增量列 + 数据回填，可重复执行。

ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS must_change_password SMALLINT NOT NULL DEFAULT 0;

COMMENT ON COLUMN sys_user.must_change_password IS '首次登录强制改密标记：1=必须先修改密码（仅允许改密/登出/me），0=正常';

UPDATE sys_user
SET must_change_password = 1
WHERE username = 'admin'
  AND password = '$2a$10$efhAaeAhAeMS7eVro/Iz5.Ai5frxt.3U9DwEa1KGaYwCpClUnejUG'
  AND deleted = 0;
