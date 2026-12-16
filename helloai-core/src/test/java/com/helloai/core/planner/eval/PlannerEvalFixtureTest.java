package com.helloai.core.planner.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.planner.policy.RequirementCoverage;
import com.helloai.core.planner.policy.RequirementPackageParser;
import com.helloai.core.planner.policy.RequirementSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * `RT-1`：需求转任务评测夹具与离线指标（不调用 LLM、不改变生产链路）。
 *
 * <p>夹具是对既有样本的静态快照；指标计算是确定性的，供后续每次改动前后对照。
 * 基线值只描述夹具，不代表模型未来输出必须固定成同样条数。</p>
 */
@DisplayName("需求转任务评测夹具（RT-1）")
class PlannerEvalFixtureTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("trade-cloud 基线：7 条草案、0 声明覆盖、1 契约、2 静态验收、1 纯文档")
    void tradeCloudBaseline() throws Exception {
        CaseMetrics metrics = evaluate(findCase("trade-cloud-baseline"));

        assertThat(metrics.taskCount()).isEqualTo(7);
        assertThat(metrics.targetCount()).isEqualTo(7);
        assertThat(metrics.coveredCount()).isZero();
        assertThat(metrics.uncoveredRequirementCount()).isEqualTo(7);
        assertThat(metrics.tasksWithoutCoverage()).isEqualTo(7);
        assertThat(metrics.contractTasks()).isEqualTo(1);
        assertThat(metrics.pureDocTasks()).isEqualTo(1);
        assertThat(metrics.staticAcceptanceTasks()).isEqualTo(2);
        assertThat(metrics.evidenceRefTasks()).isZero();
        assertThat(metrics.verificationTasks()).isEqualTo(7);
        assertThat(metrics.openQuestionCount()).isEqualTo(7);
    }

    @Test
    @DisplayName("简单任务与跨服务任务可按 covers 得到完整覆盖；无需求包生成 RAW 规格")
    void coverageAndRawCases() throws Exception {
        CaseMetrics simple = evaluate(findCase("simple-single-task"));
        assertThat(simple.taskCount()).isEqualTo(1);
        assertThat(simple.targetCount()).isEqualTo(2);
        assertThat(simple.coveredCount()).isEqualTo(2);
        assertThat(simple.uncoveredRequirementCount()).isZero();
        assertThat(simple.tasksWithoutCoverage()).isZero();
        assertThat(simple.evidenceRefTasks()).isEqualTo(1);

        CaseMetrics multi = evaluate(findCase("multi-service"));
        assertThat(multi.targetCount()).isEqualTo(4);
        assertThat(multi.coveredCount()).isEqualTo(4);
        assertThat(multi.uncoveredRequirementCount()).isZero();

        JsonNode rawCase = findCase("no-requirement-package");
        CaseMetrics raw = evaluate(rawCase);
        assertThat(raw.specSource()).isEqualTo("RAW");
        assertThat(raw.targetCount()).isEqualTo(1);
        assertThat(raw.archetype()).isEqualTo("DOCUMENT");
    }

    @Test
    @DisplayName("非代码文档不被标成 BUILD 纯文档；存量无 covers 不得算覆盖")
    void nonCodeAndLegacyCases() throws Exception {
        CaseMetrics document = evaluate(findCase("non-code-document"));
        assertThat(document.archetype()).isEqualTo("DOCUMENT");
        assertThat(document.pureDocTasks()).isZero();
        assertThat(document.targetCount()).isEqualTo(4);
        assertThat(document.coveredCount()).isEqualTo(4);

        CaseMetrics legacy = evaluate(findCase("legacy-no-covers"));
        assertThat(legacy.targetCount()).isEqualTo(3);
        assertThat(legacy.coveredCount()).isZero();
        assertThat(legacy.uncoveredRequirementCount()).isEqualTo(3);
        assertThat(legacy.tasksWithoutCoverage()).isEqualTo(1);

        CaseMetrics highImpact = evaluate(findCase("high-impact-open-question"));
        assertThat(highImpact.openQuestionCount()).isEqualTo(1);
        assertThat(highImpact.targetCount()).isEqualTo(2);
        assertThat(highImpact.coveredCount()).isEqualTo(2);
    }

    private JsonNode loadCases() throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("planner-eval/cases.json")) {
            assertThat(in).as("评测夹具必须存在: planner-eval/cases.json").isNotNull();
            return MAPPER.readTree(in);
        }
    }

    private JsonNode findCase(String id) throws Exception {
        for (JsonNode node : loadCases()) {
            if (id.equals(node.path("id").asText())) {
                return node;
            }
        }
        throw new AssertionError("未找到评测用例: " + id);
    }

    private CaseMetrics evaluate(JsonNode node) throws Exception {
        String taskTitle = node.path("taskTitle").asText(null);
        String taskDescription = node.path("taskDescription").asText(null);
        String archetype = node.path("archetype").asText("");
        JsonNode pkgNode = node.path("requirementPackage");
        Map<String, Object> pkgMap = pkgNode.isObject()
                ? MAPPER.convertValue(pkgNode, new TypeReference<Map<String, Object>>() { })
                : Map.of();
        RequirementSpec spec = RequirementSpec.fromPackage(
                RequirementPackageParser.parse(pkgMap), taskTitle, taskDescription);
        List<RequirementCoverage.TaskCoverage> tasks = new ArrayList<>();
        int pureDoc = 0;
        int contract = 0;
        int staticAcceptance = 0;
        int evidenceRefTasks = 0;
        int verification = 0;
        for (JsonNode draft : node.path("drafts")) {
            tasks.add(new RequirementCoverage.TaskCoverage(
                    draft.path("title").asText(""),
                    textList(draft.get("covers")),
                    draft.path("enablingReason").asText(null)));
            if (draft.path("contract").asBoolean(false)) {
                contract++;
            }
            if (draft.path("labels").path("pureDoc").asBoolean(false)) {
                pureDoc++;
            }
            if (draft.path("labels").path("staticAcceptance").asBoolean(false)) {
                staticAcceptance++;
            }
            if (!textList(draft.get("evidenceRefs")).isEmpty()) {
                evidenceRefTasks++;
            }
            if (!draft.path("acceptance").asText("").isBlank()) {
                verification++;
            }
        }
        RequirementCoverage.Result coverage = RequirementCoverage.evaluate(spec, tasks);
        int targetCount = spec.coverTargets().size();
        return new CaseMetrics(
                spec.source().name(),
                archetype,
                tasks.size(),
                targetCount,
                targetCount - coverage.uncoveredRequirementIds().size(),
                coverage.uncoveredRequirementIds().size(),
                coverage.tasksWithoutCoverage().size(),
                coverage.invalidIds().size(),
                pureDoc,
                contract,
                staticAcceptance,
                evidenceRefTasks,
                verification,
                spec.openQuestions().size());
    }

    private static List<String> textList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (item.isTextual() && !item.asText().isBlank()) {
                values.add(item.asText().trim());
            }
        }
        return List.copyOf(values);
    }

    private record CaseMetrics(
            String specSource,
            String archetype,
            int taskCount,
            int targetCount,
            int coveredCount,
            int uncoveredRequirementCount,
            int tasksWithoutCoverage,
            int invalidIdCount,
            int pureDocTasks,
            int contractTasks,
            int staticAcceptanceTasks,
            int evidenceRefTasks,
            int verificationTasks,
            int openQuestionCount) {
    }
}
