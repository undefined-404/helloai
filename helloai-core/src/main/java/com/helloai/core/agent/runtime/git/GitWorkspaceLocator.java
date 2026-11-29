package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.core.agent.runtime.sandbox.WorkspaceLayout;
import com.helloai.core.agent.runtime.sandbox.WorkspaceRef;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/**
 * 任务仓库目录定位（`GT-3`）：{@code {workspace-root}/task-{taskId}/repo}。
 *
 * <p><b>为什么单独成一个 Bean</b>：这条解析有<b>两个</b>消费方——git 审计工具要读它、
 * 约束文档的 {@code repoPath} 通道也要读它。各写一份「判 git 开关 → 判工作区根 → 拼路径」，
 * 一旦有人只改了一处（比如把开关判断去掉），症状是「一个工具说仓库没就位、另一个说读到了」，
 * 而两者看的是同一份磁盘。故解析唯一化。</p>
 *
 * <p><b>三个失败原因的区分留给调用方</b>：本类只回答「能不能定位到目录」，返回 {@code null}
 * 时具体是「git 没开」「没配工作区根」还是「没绑 taskId」，由调用方按自己的上下文说清——
 * 同一句「仓库未就位」在排障时会把三种完全不同的动作混成一种。</p>
 *
 * <p><b>不做存在性校验</b>：目录可能还没 clone。返回一个尚不存在的路径是正确行为
 * （调用方据此报「clone 尚未执行」），在这里判存在会让「先定位、后 clone」的调用顺序失效。</p>
 */
@Component
public class GitWorkspaceLocator {

    private final GitProperties gitProperties;
    private final OpenSandboxProperties sandboxProperties;

    public GitWorkspaceLocator(GitProperties gitProperties, OpenSandboxProperties sandboxProperties) {
        this.gitProperties = gitProperties;
        this.sandboxProperties = sandboxProperties;
    }

    /**
     * 任务仓库的宿主目录。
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
        return Path.of(WorkspaceLayout.repoDir(root, WorkspaceRef.task(taskId, null)));
    }

    /**
     * 某个子任务执行方的<b>独立 clone</b> 目录（`GT-8` 丙形态）：
     * {@code {root}/task-{taskId}/exec/s{subTaskId}/repo}。
     *
     * <h3>★与 {@link #repoDir} 是两个不同的仓库，不是同一份的两个视图</h3>
     * <p>平台仓是「合并执行点 + 审计基线」，执行方 clone 是「这个子任务真正在改的工作区」。
     * 每次代提交与合并都要跨仓库搬运提交（见 {@code GitMergeCoordinator#fetchFrom}），
     * 谁在哪一侧是<b>固定</b>的：<b>工作区快照与提交只在执行方 clone 里成立</b>（只有那里
     * 有 agent 写下的文件），合并在平台仓里成立。</p>
     *
     * <h3>为什么 {@code subTaskId == null} 返回 {@code null} 而不是回落平台仓</h3>
     * <p>回落的症状是「本该隔离的写入悄悄落回共享仓」——它不会报错，只会让「变更互覆」这个
     * 缺陷在某些调用路径上复现、另一些不。宁可返回 {@code null} 让调用方 fail-close。</p>
     *
     * @param taskId    任务 ID（决定 {@code task-{taskId}} 父目录）
     * @param subTaskId 子任务 ID（决定 {@code exec/s{subTaskId}}）
     * @return 目录路径；git 未启用 / 未配工作区根 / 任一 ID 为空 ⇒ {@code null}
     */
    public Path execRepoDir(Long taskId, Long subTaskId) {
        if (taskId == null || subTaskId == null || !gitProperties.isEnabled()) {
            return null;
        }
        String root = workspaceRoot();
        if (root == null || root.isBlank()) {
            return null;
        }
        return Path.of(WorkspaceLayout.execRepoDir(root,
                WorkspaceRef.task(taskId, subTaskId), subTaskId));
    }

    /** 工作区根当前值（空白视为未配）；供调用方拼「哪种原因」的说明。 */
    public String workspaceRoot() {
        OpenSandboxProperties.Volume volume = sandboxProperties.getVolume();
        return volume == null ? null : volume.getWorkspaceRoot();
    }
}
