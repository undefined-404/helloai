package com.helloai.core.planner.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.core.agent.service.ProjectCatalogService;
import com.helloai.core.agent.service.ProjectCatalogService.WorkspaceBindingCheck;
import com.helloai.core.agent.service.ProjectCatalogService.WorkspaceStatus;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.mapper.RequirementConversationMapper;
import com.helloai.core.shared.util.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** GT-14-F2：会话绑定工作区四条 fail-close 校验（各自反证 + 成功写点）。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RequirementConversationService.bindWorkspace（GT-14-F2）")
class RequirementConversationServiceBindWorkspaceTest {

    private static final Long OWNER_A = 1001L;
    private static final Long OWNER_B = 2002L;
    private static final Long CONV_ID = 501L;
    private static final Long WORKSPACE_ID = 9001L;

    @Mock
    private RequirementConversationMapper conversationMapper;
    @Mock
    private ProjectCatalogService projectCatalogService;

    private RequirementConversationServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new RequirementConversationServiceImpl(projectCatalogService);
        ReflectionTestUtils.setField(service, "baseMapper", conversationMapper);
        UserContext.set(OWNER_A);
    }

    @AfterEach
    void clearUser() {
        UserContext.clear();
    }

    @Test
    @DisplayName("归属校验反证：owner_id 不是当前用户 ⇒ 拒绝且不写库（createBy 恒 system 不作数）")
    void rejectsNonOwner() {
        RequirementConversation conv = conversation(OWNER_B);
        conv.setCreateBy(String.valueOf(OWNER_A));
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conv);

        assertThatThrownBy(() -> service.bindWorkspace(CONV_ID, WORKSPACE_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权操作该会话");

        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
        verify(projectCatalogService, never()).checkWorkspaceBinding(anyLong());
    }

    @Test
    @DisplayName("workspace 校验反证：workspace 行不存在或已软删 ⇒ 拒绝且不写库")
    void rejectsUnavailableWorkspace() {
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conversation(OWNER_A));
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.WORKSPACE_UNAVAILABLE,
                        WORKSPACE_ID, null, null, null, null));

        assertThatThrownBy(() -> service.bindWorkspace(CONV_ID, WORKSPACE_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("工作区不存在或已下架");

        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
    }

    @Test
    @DisplayName("project 校验反证：所属 project 已下架 ⇒ 400 明确文案且不写库")
    void rejectsRetiredProject() {
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conversation(OWNER_A));
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.PROJECT_RETIRED,
                        WORKSPACE_ID, 11L, null, null, null));

        BizException ex = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> service.bindWorkspace(CONV_ID, WORKSPACE_ID), BizException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getCode()).isEqualTo(400);
        assertThat(ex.getMessage()).isEqualTo("所属项目已下架，请重新选择项目");
        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
    }

    @Test
    @DisplayName("四条校验全过 ⇒ 定点写入 workspace_id（不因 createBy=system 拒绝）")
    void writesWorkspaceIdWhenAllChecksPass() {
        RequirementConversation conv = conversation(OWNER_A);
        conv.setCreateBy("system");
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conv);
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.USABLE,
                        WORKSPACE_ID, 11L, "Alpha", "https://github.com/acme/alpha", "main"));
        when(projectCatalogService.isProjectSelectable(11L)).thenReturn(true);
        when(conversationMapper.updateWorkspaceId(CONV_ID, WORKSPACE_ID)).thenReturn(1);

        service.bindWorkspace(CONV_ID, WORKSPACE_ID);

        verify(conversationMapper).updateWorkspaceId(CONV_ID, WORKSPACE_ID);
    }

    @Test
    @DisplayName("归属准入反证：workspace / project 都在线但项目不在当前用户可选集合 ⇒ 403 且不写库")
    void rejectsProjectOutsideSelectable() {
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conversation(OWNER_A));
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.USABLE,
                        WORKSPACE_ID, 12L, "Beta", "https://github.com/acme/beta", "main"));
        when(projectCatalogService.isProjectSelectable(12L)).thenReturn(false);

        BizException ex = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> service.bindWorkspace(CONV_ID, WORKSPACE_ID), BizException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getCode()).isEqualTo(403);
        assertThat(ex.getMessage()).contains("无权绑定该项目工作区");
        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
    }

    @Test
    @DisplayName("会话不存在 ⇒ 拒绝且不写库")
    void rejectsMissingConversation() {
        when(conversationMapper.selectById(CONV_ID)).thenReturn(null);

        assertThatThrownBy(() -> service.bindWorkspace(CONV_ID, WORKSPACE_ID))
                .isInstanceOf(BizException.class);

        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
    }

    @Test
    @DisplayName("validateWorkspaceBindable(null) ⇒ 400 且不查库（新建路径用非空校验，不得静默通过）")
    void validateNullRejectedWithoutQuery() {
        BizException ex = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> service.validateWorkspaceBindable(null), BizException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getCode()).isEqualTo(400);
        assertThat(ex.getMessage()).isEqualTo("工作区不存在或已下架，请重新选择项目: workspaceId=null");
        verifyNoInteractions(projectCatalogService, conversationMapper);
    }

    @Test
    @DisplayName("validateWorkspaceBindable：USABLE 通过且只读不写库")
    void validateUsablePasses() {
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.USABLE,
                        WORKSPACE_ID, 11L, "Alpha", "https://github.com/acme/alpha", "main"));
        when(projectCatalogService.isProjectSelectable(11L)).thenReturn(true);

        service.validateWorkspaceBindable(WORKSPACE_ID);

        verify(projectCatalogService).checkWorkspaceBinding(WORKSPACE_ID);
        verify(projectCatalogService).isProjectSelectable(11L);
        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
    }

    @Test
    @DisplayName("validateWorkspaceBindable：workspace 不可用 ⇒ 400 且不写库")
    void validateUnavailableRejected() {
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.WORKSPACE_UNAVAILABLE,
                        WORKSPACE_ID, null, null, null, null));

        assertThatThrownBy(() -> service.validateWorkspaceBindable(WORKSPACE_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("工作区不存在或已下架");

        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
    }

    @Test
    @DisplayName("validateWorkspaceBindable：项目下架 ⇒ 400 明确文案且不写库")
    void validateRetiredProjectRejected() {
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.PROJECT_RETIRED,
                        WORKSPACE_ID, 11L, null, null, null));

        BizException ex = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> service.validateWorkspaceBindable(WORKSPACE_ID), BizException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getCode()).isEqualTo(400);
        assertThat(ex.getMessage()).isEqualTo("所属项目已下架，请重新选择项目");
        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
    }

    @Test
    @DisplayName("validateWorkspaceBindable：项目不在用户可选集合 ⇒ 403 且不写库")
    void validateUnselectableProjectRejected() {
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.USABLE,
                        WORKSPACE_ID, 12L, "Beta", "https://github.com/acme/beta", "main"));
        when(projectCatalogService.isProjectSelectable(12L)).thenReturn(false);

        BizException ex = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> service.validateWorkspaceBindable(WORKSPACE_ID), BizException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getCode()).isEqualTo(403);
        assertThat(ex.getMessage()).contains("无权绑定该项目工作区");
        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
    }

    @Test
    @DisplayName("仓库一致性反证：已确认仓库与所选项目仓库不同 ⇒ 400 且不写库")
    void rejectsWorkspaceWithDifferentRepoThanConfirmed() {
        RequirementConversation conv = conversation(OWNER_A);
        conv.setGitIntentDecision("YES");
        conv.setGitRepoUrl("https://gitee.com/undefined_404/trade-cloud");
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conv);
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.USABLE,
                        WORKSPACE_ID, 11L, "sport-test",
                        "https://gitee.com/undefined_404/sport-test", "main"));
        when(projectCatalogService.isProjectSelectable(11L)).thenReturn(true);

        BizException ex = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> service.bindWorkspace(CONV_ID, WORKSPACE_ID), BizException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getCode()).isEqualTo(400);
        assertThat(ex.getMessage()).contains("已确认的仓库不一致");
        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
    }

    @Test
    @DisplayName("仓库一致性正例：地址写法不同但归一化后同仓 ⇒ 允许绑定")
    void allowsWorkspaceWithSameNormalizedRepo() {
        RequirementConversation conv = conversation(OWNER_A);
        conv.setGitIntentDecision("YES");
        conv.setGitRepoUrl("https://gitee.com/undefined_404/trade-cloud.git");
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conv);
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.USABLE,
                        WORKSPACE_ID, 11L, "trade-cloud",
                        "https://gitee.com/undefined_404/trade-cloud", "main"));
        when(projectCatalogService.isProjectSelectable(11L)).thenReturn(true);
        when(conversationMapper.updateWorkspaceId(CONV_ID, WORKSPACE_ID)).thenReturn(1);

        service.bindWorkspace(CONV_ID, WORKSPACE_ID);

        verify(conversationMapper).updateWorkspaceId(CONV_ID, WORKSPACE_ID);
    }

    @Test
    @DisplayName("updateGitGate：确认仓库与已绑定工作区不一致 ⇒ 自动解绑 workspace_id")
    void updateGitGateClearsMismatchedWorkspace() {
        RequirementConversation conv = conversation(OWNER_A);
        conv.setWorkspaceId(WORKSPACE_ID);
        when(conversationMapper.updateGitGate(CONV_ID, "YES",
                "https://gitee.com/undefined_404/trade-cloud", null)).thenReturn(1);
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conv);
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.USABLE,
                        WORKSPACE_ID, 11L, "sport-test",
                        "https://gitee.com/undefined_404/sport-test", "main"));
        when(conversationMapper.updateWorkspaceId(CONV_ID, null)).thenReturn(1);

        int rows = service.updateGitGate(CONV_ID, "YES",
                "https://gitee.com/undefined_404/trade-cloud", null);

        assertThat(rows).isEqualTo(1);
        verify(conversationMapper).updateWorkspaceId(CONV_ID, null);
    }

    @Test
    @DisplayName("updateGitGate：确认仓库与已绑定工作区一致 ⇒ 保留 workspace_id")
    void updateGitGateKeepsMatchingWorkspace() {
        RequirementConversation conv = conversation(OWNER_A);
        conv.setWorkspaceId(WORKSPACE_ID);
        when(conversationMapper.updateGitGate(CONV_ID, "YES",
                "https://gitee.com/undefined_404/trade-cloud", null)).thenReturn(1);
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conv);
        when(projectCatalogService.checkWorkspaceBinding(WORKSPACE_ID))
                .thenReturn(new WorkspaceBindingCheck(WorkspaceStatus.USABLE,
                        WORKSPACE_ID, 11L, "trade-cloud",
                        "https://gitee.com/undefined_404/trade-cloud.git", "main"));

        service.updateGitGate(CONV_ID, "YES",
                "https://gitee.com/undefined_404/trade-cloud", null);

        verify(conversationMapper, never()).updateWorkspaceId(anyLong(), any());
    }

    @Test
    @DisplayName("解绑：bindWorkspace(convId, null) ⇒ 不查 workspace 校验、定点清空 workspace_id")
    void bindNullClearsWorkspaceWithoutValidation() {
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conversation(OWNER_A));
        when(conversationMapper.updateWorkspaceId(CONV_ID, null)).thenReturn(1);

        service.bindWorkspace(CONV_ID, null);

        verify(projectCatalogService, never()).checkWorkspaceBinding(any());
        verify(conversationMapper).updateWorkspaceId(CONV_ID, null);
    }

    @Test
    @DisplayName("解绑归属反证：非 owner 调 bindWorkspace(convId, null) ⇒ 403 且不写库")
    void bindNullStillRequiresOwner() {
        when(conversationMapper.selectById(CONV_ID)).thenReturn(conversation(OWNER_B));

        assertThatThrownBy(() -> service.bindWorkspace(CONV_ID, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权操作该会话");

        verify(conversationMapper, never()).updateWorkspaceId(any(), any());
        verify(projectCatalogService, never()).checkWorkspaceBinding(any());
    }

    private static RequirementConversation conversation(Long ownerId) {
        RequirementConversation conv = new RequirementConversation();
        conv.setId(CONV_ID);
        conv.setOwnerId(ownerId);
        return conv;
    }
}
