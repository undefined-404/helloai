package com.helloai.core.review.support;

import com.helloai.common.constant.TaskContextKeys;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.runtime.git.AcceptanceVerifier;
import com.helloai.core.agent.runtime.git.GitAuditReader;
import com.helloai.core.agent.runtime.git.GitDispatchPayload;
import com.helloai.core.agent.runtime.git.GitWorkspaceLocator;
import com.helloai.core.task.port.SubTaskView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * reviewer 侧路径级规范守卫（`GT-6②` / `B4-2`）：审计独立候选 clone 的
 * {@code baseSha..candidateSha} 改动路径。
 */
@Slf4j
@Component
public class ReviewSpecGuard {

    private static final Set<String> BLOCKED_DIR_SEGMENTS =
            Set.of("node_modules", "target", ".gradle", ".mvn/wrapper");

    private static final Set<String> SECRET_NAMES = Set.of(
            ".env", "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "credentials.json");

    private static final Set<String> SECRET_TEMPLATES =
            Set.of(".env.example", ".env.sample", ".env.template", ".env.dist");

    private static final List<String> SECRET_SUFFIXES =
            List.of(".pem", ".key", ".p12", ".pfx", ".keystore", ".jks");

    private static final List<String> ARTIFACT_SUFFIXES =
            List.of(".class", ".jar", ".war", ".ear");

    private static final int MAX_REPORTED = 10;

    private final GitWorkspaceLocator gitWorkspaceLocator;

    /** 可选依赖：取候选绑定（{@code task.context.gitDelivery}）；单测可只传 locator。 */
    private final GitTaskContextPort gitTaskContextPort;

    @Autowired
    public ReviewSpecGuard(GitWorkspaceLocator gitWorkspaceLocator, GitTaskContextPort gitTaskContextPort) {
        this.gitWorkspaceLocator = gitWorkspaceLocator;
        this.gitTaskContextPort = gitTaskContextPort;
    }

    /** 兼容构造：无 task 上下文端口时只按载荷 baseSha 审计（无候选 sha 时 fail-close）。 */
    ReviewSpecGuard(GitWorkspaceLocator gitWorkspaceLocator) {
        this(gitWorkspaceLocator, null);
    }

    public Outcome verify(SubTaskView subTask) {
        if (subTask == null || subTask.taskId() == null || subTask.id() == null) {
            return new Outcome(AcceptanceVerifier.Status.NOT_APPLICABLE,
                    "缺少任务 / 子任务标识，跳过规范命中检查", List.of());
        }
        GitDispatchPayload payload = GitDispatchPayload.from(subTask.context() == null
                ? null : subTask.context().get(GitDispatchPayload.KEY));
        if (payload == null || payload.repoUrl() == null || payload.repoUrl().isBlank()) {
            return new Outcome(AcceptanceVerifier.Status.NOT_APPLICABLE,
                    "子任务未声明 gitDispatch，无工作区可检查", List.of());
        }
        String baseSha = payload.baseSha();
        String candidateSha = null;
        if (gitTaskContextPort != null) {
            try {
                Map<String, Object> ctx = gitTaskContextPort.findContext(subTask.taskId());
                Object raw = ctx == null ? null : ctx.get(TaskContextKeys.GIT_DELIVERY);
                if (raw instanceof Map<?, ?> map) {
                    Object b = map.get("baseSha");
                    Object c = map.get("candidateSha");
                    if (b != null && !String.valueOf(b).isBlank()) {
                        baseSha = String.valueOf(b);
                    }
                    if (c != null && !String.valueOf(c).isBlank()) {
                        candidateSha = String.valueOf(c);
                    }
                }
            } catch (Exception e) {
                log.debug("读取候选快照失败（回落载荷 baseSha）: subTaskId={}, err={}",
                        subTask.id(), e.getMessage());
            }
        }
        return verify(subTask, baseSha, candidateSha);
    }

    /** 审核侧显式传入候选上下文：只审计候选 clone（{@code baseSha..candidateSha}）。 */
    public Outcome verify(SubTaskView subTask, String baseSha, String candidateSha) {
        if (subTask == null || subTask.taskId() == null || subTask.id() == null) {
            return new Outcome(AcceptanceVerifier.Status.NOT_APPLICABLE,
                    "缺少任务 / 子任务标识，跳过规范命中检查", List.of());
        }
        GitDispatchPayload payload = GitDispatchPayload.from(subTask.context() == null
                ? null : subTask.context().get(GitDispatchPayload.KEY));
        if (payload == null || payload.repoUrl() == null || payload.repoUrl().isBlank()) {
            return new Outcome(AcceptanceVerifier.Status.NOT_APPLICABLE,
                    "子任务未声明 gitDispatch，无候选工作区可检查", List.of());
        }
        Path candidateDir = gitWorkspaceLocator.boundIntegrationRepoDir(subTask.taskId());
        if (candidateDir == null || !Files.isDirectory(candidateDir)) {
            return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                    "候选集成工作区不存在（未生成或已清理），规范命中未检查", List.of());
        }
        String baseRef = baseSha == null || baseSha.isBlank() ? payload.baseSha() : baseSha;
        if (baseRef == null || baseRef.isBlank()) {
            return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                    "缺 baseSha 无法计算候选 diff，规范命中未检查", List.of());
        }
        String candidateHead = GitAuditReader.readHeadSha(candidateDir);
        if (candidateSha == null || candidateSha.isBlank() || !candidateSha.equals(candidateHead)) {
            log.warn("候选工作区 HEAD 与候选 sha 不一致，规范命中未检查: subTaskId={}, expected={}, actual={}",
                    subTask.id(), candidateSha, candidateHead);
            return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                    "候选工作区 HEAD（" + candidateHead + "）与候选 sha（" + candidateSha
                            + "）不一致，规范命中未检查", List.of());
        }
        try {
            GitAuditReader.AuditReport report = GitAuditReader.audit(candidateDir, baseRef, false);
            if (report.truncated()) {
                return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                        "diff 条数超过审计上限（" + report.totalChanges() + " 条，仅检查 "
                                + report.changes().size() + " 条），规范命中未完整检查", List.of());
            }
            List<String> paths = report.changes().stream()
                    .map(GitAuditReader.FileChange::path)
                    .toList();
            List<String> violations = violations(paths);
            if (!violations.isEmpty()) {
                return new Outcome(AcceptanceVerifier.Status.FAILED,
                        "候选 diff 命中规范禁区（敏感文件 / 构建产物）: " + violations.size() + " 条",
                        violations);
            }
            return new Outcome(AcceptanceVerifier.Status.PASSED,
                    "候选规范命中检查通过（" + paths.size() + " 个改动文件）", List.of());
        } catch (GitAuditReader.NotARepositoryException e) {
            return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                    "无法读取候选工作区 diff（" + e.getMessage() + "），规范命中未检查", List.of());
        } catch (Exception e) {
            log.warn("候选规范命中检查异常，按环境不可用降级（不阻断）: subTaskId={}, err={}",
                    subTask.id(), e.toString());
            return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                    "规范命中检查通道异常: " + e.getMessage(), List.of());
        }
    }

    public static List<String> violations(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return List.of();
        }
        List<String> hits = new ArrayList<>();
        for (String raw : paths) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String path = raw.replace('\\', '/').trim();
            if (isViolation(path) && !hits.contains(path)) {
                hits.add(path);
                if (hits.size() >= MAX_REPORTED) {
                    break;
                }
            }
        }
        return hits;
    }

    private static boolean isViolation(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        for (String dir : BLOCKED_DIR_SEGMENTS) {
            if (lower.contains("/" + dir + "/") || lower.startsWith(dir + "/")) {
                return true;
            }
        }
        String name = lower.substring(lower.lastIndexOf('/') + 1);
        if (SECRET_TEMPLATES.contains(name)) {
            return false;
        }
        if (SECRET_NAMES.contains(name) || name.startsWith(".env.") || name.startsWith("id_rsa")
                || name.startsWith("id_ed25519")) {
            return true;
        }
        for (String suffix : SECRET_SUFFIXES) {
            if (name.endsWith(suffix)) {
                return true;
            }
        }
        for (String suffix : ARTIFACT_SUFFIXES) {
            if (name.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    public record Outcome(AcceptanceVerifier.Status status, String message, List<String> violations) {
        public boolean violated() {
            return status == AcceptanceVerifier.Status.FAILED;
        }
    }
}
