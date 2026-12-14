package com.helloai.core.agent.service.impl;

import com.helloai.core.agent.mapper.GitCredentialBindingMapper;
import com.helloai.core.agent.mapper.ProjectMapper;
import com.helloai.core.agent.mapper.WorkspaceMapper;
import com.helloai.core.agent.runtime.workspace.Project;
import com.helloai.core.agent.runtime.workspace.RepoUrlNormalizer;
import com.helloai.core.agent.runtime.workspace.Workspace;
import com.helloai.core.agent.service.ProjectCatalogService;
import com.helloai.core.shared.util.CurrentUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** GT-14-F2：可选项目只读目录与工作区可用性判定（fail-close）。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectCatalogServiceImpl implements ProjectCatalogService {

    private final GitCredentialBindingMapper gitCredentialBindingMapper;
    private final ProjectMapper projectMapper;
    private final WorkspaceMapper workspaceMapper;

    @Override
    public List<SelectableProject> listSelectable() {
        Long uid = CurrentUser.userId();
        if (uid == null) {
            return List.of();
        }
        List<String> boundRepoUrls = gitCredentialBindingMapper.selectDistinctRepoUrlsByOwner(uid);
        if (boundRepoUrls == null || boundRepoUrls.isEmpty()) {
            return List.of();
        }
        Set<String> normalizedBound = new HashSet<>();
        for (String raw : boundRepoUrls) {
            String normalized = RepoUrlNormalizer.normalize(raw);
            if (normalized != null) {
                normalizedBound.add(normalized);
            }
        }
        if (normalizedBound.isEmpty()) {
            return List.of();
        }
        List<Project> liveProjects = projectMapper.selectLive();
        if (liveProjects == null || liveProjects.isEmpty()) {
            return List.of();
        }
        List<SelectableProject> result = new ArrayList<>();
        for (Project project : liveProjects) {
            if (project == null || project.getId() == null || project.getRepoUrl() == null) {
                continue;
            }
            String projectNormalized = RepoUrlNormalizer.normalize(project.getRepoUrl());
            if (projectNormalized == null || !normalizedBound.contains(projectNormalized)) {
                continue;
            }
            result.add(new SelectableProject(project.getId(), project.getName(), project.getRepoUrl(),
                    project.getDefaultBranch(), resolveWorkspaceId(project)));
        }
        return result;
    }

    @Override
    public WorkspaceBindingCheck checkWorkspaceBinding(Long workspaceId) {
        if (workspaceId == null) {
            return new WorkspaceBindingCheck(WorkspaceStatus.WORKSPACE_UNAVAILABLE,
                    null, null, null, null, null);
        }
        Workspace workspace = workspaceMapper.selectById(workspaceId);
        if (workspace == null) {
            return new WorkspaceBindingCheck(WorkspaceStatus.WORKSPACE_UNAVAILABLE,
                    workspaceId, null, null, null, null);
        }
        Long projectId = workspace.getProjectId();
        Project project = projectId == null ? null : projectMapper.selectById(projectId);
        if (project == null) {
            return new WorkspaceBindingCheck(WorkspaceStatus.PROJECT_RETIRED,
                    workspaceId, projectId, null, null, null);
        }
        return new WorkspaceBindingCheck(WorkspaceStatus.USABLE, workspaceId, project.getId(),
                project.getName(), project.getRepoUrl(), project.getDefaultBranch());
    }

    @Override
    public WorkspaceDetails describeWorkspace(Long workspaceId) {
        if (workspaceId == null) {
            return new WorkspaceDetails(WorkspaceStatus.WORKSPACE_UNAVAILABLE,
                    null, null, null, null, null);
        }
        Workspace workspace = workspaceMapper.selectById(workspaceId);
        if (workspace == null) {
            return new WorkspaceDetails(WorkspaceStatus.WORKSPACE_UNAVAILABLE,
                    workspaceId, null, null, null, null);
        }
        Long projectId = workspace.getProjectId();
        Project project = projectId == null ? null : projectMapper.selectById(projectId);
        if (project == null) {
            return new WorkspaceDetails(WorkspaceStatus.PROJECT_RETIRED,
                    workspaceId, projectId, null, null, null);
        }
        String baseBranch = workspace.getBaseBranch();
        if (baseBranch == null || baseBranch.isBlank()) {
            baseBranch = project.getDefaultBranch();
        }
        return new WorkspaceDetails(WorkspaceStatus.USABLE, workspaceId, project.getId(),
                project.getName(), project.getRepoUrl(), baseBranch);
    }

    private Long resolveWorkspaceId(Project project) {
        List<Workspace> workspaces = workspaceMapper.selectLiveByProjectId(project.getId());
        if (workspaces == null || workspaces.isEmpty()) {
            return null;
        }
        for (Workspace workspace : workspaces) {
            if (workspace != null && project.getDefaultBranch() != null
                    && project.getDefaultBranch().equals(workspace.getBaseBranch())) {
                return workspace.getId();
            }
        }
        for (Workspace workspace : workspaces) {
            if (workspace != null && workspace.getId() != null) {
                return workspace.getId();
            }
        }
        return null;
    }
}
