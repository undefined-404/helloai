package com.helloai.api.dto.requirement;

import lombok.Data;

/** GT-14-F2：会话绑定项目工作区请求（{@code workspaceId=null} 表示解除绑定 / 取消分组）。 */
@Data
public class BindConversationWorkspaceRequest {

    /** 目标工作区 id；null = 解除绑定（清空会话的 workspace_id）。 */
    private Long workspaceId;
}
