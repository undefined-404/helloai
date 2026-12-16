package com.helloai.core.planner.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.helloai.common.base.BizException;
import com.helloai.core.agent.runtime.workspace.RepoUrlNormalizer;
import com.helloai.core.agent.service.ProjectCatalogService;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.mapper.RequirementConversationMapper;
import com.helloai.core.planner.service.RequirementClarifyService;
import com.helloai.core.planner.service.RequirementConversationService;
import com.helloai.core.shared.util.CurrentUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * 需求澄清会话薄 CRUD 服务实现。
 *
 * <p>业务编排（LLM 调用、终稿建任务）统一收口在
 * {@link com.helloai.core.planner.service.RequirementClarifyService}，本实现只提供数据访问。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RequirementConversationServiceImpl
        extends ServiceImpl<RequirementConversationMapper, RequirementConversation>
        implements RequirementConversationService {

    private final ProjectCatalogService projectCatalogService;

    @Override
    public RequirementConversation findActiveBySourceSubTask(Long sourceSubTaskId) {
        if (sourceSubTaskId == null) {
            return null;
        }
        return lambdaQuery()
                .eq(RequirementConversation::getSourceSubTaskId, sourceSubTaskId)
                .eq(RequirementConversation::getStatus, RequirementClarifyService.STATUS_ACTIVE)
                .orderByDesc(RequirementConversation::getId)
                .last("LIMIT 1")
                .one();
    }

    @Override
    public RequirementConversation findActiveBySourceDraft(Long parentTaskId, String draftCode) {
        if (parentTaskId == null || draftCode == null || draftCode.isBlank()) {
            return null;
        }
        return lambdaQuery()
                .eq(RequirementConversation::getTaskId, parentTaskId)
                .eq(RequirementConversation::getSourceDraftCode, draftCode)
                .eq(RequirementConversation::getStatus, RequirementClarifyService.STATUS_ACTIVE)
                .orderByDesc(RequirementConversation::getId)
                .last("LIMIT 1")
                .one();
    }

    @Override
    public boolean abandonByDerivedTask(Long derivedTaskId) {
        if (derivedTaskId == null) {
            return false;
        }
        return lambdaUpdate()
                .eq(RequirementConversation::getDerivedTaskId, derivedTaskId)
                .eq(RequirementConversation::getStatus, RequirementClarifyService.STATUS_FINALIZED)
                .set(RequirementConversation::getStatus, RequirementClarifyService.STATUS_ABANDONED)
                .update();
    }

    @Override
    public int updateGitGate(Long conversationId, String gitIntentDecision,
                             String gitRepoUrl, String gitPreflightJson) {
        int rows = baseMapper.updateGitGate(conversationId, gitIntentDecision, gitRepoUrl, gitPreflightJson);
        if (rows > 0 && "YES".equalsIgnoreCase(gitIntentDecision)
                && gitRepoUrl != null && !gitRepoUrl.isBlank()) {
            // 仓库一旦确认，会话绑定的工作区必须属于同一个仓库：否则任务会继承错误 workspace，
            // 确认草案时 WorkspaceProvisioner 看到「已绑定」直接跳过，仓库上下文永远错位。
            clearWorkspaceIfRepoMismatch(conversationId, gitRepoUrl);
        }
        return rows;
    }

    /**
     * 已确认仓库与会话当前绑定的工作区不属于同一仓库时清空 {@code workspace_id}。
     *
     * <p>只清「能确定仓库不同」的情形（双方归一化后都非空且不相等）；
     * workspace 行或 project 缺失保持原样，让后续按「已下架」fail-close 暴露，
     * 不把数据损坏掩盖成「未选择项目」。清空后由终稿建任务 / 确认草案走自动建档按新仓库重建。</p>
     */
    private void clearWorkspaceIfRepoMismatch(Long conversationId, String gitRepoUrl) {
        RequirementConversation conversation = getById(conversationId);
        if (conversation == null || conversation.getWorkspaceId() == null) {
            return;
        }
        String expected = RepoUrlNormalizer.normalize(gitRepoUrl);
        if (expected == null) {
            return;
        }
        ProjectCatalogService.WorkspaceBindingCheck check =
                projectCatalogService.checkWorkspaceBinding(conversation.getWorkspaceId());
        String actual = check == null ? null : RepoUrlNormalizer.normalize(check.repoUrl());
        if (actual == null || expected.equals(actual)) {
            return;
        }
        int cleared = baseMapper.updateWorkspaceId(conversationId, null);
        if (cleared > 0) {
            log.warn("会话已确认的仓库与绑定工作区不一致，已解绑工作区: conversationId={}, workspaceId={}, "
                            + "workspaceRepo={}, gitRepo={}",
                    conversationId, conversation.getWorkspaceId(), actual, expected);
        }
    }

    @Override
    public void validateWorkspaceBindable(Long workspaceId) {
        if (workspaceId == null) {
            throw new BizException(400, "工作区不存在或已下架，请重新选择项目: workspaceId=null");
        }
        ProjectCatalogService.WorkspaceBindingCheck check =
                projectCatalogService.checkWorkspaceBinding(workspaceId);
        if (check == null || check.status() == ProjectCatalogService.WorkspaceStatus.WORKSPACE_UNAVAILABLE) {
            throw new BizException(400, "工作区不存在或已下架，请重新选择项目: workspaceId=" + workspaceId);
        }
        if (check.status() == ProjectCatalogService.WorkspaceStatus.PROJECT_RETIRED) {
            throw new BizException(400, ProjectCatalogService.PROJECT_RETIRED_MESSAGE);
        }
        if (check.status() != ProjectCatalogService.WorkspaceStatus.USABLE) {
            throw new BizException(400, "工作区不可用，请重新选择项目: workspaceId=" + workspaceId);
        }
        // 归属准入：workspace/project「在线」不等于「当前用户有权用」。列表侧按用户 Git 绑定仓库
        // 过滤，写点若不按同一集合复核，拿到他人 workspaceId 即可把会话挂到别人项目的检出上，
        // 终稿建任务后 Agent 就在该仓库里执行（能读他人代码）。fail-close 且不写库。
        if (!projectCatalogService.isProjectSelectable(check.projectId())) {
            throw new BizException(403, "无权绑定该项目工作区: projectId=" + check.projectId());
        }
    }

    @Override
    public void bindWorkspace(Long conversationId, Long workspaceId) {
        Long uid = CurrentUser.userId();
        if (uid == null) {
            throw new BizException(403, "未登录，无法绑定项目");
        }
        RequirementConversation conversation = conversationId == null ? null : getById(conversationId);
        if (conversation == null || !Objects.equals(conversation.getOwnerId(), uid)) {
            throw new BizException(403, "无权操作该会话: conversationId=" + conversationId);
        }
        // null = 解除绑定（清空 workspace_id）：不校验 workspace（它已无用），只走归属校验。
        // 注意 validateWorkspaceBindable(null) 仍抛 400，新建会话路径用它保证「非空才校验」。
        if (workspaceId != null) {
            validateWorkspaceBindable(workspaceId);
            assertRepoMatchesConfirmed(conversation, workspaceId);
        }
        int rows = baseMapper.updateWorkspaceId(conversationId, workspaceId);
        if (rows == 0) {
            throw new BizException(400, "会话不存在或已删除: conversationId=" + conversationId);
        }
    }

    /**
     * 会话已确认「修改仓库代码」且仓库地址非空时，所选项目必须与已确认仓库一致。
     *
     * <p>否则与 {@link #updateGitGate} 的自动解绑口子反向：用户刚被清掉错误绑定，又手动选回
     * 另一个仓库的项目，任务仍会带着错误 workspace 进入拆解与派发。fail-close 且不写库。</p>
     */
    private void assertRepoMatchesConfirmed(RequirementConversation conversation, Long workspaceId) {
        if (conversation == null
                || !"YES".equalsIgnoreCase(conversation.getGitIntentDecision())
                || conversation.getGitRepoUrl() == null
                || conversation.getGitRepoUrl().isBlank()) {
            return;
        }
        String expected = RepoUrlNormalizer.normalize(conversation.getGitRepoUrl());
        if (expected == null) {
            return;
        }
        ProjectCatalogService.WorkspaceBindingCheck check =
                projectCatalogService.checkWorkspaceBinding(workspaceId);
        String actual = check == null ? null : RepoUrlNormalizer.normalize(check.repoUrl());
        if (actual != null && !expected.equals(actual)) {
            throw new BizException(400, "所选项目与已确认的仓库不一致，请选择对应仓库的项目或重新确认仓库: "
                    + "workspaceId=" + workspaceId + ", 已确认仓库=" + expected + ", 所选项目仓库=" + actual);
        }
    }
}
