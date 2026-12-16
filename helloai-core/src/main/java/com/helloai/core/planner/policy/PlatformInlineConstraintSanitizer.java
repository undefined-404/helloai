package com.helloai.core.planner.policy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 平台级内联约束的确定性剥离（`RT-7` / 第 4 版 §3.5）。
 *
 * <p>只读 {@link PlatformInlineConstraints#TEXT} 单源：把模型复制进任务
 * {@code constraints} 的平台约束行 / 句剥离，任务特有约束保留。这里不调用模型、不自动修复
 * 任务内容；剥离结果与计数由调用方回写并记审计。</p>
 */
public final class PlatformInlineConstraintSanitizer {

    private static final String PUNCTUATION = "[\\s\\p{Punct}，。；：、！？（）【】《》“”‘’·—…]";
    private static final List<String> CORE_LINES = coreLines();

    private PlatformInlineConstraintSanitizer() {
    }

    public record Result(String constraints, int strippedCount) {
    }

    public static Result sanitize(String constraints) {
        if (constraints == null || constraints.isBlank()) {
            return new Result(constraints, 0);
        }
        String[] parts = constraints.split("(?<=[\\n。；;])");
        StringBuilder kept = new StringBuilder();
        int stripped = 0;
        for (String part : parts) {
            if (part.isBlank()) {
                continue;
            }
            if (copiesPlatformLine(part)) {
                stripped++;
            } else {
                kept.append(part);
            }
        }
        return new Result(kept.toString().trim(), stripped);
    }

    /** 兜底判定：约束文本中是否仍包含任一平台约束的核心句（按去空白 / 标点归一）。 */
    public static boolean containsCopiedLine(String constraints) {
        return constraints != null && !constraints.isBlank() && copiesPlatformLine(constraints);
    }

    private static boolean copiesPlatformLine(String text) {
        String normalized = normalize(text);
        if (normalized.isEmpty()) {
            return false;
        }
        for (String line : CORE_LINES) {
            if (normalized.contains(line)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> coreLines() {
        List<String> lines = new ArrayList<>();
        for (String raw : PlatformInlineConstraints.TEXT.split("\\R")) {
            String line = raw.trim();
            while (line.startsWith("-") || line.startsWith("•") || line.startsWith("*")) {
                line = line.substring(1).trim();
            }
            String normalized = normalize(line);
            if (normalized.length() >= 8) {
                lines.add(normalized);
            }
        }
        return List.copyOf(lines);
    }

    private static String normalize(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll(PUNCTUATION, "").toLowerCase(Locale.ROOT);
    }
}
