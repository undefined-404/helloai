package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.core.agent.runtime.sandbox.ExecuteResponse;
import com.helloai.core.agent.runtime.sandbox.SandboxExecutionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * 结构化验收机（`GT-8`「合并后重跑验收机」的唯一执行点）。
 *
 * <h2>它在链路里的位置</h2>
 * <p>「合并 → <b>验收</b> → 通过才发布」。放在合并之后、发布之前，是因为<b>已推送的 ref 不可回滚</b>
 * （写者切分：{@code t{taskId}} 归平台，但远端 ref 一旦被外部 agent 拉走就收不回来了）。验收失败时
 * 远端保持干净，不需要「推上去再撤回」这种做不到的操作。</p>
 *
 * <h2>★能力边界：它只判「命令退出码」，不判「代码对不对」</h2>
 * <p>验收机是<b>证据提供者</b>，不是判定者（与 {@code ExecuteResponse} 同一哲学）。它回答的
 * 只有一件事：「这条被显式声明的命令，在这个工作区里，是否以期望的退出码结束」。至于
 * 「命令本身能不能代表业务正确性」，那是声明方（人）的责任——这条边界必须写清，否则
 * 命令写漏了某个测试，会被读成「验收通过 = 功能正确」。</p>
 *
 * <h2>★三种结论必须分开，合成两种就会归错因</h2>
 * <ul>
 *   <li>{@link Status#NOT_APPLICABLE}——没声明命令（键缺失 / {@code cmd} 空）。<b>不是通过，
 *       也不是失败</b>：存量任务、文档类任务、非 git 任务都落在这一档。</li>
 *   <li>{@link Status#ENVIRONMENT_UNAVAILABLE}——沙箱没启用 / 通道不支持 / 规格名不存在 /
 *       cwd 目录不在。这是<b>平台侧问题</b>，命令一次都没真正跑起来。</li>
 *   <li>{@link Status#FAILED}——命令真的跑了，退出码不符合期望。<b>只有这一档是「代码问题」</b>。</li>
 * </ul>
 * <p>把第二档并进第三档的后果很具体：镜像里没有 {@code mvn} 时，所有 Java 子任务都会被记成
 * 「验收不通过」，于是真正要改的代码问题会被这片噪声淹掉。</p>
 *
 * <h2>为什么不从 {@code acceptance} 文本里抠命令</h2>
 * <p>见 {@link AcceptanceCommand} 类注释。简版：从自由文本抠命令等于让正则 / LLM 在关键闸门
 * 上做解释，解释错了不报错、只表现为「验收恒过」或「恒不过」。</p>
 *
 * <h2>★管道吞退出码这条坑，由闸门自己封而不交给声明方</h2>
 * <p>退出码是唯一权威判据，而 shell 管道会把上游的失败换成下游的成功：{@code mvn test | tail -5}
 * 在 {@code mvn} 失败时退出码仍是 {@code 0}（实测）。因此本类在拼命令时<b>无条件</b>前置
 * {@code set -o pipefail}（见 {@link #PIPE_FAIL_PREFIX}），并对不支持它的 shell 降级留痕而非阻断。
 * 口径与 {@link #EXIT_CODE_CWD_MISSING} 相同：<b>凡是会让退出码失去意义的因素，都在闸门这一处收口</b>，
 * 写进声明规范靠人记，迟早漏（判据 40：退出码类闸门必须防管道吞码）。</p>
 *
 * <h2>为什么自己注入 {@link SandboxExecutionService} 而不去要 {@code SandboxRuntime}</h2>
 * <p>验收机跑在平台编排层，不在工具循环里——直接调 {@code execute(subTaskId, ...)} 会走
 * {@code toRef} 的身份分面并落到<b>另一个容器</b>（`RV-15` 同一个坑）。故必须走
 * {@link SandboxExecutionService#executeForTask} 这条显式身份通道。</p>
 */
@Component
public class AcceptanceVerifier {

    private static final Logger log = LoggerFactory.getLogger(AcceptanceVerifier.class);

    /**
     * 「工作目录不存在」的专属退出码（`GT-8`）。
     *
     * <p><b>为什么必须与普通非零码分开</b>：{@code cd X && cmd} 在 {@code X} 不存在时得到
     * 普通非零码（{@code 1}），与「测试没过」<b>完全同形</b>。合成一个码的后果是：配置写错
     * （cwd 拼错 / 工作区没挂上）会被记成「代码不通过」并触发一次返工，而归因方向完全错。
     * 取 125 是为了避开已占用的语义（{@code 124}=超时、{@code 0}=成功、{@code -1}=通道错误）。</p>
     */
    public static final int EXIT_CODE_CWD_MISSING = 125;

    /**
     * 命令前缀：开启 {@code pipefail}，让管道不再吞掉真实的退出码。
     *
     * <p><b>为什么必须由闸门统一加，而不靠声明方自律</b>：实测同一条必然失败的
     * {@code mvn -B test -DskipTests=false}，裸命令退出码 {@code 1}（判 FAILED，正确），
     * 而 {@code mvn ... 2>&1 | tail -5} 的退出码是 <b>{@code 0}</b>——管道把 {@code mvn} 的失败
     * 换成了 {@code tail} 的成功，验收被判 <b>PASSED</b>。这比 {@code skipTests} 更隐蔽：
     * {@code skipTests} 至少在日志里印「Tests are skipped」，管道吞码只留下一条看起来正常的
     * {@code BUILD FAILURE} 日志。放在声明侧靠人记得写，等于把一个必然闸门的正确性交给记性。</p>
     *
     * <p><b>降级口径（不能因为加了它就全线失败）</b>：镜像里的 shell 若是 {@code dash} 之类不支持
     * {@code pipefail} 的实现，{@code set -o pipefail} 会非零返回。此时<b>留痕但不阻断</b>——
     * 记一条警告到 stderr（会随输出进时间线），后续命令照原样执行，退出码语义退回加前缀之前。
     * 反过来若直接 {@code exit 126}，所有声明了管道的验收都会变成「环境不可用」，比原来的缺陷更糟。</p>
     *
     * <p><b>★已知代价</b>：{@code ... | head -n} 这类「读几行就关管道」的命令，上游会拿到 SIGPIPE
     * （退出码 {@code 141}），在 {@code pipefail} 下被判 FAILED——而它此前「通过」只是因为退出码
     * 被 {@code head} 覆盖了，本来就没验过任何东西。声明侧应改用 {@code | tail}（读到底）或在
     * {@code expectExitCode} 里显式写 {@code 141}，不要为了让它变绿而关掉 {@code pipefail}。</p>
     */
    static final String PIPE_FAIL_PREFIX = "set -o pipefail || echo"
            + " '[helloai] 警告: 当前 shell 不支持 pipefail，管道可能吞掉退出码' >&2";

    /**
     * 命令里是否调用了 {@code git}（独立词，允许被 {@code ; & | ( } 空格} 等分隔）。
     *
     * <p><b>为什么要在执行前拦</b>：沙箱镜像按架构约定<b>不提供 git</b>（GT-11 写者切分：
     * 提交/推送/跟踪状态由平台 JGit 完成，沙箱内不执行 git）。命令里出现 git 时，
     * 容器只会给出 {@code 127 command not found}，与「脚本自己写错返回 127」同形，
     * 会被误记成代码不通过。故按环境不可用处置（不触发返工、不拦审核结论），
     * 提示把这类断言交回平台。</p>
     */
    static final Pattern GIT_INVOCATION =
            Pattern.compile("(^|[\\s;&|()])git(\\s|$)", Pattern.MULTILINE);

    private final SandboxExecutionService sandboxExecutionService;
    private final OpenSandboxProperties sandboxProperties;

    public AcceptanceVerifier(SandboxExecutionService sandboxExecutionService,
                              OpenSandboxProperties sandboxProperties) {
        this.sandboxExecutionService = sandboxExecutionService;
        this.sandboxProperties = sandboxProperties;
    }

    /** 验收结论类型（<b>三档不可合并</b>，见类注释）。 */
    public enum Status {
        /** 未声明验收命令 ⇒ 不适用（跳过，不算通过也不算失败）。 */
        NOT_APPLICABLE,
        /** 环境不满足（沙箱未启用 / 通道不支持 / 规格不存在 / cwd 不在）⇒ 平台侧问题。 */
        ENVIRONMENT_UNAVAILABLE,
        /** 命令执行完成且退出码符合期望。 */
        PASSED,
        /** 命令执行完成但退出码不符合期望 ⇒ 代码问题。 */
        FAILED
    }

    /**
     * 验收结论。
     *
     * @param status   结论类型
     * @param message  人可读原因（进时间线 / 人工标记，必须能让人直接判断下一步做什么）
     * @param exitCode 命令退出码；未真正执行时为 {@code null}（<b>不要填 0</b>——那会让
     *                 「没跑」看起来像「跑过了」）
     * @param command  实际执行的命令原文（排障用；未执行时为 {@code null}）
     * @param output   输出摘录（已截断；未执行时为 {@code null}）
     */
    public record Result(Status status, String message, Integer exitCode, String command, String output) {

        /** 是否可以继续发布。 */
        public boolean publishable() {
            // 不适用与通过都放行；环境不可用<b>不</b>放行——命令没跑过就不能声称验过
            return status == Status.PASSED || status == Status.NOT_APPLICABLE;
        }

        /** 是否属于「代码问题」（只有这一档该触发返工）。 */
        public boolean codeFailure() {
            return status == Status.FAILED;
        }

        static Result notApplicable(String message) {
            return new Result(Status.NOT_APPLICABLE, message, null, null, null);
        }

        static Result environment(String message, String command) {
            return new Result(Status.ENVIRONMENT_UNAVAILABLE, message, null, command, null);
        }
    }

    /**
     * 对某任务执行一次验收（合并之后、发布之前调用）。
     *
     * @param taskId    任务 ID（定位任务级工作区；{@code null} ⇒ 不适用的降级说法）
     * @param subTaskId 子任务 ID（观测归属 + 承载 {@code context.acceptanceCommand} 的行）
     * @param command   已解析的验收命令；{@code null} ⇒ {@link Status#NOT_APPLICABLE}
     * @return 结论（永不抛异常——验收机自身故障不该炸掉审核链路，但必须留痕）
     */
    public Result verify(Long taskId, Long subTaskId, AcceptanceCommand command) {
        if (command == null) {
            return Result.notApplicable("未声明结构化验收命令（sub_task.context."
                    + AcceptanceCommand.CONTEXT_KEY + " 缺失），验收机不适用");
        }
        if (taskId == null) {
            return Result.environment("无法定位任务工作区（taskId 为空），验收命令未执行", command.cmd());
        }
        if (!sandboxProperties.isEnabled()) {
            return Result.environment("沙箱未启用（helloai.sandbox.opensandbox.enabled=false），"
                    + "验收命令未执行；★这不是验收不通过", command.cmd());
        }
        if (GIT_INVOCATION.matcher(command.cmd()).find()) {
            return Result.environment("验收命令包含 git 调用，但沙箱镜像按架构约定不提供 git（no-git），"
                    + "命令未执行；请把「已提交 / 已跟踪 / 已推送」交给平台校验，"
                    + "命令只断言文件与内容；★这不是验收不通过", command.cmd());
        }
        String workDir = resolveWorkDir(command);
        // ★cwd 失败必须有自己的退出码，不能让它混进「命令返回非零」
        //   沙箱命令的 cwd 固定 /workspace（SL-3），而验收要在仓库根跑，故显式 cd。
        //   用 `cd X && cmd` 的写法时，目录不在会得到一个普通非零码（1），与「测试没过」
        //   完全同形 ⇒ 配置错被记成代码错、触发一次无意义的返工。故先单独判 cd 并给专属码。
        // ★pipefail 同理必须由闸门统一开（见 PIPE_FAIL_PREFIX）：`mvn ... | tail` 的退出码是 tail 的 0。
        String shell = PIPE_FAIL_PREFIX
                + "\ncd " + shellQuote(workDir) + " || exit " + EXIT_CODE_CWD_MISSING
                + "\n" + command.cmd();
        ExecuteResponse response;
        try {
            response = sandboxExecutionService.executeForTask(taskId, subTaskId, command.spec(), shell,
                    command.effectiveTimeoutSeconds());
        } catch (Exception e) {
            // 通道异常不冒泡：验收机是链路末端的一环，它炸掉不该让「审核通过」变成一次失败
            log.warn("验收机执行异常（不阻断审核主链，按环境不可用处置）: taskId={}, subTaskId={}, err={}",
                    taskId, subTaskId, e.toString());
            return Result.environment("验收命令执行通道异常（未得到退出码）: " + e.getMessage(), command.cmd());
        }
        return judge(command, response, workDir);
    }

    /**
     * 判读执行结果。
     *
     * <p><b>★超时与 SDK 异常都不能算「代码不通过」</b>：{@code 124} 是超时（可能是命令写得太重，
     * 也可能是依赖装不上在等网络），{@code -1} 是通道异常。把它们与「退出码 1」混为一谈，
     * 会让「环境问题」被记成「子任务返工」——而返工一次的成本远高于重跑一次验收。</p>
     */
    private Result judge(AcceptanceCommand command, ExecuteResponse response, String workDir) {
        int code = response.exitCode();
        if (code == EXIT_CODE_CWD_MISSING) {
            return new Result(Status.ENVIRONMENT_UNAVAILABLE,
                    "验收命令的工作目录不存在: " + workDir + "（工作区未就位 / cwd 写错）；"
                            + "★这不是验收不通过",
                    code, command.cmd(), excerpt(response.output()));
        }
        if (code == ExecuteResponse.EXIT_CODE_TIMEOUT) {
            return new Result(Status.ENVIRONMENT_UNAVAILABLE,
                    "验收命令超时（" + command.effectiveTimeoutSeconds() + "s），未取得有效结论；"
                            + "★这不是验收不通过，可调大 timeoutSeconds 或缩短命令",
                    code, command.cmd(), excerpt(response.output()));
        }
        if (code == ExecuteResponse.EXIT_CODE_ERROR
                || code == SandboxExecutionService.EXIT_CODE_UNSUPPORTED
                || code == SandboxExecutionService.EXIT_CODE_SPEC_NOT_FOUND) {
            return new Result(Status.ENVIRONMENT_UNAVAILABLE,
                    "验收命令未真正执行（通道错误码 " + code + "）: " + excerpt(response.output()),
                    code, command.cmd(), excerpt(response.output()));
        }
        if (!command.matched(code)) {
            return new Result(Status.FAILED,
                    "验收命令退出码 " + code + "，期望 " + command.expectExitCode(),
                    code, command.cmd(), excerpt(response.output()));
        }
        if (response.truncated()) {
            // 通过但输出被截断：退出码仍可信（截断的是输出，不是判定依据），只记一笔便于排障
            log.info("验收命令通过但输出被截断: cmd={}, chars={}", command.cmd(),
                    response.output() == null ? 0 : response.output().length());
        }
        return new Result(Status.PASSED,
                "验收命令通过（退出码 " + code + "）", code, command.cmd(), excerpt(response.output()));
    }

    /** 生效工作目录：声明值优先，缺省 {@link AcceptanceCommand#DEFAULT_CWD}。 */
    private String resolveWorkDir(AcceptanceCommand command) {
        String cwd = command.cwd();
        return cwd == null || cwd.isBlank() ? AcceptanceCommand.DEFAULT_CWD : cwd;
    }

    /** 输出摘录（人工标记里只放一小段，完整输出按 callId 前后文查台账）。 */
    private static String excerpt(String output) {
        if (output == null || output.isBlank()) {
            return null;
        }
        String trimmed = output.trim();
        int limit = 800;
        return trimmed.length() <= limit ? trimmed : trimmed.substring(0, limit) + "…[已截断]";
    }

    /** POSIX 单引号转义（路径里可能有空格；不转义会把一条命令拆成两条）。 */
    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}