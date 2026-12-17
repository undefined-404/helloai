package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.core.agent.runtime.sandbox.ExecuteResponse;
import com.helloai.core.agent.runtime.sandbox.SandboxExecutionService;
import com.helloai.core.agent.runtime.sandbox.SandboxSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * `GT-8` 结构化验收机（{@link AcceptanceVerifier}）与 {@link AcceptanceCommand} 的判据。
 *
 * <p><b>本类的核心不是「跑通」，而是「三档不许混」</b>：未声明 / 环境不可用 / 代码不通过
 * 三种结论的处置完全不同（跳过 / 修环境 / 改代码），合成两种就会让「镜像缺 mvn」被记成
 * 「代码不合格」，于是真正要改的问题被噪声淹没。</p>
 */
class AcceptanceVerifierTest {

    private static final Long TASK_ID = 9001L;
    private static final Long SUB_TASK_ID = 9002L;
    /** 验收宣称对应的提交（`GT-13②`）；断言它原样回传到 {@code Result.verifiedSha}。 */
    private static final String EXPECTED_SHA = "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678";

    private OpenSandboxProperties properties;
    private StubSandbox sandbox;

    @BeforeEach
    void setUp() {
        properties = new OpenSandboxProperties();
        properties.setEnabled(true);
        // 注册一个 java 预设，用于「声明了规格就按该规格跑」的判据
        OpenSandboxProperties.Spec javaSpec = new OpenSandboxProperties.Spec();
        javaSpec.setImage("maven:3.9-eclipse-temurin-17");
        properties.getSpecPresets().put("java", javaSpec);
        sandbox = new StubSandbox();
    }

    private AcceptanceVerifier verifier() {
        return new AcceptanceVerifier(sandbox, properties);
    }

    /** 默认按代码档（AUTOMATED）验，覆盖绝大多数用例。 */
    private AcceptanceVerifier.Result verify(AcceptanceCommand command) {
        return verify(command, AcceptanceKind.AUTOMATED);
    }

    private AcceptanceVerifier.Result verify(AcceptanceCommand command, AcceptanceKind kind) {
        return verifier().verify(TASK_ID, SUB_TASK_ID, command, kind, EXPECTED_SHA);
    }

    private AcceptanceVerifier.Result verifyCandidate(AcceptanceCommand command) {
        return verifier().verifyForCandidate(
                TASK_ID, SUB_TASK_ID, command, AcceptanceKind.AUTOMATED, EXPECTED_SHA);
    }

    @Nested
    @DisplayName("verifiesCode：取回外部执行者分支的判据")
    class VerifiesCode {

        @Test
        @DisplayName("★python3 -c 脚本断言属于代码验证（此前漏判让 review 跳过取回、合并了旧基线）")
        void python3ScriptIsCodeVerification() {
            AcceptanceCommand cmd = new AcceptanceCommand(
                    "python3 -c 'open(\"gt9-preflight-probe.txt\", encoding=\"utf-8\").read()'",
                    null, null, null, null);
            assertThat(cmd.verifiesCode()).isTrue();
        }

        @Test
        @DisplayName("纯 git 命令仍视为勘察，不触发取回等待")
        void pureGitCommandIsNotCodeVerification() {
            AcceptanceCommand cmd = new AcceptanceCommand("git rev-parse HEAD", null, null, null, null);
            assertThat(cmd.verifiesCode()).isFalse();
        }

        @Test
        @DisplayName("★make / go test / gradle / cargo / dotnet 均视为验码（GT-13③ 关键词补全）")
        void buildToolSignalsAreCodeVerification() {
            for (String command : new String[]{"make test", "go test ./...", "gradle build",
                    "cargo test", "dotnet test", "pnpm test"}) {
                assertThat(new AcceptanceCommand(command, null, null, null, null).verifiesCode())
                        .as(command).isTrue();
            }
        }

        @Test
        @DisplayName("★显式 verifiesCode=false 压过启发式（勘察命令不被当成验码）")
        void declaredFalseOverridesHeuristic() {
            AcceptanceCommand cmd = new AcceptanceCommand(
                    "npm run lint", null, null, null, null, false);
            // 启发式仍认为是验码（review 前取回等调用方依赖它）；发布闸门用 effective 值
            assertThat(cmd.verifiesCode()).isTrue();
            assertThat(cmd.effectiveVerifiesCode()).isFalse();
        }

