package com.helloai.common.util;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 结构化验收命令（{@code sub_task.context.acceptanceCommand}）的解析与规范化。
 *
 * <p><b>解决的问题（`GT-8` 「合并后重跑验收机」此前阻塞的根因）</b>：{@code sub_task.acceptance}
 * 是一段<b>自然语言</b>，`AcceptanceKind.AUTOMATED` 只约束它「要写出可执行命令或断言」——
 * 那是写给 reviewer / agent 看的文本，平台侧<b>从未把这段文字变成命令去跑</b>。于是
 * 「每合并一支重跑验收机」没有承载点。</p>
 *
 * <p><b>为什么不从 {@code acceptance} 文本里抠命令</b>：抠命令等于让正则/LLM 在<b>关键闸门</b>上
 * 做解释；解释错了不报错，只表现为「验收恒过」或「验收恒不过」。判据 9 要求闸门 fail-close 且
 * 判据同源——所以命令必须是<b>显式声明</b>的独立字段，与验收文本各管一段。</p>
 *
 * <p><b>为什么放 {@code helloai-common}</b>：写入方在拆解域（{@code planner}，随草案一起声明）
 * 与任务域（{@code task}，人工编辑），读取方在 {@code review} / {@code agent} 域。按依赖链
 * {@code planner(0) > review(1) > task(2) > agent(4)}，任何一端持有键名都会让另一端反向依赖；
 * 纯数据契约落最底层，与 {@link ExecutionEnv}、{@link com.helloai.common.constant.SubTaskContextKeys}
 * 同一条理由（§7.2）。</p>
 *
 * <p><b>★「未声明」与「声明了但跑不起来」是两件事，不能混</b>：前者（键缺失 / {@code cmd} 空）
 * 表示本子任务<b>不适用</b>验收机，跳过即可；后者表示<b>环境或命令有问题</b>，必须显式失败。
 * 合并二者会让「没有验收命令」被读成「验收通过」，也会让「镜像缺 mvn」被读成「代码不合格」。</p>
 *
 * @param cmd            要执行的命令（bash 语义；空白 ⇒ 视为未声明）
 * @param cwd            容器内工作目录；缺省 {@link #DEFAULT_CWD}。**不做存在性校验**——
 *                       目录不在时命令自己非零退出，比平台先猜一遍更准
 * @param spec           沙箱规格名；{@code null} ⇒ 全局默认规格（见 {@code SandboxSpec} 解析）
 * @param timeoutSeconds 超时秒数；{@code null} / 非正 ⇒ 默认；调用方负责按
 *                       {@code SandboxExecutionService} 的钳制上限再收一次
 * @param expectExitCode 期望退出码；{@code null} ⇒ {@link #DEFAULT_EXPECT_EXIT_CODE}
 * @param verifiesCodeDeclared 声明方对「这条命令是否在验证代码产物」的显式判断；{@code null}
 *                       ⇒ 未声明，回落关键词启发式（`GT-13③`）。**显式值优先**：规划器知道
 *                       命令语义，启发式只兜底；兜底判不出时由发布闸门 fail-close
 */
public record AcceptanceCommand(String cmd, String cwd, String spec,
                                Integer timeoutSeconds, Integer expectExitCode,
                                Boolean verifiesCodeDeclared) {

    /** {@code sub_task.context} 上的键（与 {@link com.helloai.common.constant.SubTaskContextKeys} 同族）。 */
    public static final String CONTEXT_KEY = "acceptanceCommand";

    /**
     * 默认工作目录。
     *
     * <p>取 {@code /workspace/repo} 而不是 {@code /workspace}：平台仓挂在 {@code /workspace/repo}，
     * 沙箱命令的 cwd 固定为 {@code /workspace}（{@code SL-3}）。若默认用 {@code /workspace}，
     * 绝大多数「在仓库根跑」的命令都会因找不到 {@code package.json} / {@code pom.xml} 而失败，
     * 且失败原因是路径而非代码——归因方向就错了。</p>
     */
    public static final String DEFAULT_CWD = "/workspace/repo";

    /** 默认期望退出码。 */
    public static final int DEFAULT_EXPECT_EXIT_CODE = 0;

    /** 默认超时秒数（与 {@code SandboxExecutionService} 的三参默认值同源，便于对账）。 */
    public static final int DEFAULT_TIMEOUT_SECONDS = 300;

    public AcceptanceCommand {
        cmd = cmd == null || cmd.isBlank() ? null : cmd.trim();
        cwd = cwd == null || cwd.isBlank() ? DEFAULT_CWD : cwd.trim();
        spec = spec == null || spec.isBlank() ? null : spec.trim();
        timeoutSeconds = timeoutSeconds == null || timeoutSeconds <= 0 ? null : timeoutSeconds;
        expectExitCode = expectExitCode == null ? DEFAULT_EXPECT_EXIT_CODE : expectExitCode;
    }

    /** 兼容构造：不含显式 {@code verifiesCode}（回落关键词启发式）。 */
    public AcceptanceCommand(String cmd, String cwd, String spec,
                             Integer timeoutSeconds, Integer expectExitCode) {
        this(cmd, cwd, spec, timeoutSeconds, expectExitCode, null);
    }

    /**
     * 这条验收命令是否在验证代码/工作区产物（而不是纯 git / 勘察命令）。
     *
     * <p><b>为什么需要</b>：外部 git 任务的「提交前必须 push」「review 前必须取回」只对
     * 会写代码的子任务成立。规划器会给勘察类子任务也生成 `git rev-parse ...` 这类
     * AUTOMATED 命令；若只看「有 acceptanceCommand」就拦，勘察子任务永远交不了。</p>
     *
     * <p>判据取「文件/构建断言」正向信号，且排除以 {@code git } 开头的纯 git 命令；
     * 这是启发式而非语义判定——真正的语义由声明方写在 {@link #verifiesCodeDeclared()}，
     * 本方法只作<b>兜底</b>（`GT-13③`：关键词表补全 `make` / `go test` / `gradle` /
     * `cargo` / `dotnet` / `pnpm`，此前这些命令被判成「不验码」而绕过了取回等待）。</p>
     */
    public boolean verifiesCode() {
        if (cmd == null || cmd.isBlank()) {
            return false;
        }
        String c = cmd.stripLeading();
        if (c.startsWith("git ")) {
            return false;
        }
        for (String signal : new String[]{"test -f", "cat ", "cmp ", "grep ", "mvn ", "npm ",
                "pnpm ", "pytest", "javac", "python", "node ", "bash ", "sh -c",
                "make ", "go test", "gradle ", "cargo ", "dotnet "}) {
            if (c.contains(signal)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 生效的「是否验证代码」：显式声明优先，未声明回落 {@link #verifiesCode()} 启发式。
     *
     * <p><b>为什么不直接改 {@link #verifiesCode()} 的语义</b>：review 前取回执行者分支
     * （{@code SubTaskReviewServiceImpl} / {@code McpAgentReportServiceImpl}）用的是
     * 「这条命令会不会验到代码」这一信号；若声明值可以把它压成 {@code false}，一条被误标的
     * 代码任务就会跳过取回、让 reviewer 看到基线代码。发布闸门用的是本方法——它需要
     * 声明方的语义判断。</p>
     */
    public boolean effectiveVerifiesCode() {
        return verifiesCodeDeclared != null ? verifiesCodeDeclared : verifiesCode();
    }

    /**
     * 防御式解析 {@code sub_task.context.acceptanceCommand}。
     *
     * <p>非 Map / 空 Map / {@code cmd} 空白 ⇒ {@code null}（= 未声明，<b>不是失败</b>）。
     * 脏字段一律回落默认值而非整键丢弃：{@code cmd} 在就说明「确实要跑这条命令」，
     * 因为一个拼错的 {@code timeoutSeconds} 把整条命令丢掉，会让验收静默变成「没声明」。</p>
     *
     * <p><b>本方法不抛异常</b>（与 {@link ExecutionEnv#parse} 同一哲学）：它是读取侧，
     * 脏数据的最坏后果应是「这条验收跑不了」，而不是「整个审核链路炸掉」。</p>
     *
     * @param raw JSONB 反序列化后的原始值（期望 {@code Map}，可为 {@code null}）
     * @return 解析结果；未声明返回 {@code null}
     */
    public static AcceptanceCommand parse(Object raw) {
        if (!(raw instanceof Map<?, ?> rawMap) || rawMap.isEmpty()) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        rawMap.forEach((k, v) -> map.put(String.valueOf(k), v));
        String cmd = text(map.get("cmd"));
        if (cmd == null) {
            // 键在但命令空 = 未声明（不是「声明了一条空命令」——那没有任何可执行语义）
            return null;
        }
        return new AcceptanceCommand(
                cmd,
                text(map.get("cwd")),
                text(map.get("spec")),
                integer(map.get("timeoutSeconds")),
                integer(map.get("expectExitCode")),
                bool(map.get("verifiesCode")));
    }

    /**
     * 序列化回 JSONB 可存形态（声明通道用；只写非缺省字段）。
     *
     * <p>只写非缺省值：让「缺省」只有一个表示（键缺失），否则 {@code cwd} 会同时存在
     * 「没写」与「写了默认值」两种等价形态，读侧比对指纹时必然分叉（判据 4）。</p>
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (cmd != null) {
            out.put("cmd", cmd);
        }
        if (!DEFAULT_CWD.equals(cwd)) {
            out.put("cwd", cwd);
        }
        if (spec != null) {
            out.put("spec", spec);
        }
        if (timeoutSeconds != null) {
            out.put("timeoutSeconds", timeoutSeconds);
        }
        if (expectExitCode != null && expectExitCode != DEFAULT_EXPECT_EXIT_CODE) {
            out.put("expectExitCode", expectExitCode);
        }
        if (verifiesCodeDeclared != null) {
            out.put("verifiesCode", verifiesCodeDeclared);
        }
        return out;
    }

    /** 是否命中期盼退出码。 */
    public boolean matched(int exitCode) {
        return expectExitCode == null || exitCode == expectExitCode;
    }

    /** 生效超时：显式值优先，否则默认（调用方仍须按沙箱上限再钳一次）。 */
    public int effectiveTimeoutSeconds() {
        return timeoutSeconds == null ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds;
    }

    /** 只取非空白字符串（JSONB 里的数字/布尔一律视为脏值）。 */
    private static String text(Object value) {
        if (value instanceof String str) {
            String trimmed = str.trim();
            return trimmed.isEmpty() ? null : trimmed;
        }
        return null;
    }

    /** 只取整数（兼容字符串形态：JSONB 经不同序列化器可能把数字读成字符串）。 */
    private static Integer integer(Object value) {
        if (value instanceof Number num) {
            return num.intValue();
        }
        if (value instanceof String str && !str.isBlank()) {
            try {
                return Integer.parseInt(str.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /** 只取布尔（兼容 {@code "true"} / {@code "false"} 字符串；其余脏值 ⇒ {@code null} 走启发式兜底）。 */
    private static Boolean bool(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String str) {
            String trimmed = str.trim();
            if ("true".equalsIgnoreCase(trimmed)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(trimmed)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }
}