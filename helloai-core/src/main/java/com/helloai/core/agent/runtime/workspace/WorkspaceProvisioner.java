package com.helloai.core.agent.runtime.workspace;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.helloai.core.agent.mapper.ProjectMapper;
import com.helloai.core.agent.mapper.WorkspaceMapper;
import com.helloai.core.agent.runtime.git.GitCredentialBindingService;
import com.helloai.core.system.port.TaskWorkspacePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 首个带仓库地址的任务自动建档（`GT-14` §3① / §3⑤）：project upsert → workspace upsert →
 * 回填 {@code task.workspace_id}。
 *
 * <h3>五条入口口径（计划 §3① 钉死）</h3>
 * <ol>
 *   <li><b>入口形态</b>：不新增前端入口；带 {@code repoUrl} 的任务在派发前置首次就位时建档；</li>
 *   <li><b>去重键</b>：{@link RepoUrlNormalizer} 归一化后的 {@code repo_url}；</li>
 *   <li><b>base_branch</b>：取任务声明的 {@code branchName}（预检默认分支经它透传），
 *       解析不出回落 {@code main} 并记 WARN——不静默；</li>
 *   <li><b>凭证</b>：取 V162 命中的绑定行 id；<b>无绑定 fail-close</b>（不建半套 project）；</li>
 *   <li><b>并发</b>：{@code ON CONFLICT … DO NOTHING} + 回查复用；插入 0 行不是错误。</li>
 * </ol>
 *
 * <p><b>本类不做 clone</b>：clone 仍由 {@code GitRepoProvisioner} 在目标目录上执行一次
 * （「建 workspace 时 clone 一次」的时机在派发前置、沙箱建立之前，与卷挂载时序一致）。</p>
 */
@Slf4j
@Service
public class WorkspaceProvisioner {

    /** base_branch 解析不出时的回落值（必须可见：WARN）。 */
    static final String DEFAULT_BASE_BRANCH = "main";

    private final ProjectMapper projectMapper;
    private final WorkspaceMapper workspaceMapper;
    private final TaskWorkspacePort taskWorkspacePort;
    private final GitCredentialBindingService credentialBindingService;

    public WorkspaceProvisioner(ProjectMapper projectMapper, WorkspaceMapper workspaceMapper,
                                TaskWorkspacePort taskWorkspacePort,
                                GitCredentialBindingService credentialBindingService) {
        this.projectMapper = projectMapper;
        this.workspaceMapper = workspaceMapper;
        this.taskWorkspacePort = taskWorkspacePort;
        this.credentialBindingService = credentialBindingService;
    }

    /** 建档结论。 */
    public enum Status {
        /** 本次绑定成功（可能复用了别人先建的行）。 */
        BOUND,
        /** 任务早已绑定且 workspace 行仍有效——零写入。 */
        ALREADY_BOUND,
        /** 前置不满足（无绑定 / 地址非法 / 任务不存在）：调用方必须 fail-close。 */
        REJECTED
    }

    /**
     * 建档结论。
     *
     * @param status     结论
     * @param workspaceId 绑定的 workspace（REJECTED 时为 null）
     * @param repoUrl    归一化后的仓库地址
     * @param baseBranch 实际使用的基线分支
     * @param message    人可读原因
     */
    public record Result(Status status, Long workspaceId, String repoUrl, String baseBranch,
                         String message) {
        public boolean bound() {
            return status != Status.REJECTED;
        }
    }

