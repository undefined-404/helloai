package com.helloai.core.task.service;

import java.time.OffsetDateTime;

/**
 * 外部 CLI Agent 的 Git 凭证签发（`GT-7③`）。
 *
 * <p><b>为什么在 task 域</b>：签发要读子任务归属（{@code assignedAgentId}）与
 * {@code sub_task.context.gitDispatch}，两者都是 task 域数据；放到 agent 域会新增
 * {@code agent → task} 反向依赖（CODE_STYLE §6.1 禁新增）。task → agent 是顺向合法，
 * 所以本服务放在这里，由 api 层调用。</p>
 *
 * <p><b>签发的不是「远端短期令牌」</b>：Gitee 等托管方没有通用短时令牌 API。平台返回的是
 * 系统设置页里那条长期令牌 + 一个 {@code expiresAt}（平台授权时窗）。真正的吊销只能通过
 * 设置页轮换 / 清除——接入方不得把 TTL 当作远端失效时间。</p>
 */
public interface AgentGitCredentialService {

    /**
     * 为外部 agent 签发其子任务的 Git 凭证。
     *
     * @param agentId   认证得到的 agent（来自 Bearer API Key，不接受请求体自报）
     * @param subTaskId 子任务
     * @return 凭证（含明文令牌；只应出现在本次响应里，不落库、不进日志）
     */
    IssuedCredential issue(Long agentId, Long subTaskId);

    /**
     * 签发结果。
     *
     * @param repoUrl    远端仓库（来自子任务派发载荷，不是请求体）
     * @param branchName 执行者分支全名
     * @param username   HTTP Basic 用户名（Gitee 为真实用户名）
     * @param token      明文令牌（调用方负责不在日志中输出）
     * @param expiresAt  平台建议的丢弃时刻（非远端吊销时刻）
     */
    record IssuedCredential(String repoUrl, String branchName, String username,
                            String token, OffsetDateTime expiresAt) {
    }
}