package com.helloai.core.agent.runtime.workspace;

import com.helloai.common.config.WorkspaceSyncProperties;
import com.helloai.core.agent.mapper.WorkspaceMapper;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.agent.runtime.git.WorkspaceRepoGateway;
import com.helloai.core.system.port.TaskWorkspacePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("WorkspaceSyncService（RT-3）")
class WorkspaceSyncServiceTest {

    private static final Long TASK_ID = 7L;
    private static final Long WORKSPACE_ID = 70L;
    private static final String REPO = "https://github.com/acme/repo";

    private WorkspaceProvisioner provisioner;
    private WorkspaceMapper mapper;
    private TaskWorkspacePort port;
    private WorkspaceRepoGateway gateway;
    private WorkspaceSyncProperties properties;
    private WorkspaceSyncService service;

    @BeforeEach
    void setUp() {
        provisioner = mock(WorkspaceProvisioner.class);
        mapper = mock(WorkspaceMapper.class);
        port = mock(TaskWorkspacePort.class);
        gateway = mock(WorkspaceRepoGateway.class);
        properties = new WorkspaceSyncProperties();
        service = new WorkspaceSyncService(provisioner, mapper, port, gateway, properties);
    }

    @Test
    @DisplayName("认领成功 → fetch/FF → READY，写入最近成功 head")
    void syncReady() {
        when(provisioner.ensure(TASK_ID, REPO, "main", 3L))
                .thenReturn(new WorkspaceProvisioner.Result(
                        WorkspaceProvisioner.Status.BOUND, WORKSPACE_ID, REPO, "main", "ok"));
        Workspace workspace = workspace();
        when(mapper.selectById(WORKSPACE_ID)).thenReturn(workspace);
        when(mapper.claimSync(eq(WORKSPACE_ID), any(OffsetDateTime.class), any(OffsetDateTime.class)))
                .thenReturn(1);
        when(gateway.sync(eq(TASK_ID), any(RepoDeclaration.class), eq("main")))
                .thenReturn(new WorkspaceRepoGateway.Result(
                        WorkspaceRepoGateway.Status.SYNCED, "abcdef", null, "ok"));
        when(mapper.markSyncReady(eq(WORKSPACE_ID), eq("abcdef"), any(OffsetDateTime.class)))
                .thenReturn(1);

        WorkspaceSyncService.Result result = service.ensureSynced(
                TASK_ID, new RepoDeclaration(REPO, null, "main", "fresh"), 3L, true);

        assertThat(result.ok()).isTrue();
        assertThat(result.workspaceId()).isEqualTo(WORKSPACE_ID);
        assertThat(result.headSha()).isEqualTo("abcdef");
        verify(mapper).markSyncReady(eq(WORKSPACE_ID), eq("abcdef"), any(OffsetDateTime.class));
    }

    @Test
    @DisplayName("CAS 未认领（另一 syncer 持有）→ BUSY；不执行 git，不写 READY")
    void busyWhenAnotherSyncerHoldsClaim() {
        when(provisioner.ensure(TASK_ID, REPO, "main", 3L))
                .thenReturn(new WorkspaceProvisioner.Result(
                        WorkspaceProvisioner.Status.BOUND, WORKSPACE_ID, REPO, "main", "ok"));
        when(mapper.selectById(WORKSPACE_ID)).thenReturn(workspace());
        when(mapper.claimSync(eq(WORKSPACE_ID), any(OffsetDateTime.class), any(OffsetDateTime.class)))
                .thenReturn(0);

        WorkspaceSyncService.Result result = service.ensureSynced(
                TASK_ID, new RepoDeclaration(REPO, null, "main", "fresh"), 3L, true);

        assertThat(result.status()).isEqualTo(WorkspaceSyncService.Status.BUSY);
        assertThat(result.errorCode()).isEqualTo("SYNC_BUSY");
        verify(gateway, never()).sync(anyLong(), any(), any());
    }

