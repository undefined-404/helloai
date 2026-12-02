package com.helloai.core.planner.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.agent.port.SemanticJudgePort;
import com.helloai.core.task.port.SubTaskView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 语义门 `G4_UNSATISFIABLE_CONTRACT` 的判据测试。
 *
 * <p><b>不打桩整类</b>：要测的是「模型输出 → findings」这条映射链与三种降级路径，
 * mock 掉 gate 就只剩「调用发生过」这一个事实。模型本身用端口替身（lambda），不联网。</p>
 */
@DisplayName("SemanticContractGate（语义门 G4）")
class SemanticContractGateTest {

    private static final Long TASK_ID = 200L;
    private static final Long PLANNER_AGENT_ID = 9001L;

    private final ObjectMapper objectMapper = new ObjectMapper();

    // ── 夹具 ─────────────────────────────────────────────────────

    private SubTaskView draft(long id, String code, String acceptance, String constraints, List<Long> dependsOn) {
        return draft(id, code, acceptance, constraints, dependsOn, Map.of("plannerAgentId", PLANNER_AGENT_ID));
    }

    private SubTaskView draft(long id, String code, String acceptance, String constraints, List<Long> dependsOn,
                              Map<String, Object> context) {
        return new SubTaskView(id, TASK_ID, SubTaskStatus.PENDING, null, null, "子任务" + id, "内容描述", "交付物完整清单", acceptance, null, constraints, context, List.of(), dependsOn, null, null, null, List.of(), null, null, null, null, null, null, null, code);
    }

    private Map<String, Object> scope(String create, String modify) {
        return Map.of("plannerAgentId", PLANNER_AGENT_ID,
                SubTaskContextKeys.FILE_SCOPE, Map.of("create", List.of(create), "modify", List.of(modify)));
    }

    /** 单条上游 → 下游的最小 DAG：1（约束「不得引用外部资料」）← 2（验收「必须附 URL」）。 */
    private List<SubTaskView> twoDrafts() {
        return List.of(
                draft(1L, "202611090001", "运行 X 命令输出预期 Y", "不得引用任何外部资料，不得联网检索", List.of()),
                draft(2L, "202611090001-001", "必须引用至少 3 条外部资料并附可打开 URL",
                        "不得编造未确认的事实", List.of(1L)));
    }

    private SemanticContractGate gate(SemanticJudgePort port) {
        return new SemanticContractGate(port, objectMapper);
    }

    /** 走真实 expected pairs 计算链渲染材料（不另造测试专用入口）。 */
    private String promptOf(SemanticContractGate g, List<SubTaskView> drafts) throws Exception {
        List<SemanticContractGate.Node> nodes = g.buildNodes(drafts);
        return g.renderUserPrompt(g.buildScanPairs(drafts, nodes));
    }

    // ── 解析 ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("模型输出解析")
    class Parse {

        @Test
        @DisplayName("约定 JSON → 冲突逐字段解析")
        void shouldParseConflict() {
            String raw = "{\"conflicts\":[{\"draftRef\":\"202611090001-001\",\"upstreamRef\":\"202611090001\","
                    + "\"acceptanceQuote\":\"必须附 URL\",\"constraintQuote\":\"不得引用外部资料\","
                    + "\"reason\":\"下游要外部资料，上游禁止\"}]}";
            SemanticContractGate g = gate((a, s, u) -> "");
            List<SemanticContractGate.Conflict> conflicts = g.parse(raw, g.buildNodes(twoDrafts()));

            assertThat(conflicts).hasSize(1);
            assertThat(conflicts.get(0).draftRef()).isEqualTo("202611090001-001");
            assertThat(conflicts.get(0).upstreamRef()).isEqualTo("202611090001");
            assertThat(conflicts.get(0).reason()).contains("上游禁止");
        }

        @Test
        @DisplayName("空数组 → 无冲突（不是「解析失败」）")
        void shouldParseEmpty() {
            SemanticContractGate g = gate((a, s, u) -> "");
            assertThat(g.parse("{\"conflicts\":[]}", g.buildNodes(twoDrafts()))).isEmpty();
        }