        @Test
        @DisplayName("未声明 verifiesCode ⇒ effective 回落启发式")
        void undeclaredVerifiesCodeFallsBackToHeuristic() {
            AcceptanceCommand cmd = new AcceptanceCommand("cat README.md", null, null, null, null);
            assertThat(cmd.effectiveVerifiesCode()).isEqualTo(cmd.verifiesCode());
        }
    }

    // ---------------------------------------------------------------- AcceptanceCommand 解析

    @Nested
    @DisplayName("AcceptanceCommand 解析")
    class Parsing {

        @Test
        @DisplayName("完整声明：五字段全部生效")
        void parsesAllFields() {
            Map<String, Object> raw = Map.of(
                    "cmd", "  npm test -- --run  ",
                    "cwd", "/workspace/repo/web",
                    "spec", "node",
                    "timeoutSeconds", 120,
                    "expectExitCode", 0);
            AcceptanceCommand parsed = AcceptanceCommand.parse(raw);
            assertThat(parsed).isNotNull();
            assertThat(parsed.cmd()).isEqualTo("npm test -- --run");
            assertThat(parsed.cwd()).isEqualTo("/workspace/repo/web");
            assertThat(parsed.spec()).isEqualTo("node");
            assertThat(parsed.timeoutSeconds()).isEqualTo(120);
            assertThat(parsed.expectExitCode()).isZero();
        }

        @Test
        @DisplayName("键缺失 / 空对象 ⇒ null（未声明，不是失败）")
        void missingIsNotFailure() {
            assertThat(AcceptanceCommand.parse(null)).isNull();
            assertThat(AcceptanceCommand.parse(Map.of())).isNull();
            assertThat(AcceptanceCommand.parse("not-a-map")).isNull();
        }

        @Test
        @DisplayName("cmd 为空白 ⇒ null：键在但没命令，没有任何可执行语义")
        void blankCmdIsUndeclared() {
            assertThat(AcceptanceCommand.parse(Map.of("cmd", "   "))).isNull();
            assertThat(AcceptanceCommand.parse(Map.of("cwd", "/workspace/repo"))).isNull();
        }

        @Test
        @DisplayName("cwd 缺省是 /workspace/repo，不是 /workspace（沙箱命令 cwd 固定 /workspace）")
        void defaultCwdIsRepoRoot() {
            AcceptanceCommand parsed = AcceptanceCommand.parse(Map.of("cmd", "mvn test"));
            assertThat(parsed.cwd()).isEqualTo("/workspace/repo");
            assertThat(parsed.cwd()).isNotEqualTo("/workspace");
        }

        @Test
        @DisplayName("脏 timeout（字符串 / 0 / 负数）回落默认，但整条命令不丢")
        void dirtyTimeoutKeepsCommand() {
            AcceptanceCommand fromString = AcceptanceCommand.parse(
                    Map.of("cmd", "mvn test", "timeoutSeconds", "90"));
            assertThat(fromString.timeoutSeconds()).isEqualTo(90);
            assertThat(fromString.effectiveTimeoutSeconds()).isEqualTo(90);

            AcceptanceCommand zero = AcceptanceCommand.parse(
                    Map.of("cmd", "mvn test", "timeoutSeconds", 0));
            assertThat(zero.timeoutSeconds()).isNull();
            assertThat(zero.effectiveTimeoutSeconds())
                    .isEqualTo(AcceptanceCommand.DEFAULT_TIMEOUT_SECONDS);
            // ★关键：命令仍在 —— 一个拼错超时不该让整条验收静默变成「未声明」
            assertThat(zero.cmd()).isEqualTo("mvn test");
        }

        @Test
        @DisplayName("toMap 只写非缺省值：缺省只有「键缺失」一种表示")
        void toMapOmitsDefaults() {
            AcceptanceCommand bare = new AcceptanceCommand("mvn test", null, null, null, null);
            Map<String, Object> map = bare.toMap();
            assertThat(map).containsOnlyKeys("cmd");
            assertThat(map.get("cmd")).isEqualTo("mvn test");
            // 缺省值回读仍是默认，不因省略而分叉
            AcceptanceCommand back = AcceptanceCommand.parse(map);
            assertThat(back.cwd()).isEqualTo(AcceptanceCommand.DEFAULT_CWD);
            assertThat(back.effectiveTimeoutSeconds())
                    .isEqualTo(AcceptanceCommand.DEFAULT_TIMEOUT_SECONDS);
        }

