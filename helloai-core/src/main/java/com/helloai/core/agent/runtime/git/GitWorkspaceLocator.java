package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.core.agent.runtime.sandbox.WorkspaceLayout;
import com.helloai.core.agent.runtime.sandbox.WorkspaceRef;
import com.helloai.core.system.port.TaskWorkspacePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 任务仓库目录定位（`GT-3` / `GT-14`）。
 *
 * <p><b>两条路径</b>：任务绑定 workspace（V167）后走 {@code {root}/workspace-{W}/repo}；
 * 未绑定（存量任务）回退 {@code {root}/task-{taskId}/repo}。<b>调用点签名不变</b>——
 * 「taskId → workspaceId」通道由 system 域端口 {@link TaskWorkspacePort} 提供
 * （agent → system 为顺向依赖），本类仍是纯路径解析。</p>
 *
 * <p><b>fail-soft 与 fail-close 的方向相反（★刻意）</b>：{@code workspace_id} 有值但
 * {@code workspace-{W}/repo} 不在盘上时，<b>回退旧路径并 WARN</b>，不抛异常、不自动重 clone。
 * git 交付闸门（三 sha）必须 fail-close，因为「验错东西」比「没验」更危险；这里恰恰相反——
 * workspace 目录被误删 / 卷没挂上时，存量任务仍应能按其旧目录继续跑，把「存量任务跑不动」
 * 升级成发布事故才是真正的损失。</p>
 *
 * <p><b>三个失败原因的区分留给调用方</b>：本类只回答「能不能定位到目录」，返回 {@code null}
 * 时具体是「git 没开」「没配工作区根」还是「没绑 taskId」，由调用方按自己的上下文说清。</p>
 *
 * <p><b>不做存在性校验（无 workspace 时）</b>：目录可能还没 clone。返回一个尚不存在的路径是
 * 正确行为（调用方据此报「clone 尚未执行」），在这里判存在会让「先定位、后 clone」的调用顺序失效。
 * 绑定 workspace 的路径才判存在，且判失败只回退、不报错（见上）。</p>
 */
@Slf4j
@Component
public class GitWorkspaceLocator {

    private final GitProperties gitProperties;
    private final OpenSandboxProperties sandboxProperties;
    private final TaskWorkspacePort taskWorkspacePort;

    @Autowired
    public GitWorkspaceLocator(GitProperties gitProperties, OpenSandboxProperties sandboxProperties,
                               TaskWorkspacePort taskWorkspacePort) {
        this.gitProperties = gitProperties;
        this.sandboxProperties = sandboxProperties;
        this.taskWorkspacePort = taskWorkspacePort;
    }

    /** 测试 / 无 DB 场景：无 workspace 通道，一律走旧路径（等价改造前行为）。 */
    GitWorkspaceLocator(GitProperties gitProperties, OpenSandboxProperties sandboxProperties) {
        this(gitProperties, sandboxProperties, null);
    }

    /**
     * 任务仓库的宿主目录（读路径：双路径 + fail-soft 回退）。
     *
     * @param taskId 任务 ID（null ⇒ 无法定位）
     * @return 目录路径；git 未启用 / 未配工作区根 / taskId 为空 ⇒ {@code null}
     */
    public Path repoDir(Long taskId) {
        if (taskId == null || !gitProperties.isEnabled()) {
            return null;
        }
        String root = workspaceRoot();
        if (root == null || root.isBlank()) {
            return null;
        }
        Long workspaceId = workspaceIdOf(taskId);
        if (workspaceId != null) {
            Path workspaceRepo = Path.of(WorkspaceLayout.repoDir(root,
                    WorkspaceRef.workspace(workspaceId, null)));
            if (Files.isDirectory(workspaceRepo.resolve(".git"))) {
                return workspaceRepo;
            }
            log.warn("任务已绑定 workspace 但仓库目录不在盘上，回退旧路径（不自动重 clone）"
                            + ": taskId={}, workspaceId={}, missing={}",
                    taskId, workspaceId, workspaceRepo);
        }
        return Path.of(WorkspaceLayout.repoDir(root, WorkspaceRef.task(taskId, null)));
    }

    /**
     * 按绑定关系定位仓库目录（<b>写路径 / 首次 clone 用</b>，不判存在）。
     *
     * <p>为什么不能复用 {@link #repoDir}：首次 clone 前目录必然不存在，带存在性判定的
     * 读路径会把它回退到旧路径，于是 clone 落点与后续读取点分叉——症状是「clone 成功、
     * 审计说仓库没就位」。</p>
     */
    public Path boundRepoDir(Long taskId) {
        if (taskId == null || !gitProperties.isEnabled()) {
            return null;
        }
        String root = workspaceRoot();
        if (root == null || root.isBlank()) {
            return null;
        }
        Long workspaceId = workspaceIdOf(taskId);
        return Path.of(workspaceId != null
                ? WorkspaceLayout.repoDir(root, WorkspaceRef.workspace(workspaceId, null))
                : WorkspaceLayout.repoDir(root, WorkspaceRef.task(taskId, null)));
    }

