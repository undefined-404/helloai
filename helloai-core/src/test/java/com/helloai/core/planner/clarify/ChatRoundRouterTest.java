package com.helloai.core.planner.clarify;

import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.service.ClarifyCommandSearchService;
import com.helloai.core.planner.service.RequirementClarifyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** `CR-3`：对话轮次路由单源。 */
@DisplayName("ChatRoundRouter")
class ChatRoundRouterTest {

    private final ClarifyCommandSearchService commands = mock(ClarifyCommandSearchService.class);
    private final SkillDirective skills = mock(SkillDirective.class);

    @BeforeEach
    void stubRouteInputs() {
        lenient().when(skills.isSkillCommand(anyString()))
                .thenAnswer(inv -> ((String) inv.getArgument(0)).startsWith("[skill:"));
        lenient().when(commands.isTaskCommand(anyString()))
                .thenAnswer(inv -> ((String) inv.getArgument(0)).startsWith("/task"));
        lenient().when(commands.isPlannerCommand(anyString()))
                .thenAnswer(inv -> ((String) inv.getArgument(0)).startsWith("/planner"));
        lenient().when(commands.plannerCommandExtra(anyString()))
                .thenAnswer(inv -> ((String) inv.getArgument(0))
                        .replaceFirst("^/planner\\s*", "").trim());
        lenient().when(commands.isChatMode(any())).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            return c != null && RequirementClarifyService.MODE_CHAT.equals(c.getMode());
        });
        lenient().when(commands.isClarifyMode(any())).thenAnswer(inv -> {
            RequirementConversation c = inv.getArgument(0);
            return c == null || c.getMode() == null
                    || RequirementClarifyService.MODE_CLARIFY.equals(c.getMode());
        });
    }

    private RequirementConversation conversation(String mode) {
        RequirementConversation c = new RequirementConversation();
        c.setId(1L);
        c.setMode(mode);
        return c;
    }

    @Test
    @DisplayName("技能前缀 → SKILL，且标记为命令")
    void skillPrefix() {
        when(skills.isSkillCommand("[skill:archify] 画图")).thenReturn(true);
        ChatRoundRouter.Decision d = ChatRoundRouter.route(commands, skills,
                conversation(RequirementClarifyService.MODE_CHAT), "[skill:archify] 画图", null);
        assertThat(d.kind()).isEqualTo(ChatRoundRouter.Kind.SKILL);
        assertThat(d.slashCommand()).isTrue();
    }

    @Test
    @DisplayName("/task → TASK_DIRECT")
    void taskCommand() {
        when(commands.isTaskCommand("/task 做登录")).thenReturn(true);
        ChatRoundRouter.Decision d = ChatRoundRouter.route(commands, skills,
                conversation(RequirementClarifyService.MODE_CHAT), "/task 做登录", null);
        assertThat(d.kind()).isEqualTo(ChatRoundRouter.Kind.TASK_DIRECT);
    }

    @Test
    @DisplayName("/planner → EXPLICIT_CLARIFY，携带附加文本")
    void plannerCommand() {
        when(commands.isChatMode(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        when(commands.isPlannerCommand("/planner 做任务")).thenReturn(true);
        when(commands.plannerCommandExtra("/planner 做任务")).thenReturn("做任务");
        ChatRoundRouter.Decision d = ChatRoundRouter.route(commands, skills,
                conversation(RequirementClarifyService.MODE_CHAT), "/planner 做任务", null);
        assertThat(d.kind()).isEqualTo(ChatRoundRouter.Kind.EXPLICIT_CLARIFY);
        assertThat(d.extra()).isEqualTo("做任务");
        assertThat(d.slashCommand()).isTrue();
    }

    @Test
    @DisplayName("已是 CLARIFY → CLARIFY_MODE")
    void clarifyMode() {
        when(commands.isClarifyMode(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        ChatRoundRouter.Decision d = ChatRoundRouter.route(commands, skills,
                conversation(RequirementClarifyService.MODE_CLARIFY), "继续", null);
        assertThat(d.kind()).isEqualTo(ChatRoundRouter.Kind.CLARIFY_MODE);
    }

    @Test
    @DisplayName("CHAT + 显式整理词 → EXPLICIT_CLARIFY（非命令）")
    void explicitWords() {
        when(commands.isChatMode(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        ChatRoundRouter.Decision d = ChatRoundRouter.route(commands, skills,
                conversation(RequirementClarifyService.MODE_CHAT), "整理成方案吧", null);
        assertThat(d.kind()).isEqualTo(ChatRoundRouter.Kind.EXPLICIT_CLARIFY);
        assertThat(d.slashCommand()).isFalse();
    }

    @Test
    @DisplayName("普通文本 → CHAT；带 selections payload 时显式词也不切")
    void chatAndPayloadGuard() {
        when(commands.isChatMode(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        assertThat(ChatRoundRouter.route(commands, skills,
                conversation(RequirementClarifyService.MODE_CHAT), "帮我看看方案", null).kind())
                .isEqualTo(ChatRoundRouter.Kind.CHAT);
        assertThat(ChatRoundRouter.route(commands, skills,
                conversation(RequirementClarifyService.MODE_CHAT), "整理成方案",
                "{\"selections\":[]}").kind()).isEqualTo(ChatRoundRouter.Kind.CHAT);
    }

    /** `5 种路由 × CHAT/CLARIFY × 带/不带 payload` 的完整对照表。 */
    private static Stream<Arguments> routeMatrix() {
        return Stream.of(
                // 技能前缀：优先级最高，模式与 payload 都不影响
                Arguments.of("技能前缀", RequirementClarifyService.MODE_CHAT, null,
                        "[skill:archify] 画图", ChatRoundRouter.Kind.SKILL, true),
                Arguments.of("技能前缀", RequirementClarifyService.MODE_CHAT, "{\"selections\":[]}",
                        "[skill:archify] 画图", ChatRoundRouter.Kind.SKILL, true),
                Arguments.of("技能前缀", RequirementClarifyService.MODE_CLARIFY, null,
                        "[skill:archify] 画图", ChatRoundRouter.Kind.SKILL, true),
                Arguments.of("技能前缀", RequirementClarifyService.MODE_CLARIFY, "{\"selections\":[]}",
                        "[skill:archify] 画图", ChatRoundRouter.Kind.SKILL, true),
                // /task：直达拆解，模式与 payload 都不影响
                Arguments.of("/task", RequirementClarifyService.MODE_CHAT, null,
                        "/task 做登录", ChatRoundRouter.Kind.TASK_DIRECT, true),
                Arguments.of("/task", RequirementClarifyService.MODE_CHAT, "{\"selections\":[]}",
                        "/task 做登录", ChatRoundRouter.Kind.TASK_DIRECT, true),
                Arguments.of("/task", RequirementClarifyService.MODE_CLARIFY, null,
                        "/task 做登录", ChatRoundRouter.Kind.TASK_DIRECT, true),
                Arguments.of("/task", RequirementClarifyService.MODE_CLARIFY, "{\"selections\":[]}",
                        "/task 做登录", ChatRoundRouter.Kind.TASK_DIRECT, true),
                // /planner：仅 CHAT 模式生效；CLARIFY 下落入普通澄清轮
                Arguments.of("/planner", RequirementClarifyService.MODE_CHAT, null,
                        "/planner 做任务", ChatRoundRouter.Kind.EXPLICIT_CLARIFY, true),
                Arguments.of("/planner", RequirementClarifyService.MODE_CHAT, "{\"selections\":[]}",
                        "/planner 做任务", ChatRoundRouter.Kind.EXPLICIT_CLARIFY, true),
                Arguments.of("/planner", RequirementClarifyService.MODE_CLARIFY, null,
                        "/planner 做任务", ChatRoundRouter.Kind.CLARIFY_MODE, false),
                Arguments.of("/planner", RequirementClarifyService.MODE_CLARIFY, "{\"selections\":[]}",
                        "/planner 做任务", ChatRoundRouter.Kind.CLARIFY_MODE, false),
                // 自然语言显式词：CHAT + 无 payload 才切模式；带 payload 视为卡提交
                Arguments.of("自然语言显式词", RequirementClarifyService.MODE_CHAT, null,
                        "整理成方案", ChatRoundRouter.Kind.EXPLICIT_CLARIFY, false),
                Arguments.of("自然语言显式词", RequirementClarifyService.MODE_CHAT, "{\"selections\":[]}",
                        "整理成方案", ChatRoundRouter.Kind.CHAT, false),
                Arguments.of("自然语言显式词", RequirementClarifyService.MODE_CLARIFY, null,
                        "整理成方案", ChatRoundRouter.Kind.CLARIFY_MODE, false),
                Arguments.of("自然语言显式词", RequirementClarifyService.MODE_CLARIFY, "{\"selections\":[]}",
                        "整理成方案", ChatRoundRouter.Kind.CLARIFY_MODE, false),
                // 普通消息：CHAT 走自由对话；CLARIFY 走澄清轮
                Arguments.of("普通消息", RequirementClarifyService.MODE_CHAT, null,
                        "帮我看看方案", ChatRoundRouter.Kind.CHAT, false),
                Arguments.of("普通消息", RequirementClarifyService.MODE_CHAT, "{\"selections\":[]}",
                        "帮我看看方案", ChatRoundRouter.Kind.CHAT, false),
                Arguments.of("普通消息", RequirementClarifyService.MODE_CLARIFY, null,
                        "帮我看看方案", ChatRoundRouter.Kind.CLARIFY_MODE, false),
                Arguments.of("普通消息", RequirementClarifyService.MODE_CLARIFY, "{\"selections\":[]}",
                        "帮我看看方案", ChatRoundRouter.Kind.CLARIFY_MODE, false));
    }

    @ParameterizedTest(name = "[{index}] {0} / {1} / payload={2} → {3}")
    @MethodSource("routeMatrix")
    @DisplayName("CR-3 矩阵：5 种路由 × CHAT/CLARIFY × 带/不带 payload")
    void routeMatrixCoversBothModesAndPayloads(String label, String mode, String payload,
                                               String message, ChatRoundRouter.Kind expected,
                                               boolean expectedSlashCommand) {
        ChatRoundRouter.Decision decision = ChatRoundRouter.route(
                commands, skills, conversation(mode), message, payload);
        assertThat(decision.kind())
                .as("%s：%s 模式 / payload=%s", label, mode, payload)
                .isEqualTo(expected);
        assertThat(decision.slashCommand()).isEqualTo(expectedSlashCommand);
    }
}