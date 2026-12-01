package com.helloai.core.planner.intent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.config.GitChangeIntentProperties;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.planner.entity.RequirementConversation;
import com.helloai.core.planner.entity.RequirementMessage;
import com.helloai.core.planner.picker.PlannerAgentPicker;
import com.helloai.core.planner.service.RequirementConversationService;
import com.helloai.core.planner.service.RequirementMessageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 仓库修改意图分析：阈值 / 多仓库 / 无地址 / 解析失败全部降级为 AMBIGUOUS。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("GitIntentAssessor（G-059）")
class GitIntentAssessorTest {

    private static final Long CONVERSATION_ID = 100L;

    @Mock private PlatformAgentExecutionService executionService;
    @Mock private PlannerAgentPicker plannerAgentPicker;
    @Mock private RequirementMessageService messageService;
    @Mock private RequirementConversationService conversationService;

    private GitChangeIntentProperties properties;
    private GitIntentAssessor assessor;

    @BeforeEach
    void setUp() {
        properties = new GitChangeIntentProperties();
        properties.setGitChangeThreshold(0.7);
        assessor = new GitIntentAssessor(executionService, plannerAgentPicker, messageService,
                conversationService, properties, new ObjectMapper());

        RequirementMessage user = new RequirementMessage();
        user.setId(1L);
        user.setRole("user");
        user.setContent("帮我在 https://gitee.com/owner/repo 的根目录加一个 README 示例文件");
        when(messageService.listByConversation(CONVERSATION_ID)).thenReturn(List.of(user));

        AgentProfileSnapshot planner = mock(AgentProfileSnapshot.class);
        when(planner.id()).thenReturn(1L);
        when(plannerAgentPicker.pick(null)).thenReturn(planner);
    }

    private void llmReturns(String output) {
        when(executionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.success(output, "STOP", "stub", 10));
    }

    @Test
    @DisplayName("高置信 + 单仓库 + 改代码 ⇒ MODIFY_REPO，给出 /git-change 建议")
    void highConfidenceModify() {
        llmReturns("""
                {"intent":"MODIFY_REPO",
                 "repoCandidates":[{"url":"https://gitee.com/owner/repo","evidence":"帮我在 … 加一个文件"}],
                 "confidence":0.92,"suggestedCommand":"/git-change https://gitee.com/owner/repo",
                 "why":"明确要求向仓库新增文件"}
                """);

        GitIntentAssessor.Assessment result = assessor.assess(CONVERSATION_ID, null);

        assertThat(result.intent()).isEqualTo(GitIntentAssessor.INTENT_MODIFY_REPO);
        assertThat(result.degraded()).isFalse();
        assertThat(result.suggestedCommand()).contains("/git-change");
        assertThat(result.repoCandidates()).hasSize(1);
    }

    @Test
    @DisplayName("★置信度低于阈值 ⇒ 降级 AMBIGUOUS（不替用户拍板）")
    void lowConfidenceIsAmbiguous() {
        llmReturns("""
                {"intent":"MODIFY_REPO","repoCandidates":[{"url":"https://gitee.com/owner/repo","evidence":"x"}],
                 "confidence":0.55,"suggestedCommand":"/git-change https://gitee.com/owner/repo","why":"可能是改代码"}
                """);

        assertThat(assessor.assess(CONVERSATION_ID, null).intent())
                .isEqualTo(GitIntentAssessor.INTENT_AMBIGUOUS);
    }

    @Test
    @DisplayName("★多仓库未指定 ⇒ 降级 AMBIGUOUS")
    void multipleReposAreAmbiguous() {
        llmReturns("""
                {"intent":"MODIFY_REPO","repoCandidates":[
                   {"url":"https://gitee.com/a/one","evidence":"a"},
                   {"url":"https://gitee.com/b/two","evidence":"b"}],
                 "confidence":0.9,"suggestedCommand":"","why":"两个仓库"}
                """);

        GitIntentAssessor.Assessment result = assessor.assess(CONVERSATION_ID, null);
        assertThat(result.intent()).isEqualTo(GitIntentAssessor.INTENT_AMBIGUOUS);
        assertThat(result.why()).contains("多个仓库");
    }

