package com.helloai.core.review.support;

import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.runtime.git.AcceptanceVerifier;
import com.helloai.core.agent.runtime.git.GitWorkspaceLocator;
import com.helloai.core.task.port.SubTaskView;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 规范命中路径守卫单测（`GT-6②` 第三问 / `B4-2` 候选对象）。
 *
 * <p>规则是纯函数：路径进、违规出。这里钉「该拦的拦、不该拦的不误伤」，
 * 并验证 B4-2 起审计对象是候选 integration clone 的 {@code baseSha..candidateSha}，
 * 不再读执行者 clone。</p>
 */
@DisplayName("规范命中路径守卫（GT-6② / B4-2 候选对象）")
class ReviewSpecGuardTest {

    private static final Long TASK_ID = 10L;
    private static final Long SUB_TASK_ID = 22L;
    private static final PersonIdent WHO = new PersonIdent("helloai-test", "test@helloai.local");

    @TempDir
    Path tempDir;

    private SubTaskView gitSubTask(String payloadBaseSha) {
        Map<String, Object> ctx = Map.of("gitDispatch", Map.of(
                "repoUrl", "https://gitee.com/acme/repo.git",
                "baseSha", payloadBaseSha,
                "branchName", "helloai/t10-s22-a1",
                "startFrom", "fresh"));
        return new SubTaskView(SUB_TASK_ID, TASK_ID, SubTaskStatus.REVIEW, null, 0,
                "写接口文档", "改代码", "代码", "覆盖全部端点", null, ctx, List.of());
    }

    private String commitFile(Git git, String relativePath, String content, String message) throws Exception {
        Path file = tempDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        git.add().addFilepattern(relativePath).call();
        return git.commit().setAuthor(WHO).setCommitter(WHO).setMessage(message).call().getName();
    }

