package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Git 仓库凭证预检（`G-027` V2 补强）——系统设置页「测试连接」与「确认前提示」的唯一实现点。
 *
 * <p><b>为什么必须存在</b>：凭证只在业务动作（异步建任务分支 / clone）时才真正被使用，
 * 配错时表现为「任务派发卡住 / 建分支连续失败 90s」，而失败原因混在一条 message 里。
 * Argo CD 用独立的 {@code TestRepository}（内部即 {@code ls-remote HEAD}）解决这个问题，
 * Flux 用类型化错误 + 发请求前配置校验；本服务取两者交集的最小形态：
 * <b>本地预检（零网络）→ {@code ls-remote}（带超时）→ 结构化归因</b>。</p>
 *
 * <p><b>为什么永不抛异常</b>：调用方是设置页按钮，失败信息本身就是结果；抛出去只会把
 * 「token 错了」变成 500。与 {@code WebSearchService#verifyApiKey} 同一范式。</p>
 *
 * <p><b>为什么不放在 confirmPlan</b>：`GT-7` 规定确认路径同步零网络 IO；确认前的预检
 * 由前端先调本接口完成，接口本身是独立管理员动作。</p>
 */
@Service
public class GitCredentialProbeService {

    private static final Logger log = LoggerFactory.getLogger(GitCredentialProbeService.class);

    private final GitRepoConfigStore gitRepoConfigStore;
    private final GitProperties gitProperties;
    private final GitCredentialsProvider credentialsProvider;
    private final GitLsRemoteBranchLister branchLister;
    private final GitCredentialBindingService bindingService;

    public GitCredentialProbeService(GitRepoConfigStore gitRepoConfigStore,
                                     GitProperties gitProperties,
                                     GitCredentialsProvider credentialsProvider,
                                     GitLsRemoteBranchLister branchLister,
                                     GitCredentialBindingService bindingService) {
        this.gitRepoConfigStore = gitRepoConfigStore;
        this.gitProperties = gitProperties;
        this.credentialsProvider = credentialsProvider;
        this.branchLister = branchLister;
        this.bindingService = bindingService;
    }

    /**
     * 探测仓库连通性与凭证可用性。
     *
     * @param requestedRepoUrl 显式地址；缺省时取白名单唯一一条，白名单为空或多条则返回
     *                         {@code needUrl=true}（不瞎猜要连哪个仓库）
     * @return 固定的响应结构（见类注释），永不为 null
     */
    public Map<String, Object> probe(String requestedRepoUrl) {
        return probe(requestedRepoUrl, null, null);
    }

    /**
     * 会话感知的预检（`G-060`）：优先使用用户在该会话绑定的凭据，其次用户默认，
     * 最后才回落平台设置页 / 环境变量 / 匿名。
     *
     * <p>绑定存在的仓库**不再要求全局白名单**——用户自带 token 即视为对该仓库的授权；
     * 但 https / 无内嵌凭据等本地约束不变。</p>
     */
    public Map<String, Object> probe(String requestedRepoUrl, Long conversationId, Long ownerId) {
        long startedAt = System.nanoTime();
        String repoUrl = firstNonBlank(requestedRepoUrl, defaultRepoUrl());
        if (repoUrl == null) {
            return needUrl();
        }
        repoUrl = repoUrl.trim();
        String host = hostOf(repoUrl);

        // ── 本地预检（零网络）：Flux 的「发请求前先判配置」+ 白名单 fail-close ──
        if (!isHttps(repoUrl)) {
            return fail(GitTransportErrors.Kind.NOT_ALLOWED,
                    "仅支持 https 仓库地址（ssh 形态不在本期范围）: " + repoUrl, repoUrl, host, null, startedAt);
        }
        if (hasUserInfo(repoUrl)) {
            return fail(GitTransportErrors.Kind.NOT_ALLOWED,
                    "仓库地址不得内嵌凭据（userinfo），请改用系统设置页保存令牌", repoUrl, host, null, startedAt);
        }
        GitCredentialBindingService.Bound bound = bindingService.resolve(conversationId, ownerId, repoUrl);
        if (bound == null && !gitRepoConfigStore.isAllowed(repoUrl)) {
            return fail(GitTransportErrors.Kind.NOT_ALLOWED,
                    "仓库未授权：平台白名单里没有它，当前会话也没有绑定该仓库的凭证；"
                            + "请先为该仓库绑定 Git 凭证，或把仓库加入设置页白名单",
                    repoUrl, host, null, startedAt);
        }
        if (bound == null && gitRepoConfigStore.isConfigured()
                && gitRepoConfigStore.resolveCredential(repoUrl) == null) {
            return fail(GitTransportErrors.Kind.HOST_MISMATCH,
                    "已保存令牌但「令牌 host」与仓库 host 不匹配，凭证不会发给该仓库；"
                            + "请检查设置页的 host 配置", repoUrl, host, "settings", startedAt);
        }
        String authMode = bound != null ? bound.authMode() : authModeOf(repoUrl);
        org.eclipse.jgit.transport.CredentialsProvider override = null;
        if (bound != null) {
            String boundUser = bound.username() == null || bound.username().isBlank()
                    ? "oauth2" : bound.username().trim();
            override = new org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider(
                    boundUser, bound.token());
        }

        // ── 真实探测：ls-remote --heads（不 clone、不落盘），带超时 ──
        int timeout = gitProperties.getProbeTimeoutSeconds();
        try {
            Set<String> branches = branchLister.listBranchNames(repoUrl, timeout, override);
            long elapsedMs = elapsedMs(startedAt);
            log.info("Git 凭证预检成功: host={}, authMode={}, branches={}, elapsedMs={}",
                    host, authMode, branches.size(), elapsedMs);
            return success("连接成功（" + branches.size() + " 个分支）",
                    repoUrl, host, authMode, branches.size(), elapsedMs);
        } catch (RemoteBranchLister.RemoteListException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            GitTransportErrors.Kind kind = GitTransportErrors.classify(cause);
            long elapsedMs = elapsedMs(startedAt);
            log.warn("Git 凭证预检失败: host={}, kind={}, authMode={}, elapsedMs={}, err={}",
                    host, kind, authMode, elapsedMs, cut(e.getMessage()));
            return fail(kind, hintOf(kind) + "；原始信息: " + cut(e.getMessage()),
                    repoUrl, host, authMode, startedAt);
        } catch (Exception e) {
            GitTransportErrors.Kind kind = GitTransportErrors.classify(e);
            long elapsedMs = elapsedMs(startedAt);
            log.warn("Git 凭证预检异常: host={}, kind={}, elapsedMs={}, err={}",
                    host, kind, elapsedMs, cut(e.toString()));
            return fail(kind, hintOf(kind) + "；原始信息: " + cut(e.getMessage()),
                    repoUrl, host, authMode, startedAt);
        }
    }

    private String defaultRepoUrl() {
        List<String> allowed = gitRepoConfigStore.allowedRepositories();
        if (allowed == null || allowed.isEmpty()) {
            return null;
        }
        if (allowed.size() > 1) {
            return null;
        }
        String only = allowed.get(0);
        return only == null || only.isBlank() ? null : only;
    }

    /** 与 `GitCredentialsProvider` 的三段来源同源：设置页 → yml/env → 匿名。 */
    private String authModeOf(String repoUrl) {
        if (gitRepoConfigStore.resolveCredential(repoUrl) != null) {
            return "settings";
        }
        return credentialsProvider.resolve(repoUrl).anonymous() ? "anonymous" : "env";
    }

    private static boolean isHttps(String url) {
        try {
            URI uri = URI.create(url);
            return "https".equalsIgnoreCase(uri.getScheme());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean hasUserInfo(String url) {
        try {
            return URI.create(url).getUserInfo() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String hostOf(String url) {
        try {
            return URI.create(url).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String hintOf(GitTransportErrors.Kind kind) {
        return switch (kind) {
            case AUTH_FAILED -> "认证失败：token 可能已过期 / 无该仓库权限 / Gitee 用户名不是真实账号";
            case REPO_NOT_FOUND -> "仓库不存在，或当前账号无权限访问（私有库常以 404 表达）";
            case NETWORK -> "出站网络异常：请检查平台到该 host 的 DNS 与连通性";
            case HOST_MISMATCH -> "令牌 host 与仓库 host 不匹配";
            case NOT_ALLOWED -> "本地策略拒绝（可绑定该仓库的会话凭证后重试）";
            default -> "未能归因的失败";
        };
    }

    private static String cut(String message) {
        if (message == null) {
            return "";
        }
        String trimmed = message.trim().replaceAll("\\s+", " ");
        return trimmed.length() <= 300 ? trimmed : trimmed.substring(0, 300) + "…";
    }

    private static long elapsedMs(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000;
    }

    private static Map<String, Object> needUrl() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", false);
        out.put("needUrl", true);
        out.put("errorKind", null);
        out.put("message", "请填写要测试的仓库地址（白名单为空或不是唯一一条时无法自动选择）");
        return out;
    }

    private static Map<String, Object> success(String message, String repoUrl, String host,
                                               String authMode, int branchCount, long elapsedMs) {
        Map<String, Object> out = base();
        out.put("success", true);
        out.put("message", message);
        out.put("repoUrl", repoUrl);
        out.put("host", host);
        out.put("authMode", authMode);
        out.put("branchCount", branchCount);
        out.put("elapsedMs", elapsedMs);
        out.put("needUrl", false);
        return out;
    }

    private static Map<String, Object> fail(GitTransportErrors.Kind kind, String message,
                                            String repoUrl, String host, String authMode, long startedAtNanos) {
        Map<String, Object> out = base();
        out.put("success", false);
        out.put("errorKind", kind.name());
        out.put("message", message);
        out.put("repoUrl", repoUrl);
        out.put("host", host);
        out.put("authMode", authMode);
        out.put("elapsedMs", elapsedMs(startedAtNanos));
        return out;
    }

    /** 统一字段顺序，方便前端/日志对账。 */
    private static Map<String, Object> base() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", false);
        out.put("errorKind", null);
        out.put("message", null);
        out.put("repoUrl", null);
        out.put("host", null);
        out.put("authMode", null);
        out.put("branchCount", null);
        out.put("elapsedMs", 0L);
        out.put("needUrl", false);
        return out;
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second != null && !second.isBlank() ? second : null;
    }
}