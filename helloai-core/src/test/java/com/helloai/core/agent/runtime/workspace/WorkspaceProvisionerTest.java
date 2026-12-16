package com.helloai.core.agent.runtime.workspace;

import com.helloai.core.agent.mapper.ProjectMapper;
import com.helloai.core.agent.mapper.WorkspaceMapper;
import com.helloai.core.agent.runtime.git.GitCredentialBindingService;
import com.helloai.core.system.port.TaskWorkspacePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("WorkspaceProvisioner（GT-14 首建 project/workspace）")
class WorkspaceProvisionerTest {

    private static final String REPO = "https://github.com/org/repo";
    private static final String RAW_REPO = "https://GitHub.com/org/repo.git";

    private ProjectMapper projectMapper;
    private WorkspaceMapper workspaceMapper;
    private StubPort port;
    private GitCredentialBindingService credentialService;
    private WorkspaceProvisioner provisioner;

    @BeforeEach
    void setUp() {
        projectMapper = mock(ProjectMapper.class);
        workspaceMapper = mock(WorkspaceMapper.class);
        port = new StubPort();
        credentialService = mock(GitCredentialBindingService.class);
        provisioner = new WorkspaceProvisioner(projectMapper, workspaceMapper, port, credentialService);
    }

    @Test
    @DisplayName("任务已绑定且 workspace 行存在且仓库一致 ⇒ ALREADY_BOUND，零写入")
    void alreadyBoundIsNoop() {
        port.workspaceId = 70L;
        Workspace existing = new Workspace();
        existing.setId(70L);
        existing.setProjectId(66L);
        when(workspaceMapper.selectById(70L)).thenReturn(existing);
        Project boundProject = new Project();
        boundProject.setId(66L);
        boundProject.setRepoUrl(REPO);
        when(projectMapper.selectById(66L)).thenReturn(boundProject);

        WorkspaceProvisioner.Result result = provisioner.ensure(7L, RAW_REPO, "main", 3L);

        assertThat(result.status()).isEqualTo(WorkspaceProvisioner.Status.ALREADY_BOUND);
        assertThat(result.workspaceId()).isEqualTo(70L);
        verify(projectMapper, never()).insertIfAbsent(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    @DisplayName("★已绑定工作区属于别的仓库 ⇒ 不返回 ALREADY_BOUND，改绑到声明仓库的工作区")
    void reboundWhenBoundWorkspaceRepoDiffers() {
        port.workspaceId = 70L;
        Workspace existing = new Workspace();
        existing.setId(70L);
        existing.setProjectId(66L);
        when(workspaceMapper.selectById(70L)).thenReturn(existing);
        Project oldProject = new Project();
        oldProject.setId(66L);
        oldProject.setRepoUrl("https://github.com/org/other");
        when(projectMapper.selectById(66L)).thenReturn(oldProject);
        when(credentialService.findBindingId(any(), any(), any())).thenReturn(55L);
        Project targetProject = new Project();
        targetProject.setId(11L);
        when(projectMapper.selectByRepoUrl(REPO)).thenReturn(null, targetProject);
        Workspace targetWorkspace = new Workspace();
        targetWorkspace.setId(22L);
        when(workspaceMapper.selectByProjectAndBranch(11L, "main")).thenReturn(null, targetWorkspace);

        WorkspaceProvisioner.Result result = provisioner.ensure(7L, RAW_REPO, "main", 3L);

        assertThat(result.status()).isEqualTo(WorkspaceProvisioner.Status.BOUND);
        assertThat(result.workspaceId()).isEqualTo(22L);
        verify(projectMapper).insertIfAbsent(anyLong(), anyString(), eq(REPO), eq("main"), eq(55L));
        verify(workspaceMapper).insertIfAbsent(anyLong(), eq(11L), eq("main"));
        assertThat(port.workspaceId).isEqualTo(22L);
    }

    @Test
    @DisplayName("★未命中凭证绑定 ⇒ REJECTED（fail-close，不建半套 project）")
    void missingCredentialIsRejected() {
        when(credentialService.findBindingId(any(), any(), any())).thenReturn(null);

        WorkspaceProvisioner.Result result = provisioner.ensure(7L, RAW_REPO, "main", 3L);

        assertThat(result.status()).isEqualTo(WorkspaceProvisioner.Status.REJECTED);
        assertThat(result.bound()).isFalse();
        verify(projectMapper, never()).insertIfAbsent(anyLong(), anyString(), anyString(), anyString(), anyLong());
        assertThat(port.workspaceId).isNull();
    }

    @Test
    @DisplayName("地址无法归一化 ⇒ REJECTED")
    void invalidUrlIsRejected() {
        WorkspaceProvisioner.Result result = provisioner.ensure(7L, "not a url", "main", 3L);

        assertThat(result.status()).isEqualTo(WorkspaceProvisioner.Status.REJECTED);
        verify(credentialService, never()).findBindingId(any(), any(), any());
    }

    @Test
    @DisplayName("首建：project upsert → workspace upsert → 回填 task.workspace_id")
    void createsProjectAndWorkspace() {
        when(credentialService.findBindingId(any(), any(), any())).thenReturn(55L);
        Project project = new Project();
        project.setId(11L);
        when(projectMapper.selectByRepoUrl(REPO)).thenReturn(null, project);
        Workspace workspace = new Workspace();
        workspace.setId(22L);
        when(workspaceMapper.selectByProjectAndBranch(11L, "release/1.0"))
                .thenReturn(null, workspace);

        WorkspaceProvisioner.Result result = provisioner.ensure(7L, RAW_REPO, "release/1.0", 3L);

        assertThat(result.status()).isEqualTo(WorkspaceProvisioner.Status.BOUND);
        assertThat(result.workspaceId()).isEqualTo(22L);
        assertThat(result.repoUrl()).isEqualTo(REPO);
        verify(projectMapper).insertIfAbsent(anyLong(), anyString(), eq(REPO), eq("release/1.0"), eq(55L));
        verify(workspaceMapper).insertIfAbsent(anyLong(), eq(11L), eq("release/1.0"));
        assertThat(port.workspaceId).isEqualTo(22L);
    }

    @Test
    @DisplayName("未声明基线分支 ⇒ 回落 main（口径：不静默，但这里只断言落值）")
    void defaultsBaseBranchToMain() {
        when(credentialService.findBindingId(any(), any(), any())).thenReturn(55L);
        Project project = new Project();
        project.setId(11L);
        when(projectMapper.selectByRepoUrl(REPO)).thenReturn(null, project);
        Workspace workspace = new Workspace();
        workspace.setId(22L);
        when(workspaceMapper.selectByProjectAndBranch(11L, "main")).thenReturn(null, workspace);

        WorkspaceProvisioner.Result result = provisioner.ensure(7L, RAW_REPO, "  ", 3L);

        assertThat(result.baseBranch()).isEqualTo("main");
    }

    @Test
    @DisplayName("★并发冲突：insert 0 行后回查为空 ⇒ 抛 ISE（不许静默当成功）")
    void recheckEmptyFailsLoudly() {
        when(credentialService.findBindingId(any(), any(), any())).thenReturn(55L);
        when(projectMapper.selectByRepoUrl(REPO)).thenReturn(null, (Project) null);

        assertThatThrownBy(() -> provisioner.ensure(7L, RAW_REPO, "main", 3L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("project 建档回查为空");
    }

    @Test
    @DisplayName("回填 task.workspace_id 失败 ⇒ REJECTED（调用方不放行派发）")
    void bindFailureIsRejected() {
        when(credentialService.findBindingId(any(), any(), any())).thenReturn(55L);
        Project project = new Project();
        project.setId(11L);
        when(projectMapper.selectByRepoUrl(REPO)).thenReturn(null, project);
        Workspace workspace = new Workspace();
        workspace.setId(22L);
        when(workspaceMapper.selectByProjectAndBranch(11L, "main")).thenReturn(null, workspace);
        port.bindResult = false;

        WorkspaceProvisioner.Result result = provisioner.ensure(7L, RAW_REPO, "main", 3L);

        assertThat(result.status()).isEqualTo(WorkspaceProvisioner.Status.REJECTED);
    }

    private static final class StubPort implements TaskWorkspacePort {

        private Long workspaceId;
        private boolean bindResult = true;

        @Override
        public Long findWorkspaceIdByTaskId(Long taskId) {
            return workspaceId;
        }

        @Override
        public Long findOwnerIdByTaskId(Long taskId) {
            return 1L;
        }

        @Override
        public boolean bindWorkspace(Long taskId, Long workspaceId) {
            if (bindResult) {
                this.workspaceId = workspaceId;
            }
            return bindResult;
        }

        @Override
        public void evictWorkspace(Long workspaceId) {
            if (workspaceId != null && workspaceId.equals(this.workspaceId)) {
                this.workspaceId = null;
            }
        }
    }
}