        @Test
        @DisplayName("带前后说明文字 / 代码围栏 → 仍能取出 JSON")
        void shouldTolerateProseAndFence() {
            SemanticContractGate g = gate((a, s, u) -> "");
            String raw = "判定结果如下：\n```json\n{\"conflicts\":[]}\n```\n以上。";
            assertThat(g.parse(raw, g.buildNodes(twoDrafts()))).isEmpty();
        }

        @Test
        @DisplayName("不是 JSON / 缺 conflicts 数组 → null（按「未执行」处理，不是「无冲突」）")
        void shouldReturnNullWhenNotJson() {
            SemanticContractGate g = gate((a, s, u) -> "");
            List<SemanticContractGate.Node> nodes = g.buildNodes(twoDrafts());
            assertThat(g.parse("没有冲突", nodes)).isNull();
            assertThat(g.parse("{\"result\":[]}", nodes)).isNull();
            assertThat(g.parse("", nodes)).isNull();
        }

        @Test
        @DisplayName("draftRef 不在本批 → 丢弃（否则会得到用户无法定位的 blocking）")
        void shouldDropUnknownRef() {
            SemanticContractGate g = gate((a, s, u) -> "");
            String raw = "{\"conflicts\":[{\"draftRef\":\"子任务2\",\"upstreamRef\":\"202611090001\","
                    + "\"acceptanceQuote\":\"x\",\"constraintQuote\":\"y\",\"reason\":\"z\"}]}";
            assertThat(g.parse(raw, g.buildNodes(twoDrafts()))).isEmpty();
        }

        @Test
        @DisplayName("draftRef 与 upstreamRef 相同 → 丢弃（自撞不是「上游约束」）")
        void shouldDropSelfReference() {
            SemanticContractGate g = gate((a, s, u) -> "");
            String raw = "{\"conflicts\":[{\"draftRef\":\"202611090001\",\"upstreamRef\":\"202611090001\","
                    + "\"acceptanceQuote\":\"x\",\"constraintQuote\":\"y\",\"reason\":\"z\"}]}";
            assertThat(g.parse(raw, g.buildNodes(twoDrafts()))).isEmpty();
        }
    }

    // ── 材料装配 ─────────────────────────────────────────────────

    @Nested
    @DisplayName("判定材料装配")
    class Prompt {

        @Test
        @DisplayName("依赖对材料：A/B 双方 Ref、关系与两侧原文可见")
        void shouldRenderDependencyPair() throws Exception {
            SemanticContractGate g = gate((a, s, u) -> "");
            String prompt = promptOf(g, twoDrafts());

            assertThat(prompt).contains("### Pair 1 | A: 202611090001");
            assertThat(prompt).contains("B: 202611090001-001");
            assertThat(prompt).contains("关系：依赖（A 为上游）");
            assertThat(prompt).contains("A 约束：不得引用任何外部资料");
            assertThat(prompt).contains("B 验收：必须引用至少 3 条外部资料");
            // 模板占位符必须被替换掉，否则模型看到的是 {{PAIRS}}
            assertThat(prompt).doesNotContain("{{PAIRS}}");
        }

        @Test
        @DisplayName("传递上游：A ← B ← C 时，A→C 也作为独立扫描对出现")
        void shouldIncludeTransitivePair() throws Exception {
            List<SubTaskView> drafts = List.of(
                    draft(1L, "202611090001", "验收A", "不得引用外部资料", List.of()),
                    draft(2L, "202611090001-001", "验收B", "数据须来自内部台账", List.of(1L)),
                    draft(3L, "202611090001-001-001", "必须附 3 条外部 URL", "无", List.of(2L)));
            SemanticContractGate g = gate((a, s, u) -> "");
            String prompt = promptOf(g, drafts);

            assertThat(prompt).contains("A: 202611090001");
            assertThat(prompt).contains("B: 202611090001-001-001");
            assertThat(prompt).contains("不得引用外部资料");
        }

