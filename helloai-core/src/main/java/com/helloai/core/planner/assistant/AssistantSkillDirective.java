package com.helloai.core.planner.assistant;

import com.helloai.core.planner.clarify.SkillDirective;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 助理对话的「本轮技能」指令（PA-11 v2）。
 *
 * <p>需求澄清链路把技能编码进消息前缀（{@code [skill:name]}）由
 * {@link SkillDirective} 解析；助理链路不跑技能轮（不建任务、不进沙箱），
 * 只需要把「用户在本轮选了什么技能」变成一段追加到 system prompt 的约束。
 * 两者共用同一份技能包正文（{@code pkg:<name>} 走 {@link SkillDirective#renderInstruction}），
 * 保证同一技能在两条链路里的规范一致。</p>
 *
 * <p><b>不编造</b>：技能标识不认识时返回空段（本轮退回普通助理问答），
 * 不猜「大概是这个意思」而注入平台并不支持的规范。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AssistantSkillDirective {

    /** 产出型技能包前缀（{@code pkg:archify}）。 */
    public static final String PACKAGE_PREFIX = "pkg:";

    private final SkillDirective skillDirective;

    /**
     * 渲染本轮技能注入段。
     *
     * @param skill 技能标识：{@code planner} / {@code task} / {@code pkg:<技能包名>}；空 → 空串
     * @return 追加到 system prompt 末尾的约束段；无技能或技能不可用时返回空串
     */
    public String render(String skill) {
        if (skill == null || skill.isBlank()) {
            return "";
        }
        String kind = skill.trim();
        // 2026-12-02 CR-9：planner/task 伪技能已从工作台移除；未知标识一律退回普通问答
        if (kind.startsWith(PACKAGE_PREFIX)) {
            String packageName = kind.substring(PACKAGE_PREFIX.length()).trim();
            if (packageName.isEmpty()) {
                return "";
            }
            // 技能包正文与需求澄清链路同源（同一份目录、同一份渲染）
            return skillDirective.renderInstruction(packageName);
        }
        log.warn("助理技能标识不认识，本轮不加技能约束: skill={}", kind);
        return "";
    }
}