    /**
     * 确保任务绑定到一个 project workspace（幂等）。
     *
     * @param taskId         任务 ID
     * @param repoUrl        {@code task.context.repoUrl} 原文
     * @param declaredBranch 任务声明的分支（可 null）
     * @param conversationId 来源会话（V162 凭证解析）
     * @return 结论；失败不抛异常（调用方按 {@link Result#bound()} 决定是否放行派发）
     */
    public Result ensure(Long taskId, String repoUrl, String declaredBranch, Long conversationId) {
        if (taskId == null) {
            return reject(repoUrl, null, "缺少 taskId，无法建档");
        }
        Long existing = taskWorkspacePort.findWorkspaceIdByTaskId(taskId);
        String normalized = RepoUrlNormalizer.normalize(repoUrl);
        if (existing != null) {
            Workspace existingWorkspace = workspaceMapper.selectById(existing);
            if (existingWorkspace != null) {
                // 无法归一化（或任务未声明仓库）时沿用既有绑定，不把「无仓库声明」误判成仓库变更。
                if (normalized == null || normalized.equals(workspaceRepoUrl(existingWorkspace))) {
                    return new Result(Status.ALREADY_BOUND, existing, repoUrl, null,
                            "任务已绑定 workspace，跳过建档");
                }
                // 历史脏绑定（如先选 A 项目、后确认 B 仓库）：不能把 ALREADY_BOUND 当正确，
                // 否则错误工作区会被永久继承，后续 clone / 合并 / 拆解上下文全部错位。
                log.warn("任务已绑定的工作区仓库与声明仓库不一致，改绑到匹配工作区: taskId={}, "
                                + "existingWorkspaceId={}, existingRepo={}, declaredRepo={}",
                        taskId, existing, workspaceRepoUrl(existingWorkspace), normalized);
            }
        }
        if (normalized == null) {
            return reject(repoUrl, null, "仓库地址无法归一化: " + repoUrl);
        }
        Long ownerId = taskWorkspacePort.findOwnerIdByTaskId(taskId);
        Long bindingId = credentialBindingService.findBindingId(conversationId, ownerId, repoUrl == null ? null : repoUrl.trim());
        if (bindingId == null && !normalized.equals(repoUrl == null ? null : repoUrl.trim())) {
            bindingId = credentialBindingService.findBindingId(conversationId, ownerId, normalized);
        }
        if (bindingId == null) {
            // fail-close：项目级工作区以用户显式授权的仓库为前提；建出无凭证的 project 只会
            // 让后续 clone 以「认证失败」形态反复重试，归因方向还是错的
            return reject(repoUrl, null, "未命中 V162 Git 凭证绑定（会话/用户默认），"
                    + "项目级工作区要求先绑定该仓库的凭证: " + normalized);
        }
        String baseBranch = resolveBaseBranch(declaredBranch, taskId, normalized);
        Project project = upsertProject(normalized, baseBranch, bindingId);
        Workspace workspace = upsertWorkspace(project.getId(), baseBranch);
        if (!taskWorkspacePort.bindWorkspace(taskId, workspace.getId())) {
            return reject(repoUrl, null, "回填 task.workspace_id 失败（任务不存在或已删除）: taskId=" + taskId);
        }
        log.info("项目工作区已建档: taskId={}, projectId={}, workspaceId={}, repo={}, baseBranch={}",
                taskId, project.getId(), workspace.getId(), normalized, baseBranch);
        return new Result(Status.BOUND, workspace.getId(), normalized, baseBranch, "建档完成");
    }

    /** 工作区所属项目的归一化仓库地址；工作区/项目缺失或地址非法 ⇒ null。 */
    private String workspaceRepoUrl(Workspace workspace) {
        if (workspace == null || workspace.getProjectId() == null) {
            return null;
        }
        Project project = projectMapper.selectById(workspace.getProjectId());
        return project == null ? null : RepoUrlNormalizer.normalize(project.getRepoUrl());
    }

    private Project upsertProject(String normalizedRepoUrl, String baseBranch, Long bindingId) {
        Project project = projectMapper.selectByRepoUrl(normalizedRepoUrl);
        if (project != null) {
            return project;
        }
        projectMapper.insertIfAbsent(IdWorker.getId(), nameOf(normalizedRepoUrl), normalizedRepoUrl,
                baseBranch, bindingId);
        // 回查断言：INSERT … ON CONFLICT DO NOTHING 在竞争时静默插 0 行，只有回查能区分
        Project rechecked = projectMapper.selectByRepoUrl(normalizedRepoUrl);
        if (rechecked == null) {
            throw new IllegalStateException("project 建档回查为空（并发插入后应可见）: " + normalizedRepoUrl);
        }
        return rechecked;
    }

    private Workspace upsertWorkspace(Long projectId, String baseBranch) {
        Workspace workspace = workspaceMapper.selectByProjectAndBranch(projectId, baseBranch);
        if (workspace != null) {
            return workspace;
        }
        workspaceMapper.insertIfAbsent(IdWorker.getId(), projectId, baseBranch);
        Workspace rechecked = workspaceMapper.selectByProjectAndBranch(projectId, baseBranch);
        if (rechecked == null) {
            throw new IllegalStateException("workspace 建档回查为空（并发插入后应可见）: projectId="
                    + projectId + ", baseBranch=" + baseBranch);
        }
        return rechecked;
    }

    private String resolveBaseBranch(String declared, Long taskId, String repoUrl) {
        if (declared != null && !declared.isBlank()) {
            return declared.trim();
        }
        log.warn("任务未声明基线分支，回落 main（GT-14 口径：不静默）: taskId={}, repo={}",
                taskId, repoUrl);
        return DEFAULT_BASE_BRANCH;
    }

    /** project 显示名：仓库路径最后一段（仅用于展示，不参与去重）。 */
    static String nameOf(String normalizedRepoUrl) {
        int slash = normalizedRepoUrl.lastIndexOf('/');
        String name = slash >= 0 ? normalizedRepoUrl.substring(slash + 1) : normalizedRepoUrl;
        return name.isBlank() ? normalizedRepoUrl : name;
    }

    private static Result reject(String repoUrl, Long workspaceId, String message) {
        log.warn("项目工作区未建档（fail-close）: repo={}, reason={}", repoUrl, message);
        return new Result(Status.REJECTED, workspaceId, repoUrl, null, message);
    }
}
