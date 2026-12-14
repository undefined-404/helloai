package com.helloai.core.planner.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.helloai.common.base.BizException;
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
        return baseMapper.updateGitGate(conversationId, gitIntentDecision, gitRepoUrl, gitPreflightJson);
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
        int rows = baseMapper.updateWorkspaceId(conversationId, workspaceId);
        if (rows == 0) {
            throw new BizException(400, "会话不存在或已删除: conversationId=" + conversationId);
        }
    }
}