    @Test
    @DisplayName("MODIFY_REPO 但文本没有仓库地址 ⇒ 降级 AMBIGUOUS")
    void missingRepoUrlIsAmbiguous() {
        llmReturns("""
                {"intent":"MODIFY_REPO","repoCandidates":[],"confidence":0.95,
                 "suggestedCommand":"","why":"要改仓库但没给地址"}
                """);

        GitIntentAssessor.Assessment result = assessor.assess(CONVERSATION_ID, null);
        assertThat(result.intent()).isEqualTo(GitIntentAssessor.INTENT_AMBIGUOUS);
        assertThat(result.why()).contains("仓库地址");
    }

    @Test
    @DisplayName("★工作台转出的需求会话：未显式传选择时，按父助理会话的勾选集合分析")
    void usesForkedMessagesFromParentConversation() {
        RequirementConversation conv = new RequirementConversation();
        conv.setId(CONVERSATION_ID);
        conv.setParentConversationId(200L);
        conv.setForkedMessageIds(List.of(9L));
        when(conversationService.getById(CONVERSATION_ID)).thenReturn(conv);

        RequirementMessage picked = new RequirementMessage();
        picked.setId(9L);
        picked.setRole("user");
        picked.setContent("在 https://gitee.com/owner/repo 里改代码");
        when(messageService.listByConversation(200L)).thenReturn(List.of(picked));
        llmReturns("""
                {"intent":"ANALYZE_REPO","repoCandidates":[{"url":"https://gitee.com/owner/repo","evidence":"改代码"}],
                 "confidence":0.9,"suggestedCommand":"","why":"只读"}
                """);

        assertThat(assessor.assess(CONVERSATION_ID, null).intent())
                .isEqualTo(GitIntentAssessor.INTENT_ANALYZE_REPO);
        verify(messageService).listByConversation(200L);
    }

    @Test
    @DisplayName("只读分析意图 ⇒ ANALYZE_REPO（不触发 git 预检）")
    void analyzeIntentStaysAsIs() {
        llmReturns("""
                {"intent":"ANALYZE_REPO","repoCandidates":[{"url":"https://gitee.com/owner/repo","evidence":"帮我看看"}],
                 "confidence":0.88,"suggestedCommand":"","why":"只读分析"}
                """);

        assertThat(assessor.assess(CONVERSATION_ID, null).intent())
                .isEqualTo(GitIntentAssessor.INTENT_ANALYZE_REPO);
    }

    @Test
    @DisplayName("非 JSON / 模型失败 ⇒ AMBIGUOUS 且 degraded=true（不阻断转任务）")
    void unparseableFallsBackToAmbiguous() {
        llmReturns("我不确定，看起来像改代码？");
        GitIntentAssessor.Assessment unparseable = assessor.assess(CONVERSATION_ID, null);
        assertThat(unparseable.intent()).isEqualTo(GitIntentAssessor.INTENT_AMBIGUOUS);
        assertThat(unparseable.degraded()).isTrue();

        when(executionService.executeSync(anyLong(), any()))
                .thenReturn(AgentResult.failure("timeout", "TIMEOUT", "stub"));
        GitIntentAssessor.Assessment failed = assessor.assess(CONVERSATION_ID, null);
        assertThat(failed.intent()).isEqualTo(GitIntentAssessor.INTENT_AMBIGUOUS);
        assertThat(failed.degraded()).isTrue();
    }

    @Test
    @DisplayName("Markdown 代码块包裹的 JSON 也能解析")
    void parsesJsonInsideCodeFence() {
        llmReturns("""
                ```json
                {"intent":"NO_REPO","repoCandidates":[],"confidence":0.9,"suggestedCommand":"","why":"与仓库无关"}
                ```
                """);

        assertThat(assessor.assess(CONVERSATION_ID, null).intent())
                .isEqualTo(GitIntentAssessor.INTENT_NO_REPO);
    }
}