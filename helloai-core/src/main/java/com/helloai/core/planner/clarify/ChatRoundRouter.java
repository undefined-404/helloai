package com.helloai.core.planner.clarify;

import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.service.ClarifyCommandSearchService;

/**
 * 对话轮次路由决策的**唯一来源**（`CR-3`）。
 *
 * <p>同步 `doRound` / `runRoundCore` 与流式 `runStreamRound` / `runChatStream` 都消费本类，
 * 只负责「这一轮属于哪种路径」；具体怎么输出（同步详情 / SSE 帧）由各通道自己处理。</p>
 *
 * <p><b>优先级</b>与改造前保持一致：技能前缀 → `/task` → `/planner|plan` → CLARIFY 直通
 * → 显式整理词 → 普通 CHAT。自动 LLM 意图决策**不在这里**：它只影响搜索/附件，
 * 不再承担模式切换。</p>
 */
public final class ChatRoundRouter {

    private ChatRoundRouter() {
    }

    /** 本轮路径。 */
    public enum Kind {
        /** 产出型技能：当场执行并产附件。 */
        SKILL,
        /** `/task`：直接终稿/建任务。 */
        TASK_DIRECT,
        /** 显式要求整理方案：切 CLARIFY（slash 或自然语言）。 */
        EXPLICIT_CLARIFY,
        /** 当前会话已是 CLARIFY：直接澄清轮。 */
        CLARIFY_MODE,
        /** 普通 CHAT。 */
        CHAT
    }

    /**
     * 路由结果。
     *
     * @param kind         路径
     * @param extra        `/planner` 后的附加文本；非 slash 为空串
     * @param slashCommand 是否斜杠命令（流式通道据此拒绝）
     */
    public record Decision(Kind kind, String extra, boolean slashCommand) {
    }

    /** 计算本轮路由；纯读，无副作用。 */
    public static Decision route(ClarifyCommandSearchService commandSearch, SkillDirective skillDirective,
                                 RequirementConversation conversation, String userMessage, String userPayload) {
        String message = userMessage == null ? "" : userMessage;
        if (skillDirective.isSkillCommand(message)) {
            return new Decision(Kind.SKILL, "", true);
        }
        if (commandSearch.isTaskCommand(message)) {
            return new Decision(Kind.TASK_DIRECT, "", true);
        }
        if (commandSearch.isChatMode(conversation) && commandSearch.isPlannerCommand(message)) {
            return new Decision(Kind.EXPLICIT_CLARIFY,
                    commandSearch.plannerCommandExtra(message), true);
        }
        if (commandSearch.isClarifyMode(conversation)) {
            return new Decision(Kind.CLARIFY_MODE, "", false);
        }
        if (commandSearch.isChatMode(conversation)
                && (userPayload == null || userPayload.isBlank())
                && ClarifyTriggerWords.matches(message)) {
            return new Decision(Kind.EXPLICIT_CLARIFY, "", false);
        }
        return new Decision(Kind.CHAT, "", false);
    }
}
