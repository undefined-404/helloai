package com.helloai.core.planner.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.agent.runtime.recon.EvidencePack;
import com.helloai.core.agent.runtime.recon.RepoReconService;
import com.helloai.core.planner.policy.ChangePlan;
import com.helloai.core.planner.policy.PlanCheckContext;
import com.helloai.core.planner.policy.PlanSnapshot;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.planner.policy.TaskContextKeys;
import com.helloai.core.system.port.TaskWorkspacePort;
import com.helloai.core.task.port.TaskView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * `RT-7`：确认前复核 / 人工重新自检时，从任务规划输入区重建 PlanCheck 上下文。
 *
 * <p>拆解当时用内存中的 RequirementSpec / ChangePlan / EvidencePack；落库后它们分别存在
 * `task.context.requirementSpec`、`task.context.changePlan` 与 `workspace_recon` 缓存里。
 * 证据包按 Plan 快照里的 baseSha 回读；回读失败只降级跳过证据校验（不把「查不到」当「不存在」）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlanCheckContextProvider {

    private final ObjectMapper objectMapper;
    private final TaskWorkspacePort taskWorkspacePort;
    private final RepoReconService repoReconService;

    /** 拆解当时直接使用内存输入，不重新查库。 */
    public PlanCheckContext of(TaskView task, RequirementSpec spec, ChangePlan plan, EvidencePack pack) {
        return new PlanCheckContext(task, spec, plan, pack);
    }

    public PlanCheckContext fromTask(TaskView task) {
        RequirementSpec spec = readRequirementSpec(task);
        PlanSnapshot snapshot = readPlanSnapshot(task);
        ChangePlan plan = snapshot == null ? null : snapshot.plan();
        EvidencePack pack = resolveEvidence(task, snapshot);
        return new PlanCheckContext(task, spec, plan, pack);
    }

    /** 只读需求规格快照（草案页展示用；不触发工作区同步 / 仓库勘查）。 */
    public RequirementSpec requirementSpecOf(TaskView task) {
        return readRequirementSpec(task);
    }

    /** 只读 Plan 快照（草案页展示用；不触发工作区同步 / 仓库勘查）。 */
    public PlanSnapshot planSnapshotOf(TaskView task) {
        return readPlanSnapshot(task);
    }

    private RequirementSpec readRequirementSpec(TaskView task) {
        if (task == null) {
            return RequirementSpec.EMPTY;
        }
        MapReader reader = new MapReader(task);
        Object raw = reader.get(TaskContextKeys.REQUIREMENT_SPEC);
        if (raw != null) {
            try {
                RequirementSpec spec = objectMapper.convertValue(raw, RequirementSpec.class);
                if (spec != null) {
                    return spec;
                }
            } catch (RuntimeException e) {
                log.warn("需求规格快照反序列化失败，按需求包重建: taskId={}, err={}",
                        task.id(), e.getMessage());
            }
        }
        return RequirementSpec.fromPackage(RequirementPackageParser.fromContext(task.context()),
                task.title(), task.description());
    }

    private PlanSnapshot readPlanSnapshot(TaskView task) {
        if (task == null) {
            return null;
        }
        Object raw = new MapReader(task).get(TaskContextKeys.CHANGE_PLAN);
        if (raw == null) {
            return null;
        }
        try {
            return objectMapper.convertValue(raw, PlanSnapshot.class);
        } catch (RuntimeException e) {
            log.warn("Plan 快照反序列化失败（PlanCheck 降级）: taskId={}, err={}",
                    task.id(), e.getMessage());
            return null;
        }
    }

    private EvidencePack resolveEvidence(TaskView task, PlanSnapshot snapshot) {
        if (task == null || snapshot == null || snapshot.evidence() == null
                || snapshot.evidence().baseSha() == null || snapshot.evidence().baseSha().isBlank()
                || !RepoDeclaration.fromContext(task.context()).hasRepoUrl()) {
            return null;
        }
        try {
            Long workspaceId = taskWorkspacePort.findWorkspaceIdByTaskId(task.id());
            if (workspaceId == null) {
                log.warn("PlanCheck 无法定位任务工作区，跳过证据引用校验: taskId={}", task.id());
                return null;
            }
            return repoReconService.ensureRecon(workspaceId, snapshot.evidence().baseSha());
        } catch (RuntimeException e) {
            log.warn("PlanCheck 回读证据包失败（跳过证据引用校验）: taskId={}, err={}",
                    task.id(), e.getMessage());
            return null;
        }
    }

    /** 只读 task.context；避免对 null 上下文反复判空。 */
    private static final class MapReader {
        private final TaskView task;

        private MapReader(TaskView task) {
            this.task = task;
        }

        private Object get(String key) {
            return task.context() == null ? null : task.context().get(key);
        }
    }
}
