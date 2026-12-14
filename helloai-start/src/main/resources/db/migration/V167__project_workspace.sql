-- V167: `G-066` / `GT-14` —— 项目级工作区（project / workspace / workspace_lease）
--
-- 目的：把「仓库」从任务属性上移为项目属性——同一 (project_id, base_branch) 只允许一份检出，
--       任务只是借用者，由 workspace_lease 保证同一时刻只有一个任务持有执行权。
-- 设计：doc/design/HelloAI 项目级工作区与 Git 交付闭环方案确认书（2026-12-13）.md §3 R1~R5
-- 计划：doc/plan/HelloAI 项目级工作区与串行交付实施计划（2026-12-13）.md §3 `GT-14`
--
-- 口径（2026-12-13 执行指令）：
--   1) 本号承载本批全部 schema 变更：三表 + requirement_conversation.workspace_id + task.workspace_id；
--   2) 本批 GT-14 占连续号 `V167`+`V168`（V168 = task_status 收口，2026-12-14 复核改置）；
--      额度记账（AC-3）原拟 `V168` 已释放，改用届时系统实际最大号+1（即 `≥V169`），不写死号；
--   3) `workspace` 列按指令精简为 id / project_id / base_branch / deleted
--      （设计稿的 head_sha / local_path / status 不在本批建列）；
--   4) `workspace_lease` 列按指令：id / workspace_id / task_id / holder / expires_at /
--      heartbeat_at / release_reason / deleted —— 释放用「deleted=1 + release_reason」保留历史；
--   5) 不建 FK（与 git_credential_binding / task 等既有软引用口径一致）；不搬存量 task-{T}/repo。
--
-- 说明：设计文档写 `conversation.workspace_id`，物理表为 `requirement_conversation`
--       （全库无名为 conversation 的表；该表即需求澄清会话实体）。

CREATE TABLE IF NOT EXISTS project (
    id                    BIGINT PRIMARY KEY,
    name                  VARCHAR(256) NOT NULL DEFAULT '',
    repo_url              VARCHAR(512) NOT NULL,
    default_branch        VARCHAR(128) NOT NULL DEFAULT 'main',
    credential_binding_id BIGINT,
    deleted               SMALLINT NOT NULL DEFAULT 0,
    create_by             VARCHAR(64) NOT NULL DEFAULT '',
    update_by             VARCHAR(64) NOT NULL DEFAULT '',
    create_time           TIMESTAMPTZ NOT NULL DEFAULT now(),
    update_time           TIMESTAMPTZ NOT NULL DEFAULT now(),
    remark                VARCHAR(512)
);

COMMENT ON TABLE project IS 'G-066 云端项目（一个归一化 repo_url 一行；仓库归属从 task 上移）';
COMMENT ON COLUMN project.repo_url IS '归一化后的仓库地址（去 .git / host 小写 / 剥尾斜杠 / 协议归一）';
COMMENT ON COLUMN project.default_branch IS '预检解析出的默认分支；解析不出回落 main';
COMMENT ON COLUMN project.credential_binding_id IS '命中的 V162 git 凭证绑定 id（软引用；无绑定 fail-close 不建档）';

-- repo_url 归一化后唯一：并发首建同一仓库只能有一行（GT-14① 的第 2、5 条）
CREATE UNIQUE INDEX IF NOT EXISTS uk_project_repo_url
    ON project (repo_url)
    WHERE deleted = 0;

CREATE TABLE IF NOT EXISTS workspace (
    id            BIGINT PRIMARY KEY,
    project_id    BIGINT NOT NULL,
    base_branch   VARCHAR(128) NOT NULL,
    deleted       SMALLINT NOT NULL DEFAULT 0,
    create_by     VARCHAR(64) NOT NULL DEFAULT '',
    update_by     VARCHAR(64) NOT NULL DEFAULT '',
    create_time   TIMESTAMPTZ NOT NULL DEFAULT now(),
    update_time   TIMESTAMPTZ NOT NULL DEFAULT now(),
    remark        VARCHAR(512)
);

COMMENT ON TABLE workspace IS 'G-066 项目工作区（实际路径 {root}/workspace-{W}/repo；同项目同基线唯一）';

-- 库层面挡「重复 clone」；ON CONFLICT 也依赖这条部分唯一索引
CREATE UNIQUE INDEX IF NOT EXISTS uk_workspace_project_branch
    ON workspace (project_id, base_branch)
    WHERE deleted = 0;

CREATE INDEX IF NOT EXISTS idx_workspace_project
    ON workspace (project_id)
    WHERE deleted = 0;

CREATE TABLE IF NOT EXISTS workspace_lease (
    id             BIGINT PRIMARY KEY,
    workspace_id   BIGINT NOT NULL,
    task_id        BIGINT NOT NULL,
    holder         VARCHAR(128) NOT NULL,
    expires_at     TIMESTAMPTZ NOT NULL,
    heartbeat_at   TIMESTAMPTZ,
    release_reason VARCHAR(512),
    deleted        SMALLINT NOT NULL DEFAULT 0,
    create_by      VARCHAR(64) NOT NULL DEFAULT '',
    update_by      VARCHAR(64) NOT NULL DEFAULT '',
    create_time    TIMESTAMPTZ NOT NULL DEFAULT now(),
    update_time    TIMESTAMPTZ NOT NULL DEFAULT now(),
    remark         VARCHAR(512)
);

COMMENT ON TABLE workspace_lease IS 'G-066 串行租约（单独一表保留历史；释放=deleted=1+release_reason）';
COMMENT ON COLUMN workspace_lease.holder IS '持有者标识（实例/进程，供排障）；业务归属看 task_id';
COMMENT ON COLUMN workspace_lease.release_reason IS '人工强制释放必须填写（D2：不可让位）';

-- 同一 workspace 同时最多一条有效租约
CREATE UNIQUE INDEX IF NOT EXISTS uk_workspace_lease_active
    ON workspace_lease (workspace_id)
    WHERE deleted = 0;

CREATE INDEX IF NOT EXISTS idx_workspace_lease_expires
    ON workspace_lease (expires_at)
    WHERE deleted = 0;

CREATE INDEX IF NOT EXISTS idx_workspace_lease_task
    ON workspace_lease (task_id)
    WHERE deleted = 0;

-- 会话与任务挂工作区（可空，存量不回填）
ALTER TABLE requirement_conversation
    ADD COLUMN workspace_id BIGINT NULL;

COMMENT ON COLUMN requirement_conversation.workspace_id IS 'GT-14：选定的项目工作区（软引用；空=未绑定，走旧路径）';

ALTER TABLE task
    ADD COLUMN workspace_id BIGINT NULL;

COMMENT ON COLUMN task.workspace_id IS 'GT-14：任务借用的工作区（软引用；空=存量任务，走 task-{T}/repo 旧路径）';

-- 回滚（未发布前如需撤回，按序执行）：
-- ALTER TABLE task DROP COLUMN IF EXISTS workspace_id;
-- ALTER TABLE requirement_conversation DROP COLUMN IF EXISTS workspace_id;
-- DROP TABLE IF EXISTS workspace_lease;
-- DROP TABLE IF EXISTS workspace;
-- DROP TABLE IF EXISTS project;
