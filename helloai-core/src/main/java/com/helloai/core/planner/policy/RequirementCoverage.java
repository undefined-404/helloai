package com.helloai.core.planner.policy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 需求覆盖矩阵（`RT-2` / `TD-13 S0`）：按稳定 ID 做机械 join，不猜文本相似度。
 *
 * <p>本类只报告结构事实：哪些目标有任务认领、哪些没有、哪些任务没有直接归属、
 * 哪些 covers 引用了不存在的 ID。它不判断任务是否真的交付了需求（语义判断留给
 * PlanCheck / 人工），也不负责落库。</p>
 */
public final class RequirementCoverage {

    private RequirementCoverage() {
    }

    /** 一条任务对覆盖矩阵的输入；`enablingReason` 只用于判断支撑任务是否说明了理由。 */
    public record TaskCoverage(String taskKey, List<String> covers, String enablingReason) {
        public TaskCoverage {
            covers = covers == null ? List.of() : List.copyOf(covers);
        }
    }

    /** 覆盖矩阵结果；所有集合保序，便于稳定展示 / 测试。 */
    public record Result(
            Map<String, List<String>> coveredByRequirement,
            List<String> uncoveredRequirementIds,
            List<String> tasksWithoutCoverage,
            List<String> invalidIds) {
    }

    public static Result evaluate(RequirementSpec spec, List<TaskCoverage> tasks) {
        List<String> targets = spec == null ? List.of() : spec.coverTargets();
        Set<String> targetSet = new LinkedHashSet<>(targets);
        Map<String, List<String>> coveredByRequirement = new LinkedHashMap<>();
        for (String target : targets) {
            coveredByRequirement.put(target, new ArrayList<>());
        }
        List<String> tasksWithoutCoverage = new ArrayList<>();
        Set<String> invalidIds = new LinkedHashSet<>();
        if (tasks != null) {
            for (TaskCoverage task : tasks) {
                if (task == null) {
                    continue;
                }
                String taskKey = task.taskKey() == null ? "" : task.taskKey();
                boolean hasCover = false;
                for (String cover : task.covers()) {
                    if (cover == null || cover.isBlank()) {
                        continue;
                    }
                    String id = cover.trim();
                    if (!targetSet.contains(id)) {
                        invalidIds.add(id);
                        continue;
                    }
                    hasCover = true;
                    List<String> owners = coveredByRequirement.get(id);
                    if (owners != null && !owners.contains(taskKey)) {
                        owners.add(taskKey);
                    }
                }
                if (!hasCover && (task.enablingReason() == null || task.enablingReason().isBlank())) {
                    tasksWithoutCoverage.add(taskKey);
                }
            }
        }
        List<String> uncovered = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : coveredByRequirement.entrySet()) {
            if (entry.getValue().isEmpty()) {
                uncovered.add(entry.getKey());
            }
        }
        return new Result(Collections.unmodifiableMap(coveredByRequirement), List.copyOf(uncovered),
                List.copyOf(tasksWithoutCoverage), List.copyOf(invalidIds));
    }
}