        @Test
        @DisplayName("★verifiesCode 解析：布尔 / 字符串两种形态；toMap 只写声明值")
        void parsesVerifiesCode() {
            assertThat(AcceptanceCommand.parse(Map.of("cmd", "ls", "verifiesCode", false))
                    .verifiesCodeDeclared()).isFalse();
            assertThat(AcceptanceCommand.parse(Map.of("cmd", "ls", "verifiesCode", "false"))
                    .verifiesCodeDeclared()).isFalse();
            assertThat(AcceptanceCommand.parse(Map.of("cmd", "ls"))
                    .verifiesCodeDeclared()).isNull();

            Map<String, Object> out = new AcceptanceCommand("ls", null, null, null, null, false).toMap();
            assertThat(out).containsEntry("verifiesCode", false);
            // 未声明时不写键：缺省只有「键缺失」一种表示
            assertThat(new AcceptanceCommand("ls", null, null, null, null).toMap())
                    .doesNotContainKey("verifiesCode");
        }

        @Test
        @DisplayName("matched：非零期望也算命中（保留「命令以 3 退出即通过」的可能）")
        void matchedHonorsExpectation() {
            AcceptanceCommand nonzero = new AcceptanceCommand("x", null, null, null, 3);
            assertThat(nonzero.matched(3)).isTrue();
            assertThat(nonzero.matched(0)).isFalse();
            AcceptanceCommand dflt = new AcceptanceCommand("x", null, null, null, null);
            assertThat(dflt.matched(0)).isTrue();
            assertThat(dflt.matched(1)).isFalse();
        }
    }

    // ---------------------------------------------------------------- 三档判读

    @Nested
    @DisplayName("三档结论不许混")
    class ThreeVerdicts {

        @Test
        @DisplayName("文档类未声明 ⇒ NOT_APPLICABLE，闸门放行，且 exitCode=null（不是 0）")
        void undeclaredDocKindIsNotApplicable() {
            AcceptanceVerifier.Result r = verify(null, AcceptanceKind.STRUCTURAL);
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.NOT_APPLICABLE);
            assertThat(PublishGate.judge(r, AcceptanceKind.STRUCTURAL, false).publishable()).isTrue();
            assertThat(r.codeFailure()).isFalse();
            // ★null 而不是 0：填 0 会让「没跑」看起来像「跑过了」
            assertThat(r.exitCode()).isNull();
            assertThat(sandbox.calls.get()).isZero();
        }

