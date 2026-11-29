package com.helloai.core.agent;

import com.helloai.common.constant.AgentAccessType;
import com.helloai.core.agent.entity.Agent;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 能力匹配工具类。
 *
 * <p>P3 能力画像：Agent 的 capabilities 是可独立覆盖的 Map，
 * 注册时按 accessType 默认值填充，调用方按需匹配。</p>
 */
public final class AgentCapability {

    private AgentCapability() {}

    /** 能力键：底层模型具备图片理解（多模态）。默认 false，注册时按模型实际能力覆盖。 */
    public static final String SUPPORTS_IMAGE_UNDERSTANDING =
            AgentAccessType.CAP_SUPPORTS_IMAGE_UNDERSTANDING;
    /** 能力键：底层模型具备音频理解（多模态）。默认 false，注册时按模型实际能力覆盖。 */
    public static final String SUPPORTS_AUDIO_UNDERSTANDING =
            AgentAccessType.CAP_SUPPORTS_AUDIO_UNDERSTANDING;
    /** 能力键：底层模型具备视频理解（多模态）。默认 false，注册时按模型实际能力覆盖。 */
    public static final String SUPPORTS_VIDEO_UNDERSTANDING =
            AgentAccessType.CAP_SUPPORTS_VIDEO_UNDERSTANDING;

    /**
     * 合并默认值与覆盖值（覆盖优先，缺失则取默认）。
     *
     * @param type     接入类型（决定默认 capabilities）
     * @param override 覆盖值（可为 null 或空）
     * @return 合并后的 Map
     */
    public static Map<String, Object> mergeDefaults(AgentAccessType type, Map<String, Object> override) {
        Map<String, Object> merged = new HashMap<>(type.defaultCapabilities());
        if (override != null && !override.isEmpty()) {
            merged.putAll(override);
        }
        return merged;
    }

    /**
     * 判断 Agent 是否具备指定能力。
     *
     * @param agent   Agent
     * @param key     能力名（如 supportsPull / supportsMCP / isSlow / supportsImageUnderstanding）
     * @return true-具备（值为 true）/ 能力未配置视为 false
     */
    public static boolean hasCapability(Agent agent, String key) {
        Map<String, Object> caps = agent.getCapabilities();
        if (caps == null || !caps.containsKey(key)) return false;
        Object v = caps.get(key);
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return Boolean.parseBoolean(String.valueOf(v));
    }

    /**
     * 判断 Agent 是否同时具备多个能力。
     */
    public static boolean hasAllCapabilities(Agent agent, List<String> keys) {
        if (keys == null || keys.isEmpty()) return true;
        for (String k : keys) {
            if (!hasCapability(agent, k)) return false;
        }
        return true;
    }

    /**
     * 判断 Agent 是否具备任一能力。
     */
    public static boolean hasAnyCapability(Agent agent, List<String> keys) {
        if (keys == null || keys.isEmpty()) return false;
        for (String k : keys) {
            if (hasCapability(agent, k)) return true;
        }
        return false;
    }

