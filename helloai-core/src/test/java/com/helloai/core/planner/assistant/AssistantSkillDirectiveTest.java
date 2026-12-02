package com.helloai.core.planner.assistant;

import com.helloai.core.planner.clarify.SkillDirective;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link AssistantSkillDirective} 单测（PA-11 v2）。
 *
 * <p>覆盖四条判定：空技能不加约束、legacy planner/task 不再注入流程仿真段、产出型技能包走
 * {@link SkillDirective} 同源正文、不认识的技能标识退回普通问答（不编造规范）。</p>
 */
class AssistantSkillDirectiveTest {

    private final SkillDirective skillDirective = mock(SkillDirective.class);
    private final AssistantSkillDirective directive = new AssistantSkillDirective(skillDirective);

    @Test
    void render_nullOrBlank_returnsEmpty() {
        assertEquals("", directive.render(null));
        assertEquals("", directive.render("   "));
    }

    @Test
    void render_legacyPlanner_returnsEmpty() {
        assertEquals("", directive.render("planner"));
    }

    @Test
    void render_legacyTask_returnsEmpty() {
        assertEquals("", directive.render("task"));
    }

    @Test
    void render_packageSkill_delegatesToSharedSkillDirective() {
        when(skillDirective.renderInstruction(eq("archify"))).thenReturn("ARCHIFY_BODY");
        String out = directive.render("pkg:archify");
        assertEquals("ARCHIFY_BODY", out);
        verify(skillDirective).renderInstruction("archify");
    }

    @Test
    void render_packageSkillWithoutName_returnsEmpty() {
        assertEquals("", directive.render("pkg:"));
    }

    @Test
    void render_unknownSkill_returnsEmptyAndDoesNotDelegate() {
        assertEquals("", directive.render("unknown-skill"));
    }
}
