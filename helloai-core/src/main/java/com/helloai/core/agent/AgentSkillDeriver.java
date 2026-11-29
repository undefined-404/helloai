package com.helloai.core.agent;

import com.helloai.common.constant.AgentAccessType;
import com.helloai.core.system.port.ModelCapabilities;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Agent 技能（skills）best-effort 推导工具类。
 *
 * <p>{@code agent.skills} 供任务 {@code required_skills} 做 AND 匹配，
 * 但注册链路未显式填充时技能匹配会落空。本类按接入类型与注册名称/描述
 * 关键词推导基础技能标签，规则：<b>显式传入的技能优先</b>，其次在已有技能
 * 为空时才做推导（不覆盖手工显式值）。</p>
 *
 * <p>推导为 best-effort：结果只是合理的起点，管理员/Agent 可在注册或管理端
 * 更新时显式覆盖。</p>
 */
public final class AgentSkillDeriver {

    private AgentSkillDeriver() {}

    /** 关键词 → 技能标签（小写匹配，先列先得不叠加同标签）。 */
    private static final Map<String, String> KEYWORD_SKILLS = keywordSkills();

    /**
     * accessType 兜底基础技能（无任何关键词命中时保证至少一个技能）。
     *
     * <p><b>{@code web-search} 不在本表</b>：它原本挂在已退役的 {@code WEB_BROWSER} 类型上。
     * 该技能本身**未退役**——仍是标准技能词表的一项，只是改由名称/描述关键词命中
     * （{@code web} / {@code browser} / {@code search} / {@code 搜索} / {@code 浏览器} / {@code 爬虫} 等），
     * 任何接入类型的 Agent 都能通过描述声明它。故删的只是「按类型白送」这一条。
     * <b>{@code browser} 关键词是为退役配套补的</b>：原先把浏览器类 Agent 命名为
     * {@code *-browser} 是习惯做法（如当时的 {@code kimi-browser}），若只删类型兜底不补关键词，
     * 这些 Agent 会静默丢掉 skills 里唯一一项（判据 15：删一条通道必须同时确认另一条能接住）。</p>
     */
    private static final Map<AgentAccessType, String> BASE_SKILLS = Map.of(
            AgentAccessType.CLI_CLIENT, "shell",
            AgentAccessType.API_KEY_LLM, "code-review");

    /**
     * 标准技能标签集合（与前端 constants/agentSkills.ts、required_skills 词表对齐）。
     *
     * <p>能力驱动校验边界（D2=A）：explicitSkills 中属于标准集合的
     * 项必须满足模型能力谓词（{@link SkillCapabilityRequirements#satisfies}，
     * 键集与 {@link SkillCapabilityRequirements#REQUIRED} 严格同集合）；
     * 非标准项视为自定义技能豁免校验（平台侧能力声明，与模型原生能力无关）。</p>
     */
    public static final Set<String> STANDARD_SKILLS = Set.of(
            "shell", "docker", "sql", "web-search", "code-review", "python", "java", "thinking");

    /**
     * 推导技能列表。
     *
     * <p>优先级：① explicitSkills 非空 → 清洗后直接返回（手工显式值优先，
     * 不被推导覆盖）；② 否则按 accessType 基础技能 + 名称/描述关键词命中合并，
     * 去重保序。</p>
     *
     * @param type          接入类型（决定基础技能；null 按无基础技能处理）
     * @param name          Agent 名称（可为 null）
     * @param description   Agent 描述（可为 null）
     * @param explicitSkills 显式技能（可为 null/空）
     * @return 清洗后的技能列表（非 null，可能为空）
     */
    public static List<String> derive(AgentAccessType type, String name, String description,
                                      List<String> explicitSkills) {
        List<String> cleaned = clean(explicitSkills);
        if (!cleaned.isEmpty()) {
            return cleaned;
        }
        LinkedHashSet<String> skills = new LinkedHashSet<>();
        if (type != null) {
            String base = BASE_SKILLS.get(type);
            if (base != null) {
                skills.add(base);
            }
        }
        String haystack = haystackOf(name, description);
        for (Map.Entry<String, String> entry : KEYWORD_SKILLS.entrySet()) {
            if (haystack.contains(entry.getKey())) {
                skills.add(entry.getValue());
            }
        }
        return new ArrayList<>(skills);
    }

