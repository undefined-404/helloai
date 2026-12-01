-- V163: `G-059/G-060` —— 修改仓库任务的预检闸门（问题 5bis/§5.1）
--
-- 口径（2026-12-01 用户裁定）：意图确认为「修 改仓库代码」后，
-- **必须**通过仓库凭证预检，否则不允许创建任务并拆解（前端禁用 + 后端 finalize 拒绝）。
--
-- 存会话上的两段事实：
--   git_intent_decision: YES / NO（用户对「是否修改仓库代码」的回答）
--   git_repo_url: 确认时绑定的仓库
--   git_preflight: 最近一次预检结果（success/errorKind/message/repoUrl/branchCount/elapsedMs）
--
-- 只存结果，不存 token；token 在 git_credential_binding（V162，AES）。

ALTER TABLE requirement_conversation
    ADD COLUMN IF NOT EXISTS git_intent_decision VARCHAR(8);

ALTER TABLE requirement_conversation
    ADD COLUMN IF NOT EXISTS git_repo_url VARCHAR(512);

ALTER TABLE requirement_conversation
    ADD COLUMN IF NOT EXISTS git_preflight JSONB;

COMMENT ON COLUMN requirement_conversation.git_intent_decision IS
    'G-059 用户对「是否修改仓库代码」的确认：YES/NO；NULL=未确认（非 git 任务）';
COMMENT ON COLUMN requirement_conversation.git_repo_url IS
    'G-059 确认时绑定的仓库地址（换仓库需重新确认）';
COMMENT ON COLUMN requirement_conversation.git_preflight IS
    'G-059 最近一次仓库预检结果（不含 token）；finalize 在 decision=YES 时要求 success=true';