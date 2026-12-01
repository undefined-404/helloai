-- V162: `G-060` —— 会话级 Git 凭证绑定（用户自带 token，不写全局配置）
--
-- 背景：平台原先只有「系统设置页全局 token」，换仓库 / 换账号只能改全局配置；
-- 用户要求凭证随对话（工作台会话）提供并继承到任务，作用域优先于平台默认。
--
-- 设计（2026-12-01 拍板）：
--   1) CONVERSATION：工作台对话内绑定，转任务后由 task.context.conversationId 反查；
--   2) USER：可选「保存为我的默认凭据」，按 owner + repo 复用；
--   3) 解析顺序：会话 → 用户默认 → 平台设置页 → 环境变量/匿名；
--   4) 只存 AES 密文，明文只在请求/签发响应中出现；消息正文与 LLM prompt 永不携带。

CREATE TABLE IF NOT EXISTS git_credential_binding (
    id              BIGINT PRIMARY KEY,
    owner_id        BIGINT NOT NULL,
    scope           VARCHAR(16) NOT NULL,
    ref_id          BIGINT NOT NULL,
    repo_url        VARCHAR(512) NOT NULL,
    host            VARCHAR(128) NOT NULL,
    username        VARCHAR(128),
    encrypted_token TEXT NOT NULL,
    deleted         SMALLINT NOT NULL DEFAULT 0,
    create_by       VARCHAR(64) NOT NULL DEFAULT '',
    update_by       VARCHAR(64) NOT NULL DEFAULT '',
    create_time     TIMESTAMPTZ NOT NULL DEFAULT now(),
    update_time     TIMESTAMPTZ NOT NULL DEFAULT now(),
    remark          VARCHAR(512)
);

COMMENT ON TABLE git_credential_binding IS 'G-060 用户自带 Git 凭证绑定（会话级 / 用户默认；AES 密文）';
COMMENT ON COLUMN git_credential_binding.scope IS 'CONVERSATION=绑定到会话（ref_id=会话 id）；USER=用户默认（ref_id=0）';
COMMENT ON COLUMN git_credential_binding.ref_id IS '作用域对象 id：CONVERSATION 时为 requirement_conversation.id；USER 时为 0';
COMMENT ON COLUMN git_credential_binding.repo_url IS '绑定仓库（精确匹配；换仓库不复用）';

CREATE UNIQUE INDEX IF NOT EXISTS uk_git_cred_binding_scope_repo
    ON git_credential_binding (owner_id, scope, ref_id, repo_url)
    WHERE deleted = 0;

CREATE INDEX IF NOT EXISTS idx_git_cred_binding_owner_repo
    ON git_credential_binding (owner_id, repo_url)
    WHERE deleted = 0;