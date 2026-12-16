package com.helloai.core.planner.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.core.agent.domain.AgentResult;
import com.helloai.core.agent.domain.AgentTask;
import com.helloai.core.agent.service.PlatformAgentExecutionService;
import com.helloai.core.planner.policy.ChangePlan;
import com.helloai.core.planner.policy.ChangePlanParser;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.planner.policy.RequirementSpecRenderer;
import com.helloai.core.task.port.PlannerAgentRef;
import com.helloai.core.task.port.TaskView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Plan（ChangePlan）生成器（`RT-5`）：需求规格 + 仓库证据 / 现有上下文 → 结构化方案。
 *
 * <p>只做方案生成，不落库、不改需求终稿、不改 TaskGraph 产物。调用失败或输出无法解析时抛
 * {@link BizException}，由既有拆解失败 / 重试协议统一收口（不落半份 Plan）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlannerChangePlanGenerator {

    private static final String PROMPT_TEMPLATE_PATH = "prompts/planner-plan.md";

    private final PlatformAgentExecutionService platformAgentExecutionService;
    private final ObjectMapper objectMapper;

    /**
     * @param evidenceSummary 有界证据摘要；非 GIT 任务由调用方传入显式「无证据」占位
     * @param contextSnapshot 现有上下文快照（只读）
     * @param executionEnv    执行环境声明（未声明时为占位）
     */
    public ChangePlan generate(TaskView task, RequirementSpec requirementSpec, String evidenceSummary,
                               String contextSnapshot, String executionEnv, PlannerAgentRef planner) {
        String prompt = renderPrompt(task, requirementSpec, evidenceSummary, contextSnapshot, executionEnv);
        AgentTask agentTask = AgentTask.builder()
                .systemPrompt("")
                .userPrompt(prompt)
                .context(Map.of("taskId", task.id(), "scene", "planner_change_plan"))
                .requiredCapabilities(Map.of())
                .skills(task.requiredSkills() != null ? task.requiredSkills() : List.of())
                .build();
        long startMs = System.currentTimeMillis();
        AgentResult result = platformAgentExecutionService.executeSync(planner.id(), agentTask);
        long costMs = System.currentTimeMillis() - startMs;
        if (!result.isSuccess()) {
            throw new BizException("Planner 方案 LLM 调用失败: " + result.getErrorMessage());
        }
        ChangePlan plan;
        try {
            plan = ChangePlanParser.parse(objectMapper, result.getOutput());
        } catch (Exception e) {
            throw new BizException("Planner 方案输出解析失败: " + e.getMessage()
                    + "; 原始输出摘要: " + summarize(result.getOutput()));
        }
        log.info("Planner 方案生成完成: taskId={}, plannerAgentId={}, costMs={}, "
                        + "impactedModules={}, contractChanges={}, openDecisions={}",
                task.id(), planner.id(), costMs,
                plan.impactedModules().size(), plan.contractChanges().size(), plan.openDecisions().size());
        return plan;
    }

    private String renderPrompt(TaskView task, RequirementSpec requirementSpec, String evidenceSummary,
                                String contextSnapshot, String executionEnv) {
        ClassPathResource resource = new ClassPathResource(PROMPT_TEMPLATE_PATH);
        if (!resource.exists()) {
            throw new BizException("未找到方案 Prompt 模板: " + PROMPT_TEMPLATE_PATH);
        }
        String template;
        try (InputStream in = resource.getInputStream()) {
            template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new BizException("读取方案 Prompt 模板失败: " + e.getMessage());
        }
        TaskArchetype archetype = task.taskArchetype() != null
                ? task.taskArchetype() : TaskArchetype.DEFAULT();
        return template
                .replace("{{TASK_TITLE}}", task.title() != null ? task.title() : "")
                .replace("{{TASK_DESCRIPTION}}",
                        task.description() != null && !task.description().isBlank()
                                ? task.description() : "（无补充描述，请依据标题生成方案）")
                .replace("{{TASK_ARCHETYPE}}", archetype.name())
                .replace("{{REQUIREMENT_PACKAGE}}", RequirementSpecRenderer.render(requirementSpec))
                .replace("{{EVIDENCE_PACK}}", evidenceSummary != null
                        ? evidenceSummary : "（本任务无仓库证据包）")
                .replace("{{TASK_CONTEXT_SNAPSHOT}}", contextSnapshot != null
                        ? contextSnapshot : "（本次无可用上下文快照）")
                .replace("{{EXECUTION_ENV}}", executionEnv != null
                        ? executionEnv : "（未声明执行环境）");
    }

    private static String summarize(String rawOutput) {
        if (rawOutput == null) {
            return "";
        }
        String text = rawOutput.replaceAll("\\s+", " ").trim();
        return text.length() <= 300 ? text : text.substring(0, 300) + "…";
    }
}
