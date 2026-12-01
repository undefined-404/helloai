package com.helloai.core.task.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.common.config.GitProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.runtime.git.GitDispatchPayload;
import com.helloai.core.agent.runtime.git.GitRepoConfigStore;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.service.AgentGitCredentialService;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskTimelineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 外部 CLI Agent 的 Git 凭证签发单测（`GT-7③`）。
 *
 * <p>核心是四道准入：不是本人执行者、不是 CLI_CLIENT、载荷不完整、白名单外 / 无凭证，
 * 任一不满足都必须拒绝，且拒绝原因可读。成功路径只断言「返回了仓库 / 分支 / 令牌 / 过期时刻」，
 * 不把令牌写进任何断言消息。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("外部 agent Git 凭证签发（GT-7③）")
class AgentGitCredentialServiceImplTest {

    private static final Long AGENT_ID = 5L;
    private static final Long SUB_TASK_ID = 22L;
    private static final Long TASK_ID = 10L;
    private static final String REPO = "https://gitee.com/acme/repo";
    private static final String BRANCH = "helloai/t10-s22-a1";

    @Mock
    private SubTaskService subTaskService;
    @Mock
    private AgentService agentService;
    @Mock
    private GitRepoConfigStore gitRepoConfigStore;
    @Mock
    private TaskTimelineService taskTimelineService;
    @Mock
    private com.helloai.core.agent.runtime.git.GitCredentialBindingService gitCredentialBindingService;
    @Mock
    private com.helloai.core.task.service.TaskService taskService;

    private GitProperties gitProperties;
    private AgentGitCredentialServiceImpl service;

    @BeforeEach
    void setUp() {
        gitProperties = new GitProperties();
        service = new AgentGitCredentialServiceImpl(subTaskService, agentService,
                gitRepoConfigStore, gitCredentialBindingService, taskService,
                gitProperties, taskTimelineService);
    }

    @Test
    @DisplayName("本人执行 + CLI_CLIENT + 载荷完整 + 白名单有凭证 ⇒ 签发")
    void issuesCredentialForEligibleAgent() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID, dispatchMap()));
        when(agentService.getProfileById(AGENT_ID)).thenReturn(profile(AgentAccessType.CLI_CLIENT));
        when(gitRepoConfigStore.isAllowed(REPO)).thenReturn(true);
        when(gitRepoConfigStore.resolveCredential(REPO))
                .thenReturn(new GitRepoConfigStore.Credential("acme", "tok-123"));

        AgentGitCredentialService.IssuedCredential issued = service.issue(AGENT_ID, SUB_TASK_ID);

        assertThat(issued.repoUrl()).isEqualTo(REPO);
        assertThat(issued.branchName()).isEqualTo(BRANCH);
        assertThat(issued.username()).isEqualTo("acme");
        assertThat(issued.token()).isEqualTo("tok-123");
        assertThat(issued.expiresAt()).isAfter(OffsetDateTime.now());
        verify(taskTimelineService).recordEvent(eq(TASK_ID), eq(SUB_TASK_ID),
                eq("git_credential_issued"), any(), eq(AGENT_ID), any());
    }

    @Test
    @DisplayName("不是本人执行 ⇒ 拒绝（任一 agent 不得拿别人的仓库凭证）")
    void rejectsNonAssignee() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask(6L, dispatchMap()));

        assertThatThrownBy(() -> service.issue(AGENT_ID, SUB_TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不属于当前 Agent");
        verify(gitRepoConfigStore, never()).resolveCredential(any());
    }

    @Test
    @DisplayName("内部 LLM ⇒ 拒绝（沙箱内不跑 git，无需远端凭证）")
    void rejectsInternalLlm() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID, dispatchMap()));
        when(agentService.getProfileById(AGENT_ID)).thenReturn(profile(AgentAccessType.API_KEY_LLM));

        assertThatThrownBy(() -> service.issue(AGENT_ID, SUB_TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("CLI_CLIENT");
    }

    @Test
    @DisplayName("gitDispatch 缺失 ⇒ 拒绝（不接受请求体自报仓库）")
    void rejectsMissingDispatch() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID, Map.of()));
        when(agentService.getProfileById(AGENT_ID)).thenReturn(profile(AgentAccessType.CLI_CLIENT));

        assertThatThrownBy(() -> service.issue(AGENT_ID, SUB_TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("gitDispatch");
    }

    @Test
    @DisplayName("白名单外仓库 ⇒ 拒绝")
    void rejectsRepoOutsideAllowlist() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID, dispatchMap()));
        when(agentService.getProfileById(AGENT_ID)).thenReturn(profile(AgentAccessType.CLI_CLIENT));
        when(gitRepoConfigStore.isAllowed(REPO)).thenReturn(false);

        assertThatThrownBy(() -> service.issue(AGENT_ID, SUB_TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("白名单");
    }

    @Test
    @DisplayName("平台未配置凭证 ⇒ 拒绝并给出配置入口")
    void rejectsWhenNoCredentialConfigured() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID, dispatchMap()));
        when(agentService.getProfileById(AGENT_ID)).thenReturn(profile(AgentAccessType.CLI_CLIENT));
        when(gitRepoConfigStore.isAllowed(REPO)).thenReturn(true);
        when(gitRepoConfigStore.resolveCredential(REPO)).thenReturn(null);

        assertThatThrownBy(() -> service.issue(AGENT_ID, SUB_TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("gitCredential");
    }

    @Test
    @DisplayName("审计写入失败不阻断签发")
    void auditFailureDoesNotBlockIssue() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID, dispatchMap()));
        when(agentService.getProfileById(AGENT_ID)).thenReturn(profile(AgentAccessType.CLI_CLIENT));
        when(gitRepoConfigStore.isAllowed(REPO)).thenReturn(true);
        when(gitRepoConfigStore.resolveCredential(REPO))
                .thenReturn(new GitRepoConfigStore.Credential("acme", "tok-123"));
        doThrow(new IllegalStateException("timeline down"))
                .when(taskTimelineService).recordEvent(any(), any(), any(), any(), any(), any());

        AgentGitCredentialService.IssuedCredential issued = service.issue(AGENT_ID, SUB_TASK_ID);

        assertThat(issued.token()).isEqualTo("tok-123");
    }

    private static SubTaskView subTask(Long assignedAgentId, Map<String, Object> context) {
        return new SubTaskView(SUB_TASK_ID, TASK_ID, SubTaskStatus.REVIEW, assignedAgentId, 0,
                "写接口文档", "整理 REST 接口清单", "接口文档", "覆盖全部端点", null,
                context, List.of());
    }

    private static Map<String, Object> dispatchMap() {
        return Map.of(GitDispatchPayload.KEY, Map.of(
                "repoUrl", REPO,
                "baseSha", "abc123",
                "branchName", BRANCH,
                "startFrom", "fresh"));
    }

    private static AgentProfileSnapshot profile(AgentAccessType accessType) {
        return AgentProfileSnapshot.builder()
                .id(AGENT_ID)
                .accessType(accessType)
                .build();
    }
}