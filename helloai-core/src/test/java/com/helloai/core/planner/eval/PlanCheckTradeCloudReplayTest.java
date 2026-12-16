package com.helloai.core.planner.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskArchetype;
import com.helloai.common.constant.TaskStatus;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.agent.runtime.recon.EvidencePack;
import com.helloai.core.planner.policy.PlanCheckContext;
import com.helloai.core.planner.policy.PlanCheckEvaluator;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.policy.RequirementSpec;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.port.TaskView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("RT-7：trade-cloud 旧草案回放（G5_* 形态规则）")
class PlanCheckTradeCloudReplayTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("7 条旧草案命中纯文档 / 过拆 / 契约不必要 / 静态验收；不适用的重复 uncertainty 与约束复制不误报")
    void replaysTradeCloudBaseline() throws Exception {
        JsonNode baseline = findCase("trade-cloud-baseline");
        RequirementSpec spec = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(mapper.convertValue(baseline.path("requirementPackage"),
                        new TypeReference<Map<String, Object>>() { })),
                baseline.path("taskTitle").asText(), baseline.path("taskDescription").asText());
        TaskView task = new TaskView(2133032037943418881L, baseline.path("taskTitle").asText(),
                baseline.path("taskDescription").asText(), null, null, null, null, null,
                TaskStatus.AWAITING_PLAN_CONFIRM, null, null,
                Map.of(RepoDeclaration.KEY_REPO_URL, "https://example.test/trade-cloud"),
                List.of(), null, null, TaskArchetype.BUILD);
        EvidencePack pack = new EvidencePack("abc", "READY", List.of(),
                List.of(new EvidencePack.ModuleFact("trade-mall", "trade-mall", "pom.xml", "Java",
                                List.of(), List.of(), "abc:trade-mall/pom.xml:1"),
                        new EvidencePack.ModuleFact("trade-ui", "trade-ui", "package.json", "JavaScript",
                                List.of(), List.of(), "abc:trade-ui/package.json:1")),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

        List<SubTaskView> drafts = new ArrayList<>();
        int seq = 0;
        for (JsonNode draftNode : baseline.path("drafts")) {
            seq++;
            Map<String, Object> context = new HashMap<>();
            context.put(SubTaskContextKeys.COVERS, strings(draftNode.path("covers")));
            context.put(SubTaskContextKeys.ENABLING_REASON, draftNode.path("enablingReason").asText(""));
            context.put(SubTaskContextKeys.EVIDENCE_REFS, strings(draftNode.path("evidenceRefs")));
            context.put(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED");
            boolean contract = draftNode.path("contract").asBoolean(false);
            drafts.add(new SubTaskView((long) seq, 2133032037943418881L, SubTaskStatus.PENDING,
                    null, 0, draftNode.path("title").asText(), "内容",
                    draftNode.path("deliverable").asText(), draftNode.path("acceptance").asText(),
                    AcceptanceKind.AUTOMATED, null, context, List.of(), List.of(), null, "MEDIUM",
                    contract ? 1 : null, List.of(), null, null, null, null, null, null, null,
                    "20261116" + String.format("%04d", seq), null));
        }

        List<DraftGateChecker.Finding> findings =
                PlanCheckEvaluator.evaluate(drafts, new PlanCheckContext(task, spec, null, pack));

        assertThat(findings).extracting(DraftGateChecker.Finding::ruleId)
                .contains(DraftGateChecker.G5_PURE_DOC_DRAFT,
                        DraftGateChecker.G5_OVER_SPLIT,
                        DraftGateChecker.G5_CONTRACT_UNNECESSARY,
                        DraftGateChecker.G5_STATIC_ACCEPTANCE)
                .doesNotContain(DraftGateChecker.G5_DUPLICATE_UNCERTAINTY,
                        DraftGateChecker.G5_INLINE_CONSTRAINT_COPY);
        // RT-10 评测口径固化：未覆盖 / 无归属 / 证据缺失 / 过度拆分必须可量化。
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G3A_COVERAGE_GAP))
                .hasSize(7);
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G3A_TASK_UNATTRIBUTED))
                .hasSize(7);
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G6_EVIDENCE_MISSING))
                .hasSize(5);
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_OVER_SPLIT))
                .hasSize(1);
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_CONTRACT_UNNECESSARY))
                .hasSize(1);
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G5_STATIC_ACCEPTANCE))
                .hasSize(5);
        assertThat(findings).filteredOn(f -> f.ruleId().equals(DraftGateChecker.G6_UNK_UNOWNED))
                .hasSize(7);
    }

    private JsonNode findCase(String id) throws Exception {
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("planner-eval/cases.json")) {
            assertThat(in).as("评测夹具必须存在").isNotNull();
            for (JsonNode node : mapper.readTree(in)) {
                if (id.equals(node.path("id").asText())) {
                    return node;
                }
            }
        }
        throw new IllegalStateException("未找到用例: " + id);
    }

    private static List<String> strings(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (item.isTextual() && !item.asText().isBlank()) {
                values.add(item.asText());
            }
        }
        return List.copyOf(values);
    }
}
