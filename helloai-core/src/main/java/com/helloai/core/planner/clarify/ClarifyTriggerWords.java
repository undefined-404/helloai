package com.helloai.core.planner.clarify;

/** 显式「整理方案」自然语言触发词（`SP` 之后的自由对话恢复口径）。 */
public final class ClarifyTriggerWords {

    private ClarifyTriggerWords() {
    }

    /** 只认明确动作词，避免把普通任务描述误判成切模式。 */
    public static boolean matches(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String t = text.trim();
        return t.contains("整理成方案") || t.contains("整理方案") || t.contains("转成方案")
                || t.contains("转方案") || t.contains("开始规划") || t.contains("方案澄清");
    }
}
