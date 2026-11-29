package com.helloai.api.dto.agent;

import com.helloai.core.task.service.AgentGitCredentialService;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * Git 凭证签发响应（`GT-7③`）。
 *
 * <p><b>明文令牌只出现在这里一次</b>：调用方必须立刻使用并在 {@code expiresAt} 后丢弃；
 * 平台不落库、不写日志。{@code expiresAt} 是平台授权时窗，不是远端令牌的吊销时间。</p>
 */
@Data
@AllArgsConstructor
public class GitCredentialIssueResponse {

    private String repoUrl;
    private String branchName;
    private String username;
    private String token;
    private OffsetDateTime expiresAt;

    public static GitCredentialIssueResponse of(AgentGitCredentialService.IssuedCredential issued) {
        return new GitCredentialIssueResponse(issued.repoUrl(), issued.branchName(),
                issued.username(), issued.token(), issued.expiresAt());
    }
}