    /**
     * 某个子任务执行方的<b>独立 clone</b> 目录（`GT-8` 丙形态）。
     *
     * <p>绑定 workspace 时为 {@code {root}/workspace-{W}/exec/s{subTaskId}/repo}；
     * 容器内路径仍是 {@code /workspace/exec/s{subTaskId}/repo}（挂载根换成 workspace 目录，
     * 叶名不变，故派发载荷与提示词零改动）。未绑定回退旧路径。</p>
     *
     * <p><b>为什么 {@code subTaskId == null} 返回 {@code null} 而不是回落平台仓</b>：
     * 回落的症状是「本该隔离的写入悄悄落回共享仓」——不报错，只让缺陷偶发。宁可 fail-close。</p>
     */
    public Path execRepoDir(Long taskId, Long subTaskId) {
        if (taskId == null || subTaskId == null || !gitProperties.isEnabled()) {
            return null;
        }
        String root = workspaceRoot();
        if (root == null || root.isBlank()) {
            return null;
        }
        Long workspaceId = workspaceIdOf(taskId);
        if (workspaceId != null) {
            Path workspaceRepo = Path.of(WorkspaceLayout.repoDir(root,
                    WorkspaceRef.workspace(workspaceId, null)));
            if (Files.isDirectory(workspaceRepo.resolve(".git"))) {
                return Path.of(WorkspaceLayout.execRepoDir(root,
                        WorkspaceRef.workspace(workspaceId, subTaskId), subTaskId));
            }
            log.warn("任务已绑定 workspace 但平台仓不在盘上，执行方目录回退旧路径: taskId={}, "
                    + "workspaceId={}, missing={}", taskId, workspaceId, workspaceRepo);
        }
        return Path.of(WorkspaceLayout.execRepoDir(root,
                WorkspaceRef.task(taskId, subTaskId), subTaskId));
    }

    /**
     * 按绑定关系定位执行方 clone 目录（写路径：不判平台仓是否存在）。
     */
    public Path boundExecRepoDir(Long taskId, Long subTaskId) {
        if (taskId == null || subTaskId == null || !gitProperties.isEnabled()) {
            return null;
        }
        String root = workspaceRoot();
        if (root == null || root.isBlank()) {
            return null;
        }
        Long workspaceId = workspaceIdOf(taskId);
        return Path.of(workspaceId != null
                ? WorkspaceLayout.execRepoDir(root, WorkspaceRef.workspace(workspaceId, subTaskId), subTaskId)
                : WorkspaceLayout.execRepoDir(root, WorkspaceRef.task(taskId, subTaskId), subTaskId));
    }

    /**
     * 按绑定关系定位候选集成目录（写路径 / 首次 clone 用：不判平台仓是否存在）。
     */
    public Path boundIntegrationRepoDir(Long taskId) {
        if (taskId == null || !gitProperties.isEnabled()) {
            return null;
        }
        String root = workspaceRoot();
        if (root == null || root.isBlank()) {
            return null;
        }
        Long workspaceId = workspaceIdOf(taskId);
        return Path.of(workspaceId != null
                ? WorkspaceLayout.integrationRepoDir(root, WorkspaceRef.workspace(workspaceId, null))
                : WorkspaceLayout.integrationRepoDir(root, WorkspaceRef.task(taskId, null)));
    }

    /** 工作区根当前值（空白视为未配）；供调用方拼「哪种原因」的说明。 */
    public String workspaceRoot() {
        OpenSandboxProperties.Volume volume = sandboxProperties.getVolume();
        return volume == null ? null : volume.getWorkspaceRoot();
    }

    /**
     * 指定 workspace 的云端仓库目录（按绑定路径拼法，不判存在）；未配置工作区根 ⇒ {@code null}。
     */
    public Path workspaceRepoPath(Long workspaceId) {
        if (workspaceId == null) {
            return null;
        }
        String root = workspaceRoot();
        if (root == null || root.isBlank()) {
            return null;
        }
        return Path.of(WorkspaceLayout.repoDir(root, WorkspaceRef.workspace(workspaceId, null)));
    }

    private Long workspaceIdOf(Long taskId) {
        if (taskWorkspacePort == null) {
            return null;
        }
        try {
            return taskWorkspacePort.findWorkspaceIdByTaskId(taskId);
        } catch (RuntimeException e) {
            // 纯定位器不得因一次查询失败让整条 git 链不可用：回退旧路径并留痕
            log.warn("查询 task.workspace_id 失败，按未绑定处理: taskId={}, err={}", taskId, e.getMessage());
            return null;
        }
    }
}
