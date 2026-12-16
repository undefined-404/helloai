package com.helloai.core.planner.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.planner.policy.TaskContextKeys;
import com.helloai.core.planner.port.PlanReviewView;
import com.helloai.core.planner.service.impl.PlanDecisionServiceImpl;
import com.helloai.core.planner.support.PlanCheckContextProvider;
import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.service.TaskService;
import com.helloai.core.task.service.TaskTimelineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PlanDecisionService（方案待拍板）")
class PlanDecisionServiceTest {

    private static final long TASK_ID = 100L;
    private static final String UNKNOWN_TEXT = "trade-cloud 商品表结构";

    @Mock
    private TaskService taskService;
    @Mock
    private PlanCheckContextProvider planCheckContextProvider;
    @Mock
    private PlannerAnalysisService plannerAnalysisService;
    @Mock
    private PlanReviewService planReviewService;
    @Mock
    private TaskTimelineService taskTimelineService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private PlanDecisionService service;

    @BeforeEach
    void setUp() {
        service = new PlanDecisionServiceImpl(taskService, planCheckContextProvider,
                plannerAnalysisService, planReviewService, taskTimelineService, objectMapper);
    }

    @Test
    @DisplayName("DECISION：写入规划输入副本的 decisions 与 spec 快照，重新自检并返回新视图")
    void resolvesDecision() {
        TaskView task = task();
        RequirementSpec spec = spec();
        when(taskService.getView(TASK_ID)).thenReturn(task);
        when(planCheckContextProvider.requirementSpecOf(task)).thenReturn(spec);
        when(planReviewService.getByTaskId(TASK_ID)).thenReturn(emptyView());

        PlanReviewView view = service.resolve(TASK_ID, List.of(new PlanDecisionService.Decision(
                "UNK-001", "DECISION", "以 product_sku / product_snapshot / product_stock 为准",
                "仓库 V3.0 数据模型")));

        assertThat(view).isNotNull();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(taskService).updateContext(eq(TASK_ID), captor.capture());
        assertThat(captor.getValue()).containsOnlyKeys(
                TaskContextKeys.REQUIREMENT_SPEC, TaskContextKeys.REQUIREMENT_PACKAGE);
        @SuppressWarnings("unchecked")
        Map<String, Object> pkg = (Map<String, Object>) captor.getValue()
                .get(TaskContextKeys.REQUIREMENT_PACKAGE);
        assertThat((List<?>) pkg.get("decisions")).singleElement().satisfies(item -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> decision = (Map<String, Object>) item;
            assertThat(decision).containsEntry("topic", UNKNOWN_TEXT)
                    .containsEntry("choice", "以 product_sku / product_snapshot / product_stock 为准");
            assertThat(String.valueOf(decision.get("reason"))).contains("[user]", "UNK-001");
        });
        @SuppressWarnings("unchecked")
        RequirementSpec updated = objectMapper.convertValue(
                captor.getValue().get(TaskContextKeys.REQUIREMENT_SPEC), RequirementSpec.class);
        assertThat(updated.acceptsUnknown(new RequirementSpec.RequirementItem("UNK-001", UNKNOWN_TEXT)))
                .isTrue();
        verify(plannerAnalysisService).recheckPlanDrafts(TASK_ID);
        verify(planReviewService).getByTaskId(TASK_ID);
        ArgumentCaptor<Map<String, Object>> timeline = ArgumentCaptor.forClass(Map.class);
        verify(taskTimelineService).recordEvent(eq(TASK_ID), isNull(),
                eq(TimelineEventCode.TASK_PLAN_DECISION_RESOLVED.code()),
                eq(AgentRole.PLANNER), isNull(), timeline.capture());
        assertThat((List<?>) timeline.getValue().get("items")).singleElement()
                .satisfies(item -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> itemMap = (Map<String, Object>) item;
                    assertThat(itemMap)
                            .containsEntry("requirementRef", "UNK-001")
                            .containsEntry("mode", "DECISION");
                });
    }

    @Test
    @DisplayName("ASSUMPTION：写入规划输入副本的 assumptions，并被视为 accepted")
    void resolvesAsAssumption() {
        TaskView task = task();
        RequirementSpec spec = spec();
        when(taskService.getView(TASK_ID)).thenReturn(task);
        when(planCheckContextProvider.requirementSpecOf(task)).thenReturn(spec);
        when(planReviewService.getByTaskId(TASK_ID)).thenReturn(emptyView());

        service.resolve(TASK_ID, List.of(new PlanDecisionService.Decision(
                "UNK-001", "assumption", "暂按已有表结构实现，执行前核对 DDL", "用户显式接受")));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(taskService).updateContext(eq(TASK_ID), captor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> pkg = (Map<String, Object>) captor.getValue()
                .get(TaskContextKeys.REQUIREMENT_PACKAGE);
        assertThat((List<?>) pkg.get("assumptions"))
                .anySatisfy(item -> assertThat(String.valueOf(item))
                        .contains(UNKNOWN_TEXT).contains("采用假设"));
        @SuppressWarnings("unchecked")
        RequirementSpec updated = objectMapper.convertValue(
                captor.getValue().get(TaskContextKeys.REQUIREMENT_SPEC), RequirementSpec.class);
        assertThat(updated.acceptsUnknown(new RequirementSpec.RequirementItem("UNK-001", UNKNOWN_TEXT)))
                .isTrue();
    }

    @Test
    @DisplayName("非法 mode / 未决项不存在：400，不写 context")
    void rejectsInvalidCommands() {
        TaskView task = task();
        RequirementSpec spec = spec();
        when(taskService.getView(TASK_ID)).thenReturn(task);
        when(planCheckContextProvider.requirementSpecOf(task)).thenReturn(spec);

        assertThatThrownBy(() -> service.resolve(TASK_ID, List.of(new PlanDecisionService.Decision(
                "UNK-001", "WHATEVER", "answer", null))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不支持的未决项处理方式");
        assertThatThrownBy(() -> service.resolve(TASK_ID, List.of(new PlanDecisionService.Decision(
                "UNK-999", "DECISION", "answer", null))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("未决项不存在");
        verify(taskService, never()).updateContext(eq(TASK_ID), anyMap());
        verify(plannerAnalysisService, never()).recheckPlanDrafts(TASK_ID);
    }

    @Test
    @DisplayName("非待确认状态：400，不写 context")
    void rejectsNonAwaitingTask() {
        TaskView task = new TaskView(TASK_ID, "商品导入", "描述", null, null, null, null, null,
                TaskStatus.PENDING, null, null, Map.of(), List.of(), null, null, TaskArchetype.BUILD);
        when(taskService.getView(TASK_ID)).thenReturn(task);

        assertThatThrownBy(() -> service.resolve(TASK_ID, List.of(new PlanDecisionService.Decision(
                "UNK-001", "DECISION", "answer", null))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("待确认");
        verify(taskService, never()).updateContext(eq(TASK_ID), anyMap());
    }

    private static TaskView task() {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put(TaskContextKeys.REQUIREMENT_PACKAGE, Map.of(
                "goal", "商品导入",
                "openQuestions", List.of(UNKNOWN_TEXT)));
        return new TaskView(TASK_ID, "商品导入", "描述", null, null, null, null, null,
                TaskStatus.AWAITING_PLAN_CONFIRM, null, null, context, List.of(), null, null,
                TaskArchetype.BUILD);
    }

    private static RequirementSpec spec() {
        return RequirementSpec.fromPackage(RequirementPackageParser.parse(Map.of(
                "goal", "商品导入", "openQuestions", List.of(UNKNOWN_TEXT))), "商品导入", "描述");
    }

    private static PlanReviewView emptyView() {
        return new PlanReviewView(TASK_ID, "FINAL", 1, null, null, null, List.of(), List.of());
    }
}