        @Test
        @DisplayName("共享文件对：可并行且路径交集 → 进材料并标注共享路径")
        void shouldRenderSharedFilePair() throws Exception {
            List<SubTaskView> drafts = List.of(
                    draft(1L, "202611090001", "验收A", "约束A", List.of(), scope("src/Foo.java", "pom.xml")),
                    draft(2L, "202611090002", "验收B", "约束B", List.of(), scope("docs/readme.md", "POM.XML")));
            SemanticContractGate g = gate((a, s, u) -> "");
            String prompt = promptOf(g, drafts);

            assertThat(prompt).contains("关系：共享文件（可并行）");
            assertThat(prompt).contains("共享路径：pom.xml");
        }
    }

    // ── Expected pairs ───────────────────────────────────────────

    @Nested
    @DisplayName("expected pairs 机械计算")
    class ExpectedPairs {

        @Test
        @DisplayName("依赖传递闭包：A←B←C → (A,B)/(B,C)/(A,C) 三对")
        void shouldComputeTransitiveDependencyPairs() {
            List<SubTaskView> drafts = List.of(
                    draft(1L, "202611090001", "验收A", "约束A", List.of()),
                    draft(2L, "202611090001-001", "验收B", "约束B", List.of(1L)),
                    draft(3L, "202611090001-001-001", "验收C", "约束C", List.of(2L)));
            SemanticContractGate g = gate((a, s, u) -> "");
            List<SemanticContractGate.ScanPair> pairs =
                    g.buildScanPairs(drafts, g.buildNodes(drafts));

            assertThat(pairs).hasSize(3);
            assertThat(pairs.get(0).dependency()).isTrue();
            assertThat(pairs.get(0).a().ref()).isEqualTo("202611090001");
            assertThat(pairs.get(0).b().ref()).isEqualTo("202611090001-001");
        }

        @Test
        @DisplayName("共享文件对：路径规范化后交集非空；有依赖路径的平行对不算共享文件对")
        void shouldComputeSharedFilePairsOnlyWhenParallel() {
            List<SubTaskView> drafts = List.of(
                    draft(1L, "202611090001", "验收A", "约束A", List.of(), scope("src/Foo.java", "pom.xml")),
                    draft(2L, "202611090002", "验收B", "约束B", List.of(), scope("docs/readme.md", "POM.XML")),
                    draft(3L, "202611090003", "验收C", "约束C", List.of(1L), scope("src/Foo.java", "other.xml")));
            SemanticContractGate g = gate((a, s, u) -> "");
            List<SemanticContractGate.ScanPair> pairs =
                    g.buildScanPairs(drafts, g.buildNodes(drafts));

            // 1-2 可并行且 pom.xml 交集 → 共享文件对；1-3 有依赖路径，不再作为共享文件对
            assertThat(pairs).anyMatch(p -> !p.dependency()
                    && p.sharedPaths().contains("pom.xml")
                    && p.a().ref().compareTo(p.b().ref()) <= 0);
            assertThat(pairs.stream().filter(p -> !p.dependency())).hasSize(1);
        }

        @Test
        @DisplayName("expected=0（无依赖、无共享文件）→ 不调模型、不给扫描缺失告警")
        void shouldNotWarnWhenExpectedPairsEmpty() {
            List<SubTaskView> drafts = List.of(
                    draft(1L, "202611090001", "验收A", "约束A", List.of()),
                    draft(2L, "202611090002", "验收B", "约束B", List.of()));
            DraftGateChecker.Result result = gate((a, s, u) -> {
                throw new AssertionError("expected=0 时不得调用模型");
            }).judge(drafts, PLANNER_AGENT_ID);

            assertThat(result.isEmpty()).isTrue();
            assertThat(result.warnings()).isEmpty();
        }
    }

    // ── 端到端（端口替身） ───────────────────────────────────────

    @Nested
    @DisplayName("判定结论")
    class Judge {

