package com.helloai.core.planner.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.util.DraftGateChecker;
import com.helloai.core.agent.port.SemanticJudgePort;
import com.helloai.core.task.port.SubTaskView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 语义门：{@code G4_UNSATISFIABLE_CONTRACT}——验收要求撞上上游约束（设计 §6.2）。
 *
 * <p><b>要解决的是什么</b>：{@code TD-11} 的 {@code acceptancePreconditions} 只标注不阻断，
 * 于是「上游明令禁止、下游却把该事实写进验收」的草案一路放行到执行链，执行者无解——编数据与
 * 交空表都被判低分，预算耗尽进死信（{@code LOG-20261025-014} 的原始形态）。
 * 规则门看不见这一层：{@code G1} 只判依赖图、{@code G2} 只判单条字段写法、
 * {@code G3} 只判层级，都不读「验收 × 上游约束」的语义关系。</p>
 *
 * <p><b>为什么落在 planner 而不是 {@code DraftGateChecker}</b>：完整判定依赖一次模型调用，
 * 而 {@code DraftGateChecker} 在 {@code helloai-common}、零外部依赖（不许调 LLM）。
 * ruleId 常量仍登记在 {@code DraftGateChecker}，保持「所有 ruleId 一个登记处」。</p>
 *
 * <p><b>为什么整类 fail-open</b>：模型不可用 / 超时 / 输出不可解析时，本类返回一条
 * {@code severity=warn} 的「语义门未执行」结论并**放行**。理由与全链路门禁一致：
 * 质量闸门拦不住的代价（用户点确认就卡住、无法自救）高于放过一次的代价（一次不可满足契约）。
 * 但**未执行必须留痕**——否则「规则存在」会退化成「路径上不生效」，这是判据 1 的原话。</p>
 *
 * <p><b>只在确认前跑一次</b>：{@code confirmPlan} 是唯一放行口，也是唯一值得付一次模型调用的
 * 时点。拆解 / 展开 / 编辑三条生成与改造路径不调模型（改造类另有回滚兜底）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SemanticContractGate {

    private static final String PROMPT_PATH = "prompts/planner-semantic-gate.md";

    /** 逐对材料里单字段上限：20 对 × 4 字段 × 400 字会挤占过多窗口，扫描只需能判断契约是否对得上。 */
    static final int PAIR_FIELD_LIMIT = 240;

    /** 每条草案最多列出的上游约束条数（DAG 深时上游可能很多）。 */
    static final int UPSTREAM_LIMIT = 5;

    /** 判定窗口内最多扫描的任务对（超出部分按草案顺序截断，防止材料无界膨胀）。 */
    static final int MAX_SCAN_PAIRS = 20;

    /** 一次判定最多采纳的冲突条数（防止模型刷屏；超出部分截断）。 */
    static final int MAX_CONFLICTS = 8;

    /** 一次判定最多采纳的自审问题条数（只提示不阻断）。 */
    static final int MAX_SELF_REVIEW = 5;

    /** 判定证据字段上限：错误消息要能在一行里读完。 */
    static final int EVIDENCE_QUOTE_LIMIT = 60;
    static final int EVIDENCE_REASON_LIMIT = 120;

    /**
     * 单次判定的等待上限（秒）：底层请求无法强杀，超时窗口外到达的结果直接丢弃。
     *
     * <p>取 90s 而非 30s：2026-12-03 真机实测，20 对完整材料在 DeepSeek 上生成 3751 字判定
     * 需 45.8s——30s 窗口在每次确认都会过期，G4 恒降级为 warn「未执行」，等于路径不生效。
     * 90s 仍是有界等待，并给模型波动留约 2 倍余量。</p>
     */
    static final int TIMEOUT_SECONDS = 90;

    private final SemanticJudgePort semanticJudgePort;
    private final ObjectMapper objectMapper;

    /**
     * 判定「验收 × 上游约束」冲突。
     *
     * @param drafts         本任务当前全部待审草案（必须是**整批**：跨批次引入的约束只有整批才看得见）
     * @param plannerAgentId 产出这批草案的 planner agent；{@code null} 时无法借模型 ⇒ 记「未执行」放行
     * @return 结论；**从不抛异常**（失败一律折算成 warn 级「未执行」）
     */
    public DraftGateChecker.Result judge(List<SubTaskView> drafts, Long plannerAgentId) {
        if (drafts == null || drafts.isEmpty()) {
            return new DraftGateChecker.Result(List.of());
        }
        try {
            List<Node> nodes = buildNodes(drafts);
            List<ScanPair> pairs = buildScanPairs(drafts, nodes);
            if (pairs.isEmpty()) {
                // 没有依赖对、也没有共享文件对 ⇒ 没有可扫描的材料，调模型是纯浪费 token
                return new DraftGateChecker.Result(List.of());
            }
            if (plannerAgentId == null) {
                return notExecuted("未取到 planner agent（草案 context 无 plannerAgentId）");
            }
            String raw = callWithTimeout(plannerAgentId, renderUserPrompt(pairs));
            if (raw == null) {
                return notExecuted("模型调用超时或失败");
            }
            if (raw.isBlank()) {
                return notExecuted("模型返回空正文");
            }
            Parsed parsed = parseOutput(raw, nodes, pairs);
            if (parsed == null) {
                return notExecuted("模型输出不是约定 JSON");
            }
            log.info("语义门判定完成: drafts={}, expectedPairs={}, rows={}, conflicts={}, selfReviewIssues={}",
                    nodes.size(), pairs.size(), parsed.rows().size(), parsed.conflicts().size(),
                    parsed.selfReview().stream().filter(i -> "ISSUE".equals(i.verdict())).count());
            return new DraftGateChecker.Result(toFindings(nodes, parsed, pairs.size()));
        } catch (Exception e) {
            log.warn("语义门判定异常（降级放行）: err={}", e.getMessage());
            return notExecuted("判定异常: " + e.getMessage());
        }
    }

    // ── 输入装配 ───────────────────────────────────────────────────

    /** 草案 + 它的**传递**上游（依赖可跨多层，只看直接上游会漏掉 `A→B→C` 里 A 对 C 的约束）。 */
    record Node(Long id, String ref, String title, String acceptance, String constraints,
                List<String> files, List<Node> upstreams) {
    }

    List<Node> buildNodes(List<SubTaskView> drafts) {
        Map<Long, SubTaskView> byId = new LinkedHashMap<>();
        for (SubTaskView d : drafts) {
            if (d != null && d.id() != null) {
                byId.put(d.id(), d);
            }
        }
        List<Node> nodes = new ArrayList<>();
        for (SubTaskView d : byId.values()) {
            List<Node> ups = new ArrayList<>();
            Set<Long> seen = new LinkedHashSet<>();
            collectUpstreams(d, byId, seen, ups);
            nodes.add(new Node(d.id(), refOf(d), d.title(), d.acceptance(), d.constraints(), filesOf(d), ups));
        }
        return nodes;
    }

    /** 深度优先收集传递上游（`seen` 同时防环：门 1 判过环，这里只是防御脏数据）。 */
    private void collectUpstreams(SubTaskView current, Map<Long, SubTaskView> byId,
                                  Set<Long> seen, List<Node> out) {
        if (out.size() >= UPSTREAM_LIMIT || current.dependsOn() == null) {
            return;
        }
        for (Long depId : current.dependsOn()) {
            if (depId == null || !seen.add(depId)) {
                continue;
            }
            SubTaskView up = byId.get(depId);
            if (up == null) {
                continue; // 跨批次依赖：本批拿不到它的约束，规则门 G1 已单独报
            }
            out.add(new Node(up.id(), refOf(up), up.title(), up.acceptance(), up.constraints(),
                    filesOf(up), List.of()));
            if (out.size() >= UPSTREAM_LIMIT) {
                return;
            }
            collectUpstreams(up, byId, seen, out);
        }
    }

    static String refOf(SubTaskView d) {
        return d.draftCode() != null && !d.draftCode().isBlank()
                ? d.draftCode() : String.valueOf(d.id());
    }

    /** 草案声明的文件作用域（`create ∪ modify`），用于 expected pairs 的共享文件判定。 */
    static List<String> filesOf(SubTaskView d) {
        if (d.context() == null) {
            return List.of();
        }
        Object raw = d.context().get(SubTaskContextKeys.FILE_SCOPE);
        if (!(raw instanceof Map<?, ?> scope)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        collectPaths(scope.get("create"), out);
        collectPaths(scope.get("modify"), out);
        return out;
    }

    private static void collectPaths(Object raw, List<String> out) {
        if (!(raw instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (item instanceof String s && !s.isBlank()) {
                out.add(s.trim());
            }
        }
    }

    /**
     * 平台机械计算的 expected pairs（`SP-7`）：依赖闭包对 + 共享文件对。
     *
     * @param drafts 原始草案（依赖闭包需要完整 {@code dependsOn}，不能用 {@link Node#upstreams()} 的截断视图）
     */
    List<ScanPair> buildScanPairs(List<SubTaskView> drafts, List<Node> nodes) {
        Map<Long, SubTaskView> draftById = new LinkedHashMap<>();
        Map<Long, Node> nodeById = new LinkedHashMap<>();
        for (SubTaskView d : drafts) {
            if (d != null && d.id() != null) {
                draftById.put(d.id(), d);
            }
        }
        for (Node n : nodes) {
            if (n.id() != null) {
                nodeById.put(n.id(), n);
            }
        }
        Map<Long, Set<Long>> ancestors = new HashMap<>();
        for (SubTaskView d : draftById.values()) {
            ancestors.put(d.id(), ancestorIds(d, draftById));
        }

        List<ScanPair> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        // 依赖对在前：方向固定为 a=祖先、b=后代，便于模型把「A 约束 / B 验收」对齐
        for (Node child : nodeById.values()) {
            Set<Long> ids = ancestors.get(child.id());
            if (ids == null) {
                continue;
            }
            for (Long ancestorId : ids) {
                Node ancestor = nodeById.get(ancestorId);
                if (ancestor == null) {
                    continue;
                }
                if (addPair(out, seen, new ScanPair(ancestor, child, true, List.of())) >= MAX_SCAN_PAIRS) {
                    return out;
                }
            }
        }

        // 共享文件对：可并行（两方向都不存在依赖路径）且 create ∪ modify 路径交集非空
        List<Node> ordered = new ArrayList<>(nodeById.values());
        for (int i = 0; i < ordered.size(); i++) {
            for (int j = i + 1; j < ordered.size(); j++) {
                Node a = ordered.get(i);
                Node b = ordered.get(j);
                if (depends(a, b, ancestors) || depends(b, a, ancestors)) {
                    continue;
                }
                List<String> shared = sharedPaths(a.files(), b.files());
                if (shared.isEmpty()) {
                    continue;
                }
                if (addPair(out, seen, new ScanPair(a, b, false, shared)) >= MAX_SCAN_PAIRS) {
                    return out;
                }
            }
        }
        return out;
    }

    private static boolean depends(Node from, Node to, Map<Long, Set<Long>> ancestors) {
        Set<Long> ids = ancestors.get(to.id());
        return ids != null && ids.contains(from.id());
    }

    private static Set<Long> ancestorIds(SubTaskView child, Map<Long, SubTaskView> byId) {
        Set<Long> out = new LinkedHashSet<>();
        java.util.ArrayDeque<Long> queue = new java.util.ArrayDeque<>();
        if (child.dependsOn() != null) {
            queue.addAll(child.dependsOn());
        }
        while (!queue.isEmpty()) {
            Long next = queue.poll();
            if (next == null || !out.add(next)) {
                continue;
            }
            if (next.equals(child.id())) {
                continue; // 防御脏数据自引用；门 1 已单独报
            }
            SubTaskView up = byId.get(next);
            if (up != null && up.dependsOn() != null) {
                queue.addAll(up.dependsOn());
            }
        }
        return out;
    }

    private static int addPair(List<ScanPair> out, Set<String> seen, ScanPair pair) {
        if (seen.add(pairKey(pair.a().ref(), pair.b().ref()))) {
            out.add(pair);
        }
        return out.size();
    }

    static String pairKey(String x, String y) {
        return x.compareTo(y) <= 0 ? x + "\u0000" + y : y + "\u0000" + x;
    }

    /** 路径规范化与 `DraftGateChecker` 的 SP-8 口径一致（trim、`\\`→`/`、去 `./`、小写）。 */
    private static List<String> sharedPaths(List<String> a, List<String> b) {
        Set<String> normalized = new LinkedHashSet<>();
        for (String path : a) {
            String n = normalizePath(path);
            if (n != null) {
                normalized.add(n);
            }
        }
        List<String> shared = new ArrayList<>();
        for (String path : b) {
            String n = normalizePath(path);
            if (n != null && normalized.contains(n) && !shared.contains(n)) {
                shared.add(n);
            }
        }
        return shared;
    }

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        String normalized = path.trim().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized.toLowerCase(java.util.Locale.ROOT);
    }

    /** 一条平台要求扫描的任务对：{@code dependency=true} 时 {@code a} 为上游、{@code b} 为下游。 */
    record ScanPair(Node a, Node b, boolean dependency, List<String> sharedPaths) {
    }

    // ── Prompt ─────────────────────────────────────────────────────

    String renderUserPrompt(List<ScanPair> pairs) throws Exception {
        String template;
        try (InputStream in = new ClassPathResource(PROMPT_PATH).getInputStream()) {
            template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder sb = new StringBuilder();
        int index = 0;
        for (ScanPair p : pairs) {
            index++;
            sb.append("### Pair ").append(index)
                    .append(" | A: ").append(p.a().ref()).append("《").append(nz(p.a().title())).append("》")
                    .append(" | B: ").append(p.b().ref()).append("《").append(nz(p.b().title())).append("》")
                    .append(" | 关系：").append(p.dependency() ? "依赖（A 为上游）" : "共享文件（可并行）")
                    .append('\n');
            if (!p.sharedPaths().isEmpty()) {
                sb.append("共享路径：").append(String.join(", ", p.sharedPaths())).append('\n');
            }
            sb.append("A 验收：").append(clip(p.a().acceptance(), PAIR_FIELD_LIMIT)).append('\n');
            sb.append("A 约束：").append(clip(p.a().constraints(), PAIR_FIELD_LIMIT)).append('\n');
            sb.append("A fileScope：").append(renderFiles(p.a().files())).append('\n');
            sb.append("B 验收：").append(clip(p.b().acceptance(), PAIR_FIELD_LIMIT)).append('\n');
            sb.append("B 约束：").append(clip(p.b().constraints(), PAIR_FIELD_LIMIT)).append('\n');
            sb.append("B fileScope：").append(renderFiles(p.b().files())).append("\n\n");
        }
        return template.replace("{{PAIRS}}", sb.toString().trim());
    }

    private static String renderFiles(List<String> files) {
        return files == null || files.isEmpty() ? "（未声明）" : String.join(", ", files);
    }

    // ── 模型调用 ───────────────────────────────────────────────────

    /** 有界等待；失败/超时返回 {@code null}（与 {@code ExecutorIssueResolutionAssessor} 同口径）。 */
    private String callWithTimeout(Long plannerAgentId, String userPrompt) {
        String systemPrompt = "你是任务拆解的门禁判定器，只输出约定的 JSON。";
        try {
            CompletableFuture<String> future = CompletableFuture.supplyAsync(
                    () -> semanticJudgePort.judgeOnce(plannerAgentId, systemPrompt, userPrompt));
            return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            log.warn("语义门判定超时（{}s，降级放行）: plannerAgentId={}", TIMEOUT_SECONDS, plannerAgentId);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("语义门判定被中断（降级放行）");
            return null;
        } catch (Exception e) {
            log.warn("语义门判定调用失败（降级放行）: err={}", e.getMessage());
            return null;
        }
    }

    // ── 输出解析 ───────────────────────────────────────────────────

    /**
     * 一条模型给出的冲突。
     *
     * @param acceptanceQuote 验收原文片段（模型可能改写，落证据时仍原样引用，让用户能核对）
     */
    record Conflict(String draftRef, String upstreamRef, String acceptanceQuote,
                    String constraintQuote, String reason) {
    }

    /** 一条逐对扫描行；{@code verdict} 归一为 {@code CONSISTENT / CONFLICT / UNSURE}。 */
    record ScanRow(String a, String b, String produces, String consumes, String verdict) {
    }

    /** 一条拆解后自审项；{@code verdict} 归一为 {@code PASS / ISSUE / UNSURE}。 */
    record SelfReviewItem(String topic, String verdict, String detail) {
    }

    /** 一次模型调用的结构化结果；{@code rows}/{@code selfReview} 可为空但整体仍可采纳。 */
    record Parsed(List<Conflict> conflicts, List<ScanRow> rows, List<SelfReviewItem> selfReview) {
    }

    /**
     * 解析模型输出（`SP-7` 契约）：`rows` / `selfReview` 可缺失，`conflicts` 仍是冲突采纳依据。
     *
     * @return {@code null} = 连 `conflicts` 与 `rows` 都不存在（按「未执行」处理，而不是「无冲突」）
     */
    Parsed parseOutput(String raw, List<Node> nodes, List<ScanPair> pairs) {
        JsonNode root = readJson(raw);
        if (root == null || !root.isObject()) {
            return null;
        }
        JsonNode conflictsNode = root.get("conflicts");
        JsonNode rowsNode = root.get("rows");
        if (conflictsNode == null && rowsNode == null) {
            return null;
        }
        if (conflictsNode != null && !conflictsNode.isArray()) {
            return null;
        }
        List<Conflict> conflicts = conflictsNode == null
                ? List.of() : parseConflicts(conflictsNode, nodes);
        List<ScanRow> rows = parseRows(rowsNode, pairs);
        List<SelfReviewItem> selfReview = parseSelfReview(root.get("selfReview"));
        return new Parsed(conflicts, rows, selfReview);
    }

    /**
     * 兼容入口：只取冲突（旧测试与只关心冲突的调用方）。
     *
     * @return {@code null} = 输出不是约定 JSON（用方按「未执行」处理，而不是按「无冲突」）
     */
    List<Conflict> parse(String raw, List<Node> nodes) {
        JsonNode root = readJson(raw);
        if (root == null || !root.isObject()) {
            return null;
        }
        JsonNode arr = root.get("conflicts");
        if (arr == null) {
            // rows-only 是 SP-7 后的合法形态：没有冲突不等于输出无效
            return root.has("rows") ? List.of() : null;
        }
        if (!arr.isArray()) {
            return null;
        }
        return parseConflicts(arr, nodes);
    }

    /**
     * <p><b>只认本批出现过的 Ref</b>：模型常把 `draftRef` 写成标题或自造编号，这种冲突定位不到草案，
     * 采纳它只会得到一条用户无法操作的 blocking（错误消息里没有可点的行）。</p>
     */
    private List<Conflict> parseConflicts(JsonNode arr, List<Node> nodes) {
        Set<String> knownRefs = new LinkedHashSet<>();
        for (Node n : nodes) {
            knownRefs.add(n.ref());
        }
        List<Conflict> out = new ArrayList<>();
        for (JsonNode item : arr) {
            if (out.size() >= MAX_CONFLICTS) {
                break;
            }
            String draftRef = text(item, "draftRef");
            String upstreamRef = text(item, "upstreamRef");
            if (draftRef == null || upstreamRef == null) {
                continue;
            }
            if (!knownRefs.contains(draftRef) || !knownRefs.contains(upstreamRef)) {
                log.debug("语义门丢弃无法定位的冲突: draftRef={}, upstreamRef={}", draftRef, upstreamRef);
                continue;
            }
            if (draftRef.equals(upstreamRef)) {
                continue;
            }
            out.add(new Conflict(draftRef, upstreamRef, text(item, "acceptanceQuote"),
                    text(item, "constraintQuote"), text(item, "reason")));
        }
        return out;
    }

    /**
     * 逐对扫描行：只认平台算出的 expected pair（无序 Ref 对）；未知对丢弃并 debug 留痕。
     * 缺失/非法 `rows` 一律回落空表，由扫描覆盖告警暴露「没扫」，而不是把冲突一起判死。
     */
    private List<ScanRow> parseRows(JsonNode arr, List<ScanPair> pairs) {
        if (arr == null || !arr.isArray()) {
            return List.of();
        }
        Set<String> knownPairs = new LinkedHashSet<>();
        for (ScanPair p : pairs) {
            knownPairs.add(pairKey(p.a().ref(), p.b().ref()));
        }
        Set<String> seen = new LinkedHashSet<>();
        List<ScanRow> out = new ArrayList<>();
        for (JsonNode item : arr) {
            if (out.size() >= MAX_SCAN_PAIRS) {
                break;
            }
            String a = text(item, "a");
            String b = text(item, "b");
            if (a == null || b == null) {
                continue;
            }
            String key = pairKey(a, b);
            if (!knownPairs.contains(key) || !seen.add(key)) {
                log.debug("语义门丢弃不在 expected pairs 内的扫描行: a={}, b={}", a, b);
                continue;
            }
            out.add(new ScanRow(a, b, text(item, "produces"), text(item, "consumes"),
                    normalizeRowVerdict(text(item, "verdict"))));
        }
        return out;
    }

    private List<SelfReviewItem> parseSelfReview(JsonNode arr) {
        if (arr == null || !arr.isArray()) {
            return List.of();
        }
        List<SelfReviewItem> out = new ArrayList<>();
        for (JsonNode item : arr) {
            if (out.size() >= MAX_SELF_REVIEW) {
                break;
            }
            String topic = text(item, "topic");
            if (topic == null) {
                continue;
            }
            out.add(new SelfReviewItem(topic, normalizeSelfVerdict(text(item, "verdict")),
                    text(item, "detail")));
        }
        return out;
    }

    private static String normalizeRowVerdict(String raw) {
        if (raw == null) {
            return "UNSURE";
        }
        return switch (raw.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "CONSISTENT", "PASS", "OK", "NO_CONFLICT", "MATCH" -> "CONSISTENT";
            case "CONFLICT", "UNSATISFIABLE", "FAIL", "MISMATCH" -> "CONFLICT";
            default -> "UNSURE";
        };
    }

    private static String normalizeSelfVerdict(String raw) {
        if (raw == null) {
            return "UNSURE";
        }
        return switch (raw.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "PASS", "OK", "CONSISTENT" -> "PASS";
            case "ISSUE", "FAIL", "CONFLICT" -> "ISSUE";
            default -> "UNSURE";
        };
    }

    /** 优先整体当 JSON；失败时退一步取第一个 `{` 到最后一个 `}`（模型偶尔会带前后说明文字）。 */
    private JsonNode readJson(String raw) {
        String body = raw == null ? "" : raw.trim();
        JsonNode direct = tryRead(body);
        if (direct != null) {
            return direct;
        }
        int start = body.indexOf('{');
        int end = body.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        return tryRead(body.substring(start, end + 1));
    }

    private JsonNode tryRead(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        String s = v.asText();
        return s == null || s.isBlank() ? null : s.trim();
    }

    // ── 结论映射 ───────────────────────────────────────────────────

    private List<DraftGateChecker.Finding> toFindings(List<Node> nodes, Parsed parsed, int expectedPairs) {
        Map<String, Node> byRef = new HashMap<>();
        for (Node n : nodes) {
            byRef.put(n.ref(), n);
        }
        List<DraftGateChecker.Finding> findings = new ArrayList<>();
        for (Conflict c : parsed.conflicts()) {
            Node up = byRef.get(c.upstreamRef());
            String upstreamTitle = up == null ? c.upstreamRef() : nz(up.title());
            String evidence = "验收要求撞上游约束：" + quote(c.acceptanceQuote())
                    + " 与上游《" + upstreamTitle + "》的约束 " + quote(c.constraintQuote())
                    + " 不可能同时满足" + why(c.reason());
            findings.add(new DraftGateChecker.Finding(
                    DraftGateChecker.GATE_SEMANTIC,
                    DraftGateChecker.G4_UNSATISFIABLE_CONTRACT,
                    DraftGateChecker.SEVERITY_BLOCK,
                    c.draftRef(),
                    "acceptance",
                    evidence,
                    FIX_CLARIFY,
                    DraftGateChecker.DISPOSITION_OPEN,
                    DraftGateChecker.RULE_VERSION));
        }

        // 空 conflicts 分不清「扫过没冲突」与「没扫」：expected>0 且 rows=0 必须留痕
        if (expectedPairs > 0 && parsed.rows().isEmpty()) {
            findings.add(new DraftGateChecker.Finding(
                    DraftGateChecker.GATE_SEMANTIC,
                    DraftGateChecker.G4_CONTRACT_SCAN_MISSING,
                    DraftGateChecker.SEVERITY_WARN,
                    null,
                    "contractScan",
                    "语义门未执行（扫描表缺失：expected=" + expectedPairs + " 对，rows=0），本次仅按规则门放行",
                    FIX_CLARIFY,
                    DraftGateChecker.DISPOSITION_OPEN,
                    DraftGateChecker.RULE_VERSION));
        }

        for (SelfReviewItem item : parsed.selfReview()) {
            if (!"ISSUE".equals(item.verdict())) {
                continue;
            }
            findings.add(new DraftGateChecker.Finding(
                    DraftGateChecker.GATE_SEMANTIC,
                    DraftGateChecker.G4_SELF_REVIEW,
                    DraftGateChecker.SEVERITY_WARN,
                    null,
                    "selfReview",
                    "拆解后自审发现问题（" + clip(item.topic(), EVIDENCE_REASON_LIMIT) + "）"
                            + (item.detail() == null ? "" : "：" + clip(item.detail(), EVIDENCE_REASON_LIMIT)),
                    FIX_CLARIFY,
                    DraftGateChecker.DISPOSITION_OPEN,
                    DraftGateChecker.RULE_VERSION));
        }
        return findings;
    }

    /**
     * 「未执行」结论：{@code warn} 级，挂批次（`draftRef = null`）→ 由
     * {@code SubTaskGateFindingsStore} 落到首条草案。
     *
     * <p>刻意用 warn 而非 block：模型不可用时拦下确认等于让用户无路可走；但也不能什么都不写，
     * 否则没人知道这一轮的「通过」只过了规则门。</p>
     */
    private DraftGateChecker.Result notExecuted(String reason) {
        return new DraftGateChecker.Result(List.of(new DraftGateChecker.Finding(
                DraftGateChecker.GATE_SEMANTIC,
                DraftGateChecker.G4_UNSATISFIABLE_CONTRACT,
                DraftGateChecker.SEVERITY_WARN,
                null,
                "acceptance",
                "语义门未执行（" + reason + "），本次仅按规则门放行",
                FIX_CLARIFY,
                DraftGateChecker.DISPOSITION_OPEN,
                DraftGateChecker.RULE_VERSION)));
    }

    /**
     * 语义冲突的处置类别 = {@code C}（澄清或显式假设）。
     *
     * <p>不走 {@code A}（整条重修）：冲突是「验收与上游约束」这对关系的矛盾，重写整条草案
     * 往往会把上游约束一起改掉；{@code C} 的语义正是「要么澄清上游约束、要么在验收里写显式假设」，
     * 与本判据给的修复路径一致。</p>
     */
    private static final String FIX_CLARIFY = "C";

    private static String quote(String s) {
        if (s == null || s.isBlank()) {
            return "（原文缺失）";
        }
        return "「" + clip(s, EVIDENCE_QUOTE_LIMIT) + "」";
    }

    private static String why(String reason) {
        return reason == null || reason.isBlank() ? "" : "：" + clip(reason, EVIDENCE_REASON_LIMIT);
    }

    private static String nz(String s) {
        return s == null || s.isBlank() ? "（未命名）" : s;
    }

    static String clip(String s, int limit) {
        if (s == null) {
            return "";
        }
        String t = s.trim().replaceAll("\\s+", " ");
        return t.length() <= limit ? t : t.substring(0, limit) + "…";
    }
}
