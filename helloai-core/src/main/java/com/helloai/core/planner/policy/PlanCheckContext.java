package com.helloai.core.planner.policy;

import com.helloai.common.constant.TaskArchetype;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.agent.runtime.recon.EvidencePack;
import com.helloai.core.task.port.TaskView;

/**
 * `RT-7` PlanCheck 的只读上下文：把需求规格、Plan、证据包与任务事实集中递给检查器。
 *
 * <p>没有它时（旧调用方 / 存量任务）PlanCheck 不产出新规则 findings，只保留 G1~G4；
 * 新链的拆解、确认前复核与人工重新自检都必须显式构造并传入。</p>
 */
public record PlanCheckContext(
        TaskView task,
        RequirementSpec requirementSpec,
        ChangePlan changePlan,
        EvidencePack evidencePack) {

    public TaskArchetype archetype() {
        return task != null && task.taskArchetype() != null
                ? task.taskArchetype() : TaskArchetype.DEFAULT();
    }

    public String repoUrl() {
        return task == null ? null
                : RepoDeclaration.fromContext(task.context()).repoUrl();
    }

    public boolean gitRepo() {
        return repoUrl() != null && !repoUrl().isBlank();
    }

    public String taskDescription() {
        return task == null || task.description() == null ? "" : task.description();
    }

    public Integer pinnedSubtaskCount() {
        if (task == null || task.context() == null) {
            return null;
        }
        Object raw = task.context().get(TaskContextKeys.SUBTASK_COUNT);
        if (raw instanceof Number number) {
            return number.intValue() > 0 ? number.intValue() : null;
        }
        if (raw instanceof CharSequence text && !text.toString().isBlank()) {
            try {
                int value = Integer.parseInt(text.toString().trim());
                return value > 0 ? value : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