        @Test
        @DisplayName("命中 → 一条 block finding：gate3_semantic / G4 / subject=acceptance / fixClass=C")
        void shouldProduceBlockFinding() {
            SemanticContractGate g = gate((agentId, system, user) -> {
                assertThat(agentId).isEqualTo(PLANNER_AGENT_ID);
                assertThat(user).contains("202611090001-001");
                return "{\"conflicts\":[{\"draftRef\":\"202611090001-001\",\"upstreamRef\":\"202611090001\","
                        + "\"acceptanceQuote\":\"必须引用至少 3 条外部资料并附可打开 URL\","
                        + "\"constraintQuote\":\"不得引用任何外部资料\",\"reason\":\"两者不能同时满足\"}]}";
            });

            DraftGateChecker.Result result = g.judge(twoDrafts(), PLANNER_AGENT_ID);

            assertThat(result.hasBlocking()).isTrue();
            DraftGateChecker.Finding f = result.blocking().get(0);
            assertThat(f.ruleId()).isEqualTo(DraftGateChecker.G4_UNSATISFIABLE_CONTRACT);
            assertThat(f.gate()).isEqualTo(DraftGateChecker.GATE_SEMANTIC);
            assertThat(f.severity()).isEqualTo(DraftGateChecker.SEVERITY_BLOCK);
            assertThat(f.draftRef()).isEqualTo("202611090001-001");
            assertThat(f.subject()).isEqualTo("acceptance");
            assertThat(f.fixClass()).isEqualTo("C");
            assertThat(f.ruleVersion()).isEqualTo(DraftGateChecker.RULE_VERSION);
            // 消息要能让用户对上「哪条验收 / 哪条约束的哪句话」
            assertThat(f.evidence()).contains("不可能同时满足")
                    .contains("不得引用任何外部资料");
        }

        @Test
        @DisplayName("模型报无冲突但没给 rows → 无 block，但有「扫描表缺失」warn")
        void shouldWarnWhenRowsMissing() {
            DraftGateChecker.Result result =
                    gate((a, s, u) -> "{\"conflicts\":[]}").judge(twoDrafts(), PLANNER_AGENT_ID);
            assertThat(result.hasBlocking()).isFalse();
            assertThat(result.warnings()).hasSize(1);
            assertThat(result.warnings().get(0).ruleId())
                    .isEqualTo(DraftGateChecker.G4_CONTRACT_SCAN_MISSING);
            assertThat(result.warnings().get(0).evidence()).contains("扫描表缺失")
                    .contains("expected=1");
        }

        @Test
        @DisplayName("给出覆盖 expected pairs 的 rows → 不再告警扫描缺失")
        void shouldNotWarnWhenRowsCoverExpectedPairs() {
            String raw = "{\"rows\":[{\"a\":\"202611090001\",\"b\":\"202611090001-001\","
                    + "\"produces\":\"资料\",\"consumes\":\"URL 引用\",\"verdict\":\"CONSISTENT\"}],"
                    + "\"conflicts\":[]}";
            DraftGateChecker.Result result =
                    gate((a, s, u) -> raw).judge(twoDrafts(), PLANNER_AGENT_ID);

            assertThat(result.hasBlocking()).isFalse();
            assertThat(result.warnings()).isEmpty();
        }

        @Test
        @DisplayName("rows 中未知任务对被丢弃；verdict 缺失/非法 → UNSURE")
        void shouldNormalizeRowsAndDropUnknownPairs() {
            SemanticContractGate g = gate((a, s, u) -> "");
            String raw = "{\"rows\":["
                    + "{\"a\":\"202611090001\",\"b\":\"202611090001-001\",\"verdict\":\"weird\"},"
                    + "{\"a\":\"202611090001\",\"b\":\"209999999999\",\"verdict\":\"CONFLICT\"}"
                    + "],\"conflicts\":[]}";
            List<SubTaskView> drafts = twoDrafts();
            List<SemanticContractGate.Node> nodes = g.buildNodes(drafts);
            List<SemanticContractGate.ScanPair> pairs = g.buildScanPairs(drafts, nodes);
            SemanticContractGate.Parsed parsed = g.parseOutput(raw, nodes, pairs);

            assertThat(parsed.rows()).hasSize(1);
            assertThat(parsed.rows().get(0).verdict()).isEqualTo("UNSURE");
        }

