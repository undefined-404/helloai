package com.helloai.core.planner.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * Plan（ChangePlan）LLM 输出解析（`RT-5`）。
 *
 * <p>解析失败按 Plan 生成失败处理（上层并入既有 doDecompose 失败 / 重试协议），
 * 不做静默补字段；数组字段缺失时按空列表承接，便于简单任务输出短方案。</p>
 */
public final class ChangePlanParser {

    private ChangePlanParser() {
    }

    public static ChangePlan parse(ObjectMapper mapper, String raw) throws JsonProcessingException {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Planner 方案输出为空");
        }
        String cleaned = LlmJsonOutput.stripFence(raw);
        if (cleaned.isBlank()) {
            throw new IllegalArgumentException("Planner 方案输出为空");
        }
        if (LlmJsonOutput.firstStructuralChar(cleaned) != '{') {
            throw new IllegalArgumentException("Planner 方案输出不是 JSON 对象");
        }
        JsonNode root = mapper.readTree(cleaned);
        // 容忍模型多包一层 {"plan": {...}}；正文仍按方案字段解析。
        if (root.path("plan").isObject()) {
            root = root.get("plan");
        }
        String approach = text(root, "approach");
        if (approach == null) {
            throw new IllegalArgumentException("Planner 方案输出缺少 approach");
        }
        return new ChangePlan(
                text(root, "goal"),
                textList(root.get("nonGoals")),
                approach,
                impactedModules(root.get("impactedModules")),
                contractChanges(root.get("contractChanges")),
                risks(root.get("risks")),
                text(root, "verificationStrategy"),
                openDecisions(root.get("openDecisions")));
    }

    private static List<ChangePlan.ImpactedModule> impactedModules(JsonNode node) {
        List<ChangePlan.ImpactedModule> items = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return List.of();
        }
        for (JsonNode element : node) {
            if (!element.isObject()) {
                continue;
            }
            String name = firstText(element, "name", "module", "path");
            String impact = firstText(element, "impact", "change", "reason");
            if (name == null && impact == null) {
                continue;
            }
            items.add(new ChangePlan.ImpactedModule(name == null ? "" : name,
                    impact == null ? "" : impact, text(element, "evidenceRef")));
        }
        return List.copyOf(items);
    }

    private static List<ChangePlan.ContractChange> contractChanges(JsonNode node) {
        List<ChangePlan.ContractChange> items = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return List.of();
        }
        for (JsonNode element : node) {
            if (!element.isObject()) {
                continue;
            }
            String description = firstText(element, "description", "change", "summary");
            if (description == null) {
                continue;
            }
            items.add(new ChangePlan.ContractChange(
                    text(element, "kind") == null ? "OTHER" : text(element, "kind"),
                    description, text(element, "evidenceRef")));
        }
        return List.copyOf(items);
    }

    private static List<ChangePlan.Risk> risks(JsonNode node) {
        List<ChangePlan.Risk> items = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return List.of();
        }
        for (JsonNode element : node) {
            if (!element.isObject()) {
                continue;
            }
            String description = firstText(element, "description", "risk");
            if (description == null) {
                continue;
            }
            items.add(new ChangePlan.Risk(description,
                    text(element, "mitigation") == null ? "" : text(element, "mitigation"),
                    text(element, "evidenceRef")));
        }
        return List.copyOf(items);
    }

    private static List<ChangePlan.OpenDecision> openDecisions(JsonNode node) {
        List<ChangePlan.OpenDecision> items = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return List.of();
        }
        for (JsonNode element : node) {
            if (!element.isObject()) {
                continue;
            }
            String question = firstText(element, "question", "topic");
            if (question == null) {
                continue;
            }
            items.add(new ChangePlan.OpenDecision(question,
                    text(element, "impact") == null ? "MEDIUM" : text(element, "impact"),
                    firstText(element, "requirementRef", "ref")));
        }
        return List.copyOf(items);
    }

    private static List<String> textList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (JsonNode element : node) {
            if (element.isTextual() && !element.asText().isBlank()) {
                values.add(element.asText().trim());
            }
        }
        return List.copyOf(values);
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = text(node, field);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            return null;
        }
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }
}
