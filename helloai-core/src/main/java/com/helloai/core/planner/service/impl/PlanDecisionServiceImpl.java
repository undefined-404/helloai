package com.helloai.core.planner.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.planner.policy.TaskContextKeys;
import com.helloai.core.planner.port.PlanReviewView;
import com.helloai.core.planner.service.PlanDecisionService;
import com.helloai.core.planner.service.PlanReviewService;
import com.helloai.core.planner.service.PlannerAnalysisService;
import com.helloai.core.planner.support.PlanCheckContextProvider;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * `PlanDecisionService` 实现：在 Plan 审阅阶段承接高影响未决项的用户决策 / 显式假设。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlanDecisionServiceImpl implements PlanDecisionService {

    private static final String MODE_DECISION = "DECISION";
    private static final String MODE_ASSUMPTION = "ASSUMPTION";

    private final TaskService taskService;
    private final PlanCheckContextProvider planCheckContextProvider;
    private final PlannerAnalysisService plannerAnalysisService;
    private final PlanReviewService planReviewService;
    private final TaskTimelineService taskTimelineService;
    private final ObjectMapper objectMapper;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public PlanReviewView resolve(Long taskId, List<Decision> commands) {
        if (taskId == null) {
            throw new BizException(400, "任务不存在: null");
        }
        if (commands == null || commands.isEmpty()) {
            throw new BizException(400, "至少提交一条方案未决项决策");
        }
        TaskView task = taskService.getView(taskId);
        if (task == null) {
            throw new BizException(400, "任务不存在: " + taskId);
        }
        if (task.status() != TaskStatus.AWAITING_PLAN_CONFIRM) {
            throw new BizException(400, "只有待确认草案状态可处理方案未决项: taskId=" + taskId
                    + ", status=" + task.status());
        }
        RequirementSpec spec = planCheckContextProvider.requirementSpecOf(task);
        if (spec == null || spec.source() != RequirementSpec.Source.FINAL) {
            throw new BizException(400, "当前任务没有 FINAL 需求规格，不能处理方案未决项: taskId=" + taskId);
        }

        List<RequirementSpec.DecisionItem> decisions =
                new ArrayList<>(spec.decisions() == null ? List.of() : spec.decisions());
        List<RequirementSpec.RequirementItem> assumptions =
                new ArrayList<>(spec.assumptions() == null ? List.of() : spec.assumptions());
        List<Map<String, Object>> appendedDecisionMaps = new ArrayList<>();
        List<String> appendedAssumptionTexts = new ArrayList<>();
        List<Map<String, Object>> auditItems = new ArrayList<>();
        Set<String> refs = new HashSet<>();
        boolean changed = false;

        for (Decision command : commands) {
            if (command == null) {
                throw new BizException(400, "方案未决项决策不能为空");
            }
            String ref = trim(command.requirementRef());
            if (ref.isEmpty()) {
                throw new BizException(400, "缺少未决项编号 requirementRef");
            }
            if (!refs.add(ref)) {
                throw new BizException(400, "同一未决项不能在一次请求中重复提交: " + ref);
            }
            RequirementSpec.RequirementItem unknown = spec.openQuestions().stream()
                    .filter(item -> item != null && ref.equals(item.id()))
                    .findFirst()
                    .orElse(null);
            if (unknown == null) {
                throw new BizException(400, "未决项不存在: " + ref);
            }
            if (spec.acceptsUnknown(unknown)) {
                // 幂等：网络重试 / 双击不会重复追加决策；仍需重新自检以修复可能落后的 findings。
                continue;
            }
            String mode = command.mode() == null ? "" : command.mode().trim().toUpperCase(Locale.ROOT);
            if (!MODE_DECISION.equals(mode) && !MODE_ASSUMPTION.equals(mode)) {
                throw new BizException(400, "不支持的未决项处理方式: " + command.mode());
            }
            String answer = trim(command.answer());
            if (answer.isEmpty()) {
                throw new BizException(400, "未决项 " + ref + " 的结论不能为空");
            }
            String reason = trim(command.reason());
            if (MODE_DECISION.equals(mode)) {
                String decisionReason = "[user] " + ref + (reason.isEmpty() ? "" : "：" + reason);
                String id = nextId("DEC", decisions.stream().map(RequirementSpec.DecisionItem::id).toList());
                decisions.add(new RequirementSpec.DecisionItem(id, unknown.text(), answer, decisionReason));
                Map<String, Object> decision = new LinkedHashMap<>();
                decision.put("topic", unknown.text());
                decision.put("choice", answer);
                decision.put("reason", decisionReason);
                appendedDecisionMaps.add(decision);
                auditItems.add(auditItem(id, ref, unknown.text(), mode, answer, reason));
            } else {
                String id = nextId("ASM", assumptions.stream().map(RequirementSpec.RequirementItem::id).toList());
                String assumptionText = unknown.text() + " → 采用假设：" + answer
                        + (reason.isEmpty() ? "" : "；理由：" + reason);
                assumptions.add(new RequirementSpec.RequirementItem(id, assumptionText));
                appendedAssumptionTexts.add(assumptionText);
                auditItems.add(auditItem(id, ref, unknown.text(), mode, answer, reason));
            }
            changed = true;
        }

        if (changed) {
            RequirementSpec updated = new RequirementSpec(
                    spec.source(), spec.goal(), spec.requirements(), spec.acceptanceCriteria(),
                    spec.outOfScope(), spec.antiGoals(), List.copyOf(assumptions), spec.openQuestions(),
                    spec.approaches(), spec.selectedApproach(), List.copyOf(decisions));
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put(TaskContextKeys.REQUIREMENT_SPEC, objectMapper.convertValue(updated,
                    new TypeReference<Map<String, Object>>() { }));
            Object rawPackage = task.context() == null
                    ? null : task.context().get(TaskContextKeys.REQUIREMENT_PACKAGE);
            if (rawPackage != null) {
                Map<String, Object> pkg = objectMapper.convertValue(rawPackage,
                        new TypeReference<Map<String, Object>>() { });
                appendDecisionMaps(pkg, appendedDecisionMaps);
                appendAssumptionTexts(pkg, appendedAssumptionTexts);
                updates.put(TaskContextKeys.REQUIREMENT_PACKAGE, pkg);
            }
            taskService.updateContext(taskId, updates);
            taskTimelineService.recordEvent(taskId, null,
                    TimelineEventCode.TASK_PLAN_DECISION_RESOLVED.code(), AgentRole.PLANNER, null,
                    Map.of("items", auditItems));
            log.info("方案未决项已拍板: taskId={}, count={}, refs={}", taskId, auditItems.size(),
                    auditItems.stream().map(item -> item.get("requirementRef")).toList());
        }

        plannerAnalysisService.recheckPlanDrafts(taskId);
        return planReviewService.getByTaskId(taskId);
    }

    private static Map<String, Object> auditItem(String id, String ref, String question,
                                                 String mode, String answer, String reason) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("requirementRef", ref);
        item.put("question", question);
        item.put("mode", mode);
        item.put("answer", answer);
        if (!reason.isEmpty()) {
            item.put("reason", reason);
        }
        return item;
    }

    private static void appendDecisionMaps(Map<String, Object> pkg, List<Map<String, Object>> additions) {
        if (additions.isEmpty()) {
            return;
        }
        List<Object> existing = mutableList(pkg.get(RequirementPackageParser.KEY_DECISIONS));
        existing.addAll(additions);
        pkg.put(RequirementPackageParser.KEY_DECISIONS, existing);
    }

    private static void appendAssumptionTexts(Map<String, Object> pkg, List<String> additions) {
        if (additions.isEmpty()) {
            return;
        }
        List<Object> existing = mutableList(pkg.get(RequirementPackageParser.KEY_ASSUMPTIONS));
        existing.addAll(additions);
        pkg.put(RequirementPackageParser.KEY_ASSUMPTIONS, existing);
    }

    private static List<Object> mutableList(Object raw) {
        return raw instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>();
    }

    private static String nextId(String prefix, List<String> existing) {
        int max = 0;
        for (String id : existing) {
            if (id == null || !id.startsWith(prefix + "-")) {
                continue;
            }
            try {
                max = Math.max(max, Integer.parseInt(id.substring(prefix.length() + 1)));
            } catch (NumberFormatException ignored) {
                // 非法历史 ID 不参与递推；新 ID 仍从已识别到的最大序号后继续。
            }
        }
        return String.format("%s-%03d", prefix, max + 1);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
