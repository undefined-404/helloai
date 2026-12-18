package com.helloai.core.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 内部执行链的「工具调用上下文」——把执行者的真实标识<b>带外</b>注入内部工具的调用参数
 * （REF-8.1 A1 接线）。
 *
 * <p><b>为什么存在</b>：内部 LLM（{@code API_KEY_LLM}）走进程内 {@code AgentLoop}，模型
 * <b>无从得知</b>自己本轮的执行者 {@code agentId} 与当前 {@code subTaskId}（这两个值不进入
 * systemPrompt / userPrompt；{@code AgentLoopInput.agentId} 仅用于事件埋点）。而
 * {@link com.helloai.core.agent.runtime.tool.InternalLlmExecutorTools} 的读型 / 交付登记工具
 * 需要这两个标识做归属校验——若交给模型自报，只会得到幻觉值。故由执行链在调用工具前
 * <b>带外</b>注入真实值，模型无需也无法自报。</p>
 *
 * <p><b>为什么用 {@link ThreadLocal} 而非显式传参</b>：工具执行入口
 * {@link ToolExecutor#execute(String, String)} 的签名由循环调用点固定（{@code ChatModelToolLoop}），
 * 而在「不动 {@code ChatModelToolLoop} 循环本体」的红线下（借鉴落地 §10.5），
 * 上下文无法经方法参数下沉到执行器——带外绑定是<b>唯一合规路径</b>。绑定/解绑严格成对
 * （{@code RuntimeTurnExecutor} 以 {@code try/finally} 保证），且为请求内线程局部状态，
 * <b>不构成单实例假设</b>（区别于进程级注册表式缺陷）。</p>
 *
 * <p><b>注入纪律（两道门控，避免误伤）</b>：
 * <ol>
 *   <li><b>前缀门控</b>——仅 {@link #INTERNAL_TOOL_PREFIX}（{@code internal_}）前缀工具注入，
 *       外部 MCP 工具（{@code web_search} / {@code get_sub_task_detail} 等）逐字不变；</li>
 *   <li><b>schema 门控</b>——仅注入工具自身 {@code @ToolParam} <b>已声明</b>的字段
 *       （从 {@code inputSchema} 的 {@code properties} 派生，与工具注解<b>同源防漂移</b>），
 *       无参 / 无该字段的工具（如 {@code internal_list_skills}）不受影响。</li>
 * </ol>
 * 平台注入值<b>覆盖</b>模型所给值（执行链鉴定的标识为权威，不信任入参）。</p>
 *
 * <p><b>纯静态工具</b>：无 Spring 依赖，可独立单测（对齐 {@code UpstreamAttachmentRenderer} 风格）。</p>
 */
@Slf4j
public final class ToolInvocationContext {

    /** 内部 LLM 进程内工具名前缀（与外部 MCP 工具区分，见 {@code InternalLlmExecutorTools}）。 */
    public static final String INTERNAL_TOOL_PREFIX = "internal_";

    /** 平台注入字段名——须与 {@code InternalLlmExecutorTools} 的 {@code @ToolParam} 同名。 */
    private static final String PARAM_AGENT_ID = "agentId";

    /**
     * 平台注入字段名（{@code taskId}）。
     *
     * <p><b>消费方（`GT-3` 起）</b>：{@code GitAuditTools} 的 {@code internal_git_status} /
     * {@code internal_git_diff} 声明了 {@code @ToolParam(required = false) Long taskId}，
     * 任务是「按任务 ID 定位宿主工作区目录」。此前该支长期零消费方、仅靠预留理由保留——
     * 保留是对的：它避免了「新工具声明了 taskId 却拿不到值」这类<b>静默失败</b>。</p>
     *
     * <p><b>工具侧仍不得采信入参</b>：注入是<b>覆盖</b>模型所给值；工具方法内一律读
     * {@link #currentTaskId()} / {@link Ids#taskId()}，不要用形参兜底——用形参等于允许模型
     * 指定「去读哪个任务的仓库」。</p>
     */
    private static final String PARAM_TASK_ID = "taskId";

    private static final String PARAM_SUB_TASK_ID = "subTaskId";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 当前线程绑定的执行者标识（未绑定为 {@code null}）。 */
    private static final ThreadLocal<Ids> CURRENT = new ThreadLocal<>();

    /**
     * 本执行链<b>已调用过的内部工具名</b>（REF-8.1.1）。
     *
     * <p>用途：「知情后才许做的动作」的判据——例如 {@code internal_report_blocked}（自报阻塞）
     * 要求先读过子任务详情（{@code internal_get_sub_task_detail}），否则拒绝。
     * 登记点在 {@link #inject}（内部工具执行的唯一咽喉），随 {@link #bind} 重置、
     * {@link #unbind} 清空，与执行链生命周期严格一致。</p>
     */
    private static final ThreadLocal<Set<String>> CALLED = new ThreadLocal<>();

    /**
     * 本执行链<b>已按需加载过的内部工具描述</b>（MA-5「目录 + 按需取」）。
     *
     * <p>用途：{@code internal_load_tool} 的 <b>turn 内缓存</b>——模型在同一轮执行里
     * 反复加载同一个工具时命中缓存，杜绝重复查询 / 重复解析。生命周期与
     * {@link #CALLED} 完全一致（{@link #bind} 重置、{@link #unbind} 清空、
     * {@link #capture}/{@link #callWith} 跨线程共享同一 Map 实例）；线程池线程
     * 复用不串味（{@code callWith} 退出时严格还原）。</p>
     */
    private static final ThreadLocal<Map<String, String>> TOOL_CACHE = new ThreadLocal<>();

    /**
     * 本轮允许执行的工具名集合（模型可见集合同源，随每一轮 LLM 调用更新）。
     * {@code null} = 未绑定本轮（直调 / 诊断路径）/ 不限制，保持既有行为；非 null（含空集）
     * = 执行层强校验，不在集合内的工具名一律拒绝（{@code tool_not_allowed}）。
     */
    private static final ThreadLocal<Set<String>> ALLOWED_TOOLS = new ThreadLocal<>();

    private ToolInvocationContext() {
    }

    /**
     * 本轮工具调用的执行者标识四元组 + 执行轮次；任一项可为 null（该字段则不注入）。
     *
     * <p>{@code taskId} 由 `SL-8` 透传：沙箱槽键是任务级的，执行链本来就知道
     * 子任务属于哪个任务；把它一并绑定后，工具层构造任务级工作区句柄不再需要二次查库。</p>
     *
     * <p>{@code reviewer} 由 `SL-10` 注入：reviewer 走业务面
     * （{@code subtask_review}/{@code task_final_report_review} 场景），其沙箱命令应选
     * {@code SandboxCallOrigin.REVIEWER} 且工作区句柄只读挂载——只有 {@code bind} 时
     * 按场景显式声明，不从 agent 角色反推（对齐 `SL-4` origin 显式声明纪律）。</p>
     */
    public record Ids(Long agentId, Long taskId, Long subTaskId, int round, boolean reviewer) {
    }

    /**
     * 绑定本轮执行链的真实标识（由 {@code RuntimeTurnExecutor} 在 {@code agentLoop.run()} 前调用）。
     * 与 {@link #unbind()} 严格成对，二次绑定覆盖旧值。
     *
     * @param taskId 子任务所属任务 ID（`SL-8`：任务级工作区句柄用；可为 null）
     * @param round  执行轮次（`SL-4`：沙箱台账来源/轮次用；缺省 0）
     * @param reviewer 是否审核角色（`SL-10`；reviewer 走只读挂载 + REVIEWER origin）
     */
    public static void bind(Long agentId, Long taskId, Long subTaskId, int round, boolean reviewer) {
        CURRENT.set(new Ids(agentId, taskId, subTaskId, Math.max(round, 0), reviewer));
        CALLED.remove();   // 二次绑定 = 新执行链，调用记录清零
        TOOL_CACHE.remove(); // 新执行链，工具描述缓存一并清零（MA-5：turn 级缓存不跨 turn）
    }

    /** 绑定标识（默认非 reviewer；任务子任务执行链使用，`SL-10`）。 */
    public static void bind(Long agentId, Long taskId, Long subTaskId, int round) {
        bind(agentId, taskId, subTaskId, round, false);
    }

    /** 绑定标识（不绑定 taskId；轮次显式；默认非 reviewer）。 */
    public static void bind(Long agentId, Long subTaskId, int round) {
        bind(agentId, null, subTaskId, round, false);
    }

    /** 绑定标识（轮次 0；业务面 / 无轮次语义的调用方使用；默认非 reviewer）。 */
    public static void bind(Long agentId, Long subTaskId) {
        bind(agentId, null, subTaskId, 0, false);
    }

    /** 当前执行轮次（未绑定返回 0）。 */
    public static int currentRound() {
        Ids ids = CURRENT.get();
        return ids == null ? 0 : ids.round();
    }

    /** 当前绑定的任务 ID（未绑定 / 未透传返回 {@code null}；`SL-8`）。 */
    public static Long currentTaskId() {
        Ids ids = CURRENT.get();
        return ids == null ? null : ids.taskId();
    }

    /**
     * 当前是否审核角色（`SL-10`）；未绑定返回 {@code false}。
     *
     * <p>供 {@code SandboxRuntimeAdapter.toRef} / {@code InternalLlmExecutorTools} 决策
     * 「只读挂载 + REVIEWER origin」。</p>
     */
    public static boolean currentReviewer() {
        Ids ids = CURRENT.get();
        return ids != null && ids.reviewer();
    }

    /** 解绑（{@code agentLoop.run()} 返回后必须调用，防线程复用串味）。 */
    public static void unbind() {
        CURRENT.remove();
        CALLED.remove();
        TOOL_CACHE.remove();
        ALLOWED_TOOLS.remove();
    }

    /**
     * 设置本轮允许执行的工具名集合（由循环在每轮请求前以「本轮交给模型的工具回调名」更新）。
     * 传 {@code null} 表示解除限制；空集合表示本轮一个工具也不许执行。
     */
    public static void restrictTools(Set<String> allowedToolNames) {
        if (allowedToolNames == null) {
            ALLOWED_TOOLS.remove();
        } else {
            ALLOWED_TOOLS.set(Set.copyOf(allowedToolNames));
        }
    }

    /**
     * 当前线程是否允许执行该工具：未设置限制（{@code null}）⇒ true；否则必须在集合内。
     */
    public static boolean isToolAllowed(String toolName) {
        Set<String> allowed = ALLOWED_TOOLS.get();
        return allowed == null || (toolName != null && allowed.contains(toolName));
    }

    /** 当前线程的工具限制集合（未限制返回 {@code null}）；供循环在每轮结束后还原。 */
    public static Set<String> allowedTools() {
        return ALLOWED_TOOLS.get();
    }

    /**
     * 登记「本执行链调用过该内部工具」（由工具方法自身在入口调用，REF-8.1.1）。
     *
     * <p>刻意<b>不</b>放在 {@link #inject} 里：注入是参数改写点，直连调用（单测 / 进程内复用）
     * 不经过它；放在工具方法入口才与「工具确实被执行」等价。</p>
     *
     * @param toolName 工具名（须与 {@code @Tool(name=…)} 逐字一致）
     */
    public static void markCalled(String toolName) {
        if (CURRENT.get() == null || toolName == null) {
            return;
        }
        Set<String> called = CALLED.get();
        if (called == null) {
            called = java.util.concurrent.ConcurrentHashMap.newKeySet();
            CALLED.set(called);
        }
        called.add(toolName);
    }

    /**
     * 本执行链是否调用过某内部工具（未绑定 / 未调用均为 false）。
     *
     * @param toolName 工具名（须与 {@code @Tool(name=…)} 逐字一致）
     */
    public static boolean hasCalled(String toolName) {
        Set<String> called = CALLED.get();
        return called != null && toolName != null && called.contains(toolName);
    }

    /**
     * 缓存「本执行链已按需加载过的工具描述」（{@code internal_load_tool} 使用，MA-5）。
     *
     * <p>turn 内缓存：同一轮执行里重复加载同一工具直接命中，杜绝重复查询 / 重复解析；
     * 生命周期随 {@link #bind}/{@link #unbind} 重置与清空，不跨 turn 泄漏。</p>
     *
     * @param name        工具名（须与 {@code @Tool(name=…)} 逐字一致）
     * @param description 生效描述；{@code null} 不缓存（未知工具不占位，允许后续重试）
     */
    public static void cacheTool(String name, String description) {
        if (CURRENT.get() == null || name == null || description == null) {
            return;
        }
        Map<String, String> cache = TOOL_CACHE.get();
        if (cache == null) {
            cache = new java.util.concurrent.ConcurrentHashMap<>();
            TOOL_CACHE.set(cache);
        }
        cache.put(name, description);
    }

    /**
     * 读取本执行链已缓存的工具描述；未绑定 / 未缓存返回 {@code null}（MA-5）。
     *
     * @param name 工具名（须与 {@code @Tool(name=…)} 逐字一致）
     */
    public static String cachedTool(String name) {
        Map<String, String> cache = TOOL_CACHE.get();
        return cache == null || name == null ? null : cache.get(name);
    }

    /** 当前线程绑定的标识；未绑定返回 {@code null}（仅供诊断 / 测试）。 */
    public static Ids current() {
        return CURRENT.get();
    }

    /**
     * 执行链上下文的**可跨线程快照**。
     *
     * <p><b>为什么必须能跨线程</b>：{@code CancellableToolExecutor}（REF-8.6 单工具超时装饰器）
     * 把工具调用提交到独立线程池（线程名 {@code agent-tool-timeout-N}）后
     * {@code future.get(timeout)} 等待。而本类的上下文状态都是 {@link ThreadLocal}——
     * 子线程读不到父线程的绑定 ⇒ {@code requireInternalChain()} 判定「缺少执行链上下文」⇒
     * <b>全部 {@code internal_*} 工具在这条路径上 100% 失败</b>（实测：get_sub_task_detail 6 次 /
     * get_deps_summary 6 次 / list_skills 2 次 / run_in_sandbox 4 次，success 全为 false）。</p>
     *
     * <p>{@code called} 刻意<b>共享同一 Set 实例</b>（不复制）：工具在子线程执行时
     * {@link #markCalled(String)} 写入的记录，必须对父线程可见——否则
     * 「internal_report_blocked 要求先读子任务详情」的判据会永远为 false。</p>
     *
 * @param ids       执行者标识
 * @param called    已调用内部工具集（同一实例引用；并发安全容器，允许超时后仍运行的
 *                  子线程与父线程并发读写，HRD-10）
 * @param toolCache 已按需加载的工具描述缓存（同一实例引用，{@link #TOOL_CACHE}；
 *                  并发安全容器）
 * @param allowedTools 本轮允许执行的工具名集合（{@code null} = 不限制；HRD-4）
     */
    public record Scope(Ids ids, Set<String> called, Map<String, String> toolCache, Set<String> allowedTools) {
    }

    /**
     * 捕获当前线程的执行链上下文；未绑定返回 {@code null}
     * （用方可据此决定「原样直调」而不必关心细节）。
     */
    public static Scope capture() {
        Ids ids = CURRENT.get();
        if (ids == null) {
            return null;
        }
        Set<String> called = CALLED.get();
        if (called == null) {
            // ★必须写回当前线程：否则子线程 markCalled 写的是「父线程拿不到的临时 Set」，
            // hasCalled() 在父线程永远为 false（「先读详情才许报阻塞」的判据会失效）
            called = java.util.concurrent.ConcurrentHashMap.newKeySet();
            CALLED.set(called);
        }
        Map<String, String> toolCache = TOOL_CACHE.get();
        if (toolCache == null) {
            // 同 called：必须写回当前线程，否则子线程 cacheTool 写进「父线程拿不到」的临时 Map，
            // 父线程的 cachedTool 命中率恒为 0（internal_load_tool 的 turn 内缓存会失效）
            toolCache = new java.util.concurrent.ConcurrentHashMap<>();
            TOOL_CACHE.set(toolCache);
        }
        return new Scope(ids, called, toolCache, ALLOWED_TOOLS.get());
    }

    /**
     * 在指定上下文快照中执行动作（供跨线程工具执行使用）：进入时装载、退出时严格还原，
     * 不污染宿主线程（线程池线程会被复用，必须还原）。
     *
     * @param scope  快照（{@code null} ⇒ 无上下文，直接执行）
     * @param action 实际动作
     */
    public static <T> T callWith(Scope scope, java.util.function.Supplier<T> action) {
        if (scope == null) {
            return action.get();
        }
        Ids prevIds = CURRENT.get();
        Set<String> prevCalled = CALLED.get();
        Map<String, String> prevToolCache = TOOL_CACHE.get();
        Set<String> prevAllowed = ALLOWED_TOOLS.get();
        CURRENT.set(scope.ids());
        CALLED.set(scope.called());
        TOOL_CACHE.set(scope.toolCache());
        if (scope.allowedTools() == null) {
            ALLOWED_TOOLS.remove();
        } else {
            ALLOWED_TOOLS.set(scope.allowedTools());
        }
        try {
            return action.get();
        } finally {
            if (prevIds == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(prevIds);
            }
            if (prevCalled == null) {
                CALLED.remove();
            } else {
                CALLED.set(prevCalled);
            }
            if (prevToolCache == null) {
                TOOL_CACHE.remove();
            } else {
                TOOL_CACHE.set(prevToolCache);
            }
            if (prevAllowed == null) {
                ALLOWED_TOOLS.remove();
            } else {
                ALLOWED_TOOLS.set(prevAllowed);
            }
        }
    }

    /**
     * 把平台标识注入内部工具的调用参数（两道门控见类 javadoc）。
     *
     * <p><b>三支的消费现状</b>：{@code agentId} / {@code subTaskId} 各有多个内部工具以
     * {@code @ToolParam} 声明，属<b>在用</b>；{@code taskId} 自 `GT-3` 起也有消费方
     * （{@code GitAuditTools} 的两个工具），同时在 {@link #currentTaskId()} 上仍有一条
     * <b>不经参数</b>的直读通路（任务级工作区句柄）。两条通路不是二选一：注入让工具形参拿到
     * 真实值，直读让「不在参数面」的代码也能拿到——工具方法内只应使用后者。</p>
     *
     * @param toolName      工具名（非 {@link #INTERNAL_TOOL_PREFIX} 前缀则<b>原样返回</b>）
     * @param inputSchema   工具自身的输入 schema（JSON 字符串，取自
     *                      {@code ToolCallback.getToolDefinition().inputSchema()}）；
     *                      null / 空白 / 解析失败时按「放行」处理（已受前缀门控约束，
     *                      且多重键会被 spring-ai 按参数名取参时忽略）
     * @param argumentsJson 模型产出的调用参数（原样透传；非法 JSON 时退化为「仅平台标识」对象）
     * @return 注入后的参数 JSON；未绑定上下文或非内部工具时返回入参本身
     */
    public static String inject(String toolName, String inputSchema, String argumentsJson) {
        Ids ids = CURRENT.get();
        if (ids == null || toolName == null || !toolName.startsWith(INTERNAL_TOOL_PREFIX)) {
            return argumentsJson;
        }
        ObjectNode node = parseObject(argumentsJson);
        if (ids.agentId() != null && declares(inputSchema, PARAM_AGENT_ID)) {
            node.put(PARAM_AGENT_ID, ids.agentId());
        }
        // taskId：`GT-3` 起有真实消费方（GitAuditTools 的两个工具声明了 @ToolParam taskId），
        // 故 schema 门控在此路径上不再恒为 false。写作位置不变，仍受 declares() 约束——
        // 未声明该字段的工具逐字不会多出键（含 schema 取不到时的 fail-open 放行，那时多写的键
        // 会被 spring-ai 按参数名取参忽略）。
        //
        // ★工具侧纪律（本次同批写进 GitAuditTools）：只读 currentTaskId()，不用形参兜底。
        // 注入值覆盖模型所给值，所以「用形参」在本路径上等价于「采信模型」，那会让模型得以
        // 指定去读哪个任务的仓库。
        if (ids.taskId() != null && declares(inputSchema, PARAM_TASK_ID)) {
            node.put(PARAM_TASK_ID, ids.taskId());
        }
        if (ids.subTaskId() != null && declares(inputSchema, PARAM_SUB_TASK_ID)) {
            node.put(PARAM_SUB_TASK_ID, ids.subTaskId());
        }
        return node.toString();
    }

    /** 解析模型参数为可写对象；null / 空白 → 空对象；非法 JSON → 空对象（仅保留平台标识）。 */
    private static ObjectNode parseObject(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode node = MAPPER.readTree(argumentsJson);
            if (node != null && node.isObject()) {
                return (ObjectNode) node;
            }
            return MAPPER.createObjectNode();
        } catch (Exception e) {
            log.warn("工具调用参数非合法 JSON，退化为仅注入平台标识: err={}", e.getMessage());
            return MAPPER.createObjectNode();
        }
    }

    /** schema 是否声明了某字段（从 {@code properties} 派生，与 {@code @ToolParam} 同源）。 */
    private static boolean declares(String inputSchema, String param) {
        if (inputSchema == null || inputSchema.isBlank()) {
            return true;
        }
        try {
            JsonNode properties = MAPPER.readTree(inputSchema).path("properties");
            return properties.isObject() && properties.has(param);
        } catch (Exception e) {
            log.debug("工具 inputSchema 解析失败，按放行处理: err={}", e.getMessage());
            return true;
        }
    }
}
