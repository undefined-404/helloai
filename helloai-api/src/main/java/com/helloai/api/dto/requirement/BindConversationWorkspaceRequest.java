package com.helloai.api.dto.requirement;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

/** GT-14-F2：会话绑定项目工作区请求。 */
@Data
public class BindConversationWorkspaceRequest {

    @NotNull(message = "workspaceId 不能为空")
    private Long workspaceId;
}
