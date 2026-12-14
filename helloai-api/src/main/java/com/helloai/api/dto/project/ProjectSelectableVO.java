package com.helloai.api.dto.project;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

/** GT-14-F2：工作台可选项目条目。 */
public record ProjectSelectableVO(
        @JsonSerialize(using = ToStringSerializer.class) Long id,
        String name,
        String repoUrl,
        String defaultBranch,
        @JsonSerialize(using = ToStringSerializer.class) Long workspaceId) {
}