    /**
     * 取数值型能力（如 maxConcurrentTasks）。
     *
     * @param defaultValue 缺失或非数值时返回的默认值
     */
    public static int getIntCapability(Agent agent, String key, int defaultValue) {
        Map<String, Object> caps = agent.getCapabilities();
        if (caps == null) return defaultValue;
        Object v = caps.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) {
            try { return Integer.parseInt(s); } catch (NumberFormatException ignored) {
                // 解析失败按缺省处理（返回 null），调用方回退默认值
            }
        }
        return defaultValue;
    }

    /**
     * §6.52 本机执行能力判定：CLI_CLIENT 天然可本机操作；
     * API_KEY_LLM 需 {@code capabilities.supportsMCP=true}。
     *
     * <p><b>归属说明（W8 归位）</b>：原为 {@code task.service.SubTaskDispatchService}
     * 的静态方法，但它判定依据**全部是 Agent 自身字段**（{@code accessType} + {@code capabilities}），
     * 属 agent 领域规则，故迁入本工具类。归位后：
     * <ul>
     *   <li>{@code agent} 侧（{@code ResilientDispatcher}）直接调用，不再 import task 域；</li>
     *   <li>{@code task} / {@code review} 侧调用成为顺向合法的 {@code *→agent} 依赖。</li>
     * </ul>
     * 判定语义与原实现<b>逐字一致</b>（含「值非 {@code Boolean.TRUE} 即视为无能力」这一严格口径，
     * 故此处刻意不复用 {@link #hasCapability} 的宽松解析）。</p>
     *
     * @param agent Agent；null 视为可本机执行（与原实现一致）
     * @return true-具备本机执行能力
     */
    public static boolean hasLocalExecutionCapability(Agent agent) {
        return hasLocalExecutionCapability(agent, false);
    }

    /**
     * §6.52 本机执行能力判定（<b>含沙箱通道</b>）。
     *
     * <h2>为什么需要这个重载（★口径订正 2026-11-29）</h2>
     * <p>原判据只有 {@code supportsMCP}，那是按「执行手段挂在 Agent 自己身上」设计的。但本闸立于
     * <b>2026-08-10</b>（{@code 95e646d3}），而平台给内部 LLM 配沙箱执行通道是在
     * <b>2026-11-15/19</b>（{@code fdc61af8} / {@code 18deac4d}，{@code internal_run_in_sandbox}）——
     * <b>闸的立论前提在它自身代码之后三个月就被推翻了</b>，而判据没跟着改。</p>
     *
     * <p>事实层面（2026-11-29 真机实测，不是推断）：内部 LLM 的 {@code internal_run_in_sandbox}
     * 在 {@code python:3.12} 默认规格里有 {@code python3} 与 {@code git}，能执行 shell、能改
     * {@code /workspace/repo} 下的文件；而平台 JGit 读的是<b>同一份磁盘</b>，因此它的改动照样能
     * 被 {@code ExecutorCommitCoordinator} 代提交成 {@code a{n}}。<b>「不能在本机跑东西」这个
     * 结论对内部 LLM 已经不成立</b>。</p>
     *
     * <p><b>所以 {@code supportsMCP} 是问错了问题</b>：它问「这个 Agent 自己能不能挂 MCP」，
     * 而闸想问的是「这个 Agent 有没有可用的执行手段」。执行手段有两个来源——Agent 自带
     * （{@code supportsMCP}）<b>或</b>平台代跑（沙箱）。只看前者会漏掉后者。</p>
     *
     * <h2>为什么沙箱可用性由调用方传入，而不是在这里查配置</h2>
     * <p>本类是<b>纯静态工具、零依赖</b>（无 {@code @Component}、不持有任何 Bean），这是它在
     * {@code agent}/{@code task}/{@code review} 三域被直接调用的前提。为查「沙箱是否启用」而注入
     * {@code OpenSandboxProperties} 会把纯函数变成有状态组件，调用点全部要改。故由<b>已经持有配置的
     * 调用方</b>（{@code ResilientDispatcher}）传入。默认重载传 {@code false} = 维持旧语义，
     * 保证「不知道沙箱状态」的调用方行为不变（fail-close：宁可少判能力，不可凭空放行）。</p>
     *
     * <p><b>★与「A 能力闸」的区别不变</b>：沙箱能跑 shell <b>不等于</b>能解析结构化附件
     * （{@code xlsx}/{@code docx} 的列还得用库解）。故 {@link #hasStructuredAttachmentReadCapability}
     * <b>不跟着改</b>——两者本就刻意分开命名，此处正是它兑现价值的地方。</p>
     *
     * @param agent        Agent；null 视为可本机执行（与原实现一致）
     * @param sandboxReady 平台沙箱执行通道此刻是否可用（{@code internal_run_in_sandbox} 是否在册）
     * @return true-具备本机执行能力
     */
    public static boolean hasLocalExecutionCapability(Agent agent, boolean sandboxReady) {
        if (agent == null || agent.getAccessType() != AgentAccessType.API_KEY_LLM) {
            return true;
        }
        Object supportsMcp = agent.getCapabilities() != null
                ? agent.getCapabilities().get("supportsMCP") : null;
        // 自带执行手段（挂 MCP 工具）或平台代跑（沙箱执行链），任一成立即可。
        return Boolean.TRUE.equals(supportsMcp) || sandboxReady;
    }

    /**
     * `LOG-20261011-007` A 能力闸：判断 Agent 是否具备「<b>读取并解析原始附件</b>」的能力。
     *
     * <p><b>为什么需要独立命名（而不直接在调用点复用 {@link #hasLocalExecutionCapability}）</b>：
     * 两者当前判据相同，但<b>问题域不同</b>——前者问「能不能在本机跑东西」，本方法问
     * 「能不能打开用户给的结构化文件本体」。独立命名让语义在调用点自解释，
     * 且未来若出现「只能读结构化附件、但不能跑 shell」的新接入类型（或反之），
     * 只需在本方法内扩展，<b>调用方零改动</b>。</p>
     *
     * <p><b>当前判据 = 本机执行能力</b>（委托 {@link #hasLocalExecutionCapability}，判据单源防漂移）：</p>
     * <ul>
     *   <li>{@code CLI_CLIENT} ⇒ {@code true}（自己有文件系统 / 浏览器，能真打开文件）；</li>
     *   <li>{@code API_KEY_LLM} ⇒ 仅当 {@code capabilities.supportsMCP == Boolean.TRUE}（可挂结构化解析类 MCP 工具）。</li>
     * </ul>
     *
     * <p><b>为什么 API_KEY_LLM 默认判「无能力」</b>：内部执行者虽有
     * {@code internal_read_attachment}（`REF-8.1` 交付），但它<b>只服务文本族</b>——
     * xlsx / docx / pdf 等二进制结构化附件的正文由本平台<b>解不出结构化列</b>，
     * 只能由执行者在沙箱里用脚本/库自己解。
     * <p><b>口径订正（`G-055` ②）</b>：该工具此前是
     * {@code new String(content, UTF_8)} 一条直路，二进制被解成乱码<b>冒充正文</b>回给模型；
     * 现已改为「非文本族显式拒绝 + 指路 {@code internal_stage_attachment_to_sandbox}」。
     * ⇒ 本方法<b>结论不变</b>（平台仍不具备结构化解析能力），但理由已从
     * 「通道会把字节读坏」改为「通道只读文本、二进制须由沙箱解析」——
     * 若沿用旧措辞，读的人会以为这是解码 bug，而它其实是能力边界。</p>
     *
     * @param agent Agent；null 视为具备（与 {@link #hasLocalExecutionCapability} 同口径，
     *              保证「缺失提交者不误拦」的既有语义）
     * @return true-具备读取并解析原始附件的能力
     */
    public static boolean hasStructuredAttachmentReadCapability(Agent agent) {
        // 判据单源：当前与「本机执行能力」同判据；差异只在语义与未来扩展点。
        return hasLocalExecutionCapability(agent);
    }
}
