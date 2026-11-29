package com.helloai.api.dto.agent;

import lombok.Data;

/**
 * 外部 CLI Agent 换取 Git 凭证的请求（`GT-7③`）。
 *
 * <p><b>只接受 subTaskId</b>：仓库地址与分支一律取自平台写入的
 * {@code sub_task.context.gitDispatch}，不接受请求体自报——否则等于开放任意仓库的凭证。</p>
 */
@Data
public class GitCredentialIssueRequest {

    private Long subTaskId;
}