package com.helloai.core.task.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.common.config.GitProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.runtime.git.GitDispatchPayload;
import com.helloai.core.agent.runtime.git.GitRepoConfigStore;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.agent.runtime.git.GitCredentialBindingService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.service.AgentGitCredentialService;
import com.helloai.core.task.service.SubTaskService;
import com.helloai.core.task.service.TaskTimelineService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * 外部 CLI Agent 的 Git 凭证签发实现（`GT-7③`）。
 *
 * <h2>四道准入（顺序不可换）</h2>
 * <ol>
 *   <li><b>执行者本人</b>：{@code assignedAgentId} 必须等于认证 agentId——否则任一外部 agent
 *       都能拿别的子任务的仓库凭证；</li>
 *   <li><b>CLI_CLIENT</b>：内部 LLM 在沙箱内不跑 git，对远端凭证零需求；对它签发只会扩大泄露面；</li>
 *   <li><b>派发载荷完整</b>：repoUrl / branchName 必须来自平台写入的
 *       {@code sub_task.context.gitDispatch}，<b>不接受请求体自报</b>——否则等于开放任意仓库的凭证；</li>
 *   <li><b>白名单 + 已配置凭证</b>：与平台出站通道同一判据（{@link GitRepoConfigStore#isAllowed} /
 *       {@link GitRepoConfigStore#resolveCredential}），不另写一套。</li>
 * </ol>
 *
 * <h2>令牌不落库</h2>
 * <p>本服务只把明文放在返回值里，响应层负责 {@code Cache-Control: no-store}；审计事件只记
 * repoUrl / branchName / expiresAt，不记令牌与用户名。令牌的来源仍是系统设置页的
 * {@code enc:} 密文，轮换 / 清除也从那里做。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentGitCredentialServiceImpl implements AgentGitCredentialService {

    private final SubTaskService subTaskService;
    private final AgentService agentService;
    private final GitRepoConfigStore gitRepoConfigStore;
    private final GitCredentialBindingService gitCredentialBindingService;
    private final TaskService taskService;
    private final GitProperties gitProperties;
    private final TaskTimelineService taskTimelineService;

    @Override
    public IssuedCredential issue(Long agentId, Long subTaskId) {
        if (agentId == null || subTaskId == null) {
            throw new BizException(400, "agentId / subTaskId 不能为空");
        }
        SubTaskView subTask = subTaskService.getView(subTaskId);
        if (subTask == null) {
            throw new BizException(400, "子任务不存在: " + subTaskId);
        }
        if (!agentId.equals(subTask.assignedAgentId())) {
            throw new BizException(403, "该子任务不属于当前 Agent（assignedAgentId="
                    + subTask.assignedAgentId() + "），拒绝签发 Git 凭证");
        }
        AgentProfileSnapshot profile = agentService.getProfileById(agentId);
        if (profile == null || profile.accessType() != AgentAccessType.CLI_CLIENT) {
            throw new BizException(400, "仅外部 CLI Agent（CLI_CLIENT）需要平台签发 Git 凭证；"
                    + "内部 LLM 在沙箱内不执行 git");
        }
        GitDispatchPayload payload = GitDispatchPayload.from(
                subTask.context() == null ? null : subTask.context().get(GitDispatchPayload.KEY));
        if (payload == null || !payload.complete()) {
            throw new BizException(400, "子任务尚未完成 git 派发（context.gitDispatch 缺失或残缺），"
                    + "无可签发的仓库 / 分支");
        }
        // G-060：优先用会话绑定的用户自带凭据（工作台转任务时提供），未命中才回落平台设置页
        Long conversationId = conversationIdOf(subTask.taskId());
        GitCredentialBindingService.Bound bound =
                gitCredentialBindingService.resolve(conversationId, null, payload.repoUrl());
        GitRepoConfigStore.Credential credential;
        if (bound != null) {
            credential = new GitRepoConfigStore.Credential(bound.username(), bound.token());
        } else {
            if (!gitRepoConfigStore.isAllowed(payload.repoUrl())) {
                throw new BizException(403, "仓库不在白名单（系统设置页 git.allowed.repositories）: "
                        + payload.repoUrl());
            }
            credential = gitRepoConfigStore.resolveCredential(payload.repoUrl());
            if (credential == null) {
                throw new BizException(400, "该仓库既没有会话级凭证，平台也未配置（系统设置页 / "
                        + "PUT /api/admin/config/gitCredential），无法签发");
            }
        }
        OffsetDateTime expiresAt = OffsetDateTime.now()
                .plusMinutes(Math.max(1, gitProperties.getCredentialTtlMinutes()));
        recordIssued(subTask, agentId, payload, expiresAt);
        log.info("Git 凭证已签发: agentId={}, subTaskId={}, repo={}, branch={}, expiresAt={}",
                agentId, subTaskId, payload.repoUrl(), payload.branchName(), expiresAt);
        return new IssuedCredential(payload.repoUrl(), payload.branchName(),
                credential.username(), credential.token(), expiresAt);
    }

    /** 任务上下文里的来源会话 id（G-060：会话级凭证按它解析）。 */
    private Long conversationIdOf(Long taskId) {
        if (taskId == null) {
            return null;
        }
        try {
            var task = taskService.getView(taskId);
            Object raw = task == null || task.context() == null ? null : task.context().get("conversationId");
            if (raw instanceof Number number) {
                return number.longValue();
            }
            return raw == null ? null : Long.valueOf(String.valueOf(raw));
        } catch (Exception e) {
            log.warn("读取任务来源会话失败（按无会话凭证处理）: taskId={}, err={}", taskId, e.getMessage());
            return null;
        }
    }

    /** 审计只记「谁、对哪个子任务、哪个仓库 / 分支、何时过期」；令牌与用户名不进事件。 */
    private void recordIssued(SubTaskView subTask, Long agentId,
                              GitDispatchPayload payload, OffsetDateTime expiresAt) {
        try {
            Map<String, Object> extra = new HashMap<>();
            extra.put("agentId", agentId);
            extra.put("subTaskId", subTask.id());
            extra.put("repoUrl", payload.repoUrl());
            extra.put("branchName", payload.branchName());
            extra.put("expiresAt", expiresAt.toString());
            taskTimelineService.recordEvent(subTask.taskId(), subTask.id(),
                    TimelineEventCode.GIT_CREDENTIAL_ISSUED.code(), AgentRole.EXECUTOR, agentId, extra);
        } catch (Exception e) {
            // 审计失败不阻断签发：凭证本身已可用，丢一条事件比让 agent 卡住更可接受
            log.warn("Git 凭证签发审计写入失败（不阻断签发）: subTaskId={}, err={}",
                    subTask.id(), e.getMessage());
        }
    }
}