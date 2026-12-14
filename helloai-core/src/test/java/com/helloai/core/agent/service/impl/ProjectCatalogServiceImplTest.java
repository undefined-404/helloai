package com.helloai.core.agent.service.impl;

import com.helloai.core.agent.mapper.GitCredentialBindingMapper;
import com.helloai.core.agent.mapper.ProjectMapper;
import com.helloai.core.agent.mapper.WorkspaceMapper;
import com.helloai.core.agent.runtime.workspace.Project;
import com.helloai.core.agent.runtime.workspace.Workspace;
import com.helloai.core.agent.service.ProjectCatalogService;
import com.helloai.core.agent.service.ProjectCatalogService.WorkspaceStatus;
import com.helloai.core.shared.util.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** GT-14-F2：可选项目目录（用户隔离 / 归一化双向 / 工作区可用性）。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ProjectCatalogService（GT-14-F2 可选项目与可绑定校验）")
class ProjectCatalogServiceImplTest {

    private static final Long USER_A = 1001L;
    private static final Long USER_B = 2002L;

    @Mock
    private GitCredentialBindingMapper gitCredentialBindingMapper;
    @Mock
    private ProjectMapper projectMapper;
    @Mock
    private WorkspaceMapper workspaceMapper;

    @InjectMocks
    private ProjectCatalogServiceImpl service;

    @AfterEach
    void clearUser() {
        UserContext.clear();
    }

    @Test
    @DisplayName("列表按当前用户绑定仓库隔离：A 只看到 A 绑定的仓库，B 只看到 B 的")
    void listSelectableIsolatesByCurrentUser() {
        Project alpha = project(11L, "Alpha", "https://github.com/acme/alpha");
        Project beta = project(12L, "Beta", "https://github.com/acme/beta");
        when(projectMapper.selectLive()).thenReturn(List.of(alpha, beta));
        when(gitCredentialBindingMapper.selectDistinctRepoUrlsByOwner(USER_A))
                .thenReturn(List.of("https://github.com/acme/alpha.git"));
        when(gitCredentialBindingMapper.selectDistinctRepoUrlsByOwner(USER_B))
                .thenReturn(List.of("https://github.com/acme/beta"));

        UserContext.set(USER_A);
        List<ProjectCatalogService.SelectableProject> asA = service.listSelectable();
        assertThat(asA).extracting(ProjectCatalogService.SelectableProject::id).containsExactly(11L);

        UserContext.set(USER_B);
        List<ProjectCatalogService.SelectableProject> asB = service.listSelectable();
        assertThat(asB).extracting(ProjectCatalogService.SelectableProject::id).containsExactly(12L);

        verify(gitCredentialBindingMapper).selectDistinctRepoUrlsByOwner(USER_A);
        verify(gitCredentialBindingMapper).selectDistinctRepoUrlsByOwner(USER_B);
    }

    @Test
    @DisplayName("归一化双向：绑定带 .git ↔ 项目无 .git、绑定无 .git ↔ 项目带 .git 均匹配；未绑定不返回")
    void listSelectableNormalizesBothSides() {
        Project alpha = project(11L, "Alpha", "https://github.com/acme/alpha");
        Project beta = project(12L, "Beta", "https://github.com/acme/beta.git");
        Project gamma = project(13L, "Gamma", "https://github.com/acme/gamma");
        when(gitCredentialBindingMapper.selectDistinctRepoUrlsByOwner(USER_A))
                .thenReturn(List.of("https://github.com/acme/alpha.git", "https://github.com/acme/beta"));
        when(projectMapper.selectLive()).thenReturn(List.of(alpha, beta, gamma));
        Workspace main = workspace(102L, 11L, "main");
        Workspace develop = workspace(101L, 11L, "develop");
        when(workspaceMapper.selectLiveByProjectId(11L)).thenReturn(List.of(develop, main));
        when(workspaceMapper.selectLiveByProjectId(12L)).thenReturn(List.of());

        UserContext.set(USER_A);
        List<ProjectCatalogService.SelectableProject> rows = service.listSelectable();

        assertThat(rows).extracting(ProjectCatalogService.SelectableProject::id).containsExactly(11L, 12L);
        ProjectCatalogService.SelectableProject alphaRow = rows.get(0);
        assertThat(alphaRow.name()).isEqualTo("Alpha");
        assertThat(alphaRow.workspaceId()).as("优先取与默认分支一致的工作区").isEqualTo(102L);
        assertThat(rows.get(1).workspaceId()).as("无在线工作区时返回 null").isNull();
        verify(workspaceMapper, never()).selectLiveByProjectId(13L);
    }

    @Test
    @DisplayName("未登录（uid=null）⇒ 空列表且不查任何表")
    void listSelectableWithoutUserReturnsEmpty() {
        UserContext.clear();

        assertThat(service.listSelectable()).isEmpty();
        verifyNoInteractions(gitCredentialBindingMapper, projectMapper, workspaceMapper);
    }

    @Test
    @DisplayName("绑定校验：workspace 在线且 project 在线 ⇒ USABLE")
    void checkBindingUsable() {
        when(workspaceMapper.selectById(101L)).thenReturn(workspace(101L, 11L, "main"));
        when(projectMapper.selectById(11L)).thenReturn(project(11L, "Alpha", "https://github.com/acme/alpha"));

        ProjectCatalogService.WorkspaceBindingCheck check = service.checkWorkspaceBinding(101L);

        assertThat(check.status()).isEqualTo(WorkspaceStatus.USABLE);
        assertThat(service.isWorkspaceUsable(101L)).isTrue();
    }

