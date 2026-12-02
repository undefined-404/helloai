package com.helloai.core.planner.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.planner.service.PlannerAnalysisService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 拆解 LLM 输出解析（`SP-3`）：兼容「对象契约」与旧「裸数组」两种形态。
 *
 * <p>对象契约：{@code {"drafts":[...], "reviewFocus":[{"condition","expectedBehavior","draftRef"}]}}；
 * 裸数组是历史上唯一形态，模型偶尔仍会这么输出，解析必须容忍（否则一次提示词升级就会让
 * 拆解整体失败）。`reviewFocus` 缺失时降级为空表，由上层按「未产出」处理。</p>
 */
public final class DecomposeOutputParser {

    /** `SP-3`：计划级审查焦点上限（每计划一次，过多会产生噪音）。 */
    public static final int MAX_REVIEW_FOCUS = 5;

    private static final List<String> DRAFT_KEYS = List.of("drafts", "subtasks", "items");

    private DecomposeOutputParser() {
    }

    /** 模型输出的一条审查焦点；{@code draftRef} 保留原始形态（序号或草案 code），落库前再归一。 */
    public record ReviewFocusItem(String condition, String expectedBehavior, Object draftRef) {
    }

    /** @param objectForm true=模型按对象契约输出（即使 reviewFocus 为空）。 */
    public record Parsed(List<PlannerAnalysisService.PlanDraftItem> items,
                         List<ReviewFocusItem> reviewFocus,
                         boolean objectForm) {
    }

    public static Parsed parse(ObjectMapper mapper, String raw) throws JsonProcessingException {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Planner LLM 返回内容为空");
        }
        String cleaned = stripFence(raw);
        if (cleaned.isBlank()) {
            throw new IllegalArgumentException("Planner LLM 返回内容为空");
        }
        char first = firstStructuralChar(cleaned);
        if (first == '[') {
            JsonNode array = mapper.readTree(cleaned);
            if (!array.isArray()) {
                throw new IllegalArgumentException("拆解输出不是 JSON 数组");
            }
            return new Parsed(convertItems(mapper, array), List.of(), false);
        }
        if (first == '{') {
            JsonNode obj = mapper.readTree(cleaned);
            JsonNode drafts = null;
            for (String key : DRAFT_KEYS) {
                JsonNode node = obj.get(key);
                if (node != null && node.isArray()) {
                    drafts = node;
                    break;
                }
            }
            if (drafts == null) {
                throw new IllegalArgumentException("拆解对象缺少 drafts[] 数组");
            }
            return new Parsed(convertItems(mapper, drafts), parseReviewFocus(obj.get("reviewFocus")), true);
        }
        throw new IllegalArgumentException("拆解输出既不是 JSON 数组也不是 JSON 对象");
    }

    /**
     * 把模型给的 1-based 草案序号映射成真实草案 code（`task.context.reviewFocus` 的唯一形态）。
     *
     * @param codeByOriginalSeq 与模型输出草案同序；被外部执行者过滤掉的条目传 {@code null}
     * @return 可直接落库的 map 列表；越界 / 已被过滤 / 字段缺失的条目丢弃
     */
    public static List<Map<String, Object>> resolveDraftCodes(List<ReviewFocusItem> focus,
                                                              List<String> codeByOriginalSeq) {
        if (focus == null || focus.isEmpty() || codeByOriginalSeq == null || codeByOriginalSeq.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> resolved = new ArrayList<>();
        for (ReviewFocusItem item : focus) {
            if (resolved.size() >= MAX_REVIEW_FOCUS) {
                break;
            }
            String code = resolveCode(item.draftRef(), codeByOriginalSeq);
            if (code == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("condition", item.condition());
            row.put("expectedBehavior", item.expectedBehavior());
            row.put("draftRef", code);
            resolved.add(row);
        }
        return resolved;
    }

    private static String resolveCode(Object draftRef, List<String> codes) {
        if (draftRef instanceof Number number) {
            return codeAt(codes, number.intValue());
        }
        if (draftRef instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            if (isDigits(trimmed)) {
                return codeAt(codes, Integer.parseInt(trimmed));
            }
            return codes.contains(trimmed) ? trimmed : null;
        }
        return null;
    }

    private static String codeAt(List<String> codes, int seq) {
        if (seq < 1 || seq > codes.size()) {
            return null;
        }
        return codes.get(seq - 1);
    }

    private static List<ReviewFocusItem> parseReviewFocus(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<ReviewFocusItem> focus = new ArrayList<>();
        for (JsonNode element : node) {
            if (focus.size() >= MAX_REVIEW_FOCUS) {
                break;
            }
            if (!element.isObject()) {
                continue;
            }
            String condition = firstText(element, "condition", "input", "failureMode", "scenario");
            String expected = firstText(element, "expectedBehavior", "expected", "expectation");
            if (condition == null || expected == null) {
                continue;
            }
            focus.add(new ReviewFocusItem(condition, expected, draftRefValue(element.get("draftRef"))));
        }
        return focus;
    }

    private static Object draftRefValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            return node.intValue();
        }
        if (node.isTextual()) {
            return node.asText();
        }
        return null;
    }

    private static String firstText(JsonNode element, String... keys) {
        for (String key : keys) {
            JsonNode node = element.get(key);
            if (node != null && node.isTextual() && !node.asText().isBlank()) {
                return node.asText().trim();
            }
        }
        return null;
    }

    private static List<PlannerAnalysisService.PlanDraftItem> convertItems(ObjectMapper mapper, JsonNode array)
            throws JsonProcessingException {
        return mapper.convertValue(array, new TypeReference<List<PlannerAnalysisService.PlanDraftItem>>() {
        });
    }

    /** 剥离 markdown 代码块围栏，并截取首个 JSON 结构（对象优先于数组）。 */
    private static String stripFence(String raw) {
        String cleaned = raw.trim();
        if (cleaned.startsWith("```")) {
            int firstNewline = cleaned.indexOf('\n');
            if (firstNewline > 0) {
                cleaned = cleaned.substring(firstNewline + 1);
            }
            int fenceEnd = cleaned.lastIndexOf("```");
            if (fenceEnd >= 0) {
                cleaned = cleaned.substring(0, fenceEnd);
            }
            cleaned = cleaned.trim();
        }
        int objStart = cleaned.indexOf('{');
        int arrStart = cleaned.indexOf('[');
        if (objStart >= 0 && (arrStart < 0 || objStart < arrStart)) {
            int end = cleaned.lastIndexOf('}');
            return end > objStart ? cleaned.substring(objStart, end + 1) : cleaned;
        }
        if (arrStart >= 0) {
            int end = cleaned.lastIndexOf(']');
            return end > arrStart ? cleaned.substring(arrStart, end + 1) : cleaned;
        }
        return cleaned;
    }

    private static char firstStructuralChar(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{' || c == '[') {
                return c;
            }
            if (!Character.isWhitespace(c)) {
                return c;
            }
        }
        return 0;
    }

    private static boolean isDigits(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
