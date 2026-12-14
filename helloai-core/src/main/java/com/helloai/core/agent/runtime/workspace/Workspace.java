package com.helloai.core.agent.runtime.workspace;

import com.baomidou.mybatisplus.annotation.TableName;
import com.helloai.common.base.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 项目工作区（`G-066` / `GT-14`，V167）：{@code UNIQUE(project_id, base_branch) WHERE deleted = 0}。
 *
 * <p>磁盘布局 {@code {root}/workspace-{W}/repo}；同项目不同基线（如 {@code release/2.x}）
 * 可各有一份，同基线只允许一份。租约在 {@link WorkspaceLease}，不落在本行。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("workspace")
public class Workspace extends BaseEntity {

    private Long projectId;

    private String baseBranch;
}
