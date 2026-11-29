package com.helloai.api.controller;

import com.helloai.api.dto.agent.GitCredentialIssueRequest;
import com.helloai.api.dto.agent.GitCredentialIssueResponse;
import com.helloai.common.base.R;
import com.helloai.core.task.service.AgentGitCredentialService;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 外部 CLI Agent 的 Git 凭证签发入口（`GT-7③`）。
 *
 * <p><b>认证走既有 Bearer API Key 通道</b>（{@code AuthInterceptor} ②）：本类<b>不加</b>
 * {@code @SaCheckPermission}——外部 agent 不进入 Sa-Token 会话体系，加了必然 401。
 * 身份只从 {@code _authId} 取，请求体里的任何 agentId 都不被采信。</p>
 *
 * <p><b>{@code Cache-Control: no-store}</b>：响应含明文令牌，任何中间缓存 / 浏览器历史
 * 都不应留存它。</p>
 */
@RestController
@RequestMapping("/api/agent/git-credential")
@RequiredArgsConstructor
public class AgentGitCredentialController {

    private final AgentGitCredentialService agentGitCredentialService;

    @PostMapping
    public R<GitCredentialIssueResponse> issue(@RequestAttribute("_authId") Long agentId,
                                               @RequestBody GitCredentialIssueRequest request,
                                               HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        return R.ok(GitCredentialIssueResponse.of(
                agentGitCredentialService.issue(agentId, request.getSubTaskId())));
    }
}