    @Test
    @DisplayName("绑定校验：workspace 不存在或已软删（selectById 返回 null）⇒ WORKSPACE_UNAVAILABLE")
    void checkBindingWorkspaceUnavailable() {
        when(workspaceMapper.selectById(999L)).thenReturn(null);

        ProjectCatalogService.WorkspaceBindingCheck check = service.checkWorkspaceBinding(999L);

        assertThat(check.status()).isEqualTo(WorkspaceStatus.WORKSPACE_UNAVAILABLE);
        assertThat(service.isWorkspaceUsable(999L)).isFalse();
        verify(projectMapper, never()).selectById(anyLong());
    }

    @Test
    @DisplayName("绑定校验：workspace 在线但所属 project 已软删 ⇒ PROJECT_RETIRED")
    void checkBindingProjectRetired() {
        when(workspaceMapper.selectById(101L)).thenReturn(workspace(101L, 11L, "main"));
        when(projectMapper.selectById(11L)).thenReturn(null);

        ProjectCatalogService.WorkspaceBindingCheck check = service.checkWorkspaceBinding(101L);

        assertThat(check.status()).isEqualTo(WorkspaceStatus.PROJECT_RETIRED);
        assertThat(service.isWorkspaceUsable(101L)).isFalse();
        assertThat(ProjectCatalogService.PROJECT_RETIRED_MESSAGE).isEqualTo("所属项目已下架，请重新选择项目");
    }

    @Test
    @DisplayName("绑定校验：null workspaceId ⇒ fail-close 为 WORKSPACE_UNAVAILABLE")
    void checkBindingNullWorkspace() {
        assertThat(service.checkWorkspaceBinding(null).status()).isEqualTo(WorkspaceStatus.WORKSPACE_UNAVAILABLE);
        assertThat(service.isWorkspaceUsable(null)).isFalse();
        verifyNoInteractions(workspaceMapper, projectMapper);
    }

    @Test
    @DisplayName("归属准入：只认当前用户可选集合内的 project（他人项目 / null ⇒ false）")
    void isProjectSelectableOnlyForCurrentUser() {
        when(projectMapper.selectLive()).thenReturn(List.of(
                project(11L, "Alpha", "https://github.com/acme/alpha"),
                project(12L, "Beta", "https://github.com/acme/beta")));
        when(gitCredentialBindingMapper.selectDistinctRepoUrlsByOwner(USER_A))
                .thenReturn(List.of("https://github.com/acme/alpha"));
        UserContext.set(USER_A);

        assertThat(service.isProjectSelectable(11L)).isTrue();
        assertThat(service.isProjectSelectable(12L)).isFalse();
        assertThat(service.isProjectSelectable(null)).isFalse();
    }

    @Test
    @DisplayName("describeWorkspace：USABLE 返回项目名/仓库/工作区基线分支")
    void describeWorkspaceUsable() {
        when(workspaceMapper.selectById(101L)).thenReturn(workspace(101L, 11L, "develop"));
        when(projectMapper.selectById(11L)).thenReturn(project(11L, "Alpha", "https://github.com/acme/alpha"));

        ProjectCatalogService.WorkspaceDetails details = service.describeWorkspace(101L);

        assertThat(details.status()).isEqualTo(WorkspaceStatus.USABLE);
        assertThat(details.workspaceId()).isEqualTo(101L);
        assertThat(details.projectId()).isEqualTo(11L);
        assertThat(details.projectName()).isEqualTo("Alpha");
        assertThat(details.repoUrl()).isEqualTo("https://github.com/acme/alpha");
        assertThat(details.baseBranch()).isEqualTo("develop");
    }

    @Test
    @DisplayName("describeWorkspace：workspace.base_branch 空白回落项目默认分支")
    void describeWorkspaceBlankBaseBranchFallsBackToProjectDefault() {
        when(workspaceMapper.selectById(101L)).thenReturn(workspace(101L, 11L, " "));
        when(projectMapper.selectById(11L)).thenReturn(project(11L, "Alpha", "https://github.com/acme/alpha"));

        assertThat(service.describeWorkspace(101L).baseBranch()).isEqualTo("main");
    }

    @Test
    @DisplayName("describeWorkspace：workspace 不存在 / project 已下架 / null id 分别返回对应状态")
    void describeWorkspaceUnavailableStatuses() {
        assertThat(service.describeWorkspace(null).status())
                .isEqualTo(WorkspaceStatus.WORKSPACE_UNAVAILABLE);
        when(workspaceMapper.selectById(999L)).thenReturn(null);
        ProjectCatalogService.WorkspaceDetails missing = service.describeWorkspace(999L);
        assertThat(missing.status()).isEqualTo(WorkspaceStatus.WORKSPACE_UNAVAILABLE);
        assertThat(missing.projectName()).isNull();

        when(workspaceMapper.selectById(101L)).thenReturn(workspace(101L, 11L, "main"));
        when(projectMapper.selectById(11L)).thenReturn(null);
        ProjectCatalogService.WorkspaceDetails retired = service.describeWorkspace(101L);
        assertThat(retired.status()).isEqualTo(WorkspaceStatus.PROJECT_RETIRED);
        assertThat(retired.workspaceId()).isEqualTo(101L);
    }

    private static Project project(Long id, String name, String repoUrl) {
        Project p = new Project();
        p.setId(id);
        p.setName(name);
        p.setRepoUrl(repoUrl);
        p.setDefaultBranch("main");
        return p;
    }

    private static Workspace workspace(Long id, Long projectId, String baseBranch) {
        Workspace w = new Workspace();
        w.setId(id);
        w.setProjectId(projectId);
        w.setBaseBranch(baseBranch);
        return w;
    }
}
