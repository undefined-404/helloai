package com.helloai.common.util;

import com.helloai.common.constant.AcceptanceKind;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 草案质量门禁的**唯一判据来源**（门 1 依赖结构 / 门 2 单条机械可判项）。
 *
 * <p><b>为什么在 {@code common}</b>：拆解域（{@code planner}）与子任务域（{@code task}）都跑同一套判据
 * （整批判定 / 单条复检 / 确认前放行），放任一域都会让另一域反向依赖（{@code planner(0) > task(2)}），
 * 故与 {@link AcceptanceKindValidator} 同置最底层。</p>
 *
 * <p><b>身份口径</b>：入参是<b>已落库草案</b>而非 LLM 输出序号——序号只在单次输出内有意义，跨入口
 * （展开新增组 / 编辑过的草案）必错位。判定<b>内部键用 id</b>（依赖构图 / 环检测唯一性依据，恒非 null）；
 * findings 对外用 {@link DraftSnapshot#ref()}＝稳定 code 优先（{@code B2}，逻辑位置身份、重生成不变），
 * V147 前无 code 存量行回落 {@code String.valueOf(id)}（刻意 fail-closed：宁显示旧身份也不跳过判定）。
 * {@code G1_DEP_OUT_OF_RANGE} 语义＝「依赖指向不在本批次内的草案」（悬空引用），序号越界属解析期、由调用方映射时兜底。</p>
 *
 * <p><b>只判定，不落库、不抛异常、不依赖框架</b>：结论由调用方按 {@code severity} 处置——生成类（拆解）
 * 当产出的一部分，草案照常落库、带诊断不可确认；改造类（展开/重生成/人工编辑）据此回滚，原草案不受影响。
 * 门 2 的 {@code acceptanceKind} 写法判定是 findings 的一条、只影响该草案，不以异常连带整批作废。</p>
 *
 * <p><b>block 权只给「结论与样本分布无关」的规则</b>：字段空不空、依赖图闭不闭合判的是「有没有」与「图结构」；
 * 文本启发式（中文名词包含、覆盖矩阵）依据某一时点样本快照，分布一变就误拦合法产出。阈值型规则持 block 权的
 * 条件量化为：阈值 ≤ 存量分布最小值 / {@link #BLOCK_THRESHOLD_MARGIN}。</p>
 */
public final class DraftGateChecker {

    /**
     * 规则版本：随判据口径变更而递增，历史 findings 可据此归因。
     * `s5-0` = 落库后 id 口径；`s5-1` = draftRef 换稳定 code；`s5-2` = 新增 {@link #G3_DEPTH_LIMIT}；
     * `s5-3` = 新增语义门 {@link #G4_UNSATISFIABLE_CONTRACT}（判据实现在
     * {@code core.planner.policy.SemanticContractGate}，不在本类）；`s5-4` = 新增
     * {@link #G2_VAGUE_ACCEPTANCE}（空话验收，warn）；`s5-5` = 新增语义闸扫描覆盖
     * {@link #G4_CONTRACT_SCAN_MISSING} 与自审提示 {@link #G4_SELF_REVIEW}（均 warn）；
     * `s5-6` = `RT-7` PlanCheck 覆盖 / 证据 / 未决项规则 + 第 4 版 `G5_*` 六条形态规则
     * （均 warn，高影响未决项为 block；G1~G4 语义不变）。
     */
    public static final String RULE_VERSION = "s5-6";

    /**
     * 阈值型规则持有 {@code block} 权的余量条件：**阈值 ≤ 存量分布最小值 / 本倍数**。
     *
     * <p><b>改阈值前必须重跑存量回放并核对本倍数</b>，否则该条件退化成「某一时点的快照」。</p>
     */
    public static final int BLOCK_THRESHOLD_MARGIN = 3;

    /** acceptance 字符下限：唯一持有 {@code block} 权的阈值型规则（存量 39 字符 / 3.9 倍）。 */
    public static final int ACCEPTANCE_MIN_LENGTH = 10;

    public static final String G1_DEP_OUT_OF_RANGE = "G1_DEP_OUT_OF_RANGE";
    public static final String G1_SELF_DEP = "G1_SELF_DEP";
    public static final String G1_CYCLE = "G1_CYCLE";
    public static final String G2_BLANK = "G2_BLANK";
    public static final String G2_LEN_MIN = "G2_LEN_MIN";
    /** 验收写法与声明 {@code acceptanceKind} 矛盾（判据实现在 {@link AcceptanceKindValidator}）。 */
    public static final String G2_KIND_FORM_CONFLICT = "G2_KIND_FORM_CONFLICT";
    /**
     * 验收含无具体动作的空话（TBD / 适当处理 / 考虑边界等）：只 warn，不阻断。
     *
     * <p>中文空泛没有可靠正则，命中样本必须可在 acceptance 原文中看见；升级 block 前须先跑
     * 真实草案误报率统计（判据：「阈值型规则持 block 权」的余量条件）。</p>
     */
    public static final String G2_VAGUE_ACCEPTANCE = "G2_VAGUE_ACCEPTANCE";

    /** 空话验收的保守词表；只做「原文可见」的机械命中，不做语义判断。 */
    private static final java.util.regex.Pattern VAGUE_ACCEPTANCE_PATTERN = java.util.regex.Pattern.compile(
            "TBD|TODO|待补充|待完善|适当处理|酌情处理|视情况处理|根据情况处理|按需处理|"
                    + "考虑边界|考虑异常|做好异常|做好兼容|后续优化|后续完善");

    /**
     * 空话词前的否定语境（「全文无 TBD / 不得出现 TODO / 禁止待补充」）。
     *
     * <p>这类写法是<b>禁止性要求</b>，不是空话本身。窗口限定在同一分句内，且否定词后只允许
     * 动词 / 连接词（出现 / 包含 / 使用…），避免「无发票提交时后续完善」这类语义无关的误豁免。</p>
     */
    private static final java.util.regex.Pattern VAGUE_NEGATION = java.util.regex.Pattern.compile(
            "(无|不含|不出现|不包含|不得|禁止|严禁|杜绝|没有|不存在|排除|避免|勿|不要|零)"
                    + "(任何|所有|出现|包含|含|使用|写|留|以|的|或|及|和|、|,|\\s)*$");

    /** 分句边界：否定语境只在当前分句内生效。 */
    private static final String CLAUSE_BOUNDARY = "，,。；;！!？?、\n";

    /**
     * 草案层级超过该 {@code task_archetype} 的上限（设计 §7 分档）。
     *
     * <p><b>为什么保留这条判据</b>：派生入口按 {@code task.depth} 已经硬拒超深派生（ADR-008 §19.7），
     * 但确认前放行走的是**另一条路径**——它只看库里的草案。历史多段 code 的存量草案（V147 之前
     * 展开留下的）仍可能超深，手工改库也无法拦住。缺了它，确认会放行一个违反深度契约的批次。</p>
     */
    public static final String G3_DEPTH_LIMIT = "G3_DEPTH_LIMIT";
    /** 两条可并行草案的 modify 路径交集非空（`SP-8`，warn）。 */
    public static final String FILE_SCOPE_OVERLAP = "FILE_SCOPE_OVERLAP";

    /**
     * 验收契约**不可满足**：某条草案的 {@code acceptance} 要求的事实，被其**上游任一草案的
     * {@code constraints} 明令禁止**（设计 §6.2）。
     *
     * <p><b>为什么这条判据不在本类实现</b>：它要读「验收要求」与「上游约束」两层语义，规则只能
     * 定向、覆盖不全；完整判定依赖一次模型调用。而 {@code DraftGateChecker} 在 {@code common}
     * 模块、零外部依赖（不许调 LLM），故判据落在 {@code core.planner.policy.SemanticContractGate}。
     * 常量放这里是为了让**所有 ruleId 只有一个登记处**，前端按 ruleId 分类展示时不至于两头找。</p>
     */
    public static final String G4_UNSATISFIABLE_CONTRACT = "G4_UNSATISFIABLE_CONTRACT";

    /**
     * 语义闸未给出可识别的逐对扫描行（`SP-7`，warn）。
     *
     * <p>空 {@code conflicts[]} 分不清「扫过没冲突」与「没扫」；平台会机械计算本应扫描的
     * expected pairs，{@code expected>0 && rows=0} 时用本规则把「没扫」变成可见的 warn。
     * 与 {@link #G4_UNSATISFIABLE_CONTRACT} 分开登记，前端可区分「有冲突」与「未扫描」。</p>
     */
    public static final String G4_CONTRACT_SCAN_MISSING = "G4_CONTRACT_SCAN_MISSING";

    /**
     * 拆解后自审（跨子任务命名 / 签名一致等）发现的问题（`SP-7`，warn）。
     *
     * <p>自审与冲突扫描挂同一次模型调用，不新增调用时点；只提示不阻断，处置走人工复核。</p>
     */
    public static final String G4_SELF_REVIEW = "G4_SELF_REVIEW";

    /**
     * 需求覆盖 / 未归属（`RT-7` PlanCheck）：首版均 warn，用于回放观察；规则由
     * {@code PlanCheckEvaluator} 产出，仍落既有 `gateFindings`。
     */
    public static final String G3A_COVERAGE_GAP = "G3A_COVERAGE_GAP";
    public static final String G3A_TASK_UNATTRIBUTED = "G3A_TASK_UNATTRIBUTED";
    public static final String G3A_COVER_ID_UNKNOWN = "G3A_COVER_ID_UNKNOWN";

    /** 边界 / 约束 / 证据（`RT-7` PlanCheck，均 warn）。 */
    public static final String G6_OOS_LEAK = "G6_OOS_LEAK";
    public static final String G6_ANTI_GOAL_UNCOVERED = "G6_ANTI_GOAL_UNCOVERED";
    public static final String G6_DECISION_NOT_INHERITED = "G6_DECISION_NOT_INHERITED";
    public static final String G6_EVIDENCE_REF_UNKNOWN = "G6_EVIDENCE_REF_UNKNOWN";
    public static final String G6_EVIDENCE_MISSING = "G6_EVIDENCE_MISSING";

    /** 未决项（`RT-7`）：无归属为 block（确定性不变量）；高影响且未被用户决策 / 假设接受为 block。 */
    public static final String G6_UNK_UNOWNED = "G6_UNK_UNOWNED";
    public static final String G6_UNK_HIGH_IMPACT = "G6_UNK_HIGH_IMPACT";
    public static final String G6_UNK_UNRESOLVED = "G6_UNK_UNRESOLVED";

    /** 第 4 版 `G5_*` 六条形态规则（首版全部 warn，只展示不拦确认）。 */
    public static final String G5_PURE_DOC_DRAFT = "G5_PURE_DOC_DRAFT";
    public static final String G5_OVER_SPLIT = "G5_OVER_SPLIT";
    public static final String G5_CONTRACT_UNNECESSARY = "G5_CONTRACT_UNNECESSARY";
    public static final String G5_STATIC_ACCEPTANCE = "G5_STATIC_ACCEPTANCE";
    public static final String G5_DUPLICATE_UNCERTAINTY = "G5_DUPLICATE_UNCERTAINTY";
    public static final String G5_INLINE_CONSTRAINT_COPY = "G5_INLINE_CONSTRAINT_COPY";

    public static final String GATE_STRUCTURE = "gate1_structure";
    public static final String GATE_QUALITY = "gate2_quality";
    /**
     * 语义门（`G4_*`）的 gate 标识：与规则门的 {@code gate1/gate2} 并列，供前端分区展示
     * 「结构性错误 / 写法问题 / 语义冲突」三类结论。
     */
    public static final String GATE_SEMANTIC = "gate3_semantic";
    /** `RT-7` PlanCheck（覆盖 / 边界 / 证据 / 未决项）的 gate 标识。 */
    public static final String GATE_PLAN_CHECK = "gate6_plan_check";
    /** 第 4 版 G5_* 形态规则的 gate 标识。 */
    public static final String GATE_SHAPE = "gate5_shape";

    public static final String SEVERITY_BLOCK = "block";
    public static final String SEVERITY_WARN = "warn";

    /** 处置类别：A=整条重修 / B=结构化修补 / C=澄清或显式假设（S6 重修策略使用）。 */
    public static final String FIX_A = "A";
    public static final String FIX_B = "B";

    /** 处置状态：新建 findings 一律 `open`，由收敛守卫流转。 */
    public static final String DISPOSITION_OPEN = "open";

    private DraftGateChecker() {
    }

    /**
     * 判定输入：一条**已落库**草案的最小投影。
     *
     * <p>刻意为中性结构而非某个域的视图：两域各自适配，避免判据绑定到某一域的 DTO。</p>
     *
     * @param id              草案行 id——**判定内部键**：依赖构图 / 自引用 / 环检测的唯一性依据。
     *                        恒非 null（null 行不参与判定，见各规则的跳过分支）。
     * @param code            草案稳定身份 code（`B2` 后 findings 对外暴露用）；{@code null}（V147 前
     *                        存量行，AD-5a 存量迁入回填）时由 {@link #ref()} 回落 {@code String.valueOf(id)}。
     * @param declaredKindRaw <b>模型/用户显式声明</b>的 {@code acceptanceKind} 原文（合法枚举才带值，
     *                        未声明为 {@code null}）。<b>不能传落库后的枚举</b>：{@code AcceptanceKind.parse}
     *                        对 null/非法值回落 {@code AUTOMATED}，用它判「是否显式声明」会把这当成
     *                        「显式 AUTOMATED」，普通文本立刻被判写法不匹配（`LOG-20261024-040` 踩过）
     */
    public record DraftSnapshot(Long id, String code, String title, String content, String deliverable,
                               String acceptance, String declaredKindRaw, List<Long> dependsOn,
                               List<String> createPaths, List<String> modifyPaths) {

        /** 兼容构造：无文件作用域（旧调用方 / 旧草案）。 */
        public DraftSnapshot(Long id, String code, String title, String content, String deliverable,
                             String acceptance, String declaredKindRaw, List<Long> dependsOn) {
            this(id, code, title, content, deliverable, acceptance, declaredKindRaw, dependsOn,
                    List.of(), List.of());
        }

        public DraftSnapshot {
            dependsOn = dependsOn == null ? List.of()
                    : dependsOn.stream().filter(Objects::nonNull).toList();
            createPaths = createPaths == null ? List.of() : List.copyOf(createPaths);
            modifyPaths = modifyPaths == null ? List.of() : List.copyOf(modifyPaths);
        }

        /** findings 定位身份：code 优先（稳定位置身份），存量无 code 回落 id 字符串（fail-closed）。 */
        public String ref() {
            return code != null && !code.isBlank() ? code : String.valueOf(id);
        }
    }

    /**
     * 一条门禁结论。字段与计划 §`findings` schema 对齐：
     * {@code gate / ruleId / severity / draftRef / subject / evidence / fixClass / disposition / ruleVersion}。
     *
     * @param draftRef 命中草案的**稳定 code**（{@code B2}，无 code 存量行回落 id 字符串）；
     *                 批次级问题（如环）为 {@code null}
     */
    public record Finding(String gate, String ruleId, String severity, String draftRef,
                          String subject, String evidence, String fixClass, String disposition,
                          String ruleVersion) {

        public Finding {
            if (disposition == null || disposition.isBlank()) {
                disposition = DISPOSITION_OPEN;
            }
        }
    }

    /** 检查结果：按 {@code severity} 分区，**阻断只看 {@code block}**。 */
    public record Result(List<Finding> findings) {

        public Result {
            findings = List.copyOf(findings);
        }

        public List<Finding> blocking() {
            return findings.stream().filter(f -> SEVERITY_BLOCK.equals(f.severity())).toList();
        }

        public List<Finding> warnings() {
            return findings.stream().filter(f -> SEVERITY_WARN.equals(f.severity())).toList();
        }

        public boolean hasBlocking() {
            return !blocking().isEmpty();
        }

        public boolean isEmpty() {
            return findings.isEmpty();
        }

        /** 按草案身份（code，无 code 回落 id 字符串）分组；{@code null} 键 = 批次级问题，调用方决定挂到哪条。 */
        public Map<String, List<Finding>> byDraft() {
            Map<String, List<Finding>> grouped = new LinkedHashMap<>();
            for (Finding f : findings) {
                grouped.computeIfAbsent(f.draftRef(), k -> new ArrayList<>()).add(f);
            }
            return grouped;
        }
    }

    /**
     * 不做深度判定（{@code maxDepth} 取本值）。
     *
     * <p>调用方拿不到 {@code task_archetype} 时用它——判据宁可少判一条，也不该按错误的档位误拦。
     * 已知 {@code archetype} 的路径必须传真实上限。</p>
     */
    public static final int NO_DEPTH_LIMIT = -1;

    /** 门 1 + 门 2 全量判定，**不判深度**（等价于 {@code check(drafts, NO_DEPTH_LIMIT)}）。 */
    public static Result check(List<DraftSnapshot> drafts) {
        return check(drafts, NO_DEPTH_LIMIT);
    }

    /**
     * 门 1 + 门 2 全量判定，并按 {@code maxDepth} 判 {@link #G3_DEPTH_LIMIT}。
     *
     * @param maxDepth 该任务 {@code task_archetype} 对应的展开上限（设计 §7）；{@link #NO_DEPTH_LIMIT} = 不判
     */
    public static Result check(List<DraftSnapshot> drafts, int maxDepth) {
        List<Finding> findings = new ArrayList<>();
        if (drafts == null || drafts.isEmpty()) {
            return new Result(findings);
        }
        checkDependencyRules(drafts, findings);
        checkDepthRule(drafts, findings, maxDepth);
        checkFieldRules(drafts, findings);
        checkFileScopeRules(drafts, findings);
        return new Result(findings);
    }

    /**
     * 文件作用域重叠（`SP-8`）：两条可并行草案的 {@code modify} 交集非空 ⇒ warn。
     *
     * <p>可并行 = 二者之间不存在任一方向的依赖路径（按传递闭包判断），
     * 「都没有直接 dependsOn」不等于可并行。</p>
     */
    private static void checkFileScopeRules(List<DraftSnapshot> drafts, List<Finding> findings) {
        for (int i = 0; i < drafts.size(); i++) {
            for (int j = i + 1; j < drafts.size(); j++) {
                DraftSnapshot a = drafts.get(i);
                DraftSnapshot b = drafts.get(j);
                if (a.id() == null || b.id() == null) {
                    continue;
                }
                if (dependsOnPath(a, b, drafts) || dependsOnPath(b, a, drafts)) {
                    continue;
                }
                Set<String> overlap = new java.util.HashSet<>(normalizePaths(a.modifyPaths()));
                overlap.retainAll(normalizePaths(b.modifyPaths()));
                if (!overlap.isEmpty()) {
                    findings.add(finding(GATE_STRUCTURE, FILE_SCOPE_OVERLAP, SEVERITY_WARN, a.ref(),
                            "fileScope", "可并行草案 " + a.ref() + " / " + b.ref()
                                    + " 的 modify 路径重叠：" + String.join(", ", overlap), FIX_B));
                }
            }
        }
    }

    private static boolean dependsOnPath(DraftSnapshot from, DraftSnapshot to, List<DraftSnapshot> drafts) {
        java.util.Map<Long, DraftSnapshot> byId = new java.util.HashMap<>();
        for (DraftSnapshot d : drafts) {
            if (d.id() != null) {
                byId.put(d.id(), d);
            }
        }
        java.util.Set<Long> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<Long> queue = new java.util.ArrayDeque<>();
        if (from.dependsOn() != null) {
            queue.addAll(from.dependsOn());
        }
        while (!queue.isEmpty()) {
            Long next = queue.poll();
            if (next == null || !seen.add(next)) {
                continue;
            }
            if (next.equals(to.id())) {
                return true;
            }
            DraftSnapshot node = byId.get(next);
            if (node != null && node.dependsOn() != null) {
                queue.addAll(node.dependsOn());
            }
        }
        return false;
    }

    private static java.util.Set<String> normalizePaths(List<String> paths) {
        java.util.Set<String> result = new java.util.HashSet<>();
        for (String path : paths) {
            if (path == null || path.isBlank()) {
                continue;
            }
            String normalized = path.trim().replace('\\', '/');
            while (normalized.startsWith("./")) {
                normalized = normalized.substring(2);
            }
            result.add(normalized.toLowerCase(java.util.Locale.ROOT));
        }
        return result;
    }

    /**
     * 只跑门 2（字段空白 / 长度 / kind 写法）：供**单条草案编辑后**复检。
     *
     * <p>单条编辑不可能改变批内依赖图（{@code dependsOn} 不在任何编辑白名单里），故无需门 1。</p>
     */
    public static Result checkFields(List<DraftSnapshot> drafts) {
        List<Finding> findings = new ArrayList<>();
        checkFieldRules(drafts == null ? List.of() : drafts, findings);
        return new Result(findings);
    }

    /** 单条便捷入口。 */
    public static Result checkOne(DraftSnapshot draft) {
        return checkFields(List.of(draft));
    }

    // ── 门 1：依赖结构 ─────────────────────────────────────────────

    private static void checkDependencyRules(List<DraftSnapshot> drafts, List<Finding> findings) {
        Set<Long> known = new HashSet<>();
        for (DraftSnapshot d : drafts) {
            if (d.id() != null) {
                known.add(d.id());
            }
        }
        for (DraftSnapshot d : drafts) {
            if (d.id() == null) {
                continue;
            }
            for (Long dep : d.dependsOn()) {
                if (dep == null) {
                    continue;
                }
                if (dep.equals(d.id())) {
                    findings.add(finding(GATE_STRUCTURE, G1_SELF_DEP, SEVERITY_BLOCK, d.ref(),
                            "dependsOn", "不得依赖自身", FIX_A));
                    continue;
                }
                if (!known.contains(dep)) {
                    findings.add(finding(GATE_STRUCTURE, G1_DEP_OUT_OF_RANGE, SEVERITY_BLOCK, d.ref(),
                            "dependsOn", "依赖指向不在本批次内的草案: " + dep, FIX_A));
                }
            }
        }
        if (hasCycle(drafts)) {
            findings.add(finding(GATE_STRUCTURE, G1_CYCLE, SEVERITY_BLOCK, null, "dependsOn",
                    "存在循环依赖，需拆开环上的草案依赖边", FIX_A));
        }
    }

    /** Kahn 拓扑排序环检测（入度法：能全部出队 = 无环）。悬空依赖不参与构图（已单独记 finding）。 */
    private static boolean hasCycle(List<DraftSnapshot> drafts) {
        int n = drafts.size();
        Map<Long, Integer> index = new HashMap<>();
        for (int i = 0; i < n; i++) {
            if (drafts.get(i).id() != null) {
                index.put(drafts.get(i).id(), i);
            }
        }
        int[] inDegree = new int[n];
        List<List<Integer>> adjacency = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            adjacency.add(new ArrayList<>());
        }
        for (int i = 0; i < n; i++) {
            for (Long dep : drafts.get(i).dependsOn()) {
                Integer from = dep == null ? null : index.get(dep);
                if (from == null || from == i) {
                    continue;
                }
                adjacency.get(from).add(i);
                inDegree[i]++;
            }
        }
        Deque<Integer> queue = new ArrayDeque<>();
        for (int i = 0; i < n; i++) {
            if (inDegree[i] == 0) {
                queue.add(i);
            }
        }
        int visited = 0;
        while (!queue.isEmpty()) {
            int node = queue.poll();
            visited++;
            for (int next : adjacency.get(node)) {
                if (--inDegree[next] == 0) {
                    queue.add(next);
                }
            }
        }
        return visited < n;
    }

    // ── 门 1 附：层级深度（按 archetype 分档）──────────────────────

    /**
     * 层级深度判定：{@code depth > maxDepth} 即 block。
     *
     * <p><b>无 code 的存量行跳过</b>（{@code depthOf} 返回 -1）：V147 之前的草案没有 code，
     * 层级信息不存在，按「不判」处理是 fail-open。**不能**用 {@code 0} 兜底——那会把
     * 「不知道」当成「根层」，在 {@code DECIDE}（上限 1）这类档位上给出错误结论。</p>
     */
    private static void checkDepthRule(List<DraftSnapshot> drafts, List<Finding> findings, int maxDepth) {
        if (maxDepth < 0) {
            return;
        }
        for (DraftSnapshot d : drafts) {
            if (d.id() == null) {
                continue;
            }
            int depth = depthOf(d.code());
            if (depth > maxDepth) {
                findings.add(finding(GATE_STRUCTURE, G3_DEPTH_LIMIT, SEVERITY_BLOCK, d.ref(),
                        "code", "草案层级 depth=" + depth + " 超过上限 " + maxDepth
                                + "（更细的拆分应落在上一层的内容组织里，而不是继续下钻）", FIX_A));
            }
        }
    }

    /**
     * 由稳定 code 推导层级：{@code 段数 - 1}（{@code 202611090001} = 0，{@code 202611090001-003} = 1）。
     *
     * <p>与 {@code DraftCode#depth()} 同义——那边用 {@code split("-").size() - 1}，这里数字符，
     * 对合法 code（无连续/首尾连字符，由 {@code DraftCode} 构造时保证）完全等价。
     * 判据放在 {@code common} 不能依赖拆解域的值对象，故就地重算这一行。</p>
     *
     * @return 层级；{@code code} 为空（V147 前存量行）返回 {@code -1}
     */
    public static int depthOf(String code) {
        if (code == null || code.isBlank()) {
            return -1;
        }
        int depth = 0;
        for (int i = 0; i < code.length(); i++) {
            if (code.charAt(i) == '-') {
                depth++;
            }
        }
        return depth;
    }

    // ── 门 2：单条机械可判项 ───────────────────────────────────────

    private static void checkFieldRules(List<DraftSnapshot> drafts, List<Finding> findings) {
        for (DraftSnapshot d : drafts) {
            if (d.id() == null) {
                continue;
            }
            String missing = firstBlankField(d);
            if (missing != null) {
                findings.add(finding(GATE_QUALITY, G2_BLANK, SEVERITY_BLOCK, d.ref(),
                        missing, "缺少 " + missing + " 字段", FIX_A));
                continue;
            }
            String acceptance = d.acceptance().trim();
            // deliverable 不设长度下限：它回答「交付什么」，天然可以极短（`三行状态回执` 这类
            // 验证/夹具任务在生产数据里是主流形态）；空话风险由 acceptance 承担。
            if (acceptance.length() < ACCEPTANCE_MIN_LENGTH) {
                findings.add(finding(GATE_QUALITY, G2_LEN_MIN, SEVERITY_BLOCK, d.ref(),
                        "acceptance", "验收判据过短（acceptance=" + acceptance.length()
                                + " 字符 < " + ACCEPTANCE_MIN_LENGTH + "）——空话型子任务", FIX_A));
            }
            if (containsNonNegatedVague(acceptance)) {
                findings.add(finding(GATE_QUALITY, G2_VAGUE_ACCEPTANCE, SEVERITY_WARN, d.ref(),
                        "acceptance", "验收含无具体动作的空话（TBD/适当处理/考虑边界等），请改写成可观察的判定动作与预期结果",
                        FIX_B));
            }
            AcceptanceKindValidator.Result kindCheck =
                    AcceptanceKindValidator.validate(parseDeclaredKind(d.declaredKindRaw()), acceptance);
            if (kindCheck instanceof AcceptanceKindValidator.Result.Fail fail) {
                findings.add(finding(GATE_QUALITY, G2_KIND_FORM_CONFLICT, SEVERITY_BLOCK, d.ref(),
                        "acceptance", fail.reason(), FIX_A));
            } else if (kindCheck instanceof AcceptanceKindValidator.Result.Warn warn) {
                findings.add(finding(GATE_QUALITY, G2_KIND_FORM_CONFLICT, SEVERITY_WARN, d.ref(),
                        "acceptance", warn.hint(), FIX_B));
            }
        }
    }

    /**
     * 是否存在**非否定语境**的空话词命中：逐个匹配，回看同一分句内是否是否定句式；
     * 是则跳过该项，其余命中即视为空话。
     */
    private static boolean containsNonNegatedVague(String text) {
        java.util.regex.Matcher matcher = VAGUE_ACCEPTANCE_PATTERN.matcher(text);
        while (matcher.find()) {
            int clauseStart = clauseStartBefore(text, matcher.start());
            if (VAGUE_NEGATION.matcher(text.substring(clauseStart, matcher.start())).find()) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static int clauseStartBefore(String text, int before) {
        for (int i = before - 1; i >= 0; i--) {
            if (CLAUSE_BOUNDARY.indexOf(text.charAt(i)) >= 0) {
                return i + 1;
            }
        }
        return 0;
    }

    /**
     * 显式声明的 kind 解析：只有「非空且是合法枚举」才算显式；缺失/非法值一律返回 {@code null}
     * （= 未声明，走 WARN 放行，不误伤存量产物）。
     */
    private static AcceptanceKind parseDeclaredKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return AcceptanceKind.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String firstBlankField(DraftSnapshot d) {
        if (isBlank(d.title())) {
            return "title";
        }
        if (isBlank(d.content())) {
            return "content";
        }
        if (isBlank(d.deliverable())) {
            return "deliverable";
        }
        if (isBlank(d.acceptance())) {
            return "acceptance";
        }
        return null;
    }

    // ── payload 形状（写与清同源）───────────────────────────────────

    /**
     * 一条草案的 findings payload：{@code {findings, ruleVersion, checkedAt}}。
     *
     * <p><b>形状必须由本类出</b>：写点与清点同源，避免新增写点只照抄「写」的一半导致「只写不清」复发；
     * 「有结论」与「已清零」是同一结构的两种取值，消费方只看 {@code findings} 是否为空。</p>
     */
    public static Map<String, Object> payload(List<Finding> findings, String checkedAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("findings", findings == null ? List.of() : List.copyOf(findings));
        payload.put("ruleVersion", RULE_VERSION);
        payload.put("checkedAt", checkedAt);
        return payload;
    }

    /** 清零 payload：结构不变、{@code findings} 为空。 */
    public static Map<String, Object> emptyPayload(String clearedAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("findings", List.of());
        payload.put("ruleVersion", RULE_VERSION);
        payload.put("clearedAt", clearedAt);
        return payload;
    }

    /**
     * 读取 {@link #payload} 写下的 findings（JSONB 反序列化后的 Map 形态），供只读展示投影复用。
     *
     * <p>坏行 / 非 Map / 缺字段都按空列表处理，不抛异常：展示侧不应因为一条脏 payload
     * 让整个草案页打不开。字段名与 {@link #finding} 的写入 schema 保持单源。</p>
     */
    public static List<Finding> findingsOf(Object rawPayload) {
        if (!(rawPayload instanceof Map<?, ?> payload)
                || !(payload.get("findings") instanceof List<?> rawFindings)
                || rawFindings.isEmpty()) {
            return List.of();
        }
        List<Finding> findings = new ArrayList<>(rawFindings.size());
        for (Object item : rawFindings) {
            if (item instanceof Finding finding) {
                findings.add(finding);
                continue;
            }
            if (!(item instanceof Map<?, ?> row)) {
                continue;
            }
            findings.add(new Finding(
                    text(row.get("gate")),
                    text(row.get("ruleId")),
                    text(row.get("severity")),
                    text(row.get("draftRef")),
                    text(row.get("subject")),
                    text(row.get("evidence")),
                    text(row.get("fixClass")),
                    text(row.get("disposition")),
                    text(row.get("ruleVersion"))));
        }
        return List.copyOf(findings);
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        return value instanceof CharSequence chars ? chars.toString() : String.valueOf(value);
    }

    /**
     * 构造一条新 finding：{@code disposition} 恒 {@code open}、{@code ruleVersion} 恒取当前版本。
     *
     * <p>对外可见是刻意的：调用点若自行 {@code new Finding(...)}，就要手填 {@code disposition}
     * 与 {@code ruleVersion}——前者是收敛守卫的判据、后者是灰度统计的分组键，填错不报错、
     * 只会让统计静默失真。</p>
     */
    public static Finding finding(String gate, String ruleId, String severity, String draftRef,
                                  String subject, String evidence, String fixClass) {
        return new Finding(gate, ruleId, severity, draftRef, subject, evidence,
                fixClass, DISPOSITION_OPEN, RULE_VERSION);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
