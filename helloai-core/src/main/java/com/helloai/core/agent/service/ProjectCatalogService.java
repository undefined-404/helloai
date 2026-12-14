package com.helloai.core.agent.service;

import java.util.List;

/** GT-14-F2：工作台可选项目目录与工作区可用性（只读）。 */
public interface ProjectCatalogService {

    String PROJECT_RETIRED_MESSAGE = "所属项目已下架，请重新选择项目";

    /**
     * 当前登录用户可选择的项目列表。
     * 来源 = 用户 git 凭证绑定仓库（归一化）∩ 在线项目（repo_url 归一化后等值）。
     */
    List<SelectableProject> listSelectable();

    /** 三条校验后两条的事实核查：workspace 行 deleted=0 且其 project 行 deleted=0。 */
    WorkspaceBindingCheck checkWorkspaceBinding(Long workspaceId);

    /**
     * 交付面板用的工作区详情：在 {@link #checkWorkspaceBinding} 基础上补出工作区自身基线分支
     * （{@code workspace.base_branch}，空白回落项目默认分支）。
     */
    WorkspaceDetails describeWorkspace(Long workspaceId);

    /** 任务创建守卫：workspace 缺失 / 已删 / 所属项目已下架均视为不可用（fail-close）。 */
    default boolean isWorkspaceUsable(Long workspaceId) {
        return workspaceId != null && checkWorkspaceBinding(workspaceId).status() == WorkspaceStatus.USABLE;
    }

    /**
     * 归属准入：该项目是否落在当前登录用户的「可选项目」集合内。
     *
     * <p>与 {@link #listSelectable()} 同一口径（用户 Git 绑定仓库 ∩ 在线项目），用于**写点**复核——
     * 列表过滤只决定「看得到什么」，若绑定入口不按同一集合复核，任何拿到他人 {@code workspaceId}
     * 的用户都能把自己的会话挂到别人项目的检出上，随后终稿建任务即在该仓库里执行。</p>
     *
     * <p>未登录（{@code userId} 为空）时 {@code listSelectable} 返回空 ⇒ 恒 false（fail-close）。</p>
     */
    default boolean isProjectSelectable(Long projectId) {
        if (projectId == null) {
            return false;
        }
        return listSelectable().stream().anyMatch(project -> projectId.equals(project.id()));
    }

    record SelectableProject(Long id, String name, String repoUrl, String defaultBranch, Long workspaceId) {
    }

    enum WorkspaceStatus {
        USABLE,
        WORKSPACE_UNAVAILABLE,
        PROJECT_RETIRED
    }

    record WorkspaceBindingCheck(WorkspaceStatus status, Long workspaceId, Long projectId,
                                 String projectName, String repoUrl, String defaultBranch) {
    }

    record WorkspaceDetails(WorkspaceStatus status, Long workspaceId, Long projectId,
                            String projectName, String repoUrl, String baseBranch) {
    }
}