        @Test
        @DisplayName("selfReview ISSUE → warn（G4_SELF_REVIEW）；PASS 不落 finding")
        void shouldWarnOnSelfReviewIssue() {
            String raw = "{\"rows\":[{\"a\":\"202611090001\",\"b\":\"202611090001-001\",\"verdict\":\"CONSISTENT\"}],"
                    + "\"conflicts\":[],\"selfReview\":["
                    + "{\"topic\":\"接口命名不一致\",\"verdict\":\"ISSUE\",\"detail\":\"A 叫 getUser，B 叫 fetchUser\"},"
                    + "{\"topic\":\"其余一致\",\"verdict\":\"PASS\"}]}";
            DraftGateChecker.Result result =
                    gate((a, s, u) -> raw).judge(twoDrafts(), PLANNER_AGENT_ID);

            assertThat(result.hasBlocking()).isFalse();
            assertThat(result.warnings()).hasSize(1);
            assertThat(result.warnings().get(0).ruleId()).isEqualTo(DraftGateChecker.G4_SELF_REVIEW);
            assertThat(result.warnings().get(0).evidence()).contains("接口命名不一致");
        }

        @Test
        @DisplayName("端口抛异常 → fail-open：warn「未执行」，无 block")
        void shouldFailOpenOnPortError() {
            DraftGateChecker.Result result = gate((a, s, u) -> {
                throw new BizException("未配置可用的平台级或 Agent 级 API Key");
            }).judge(twoDrafts(), PLANNER_AGENT_ID);

            assertThat(result.hasBlocking()).isFalse();
            assertThat(result.warnings()).hasSize(1);
            DraftGateChecker.Finding w = result.warnings().get(0);
            assertThat(w.severity()).isEqualTo(DraftGateChecker.SEVERITY_WARN);
            // 批次级结论（挂首条草案由 store 决定，这里必须是 null）
            assertThat(w.draftRef()).isNull();
            assertThat(w.evidence()).contains("语义门未执行");
        }

        @Test
        @DisplayName("输出不可解析 → 也是 fail-open 的「未执行」，不是「无冲突」")
        void shouldFailOpenOnUnparseableOutput() {
            DraftGateChecker.Result result = gate((a, s, u) -> "我认为没有问题").judge(twoDrafts(), PLANNER_AGENT_ID);

            assertThat(result.hasBlocking()).isFalse();
            assertThat(result.warnings()).hasSize(1);
            assertThat(result.warnings().get(0).evidence()).contains("不是约定 JSON");
        }

        @Test
        @DisplayName("没有 planner agent → 未执行（不猜一个模型来判）")
        void shouldSkipWhenNoPlannerAgent() {
            DraftGateChecker.Result result = gate((a, s, u) -> {
                throw new AssertionError("没有 planner agent 时不得调用模型");
            }).judge(twoDrafts(), null);

            assertThat(result.hasBlocking()).isFalse();
            assertThat(result.warnings().get(0).evidence()).contains("未取到 planner agent");
        }

        @Test
        @DisplayName("整批无依赖 → 不调模型、不给结论（没有「上游约束」这个输入）")
        void shouldSkipWhenNoDependency() {
            List<SubTaskView> drafts = List.of(
                    draft(1L, "202611090001", "验收A", "约束A", List.of()),
                    draft(2L, "202611090002", "验收B", "约束B", List.of()));
            DraftGateChecker.Result result = gate((a, s, u) -> {
                throw new AssertionError("无依赖时不得调用模型");
            }).judge(drafts, PLANNER_AGENT_ID);

            assertThat(result.isEmpty()).isTrue();
        }

        @Test
        @DisplayName("空批 / null 批 → 空结论，不抛异常")
        void shouldTolerateEmptyInput() {
            SemanticContractGate g = gate((a, s, u) -> "{\"conflicts\":[]}");
            assertThat(g.judge(List.of(), PLANNER_AGENT_ID).isEmpty()).isTrue();
            assertThat(g.judge(null, PLANNER_AGENT_ID).isEmpty()).isTrue();
        }
    }
}