    /**
     * 按模型能力推导技能（API_KEY_LLM 注册/编辑使用）。
     *
     * <p>优先级：① 模型能力锁定（{@code lockedSkills}，始终追加不可取消）→
     * ② accessType 兜底基础技能 → ③ explicitSkills：标准技能按能力谓词判定（{@link SkillCapabilityRequirements#satisfies}）、
     * 自定义技能豁免放行（D2=A）→ ④ 名称/描述关键词兜底 → ⑤ <b>技能包自动挂载</b>（`G-022`）。<br>
     * 已识别模型（{@code caps != null}）时对结果净化：标准技能不满足谓词则移除（如 deepseek 模型描述含"搜索"
     * 也不会推导出 web-search）；未识别模型（{@code caps == null}）不净化，与 {@link #derive} 行为一致。</p>
     *
     * <p><b>`M-9` 换内容</b>：入参由「白名单两列」改为能力谓词快照
     * {@link ModelCapabilities}；「已识别」判据由「白名单非空」改为 {@code caps != null}；
     * {@code reasoning=false} ⇒ 结果不含 {@code thinking}（裁定 ①），{@code webSearch=false} ⇒ 不含 {@code web-search}。</p>
     *
     * <p><b>★⑤ `G-022` 技能包自动挂载</b>：选人处
     * {@code AgentSelectionConstraints} 对 {@code required_skills} 做 AND 匹配，而拆解侧
     * （本地 PG 实测 34/34 行）产出的全是 {@code eng-*} 技能包标签、能力侧只有粗粒度能力标签
     * ⇒ 跨命名空间恒失败、子任务永久 PENDING。修法不是统一词表，而是<b>让能力侧
     * 自动带上「本模型能承接的技能包」</b>：对引用边可满足的技能包，把其标签并入
     * {@code agent.skills}。于是选人处的 AND 匹配在两个命名空间之间<b>有了真实的边</b>，
     * 且边由模型事实（谓词）驱动、随模型目录变化自动重算。
     * ★不统一词表的理由：统一词表会迫使技能包点名模型，而 DSH 判据是
     * <b>「技能不点名模型」≠「技能不提需求」</b>——两者不可混同。</p>
     *
     * @param type           接入类型（决定基础技能；null 按无基础技能处理）
     * @param name           Agent 名称（可为 null）
     * @param description    Agent 描述（可为 null）
     * @param explicitSkills 用户显式传入的技能（可为 null/空）
     * @param caps           模型能力谓词快照（可为 null = 未识别模型降级）
     * @param packageLabels  可挂载技能包标签（可为 null/空 = 无技能包面，行为与补入 ⑤ 前逐字一致）
     * @return 清洗后的技能列表（非 null）
     */
    public static List<String> deriveWithCapabilities(
            AgentAccessType type, String name, String description,
            List<String> explicitSkills,
            ModelCapabilities caps,
            List<String> packageLabels) {

        LinkedHashSet<String> result = new LinkedHashSet<>();

        // ① 模型能力锁定（reasoning=true ⇒ thinking；始终追加，不可取消）
        result.addAll(SkillCapabilityRequirements.lockedSkills(caps));

        // ② accessType 兜底（保留行为）
        if (type != null) {
            String base = BASE_SKILLS.get(type);
            if (base != null) {
                result.add(base);
            }
        }

        // ③ explicitSkills：标准技能查能力谓词，自定义技能豁免放行（D2=A）
        for (String s : clean(explicitSkills)) {
            if (STANDARD_SKILLS.contains(s)) {
                if (caps != null && SkillCapabilityRequirements.satisfies(s, caps)) {
                    result.add(s);
                }
            } else {
                result.add(s);
            }
        }

        // ④ 关键词兜底（保留行为）
        String haystack = haystackOf(name, description);
        for (Map.Entry<String, String> entry : KEYWORD_SKILLS.entrySet()) {
            if (haystack.contains(entry.getKey())) {
                result.add(entry.getValue());
            }
        }

        // ⑤ G-022 技能包自动挂载：幂等并入（显式已声明的标签不重复）
        if (packageLabels != null) {
            result.addAll(packageLabels);
        }

        // 已识别模型（caps != null）：净化标准技能越界项（自定义技能与技能包保留）
        if (caps != null) {
            result.removeIf(s -> STANDARD_SKILLS.contains(s)
                    && !SkillCapabilityRequirements.satisfies(s, caps));
        }
        return new ArrayList<>(result);
    }

    /**
     * 上一重载的兼容入口（无技能包面；行为与补入 ⑤ 前<b>逐字一致</b>）。
     *
     * <p>供不关心技能包面的调用方与既有测试使用。</p>
     */
    public static List<String> deriveWithCapabilities(
            AgentAccessType type, String name, String description,
            List<String> explicitSkills,
            ModelCapabilities caps) {
        return deriveWithCapabilities(type, name, description, explicitSkills, caps, null);
    }

    /**
     * 清洗技能列表：trim、过滤空白、去重保序；null 或全空返回空列表。
     */
    public static List<String> clean(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return new ArrayList<>();
        }
        LinkedHashSet<String> skills = new LinkedHashSet<>();
        for (String s : raw) {
            if (s == null) {
                continue;
            }
            String trimmed = s.trim();
            if (!trimmed.isEmpty()) {
                skills.add(trimmed);
            }
        }
        return new ArrayList<>(skills);
    }

    private static String haystackOf(String name, String description) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        String d = description == null ? "" : description.toLowerCase(Locale.ROOT);
        return n + ' ' + d;
    }

    private static Map<String, String> keywordSkills() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("docker", "docker");
        map.put("容器", "docker");
        map.put("python", "python");
        map.put("java", "java");
        map.put("sql", "sql");
        map.put("数据库", "sql");
        map.put("shell", "shell");
        map.put("bash", "shell");
        map.put("powershell", "shell");
        map.put("脚本", "shell");
        map.put("cli", "shell");
        map.put("web", "web-search");
        map.put("search", "web-search");
        map.put("browser", "web-search");
        map.put("搜索", "web-search");
        map.put("检索", "web-search");
        map.put("联网", "web-search");
        map.put("浏览器", "web-search");
        map.put("爬虫", "web-search");
        map.put("review", "code-review");
        map.put("审查", "code-review");
        map.put("评审", "code-review");
        map.put("thinking", "thinking");
        map.put("思考", "thinking");
        map.put("推理", "thinking");
        map.put("深度思考", "thinking");
        return map;
    }
}
