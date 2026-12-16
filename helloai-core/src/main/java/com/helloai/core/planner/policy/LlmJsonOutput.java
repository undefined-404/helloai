package com.helloai.core.planner.policy;

/**
 * Planner LLM 输出取 JSON 的共享文本工具（`RT-5`）。
 *
 * <p>只做「剥围栏 + 取首个 JSON 结构」的机械处理；解析结果仍由各自的 parser 做语义校验。
 * 抽到一处是为了避免拆解 / 方案两条链路各自维护一套取 JSON 规则而分叉。</p>
 */
final class LlmJsonOutput {

    private LlmJsonOutput() {
    }

    /** 剥离 markdown 代码块围栏，并截取首个 JSON 结构（对象优先于数组）。 */
    static String stripFence(String raw) {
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

    static char firstStructuralChar(String text) {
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
}
