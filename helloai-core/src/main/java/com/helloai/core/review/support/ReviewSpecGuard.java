package com.helloai.core.review.support;

import com.helloai.core.agent.runtime.git.AcceptanceVerifier;
import com.helloai.core.agent.runtime.git.GitAuditReader;
import com.helloai.core.agent.runtime.git.GitDispatchPayload;
import com.helloai.core.agent.runtime.git.GitWorkspaceLocator;
import com.helloai.core.task.port.SubTaskView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * reviewer 侧的确定性「规范命中」守卫（`GT-6②` 第三问的最小落点）。
 *
 * <p><b>只做「路径级」规范</b>：读执行方工作区相对本次基线的 diff 文件清单，命中
 * 敏感文件 / 构建产物即视为违规。代码风格类规范（checkstyle / eslint 的具体规则）
 * 需要目标仓库自带可执行守卫，平台无法对任意仓库通用判定——那部分仍由
 * {@code acceptanceCommand} 或发布前 {@code ci-gate} 承担，本类不冒充覆盖。</p>
 *
 * <p><b>为什么这是确定性检查而不是模型判断</b>：路径是事实，规则是白名单/后缀；
 * 同一份 diff 在任何机器、任何模型下结论一致。它补的正是「reviewer 只读 diff 自述、
 * 没人看是否误提交了密钥/产物」这个缺口。</p>
 *
 * <p><b>三种降级</b>（均不阻断通过，与验收机同口径）：仓库目录不存在（执行方 clone
 * 已回收）、base 无法解析（空仓库 / 浅克隆边界）、diff 被截断（未检查全量）。
 * 降级必须留痕，不能把「没检查」说成「检查通过」。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewSpecGuard {

    /** 依赖 / 构建产物目录（整段命中即违规）。 */
    private static final Set<String> BLOCKED_DIR_SEGMENTS =
            Set.of("node_modules", "target", ".gradle", ".mvn/wrapper");

    /** 高危文件名（整名匹配）。 */
    private static final Set<String> SECRET_NAMES = Set.of(
            ".env", "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "credentials.json");

    /** 允许提交的模板文件（同前缀但非机密）。 */
    private static final Set<String> SECRET_TEMPLATES =
            Set.of(".env.example", ".env.sample", ".env.template", ".env.dist");

    /** 高危后缀。 */
    private static final List<String> SECRET_SUFFIXES =
            List.of(".pem", ".key", ".p12", ".pfx", ".keystore", ".jks");

    /** 编译产物后缀。 */
    private static final List<String> ARTIFACT_SUFFIXES =
            List.of(".class", ".jar", ".war", ".ear");

    /** 单次最多回报的违规路径数（避免事件 payload 膨胀）。 */
    private static final int MAX_REPORTED = 10;

    private final GitWorkspaceLocator gitWorkspaceLocator;

    /**
     * 对子任务的执行方工作区做一次路径级规范检查。永不抛异常（通道故障按环境不可用降级）。
     */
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
        Path repoDir = gitWorkspaceLocator.execRepoDir(subTask.taskId(), subTask.id());
        if (repoDir == null || !Files.isDirectory(repoDir)) {
            return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                    "执行方工作区不存在（clone 已回收或未就位），规范命中未检查", List.of());
        }
        String baseRef = payload.baseSha() == null || payload.baseSha().isBlank()
                ? "HEAD" : payload.baseSha();
        try {
            GitAuditReader.AuditReport report = GitAuditReader.audit(repoDir, baseRef, false);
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
                        "diff 命中规范禁区（敏感文件 / 构建产物）: " + violations.size() + " 条",
                        violations);
            }
            return new Outcome(AcceptanceVerifier.Status.PASSED,
                    "规范命中检查通过（" + paths.size() + " 个改动文件）", List.of());
        } catch (GitAuditReader.NotARepositoryException e) {
            return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                    "无法读取执行方工作区 diff（" + e.getMessage() + "），规范命中未检查", List.of());
        } catch (Exception e) {
            log.warn("规范命中检查异常，按环境不可用降级（不阻断）: subTaskId={}, err={}",
                    subTask.id(), e.toString());
            return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                    "规范命中检查通道异常: " + e.getMessage(), List.of());
        }
    }

    /**
     * 纯函数：从 diff 路径清单里挑出违规项（唯一规则实现，单测直接打这里）。
     *
     * @param paths diff 路径（{@code /} 分隔；可能为 {@code null}）
     * @return 违规路径（去重、保序、最多 {@value #MAX_REPORTED} 条）
     */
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

    /**
     * 检查结论。
     *
     * @param status     PASSED / FAILED / ENVIRONMENT_UNAVAILABLE / NOT_APPLICABLE
     * @param message    人可读原因
     * @param violations 命中的违规路径（仅 FAILED 时非空；已截断到上限）
     */
    public record Outcome(AcceptanceVerifier.Status status, String message, List<String> violations) {

        public boolean violated() {
            return status == AcceptanceVerifier.Status.FAILED;
        }
    }
}