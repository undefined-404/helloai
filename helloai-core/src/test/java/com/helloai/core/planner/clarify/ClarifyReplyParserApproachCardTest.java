package com.helloai.core.planner.clarify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.planner.entity.RequirementMessage;
import com.helloai.core.planner.policy.RequirementPackage;
import com.helloai.core.planner.service.RequirementClarifyService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SP-2 方案卡构造与 payload 读取")
class ClarifyReplyParserApproachCardTest {

    private final ClarifyReplyParser parser = new ClarifyReplyParser(new ObjectMapper());

    @Test
    @DisplayName("方案卡：单题 id=approach，value=approach.id，推荐项至多一个")
    void buildsCardFromPackage() {
        RequirementPackage pkg = pkg(
                List.of(
                        new RequirementPackage.Approach("A", "批处理", "夜间跑", List.of("延迟高")),
                        new RequirementPackage.Approach("B", "实时", "流式处理", List.of("成本高"))),
                new RequirementPackage.SelectedApproach("A", RequirementPackage.SOURCE_LLM_INFERRED, "简单"));

        RequirementClarifyService.ClarifyReply card = parser.buildApproachCard(pkg);

        assertThat(card.getType()).isEqualTo("question");
        assertThat(card.getMode()).isEqualTo(ClarifyReplyParser.MODE_STRUCTURED);
        assertThat(card.getQuestions()).hasSize(1);
        RequirementClarifyService.ClarifyQuestion question = card.getQuestions().get(0);
        assertThat(question.getId()).isEqualTo("approach");
        assertThat(question.getAllowCustom()).isTrue();
        assertThat(question.getOptions()).extracting(RequirementClarifyService.ClarifyOption::getValue)
                .containsExactly("A", "B");
        assertThat(question.getOptions().get(0).getLabel())
                .contains("批处理").contains("夜间跑").contains("延迟高");
        assertThat(question.getOptions()).filteredOn(o -> Boolean.TRUE.equals(o.getRecommended()))
                .extracting(RequirementClarifyService.ClarifyOption::getValue)
                .containsExactly("A");
    }

    @Test
    @DisplayName("方案卡：无已选方案时不置推荐项")
    void noRecommendationWithoutSelectedApproach() {
        RequirementClarifyService.ClarifyReply card = parser.buildApproachCard(pkg(
                List.of(
                        new RequirementPackage.Approach("A", "批处理", null, List.of()),
                        new RequirementPackage.Approach("B", "实时", null, List.of())),
                null));

        assertThat(card.getQuestions().get(0).getOptions())
                .noneMatch(o -> Boolean.TRUE.equals(o.getRecommended()));
    }

    @Test
    @DisplayName("用户选择快照：只认最近一条 questionId=approach 的 values")
    void readsLatestApproachSelections() {
        List<RequirementMessage> messages = List.of(
                message("user", null, "{\"selections\":[{\"questionId\":\"approach\",\"values\":[\"A\"]}]}"),
                message("assistant", null, "{\"questions\":[{\"id\":\"approach\"}]}"),
                message("user", null, "{\"selections\":[{\"questionId\":\"scope\",\"values\":[\"x\"]},"
                        + "{\"questionId\":\"approach\",\"values\":[\"B\"]}]}"));

        assertThat(parser.latestApproachSelections(messages)).containsExactly("B");
    }

    @Test
    @DisplayName("用户选择快照：无 approach 记录 → 空列表")
    void noApproachSelections() {
        List<RequirementMessage> messages = List.of(
                message("user", null, "{\"selections\":[{\"questionId\":\"scope\",\"values\":[\"x\"]}]}"));

        assertThat(parser.latestApproachSelections(messages)).isEmpty();
    }

    @Test
    @DisplayName("既往方案卡：助手 payload 的 questions[].id=approach")
    void detectsPriorApproachCard() {
        assertThat(parser.hasApproachCard(List.of(
                message("assistant", null, "{\"questions\":[{\"id\":\"q1\"}]}"),
                message("assistant", null, "{\"questions\":[{\"id\":\"approach\"}]}")))).isTrue();

        assertThat(parser.hasApproachCard(List.of(
                message("assistant", null, "{\"questions\":[{\"id\":\"q1\"}]}")))).isFalse();
        assertThat(parser.hasApproachCard(null)).isFalse();
    }

    private static RequirementPackage pkg(List<RequirementPackage.Approach> approaches,
                                          RequirementPackage.SelectedApproach selected) {
        return new RequirementPackage(null, List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), approaches, selected, List.of());
    }

    private static RequirementMessage message(String role, String content, String payload) {
        RequirementMessage message = new RequirementMessage();
        message.setRole(role);
        message.setContent(content);
        message.setPayload(payload);
        return message;
    }
}