    @Test
    @DisplayName("fetch/FF 失败 → 写 FAILED + 分类码，不返回成功")
    void syncFailureMarksFailed() {
        when(provisioner.ensure(TASK_ID, REPO, "main", 3L))
                .thenReturn(new WorkspaceProvisioner.Result(
                        WorkspaceProvisioner.Status.BOUND, WORKSPACE_ID, REPO, "main", "ok"));
        when(mapper.selectById(WORKSPACE_ID)).thenReturn(workspace());
        when(mapper.claimSync(eq(WORKSPACE_ID), any(OffsetDateTime.class), any(OffsetDateTime.class)))
                .thenReturn(1);
        when(gateway.sync(eq(TASK_ID), any(RepoDeclaration.class), eq("main")))
                .thenReturn(new WorkspaceRepoGateway.Result(
                        WorkspaceRepoGateway.Status.FAILED, null, "DIVERGED", "base 分支分叉"));

        WorkspaceSyncService.Result result = service.ensureSynced(
                TASK_ID, new RepoDeclaration(REPO, null, "main", "fresh"), 3L, true);

        assertThat(result.status()).isEqualTo(WorkspaceSyncService.Status.FAILED);
        assertThat(result.errorCode()).isEqualTo("DIVERGED");
        verify(mapper).markSyncFailed(eq(WORKSPACE_ID), eq("DIVERGED"),
                eq("base 分支分叉"), any(OffsetDateTime.class));
        verify(mapper, never()).markSyncReady(anyLong(), any(), any());
    }

    @Test
    @DisplayName("无 workspaceAuto 且无既有 workspace → WORKSPACE_MISSING，不猜工作区")
    void noWorkspaceAndNoAutoFails() {
        when(port.findWorkspaceIdByTaskId(TASK_ID)).thenReturn(null);

        WorkspaceSyncService.Result result = service.ensureSynced(
                TASK_ID, new RepoDeclaration(REPO, null, "main", "fresh"), 3L, false);

        assertThat(result.status()).isEqualTo(WorkspaceSyncService.Status.FAILED);
        assertThat(result.errorCode()).isEqualTo("WORKSPACE_MISSING");
        verify(provisioner, never()).ensure(anyLong(), any(), any(), any());
        verify(mapper, never()).claimSync(anyLong(), any(), any());
    }

    @Test
    @DisplayName("stale 窗口作为 CAS 参数传入——超时认领可回收")
    void passesStaleWindowToCas() {
        when(provisioner.ensure(TASK_ID, REPO, "main", 3L))
                .thenReturn(new WorkspaceProvisioner.Result(
                        WorkspaceProvisioner.Status.BOUND, WORKSPACE_ID, REPO, "main", "ok"));
        when(mapper.selectById(WORKSPACE_ID)).thenReturn(workspace());
        when(mapper.claimSync(eq(WORKSPACE_ID), any(OffsetDateTime.class), any(OffsetDateTime.class)))
                .thenReturn(0);

        properties.setStaleMinutes(15L);
        service.ensureSynced(TASK_ID, new RepoDeclaration(REPO, null, "main", "fresh"), 3L, true);

        ArgumentCaptor<OffsetDateTime> claimAt = ArgumentCaptor.forClass(OffsetDateTime.class);
        ArgumentCaptor<OffsetDateTime> staleBefore = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(mapper).claimSync(eq(WORKSPACE_ID), claimAt.capture(), staleBefore.capture());
        assertThat(staleBefore.getValue()).isEqualTo(claimAt.getValue().minusMinutes(15));
    }

    private static Workspace workspace() {
        Workspace workspace = new Workspace();
        workspace.setId(WORKSPACE_ID);
        workspace.setProjectId(11L);
        workspace.setBaseBranch("main");
        workspace.setSyncStatus("IDLE");
        return workspace;
    }
}