        @Test
        @DisplayName("★代码类未声明 ⇒ NOT_DECLARED（D4：没写测试不许发），不进 NOT_APPLICABLE")
        void undeclaredCodeKindIsNotDeclared() {
            AcceptanceVerifier.Result r = verify(null, AcceptanceKind.AUTOMATED);
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.NOT_DECLARED);
            assertThat(PublishGate.judge(r, AcceptanceKind.AUTOMATED, true).publishable()).isFalse();
            assertThat(r.codeFailure()).isFalse(); // 不是代码不通过 ⇒ 不该消耗返工预算
            assertThat(r.exitCode()).isNull();
            assertThat(r.verifiedSha()).isNull(); // 没跑过就不能声称「验过某个 sha」
            assertThat(sandbox.calls.get()).isZero();
        }

        @Test
        @DisplayName("退出码符合期望 ⇒ PASSED")
        void exitZeroPasses() {
            sandbox.response = new ExecuteResponse("all good", 0, false);
            AcceptanceVerifier.Result r = verify(
                    new AcceptanceCommand("mvn test", null, null, null, null));
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.PASSED);
            assertThat(PublishGate.judge(r, AcceptanceKind.AUTOMATED, true).publishable()).isTrue();
            assertThat(r.exitCode()).isZero();
            // ★GT-13②：PASSED 必须带上验收时的 sha，发布闸门要拿它和当时的 tip 比对
            assertThat(r.verifiedSha()).isEqualTo(EXPECTED_SHA);
        }

        @Test
        @DisplayName("退出码不符 ⇒ FAILED 且 codeFailure=true（唯一该触发返工的一档）")
        void exitNonZeroFails() {
            sandbox.response = new ExecuteResponse("2 tests failed", 1, false);
            AcceptanceVerifier.Result r = verify(
                    new AcceptanceCommand("mvn test", null, null, null, null));
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.FAILED);
            assertThat(r.codeFailure()).isTrue();
            assertThat(PublishGate.judge(r, AcceptanceKind.AUTOMATED, true).publishable()).isFalse();
            assertThat(r.exitCode()).isEqualTo(1);
        }

        @Test
        @DisplayName("★超时（124）⇒ 环境不可用，不是代码不通过")
        void timeoutIsEnvironmentNotCode() {
            sandbox.response = new ExecuteResponse("", ExecuteResponse.EXIT_CODE_TIMEOUT, false);
            AcceptanceVerifier.Result r = verify(
                    new AcceptanceCommand("mvn test", null, null, 30, null));
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(r.codeFailure()).isFalse();
            assertThat(PublishGate.judge(r, AcceptanceKind.AUTOMATED, true).publishable()).isFalse();
            assertThat(r.message()).contains("超时");
        }

        @Test
        @DisplayName("★通道错误码（-1 / -2）⇒ 环境不可用：命令可能一次都没真正跑起来")
        void channelErrorIsEnvironment() {
            sandbox.response = new ExecuteResponse("boom", ExecuteResponse.EXIT_CODE_ERROR, false);
            assertThat(verify(cmd())
                    .status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);

            sandbox.response = new ExecuteResponse("unsupported",
                    SandboxExecutionService.EXIT_CODE_UNSUPPORTED, false);
            AcceptanceVerifier.Result unsupported = verify(cmd());
            assertThat(unsupported.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(unsupported.codeFailure()).isFalse();
        }

        @Test
        @DisplayName("★命令带 git 调用 ⇒ 环境不可用且不跑通道：按 no-git 契约，127 不能记成代码不通过")
        void gitInvocationIsEnvironmentAndSkipsChannel() {
            AcceptanceVerifier.Result r = verify(
                    new AcceptanceCommand("test -f a.txt && git ls-files --error-unmatch a.txt",
                            null, null, null, null));
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(r.codeFailure()).isFalse();
            assertThat(r.exitCode()).isNull();
            assertThat(r.message()).contains("no-git").contains("★这不是验收不通过");
            assertThat(sandbox.calls.get()).isZero();
        }

        @Test
        @DisplayName("★带路径的 /usr/bin/git 也按 git 调用拦截，不能绕过 no-git 契约")
        void pathQualifiedGitInvocationIsBlocked() {
            AcceptanceVerifier.Result r = verify(
                    new AcceptanceCommand("/usr/bin/git status", null, null, null, null));
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(r.message()).contains("no-git");
            assertThat(sandbox.calls.get()).isZero();
        }

        @Test
        @DisplayName("git 仅作为词片段（digit / gitlab）不算调用，命令照常执行")
        void gitAsWordFragmentRunsNormally() {
            sandbox.response = new ExecuteResponse("ok", 0, false);
            AcceptanceVerifier.Result r = verify(
                    new AcceptanceCommand("python -c \"print('digit gitlab')\"", null, null, null, null));
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.PASSED);
            assertThat(sandbox.calls.get()).isEqualTo(1);
        }

        @Test
        @DisplayName("★cwd 不存在（125）⇒ 环境不可用，不能与「测试没过」同形")
        void cwdMissingIsEnvironment() {
            sandbox.response = new ExecuteResponse("", AcceptanceVerifier.EXIT_CODE_CWD_MISSING, false);
            AcceptanceVerifier.Result r = verify(
                    new AcceptanceCommand("mvn test", "/workspace/nope", null, null, null));
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(r.codeFailure()).isFalse();
            assertThat(r.message()).contains("/workspace/nope");
        }

        @Test
        @DisplayName("沙箱未启用 ⇒ 环境不可用，且一次都不调通道")
        void sandboxDisabledSkipsChannel() {
            properties.setEnabled(false);
            AcceptanceVerifier.Result r = verify(cmd());
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(sandbox.calls.get()).isZero();
        }

        @Test
        @DisplayName("★规格名不存在（-3）⇒ 环境不可用，且不回落默认规格去跑")
        void unknownSpecFailsInsteadOfFallingBack() {
            // 规格解析在通道实现侧（包内的 SandboxSpecMapper）；此处只验证验收机对该码的判读
            sandbox.response = new ExecuteResponse("声明的沙箱规格不存在: kotlin",
                    SandboxExecutionService.EXIT_CODE_SPEC_NOT_FOUND, false);
            AcceptanceVerifier.Result r = verify(
                    new AcceptanceCommand("mvn test", null, "kotlin", null, null));
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(r.codeFailure()).isFalse();
            assertThat(r.message()).contains("未真正执行");
        }

        @Test
        @DisplayName("声明的规格名被原样交给通道（不在验收机里解释配置）")
        void declaredSpecNameIsPassedThrough() {
            sandbox.response = new ExecuteResponse("ok", 0, false);
            verify(
                    new AcceptanceCommand("mvn test", null, "java", null, null));
            assertThat(sandbox.lastSpecName.get()).isEqualTo("java");
        }

        @Test
        @DisplayName("通道抛异常 ⇒ 环境不可用，不冒泡（验收机炸掉不该让审核通过变成失败）")
        void channelExceptionIsEnvironment() {
            sandbox.failure = new IllegalStateException("sdk down");
            AcceptanceVerifier.Result r = verify(cmd());
            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(r.message()).contains("sdk down");
        }
    }

    // ---------------------------------------------------------------- 候选验收工作区（B4-2）

    @Nested
    @DisplayName("候选验收工作区（verifyForCandidate）")
    class CandidateWorkspace {

        private static final String CANDIDATE_ROOT = AcceptanceVerifier.CANDIDATE_WORK_DIR;

        @Test
        @DisplayName("★缺省 cwd（/workspace/repo）映射到候选根 /workspace/integration/repo，verifiedSha 原样回传")
        void defaultCwdMapsToCandidateRoot() {
            sandbox.response = new ExecuteResponse("ok", 0, false);
            AcceptanceVerifier.Result r = verifyCandidate(cmd());

            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.PASSED);
            assertThat(r.verifiedSha()).isEqualTo(EXPECTED_SHA);
            assertThat(sandbox.lastCommand.get())
                    .contains("cd '" + CANDIDATE_ROOT + "'")
                    .doesNotContain("cd '/workspace/repo'");
        }

        @Test
        @DisplayName("平台仓子路径 /workspace/repo/sub 映射到候选根同相对路径")
        void platformRepoSubdirMapsUnderCandidateRoot() {
            sandbox.response = new ExecuteResponse("ok", 0, false);
            verifyCandidate(new AcceptanceCommand("mvn test", "/workspace/repo/web", null, null, null));
            assertThat(sandbox.lastCommand.get()).contains("cd '" + CANDIDATE_ROOT + "/web'");
        }

        @Test
        @DisplayName("执行方 clone 路径 /workspace/exec/s22/repo 及其子目录映射到候选根")
        void executorClonePathsMapUnderCandidateRoot() {
            sandbox.response = new ExecuteResponse("ok", 0, false);
            verifyCandidate(new AcceptanceCommand("mvn test", "/workspace/exec/s22/repo/web",
                    null, null, null));
            assertThat(sandbox.lastCommand.get()).contains("cd '" + CANDIDATE_ROOT + "/web'");

            verifyCandidate(new AcceptanceCommand("mvn test", "/workspace/exec/s22/repo",
                    null, null, null));
            assertThat(sandbox.lastCommand.get()).contains("cd '" + CANDIDATE_ROOT + "'");
        }

        @Test
        @DisplayName("/workspace、候选根自身与 /workspace 下其它路径都收敛到候选根，不落到宿主绝对路径")
        void workspaceAndCandidateRootStayInCandidateArea() {
            sandbox.response = new ExecuteResponse("ok", 0, false);
            verifyCandidate(new AcceptanceCommand("ls", "/workspace", null, null, null));
            assertThat(sandbox.lastCommand.get()).contains("cd '" + CANDIDATE_ROOT + "'");
            verifyCandidate(new AcceptanceCommand("ls", CANDIDATE_ROOT, null, null, null));
            assertThat(sandbox.lastCommand.get()).contains("cd '" + CANDIDATE_ROOT + "'");
            verifyCandidate(new AcceptanceCommand("ls", CANDIDATE_ROOT + "/pkg", null, null, null));
            assertThat(sandbox.lastCommand.get()).contains("cd '" + CANDIDATE_ROOT + "/pkg'");
            verifyCandidate(new AcceptanceCommand("ls", "/workspace/other", null, null, null));
            assertThat(sandbox.lastCommand.get()).contains("cd '" + CANDIDATE_ROOT + "/other'");
        }

        @Test
        @DisplayName("纯函数映射：缺省/空白 cwd 取 /workspace/repo 并归并到候选根")
        void pureMappingDefaultsAndBounds() {
            assertThat(AcceptanceVerifier.mapCandidateWorkDir(null, CANDIDATE_ROOT))
                    .isEqualTo(CANDIDATE_ROOT);
            assertThat(AcceptanceVerifier.mapCandidateWorkDir("   ", CANDIDATE_ROOT))
                    .isEqualTo(CANDIDATE_ROOT);
            assertThat(AcceptanceVerifier.mapCandidateWorkDir("/workspace/repo/src", CANDIDATE_ROOT))
                    .isEqualTo(CANDIDATE_ROOT + "/src");
            assertThat(AcceptanceVerifier.mapCandidateWorkDir("/workspace/repo/./a/../b", CANDIDATE_ROOT))
                    .isEqualTo(CANDIDATE_ROOT + "/b");
            assertThat(AcceptanceVerifier.mapCandidateWorkDir("/tmp/outside", CANDIDATE_ROOT))
                    .isNull();
            assertThat(AcceptanceVerifier.mapCandidateWorkDir("relative/path", CANDIDATE_ROOT))
                    .isNull();
            assertThat(AcceptanceVerifier.mapCandidateWorkDir("/workspace/../etc", CANDIDATE_ROOT))
                    .isNull();
            assertThat(AcceptanceVerifier.mapCandidateWorkDir("/workspace/repo/../../etc", CANDIDATE_ROOT))
                    .isNull();
            assertThat(AcceptanceVerifier.mapCandidateWorkDir("/workspace/repo", " "))
                    .isNull();
        }

        @Test
        @DisplayName("★越界 cwd（/workspace 外或含 .. 逃逸）⇒ ENVIRONMENT_UNAVAILABLE fail-close，不调沙箱")
        void outOfBoundsCwdFailsClosed() {
            for (String cwd : new String[]{"/tmp/elsewhere", "/workspace/../etc", "relative"}) {
                sandbox.calls.set(0);
                AcceptanceVerifier.Result r = verifyCandidate(
                        new AcceptanceCommand("mvn test", cwd, null, null, null));
                assertThat(r.status()).as(cwd).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
                assertThat(r.codeFailure()).isFalse();
                assertThat(r.message()).contains("越界");
                assertThat(sandbox.calls.get()).as(cwd).isZero();
            }
        }

        @Test
        @DisplayName("★候选验收 cwd 缺失（125）仍是环境不可用，不与代码失败同形")
        void cwdMissingInCandidateStaysEnvironment() {
            sandbox.response = new ExecuteResponse("", AcceptanceVerifier.EXIT_CODE_CWD_MISSING, false);
            AcceptanceVerifier.Result r = verifyCandidate(cmd());

            assertThat(r.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(r.codeFailure()).isFalse();
            assertThat(r.exitCode()).isEqualTo(AcceptanceVerifier.EXIT_CODE_CWD_MISSING);
            assertThat(r.message()).contains(CANDIDATE_ROOT);
        }
    }

    // ---------------------------------------------------------------- 命令拼装

    @Nested
    @DisplayName("命令拼装")
    class CommandAssembly {

        @Test
        @DisplayName("cwd 用 || exit 125 单独判，不混进普通非零码")
        void cwdFailureHasOwnExitCode() {
            sandbox.response = new ExecuteResponse("", 0, false);
            verify(
                    new AcceptanceCommand("mvn test", "/workspace/repo", null, null, null));
            String sent = sandbox.lastCommand.get();
            assertThat(sent).contains("cd '/workspace/repo'");
            assertThat(sent).contains("|| exit " + AcceptanceVerifier.EXIT_CODE_CWD_MISSING);
            // 必须是换行后接命令，不能用 `&& cmd`：那样目录不在得到的就是普通非零码
            assertThat(sent).doesNotContain("&& mvn test");
            assertThat(sent).endsWith("mvn test");
        }

        @Test
        @DisplayName("路径含空格时被引号包住（否则一条命令被拆成两条）")
        void quotesPathWithSpaces() {
            sandbox.response = new ExecuteResponse("", 0, false);
            verify(
                    new AcceptanceCommand("ls", "/workspace/my repo", null, null, null));
            assertThat(sandbox.lastCommand.get()).contains("cd '/workspace/my repo'");
        }

        @Test
        @DisplayName("按 taskId 走显式身份通道（不传 subTaskId 当 contextId）")
        void usesExplicitTaskIdentity() {
            sandbox.response = new ExecuteResponse("", 0, false);
            verify(cmd());
            assertThat(sandbox.lastTaskId.get()).isEqualTo(TASK_ID);
        }

        @Test
        @DisplayName("★pipefail 必须由闸门统一前置：管道吞退出码会让验收假通过")
        void alwaysPrefixesPipeFail() {
            sandbox.response = new ExecuteResponse("", 0, false);
            verify(
                    new AcceptanceCommand("mvn -B test 2>&1 | tail -5", null, null, null, null));
            String sent = sandbox.lastCommand.get();
            // 断言落在「开头就开 pipefail」：只要它没在 cd 之前的首行，管道就仍会吞码
            assertThat(sent).startsWith("set -o pipefail");
            assertThat(sent).contains("cd '/workspace/repo'");
            // 声明方写不写 pipefail 都是同一个结果——正确性不依赖记性（判据 40）
            assertThat(sent).contains("mvn -B test 2>&1 | tail -5");
        }

        @Test
        @DisplayName("★不支持 pipefail 的 shell 只留痕不阻断：非零返回不得吃掉后续命令")
        void pipeFailDegradesWithoutBlocking() {
            sandbox.response = new ExecuteResponse("", 0, false);
            verify(cmd());
            String firstLine = sandbox.lastCommand.get().split("\n", 2)[0];
            // 用 `|| echo ... >&2` 而不是 `|| exit`：后者会让 dash 镜像下所有验收变「环境不可用」
            assertThat(firstLine).contains("|| echo");
            assertThat(firstLine).doesNotContain("|| exit");
            assertThat(sandbox.lastCommand.get()).doesNotContain("SIGPIPE");
        }
    }

    private static AcceptanceCommand cmd() {
        return new AcceptanceCommand("mvn test", null, null, null, null);
    }

    /** 沙箱通道桩：记录调用参数，返回可配结果。 */
    private static final class StubSandbox implements SandboxExecutionService {

        ExecuteResponse response = new ExecuteResponse("", 0, false);
        RuntimeException failure;
        final AtomicReference<Integer> calls = new AtomicReference<>(0);
        final AtomicReference<Long> lastTaskId = new AtomicReference<>();
        final AtomicReference<String> lastSpecName = new AtomicReference<>();
        final AtomicReference<String> lastCommand = new AtomicReference<>();

        @Override
        public ExecuteResponse execute(Long subTaskId, String command, Integer timeoutSeconds) {
            throw new AssertionError("验收机不得走 execute(subTaskId, ...)——那是工具循环的身份分面");
        }

        @Override
        public ExecuteResponse executeForTask(Long taskId, Long subTaskId, String specName,
                                              String command, Integer timeoutSeconds) {
            calls.updateAndGet(v -> v + 1);
            lastTaskId.set(taskId);
            lastSpecName.set(specName);
            lastCommand.set(command);
            if (failure != null) {
                throw failure;
            }
            return response;
        }
    }

    /** 供「toMap 只写非缺省」用例复用的可变 map（Map.of 不允许 null 值）。 */
    @SuppressWarnings("unused")
    private static Map<String, Object> mutable(Object... kv) {
        Map<String, Object> out = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }
}
