package com.helloai.core.planner.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskStatus;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.domain.AgentTask;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.planner.policy.ChangePlan;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.task.port.PlannerAgentRef;
import com.helloai.core.task.port.TaskView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PlannerChangePlanGenerator（RT-5）")
class PlannerChangePlanGeneratorTest {

    @Mock
    private PlatformAgentExecutionService platformAgentExecutionService;

    private PlannerChangePlanGenerator generator;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        generator = new PlannerChangePlanGenerator(platformAgentExecutionService, mapper);
    }

    @Test
    @DisplayName("需求规格 + 证据 / 上下文渲染进方案 Prompt，并解析出 ChangePlan")
    void generatesPlanWithRequirementSpecAndEvidence() {
        TaskView task = new TaskView(100L, "商品导入发布", "需要同步仓库", null, null, null, null, null,
                TaskStatus.PLANNING, null, null, Map.of(), List.of("eng-doc-standard"),
                null, null, TaskArchetype.BUILD);
        RequirementSpec spec = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(Map.of(
                        "goal", "商品导入发布",
                        "scope", List.of("导入商品"),
                        "acceptanceCriteria", List.of("导入成功后商城可见"))),
                task.title(), task.description());
        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success("""
                        {"goal":"商品导入发布","nonGoals":["不做 UI 改造"],
                         "approach":"复用现有导入入口",
                         "impactedModules":[{"name":"trade-mall","impact":"新增导入接口",
                           "evidenceRef":"abc:pom.xml:1"}],
                         "contractChanges":[],"risks":[],"verificationStrategy":"运行导入测试",
                         "openDecisions":[{"question":"是否需要缓存","impact":"HIGH","requirementRef":"UNK-001"}]}
                        """, "stop", "llm", 100));

        ChangePlan plan = generator.generate(task, spec, "status：PARTIAL；abc:pom.xml:1",
                "- 上下文快照", "- 执行环境已声明", new PlannerAgentRef(9L, "planner"));

        ArgumentCaptor<AgentTask> captor = ArgumentCaptor.forClass(AgentTask.class);
        verify(platformAgentExecutionService).executeSync(eq(9L), captor.capture());
        String prompt = captor.getValue().getUserPrompt();
        assertThat(prompt)
                .contains("商品导入发布")
                .contains("需要同步仓库")
                .contains("BUILD")
                .contains("[R-001] 导入商品")
                .contains("[AC-001] 导入成功后商城可见")
                .contains("status：PARTIAL；abc:pom.xml:1")
                .contains("- 上下文快照")
                .contains("- 执行环境已声明")
                .doesNotContain("{{");
        assertThat(captor.getValue().getContext())
                .containsEntry("scene", "planner_change_plan");
        assertThat(plan.goal()).isEqualTo("商品导入发布");
        assertThat(plan.openDecisions()).hasSize(1);
    }

    @Test
    @DisplayName("方案 LLM 失败 / 输出不可解析 → BizException（并入既有失败路径）")
    void failsLoudlyOnLlmOrParseFailure() {
        TaskView task = new TaskView(100L, "商品导入发布", "描述", null, null, null, null, null,
                TaskStatus.PLANNING, null, null, Map.of(), List.of(), null, null, TaskArchetype.BUILD);
        RequirementSpec spec = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(Map.of("goal", "商品导入发布")), task.title(), task.description());
        PlannerAgentRef planner = new PlannerAgentRef(9L, "planner");

        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.failure("provider timeout", "stop", "llm"));
        assertThatThrownBy(() -> generator.generate(task, spec, "无证据", "无快照", "未声明", planner))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("方案 LLM 调用失败");

        when(platformAgentExecutionService.executeSync(anyLong(), any(AgentTask.class)))
                .thenReturn(AgentResult.success("not json", "stop", "llm", 10));
        assertThatThrownBy(() -> generator.generate(task, spec, "无证据", "无快照", "未声明", planner))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("方案输出解析失败");
    }
}