    @Test
    @DisplayName("★B4-2: 审计候选 clone 的 base..candidate 命中敏感文件；不读 execRepoDir")
    void auditsCandidateCloneDiffInsteadOfExecClone() throws Exception {
        try (Git git = Git.init().setDirectory(tempDir.toFile()).call()) {
            commitFile(git, "src/Main.java", "class Main {}\n", "base");
            String baseSha = git.getRepository().resolve("HEAD").name();
            String candidateSha = commitFile(git, ".env", "SECRET=1\n", "candidate adds secret");

            GitWorkspaceLocator locator = mock(GitWorkspaceLocator.class);
            when(locator.boundIntegrationRepoDir(TASK_ID)).thenReturn(tempDir);
            ReviewSpecGuard guard = new ReviewSpecGuard(locator);

            ReviewSpecGuard.Outcome outcome = guard.verify(
                    gitSubTask("stale-bad-base"), baseSha, candidateSha);

            assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.FAILED);
            assertThat(outcome.violated()).isTrue();
            assertThat(outcome.violations()).containsExactly(".env");
            verify(locator).boundIntegrationRepoDir(TASK_ID);
            verify(locator, never()).execRepoDir(anyLong(), anyLong());
        }
    }

    @Test
    @DisplayName("B4-2: 默认入口从 task.context.gitDelivery 取 baseSha/candidateSha 审计候选 clone")
    void defaultVerifyReadsCandidateBindingFromTaskContext() throws Exception {
        try (Git git = Git.init().setDirectory(tempDir.toFile()).call()) {
            commitFile(git, "src/Main.java", "class Main {}\n", "base");
            String baseSha = git.getRepository().resolve("HEAD").name();
            String candidateSha = commitFile(git, "src/Other.java", "class Other {}\n", "candidate");

            GitWorkspaceLocator locator = mock(GitWorkspaceLocator.class);
            when(locator.boundIntegrationRepoDir(TASK_ID)).thenReturn(tempDir);
            GitTaskContextPort port = mock(GitTaskContextPort.class);
            when(port.findContext(TASK_ID)).thenReturn(Map.of("gitDelivery", Map.of(
                    "baseSha", baseSha, "candidateSha", candidateSha)));
            ReviewSpecGuard guard = new ReviewSpecGuard(locator, port);

            ReviewSpecGuard.Outcome outcome = guard.verify(gitSubTask("stale-bad-base"));

            assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.PASSED);
            assertThat(outcome.message()).contains("1 个改动文件");
            verify(port).findContext(TASK_ID);
        }
    }

    @Test
    @DisplayName("B4-2 fail-close: 候选集成目录不存在 ⇒ ENVIRONMENT_UNAVAILABLE（不把缺失当通过）")
    void missingCandidateCloneIsEnvironmentUnavailable() {
        GitWorkspaceLocator locator = mock(GitWorkspaceLocator.class);
        when(locator.boundIntegrationRepoDir(TASK_ID)).thenReturn(tempDir.resolve("missing-integration"));
        ReviewSpecGuard guard = new ReviewSpecGuard(locator);

        ReviewSpecGuard.Outcome outcome = guard.verify(gitSubTask("base"), "base", "cand");

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
        assertThat(outcome.message()).contains("候选集成工作区不存在");
        assertThat(outcome.violations()).isEmpty();
    }

    @Test
    @DisplayName("★顺带a: 候选目录 HEAD 与 candidateSha 不一致 ⇒ ENVIRONMENT_UNAVAILABLE 留痕")
    void candidateHeadMismatchIsEnvironmentUnavailable() throws Exception {
        try (Git git = Git.init().setDirectory(tempDir.toFile()).call()) {
            commitFile(git, "src/Main.java", "class Main {}\n", "base");
            String baseSha = git.getRepository().resolve("HEAD").name();
            commitFile(git, "src/Other.java", "class Other {}\n", "candidate");

            GitWorkspaceLocator locator = mock(GitWorkspaceLocator.class);
            when(locator.boundIntegrationRepoDir(TASK_ID)).thenReturn(tempDir);
            ReviewSpecGuard guard = new ReviewSpecGuard(locator);

            ReviewSpecGuard.Outcome outcome = guard.verify(
                    gitSubTask("stale-bad-base"), baseSha,
                    "0000000000000000000000000000000000000000");

            assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(outcome.message()).contains("不一致");
            assertThat(outcome.violations()).isEmpty();
        }
    }

    @Test
    @DisplayName("★顺带a: 缺 baseSha ⇒ ENVIRONMENT_UNAVAILABLE（不得回退 HEAD~1）")
    void missingBaseShaIsEnvironmentUnavailableEvenWithHistory() throws Exception {
        try (Git git = Git.init().setDirectory(tempDir.toFile()).call()) {
            commitFile(git, "src/Main.java", "class Main {}\n", "base");
            String candidateSha = commitFile(git, "src/Other.java", "class Other {}\n", "candidate");

            GitWorkspaceLocator locator = mock(GitWorkspaceLocator.class);
            when(locator.boundIntegrationRepoDir(TASK_ID)).thenReturn(tempDir);
            ReviewSpecGuard guard = new ReviewSpecGuard(locator);

            ReviewSpecGuard.Outcome outcome = guard.verify(gitSubTask(" "), null, candidateSha);

            assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
            assertThat(outcome.message()).contains("缺 baseSha");
            assertThat(outcome.violations()).isEmpty();
        }
    }

    @Test
    @DisplayName("敏感文件命中：.env / 私钥 / 证书 / 凭据")
    void blocksSecretFiles() {
        assertThat(ReviewSpecGuard.violations(List.of(
                ".env",
                "deploy/.env.production",
                "id_rsa",
                "keys/server.pem",
                "secrets/app.key",
                "certs/client.p12",
                "credentials.json"))).hasSize(7);
    }

    @Test
    @DisplayName("模板文件放行：.env.example / .sample / .template")
    void allowsSecretTemplates() {
        assertThat(ReviewSpecGuard.violations(List.of(
                ".env.example",
                "deploy/.env.sample",
                ".env.template"))).isEmpty();
    }

    @Test
    @DisplayName("构建产物命中：node_modules / target / .gradle / class / jar")
    void blocksArtifacts() {
        assertThat(ReviewSpecGuard.violations(List.of(
                "node_modules/react/index.js",
                "helloai-core/target/classes/A.class",
                ".gradle/cache/x.bin",
                "lib/dependency.jar",
                "web/app.war"))).hasSize(5);
    }

    @Test
    @DisplayName("普通源码 / 文档 / 构建脚本放行（不得误伤）")
    void allowsNormalFiles() {
        assertThat(ReviewSpecGuard.violations(List.of(
                "src/main/java/com/acme/A.java",
                "README.md",
                "docs/guide.md",
                "pom.xml",
                ".gitignore",
                "scripts/build.sh"))).isEmpty();
    }

    @Test
    @DisplayName("去重且最多回报 10 条（防事件 payload 膨胀）")
    void deduplicatesAndCaps() {
        List<String> paths = new ArrayList<>();
        paths.add(".env");
        paths.add(".env");
        for (int i = 0; i < 12; i++) {
            paths.add("id_rsa_" + i);
        }

        List<String> hits = ReviewSpecGuard.violations(paths);

        assertThat(hits).hasSize(10);
        assertThat(hits).doesNotHaveDuplicates();
        assertThat(hits.get(0)).isEqualTo(".env");
    }

    @Test
    @DisplayName("空 / null 输入 ⇒ 空结果")
    void nullSafe() {
        assertThat(ReviewSpecGuard.violations(null)).isEmpty();
        assertThat(ReviewSpecGuard.violations(List.of())).isEmpty();
    }
}