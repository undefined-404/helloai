package com.helloai.core.agent.runtime.git;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * 远端 git 通讯失败的归因（`G-027` 凭证预检 / 建分支失败分型）。
 *
 * <p><b>为什么需要统一归因</b>：JGit 把所有远端故障都包成 {@code TransportException}，
 * 而「token 过期」「仓库不存在 / 无权限」「出站网络不通」的处置动作完全不同——前者去设置页
 * 换 token，中者核对仓库地址或授权，后者查网络。混成一个 FAILED 会让排障方向随机。
 * 参照 Argo CD `TestRepository` 与 Flux 类型化错误（`ErrRepositoryNotFound` /
 * `transport.ErrAuthenticationRequired`）的做法，本类只回答「属于哪一档」。</p>
 *
 * <p><b>为什么不直接看类型</b>：JGit 对 HTTP 401/403/404 的异常类型并不稳定
 * （随 transport 实现与版本变化），且宿主可能用「200 + 登录页 HTML」表达未认证
 * （Argo 对 Azure DevOps 的 {@code annotateInvalidPktLen} 就是为此）。故先按异常类型判，
 * 再退到既有 {@link GitCredentialsProvider#isAuthenticationFailure}，最后按消息关键字兜底。</p>
 */
public final class GitTransportErrors {

    /** 失败档位；{@link #nonSelfHealing()} 为 true 的档位重试不会改变结果。 */
    public enum Kind {
        /** 本地策略拒绝（白名单外 / 非 https / URL 内嵌凭据）——零网络。 */
        NOT_ALLOWED(false),
        /** 已配令牌但 host 与仓库不匹配（令牌不会发给该仓库）。 */
        HOST_MISMATCH(false),
        /** 认证失败（401/403 / token 过期 / Gitee 用户名不真实 / 登录页响应）。 */
        AUTH_FAILED(false),
        /** 仓库不存在，或当前账号无权限（私有库常以 404 表达）。 */
        REPO_NOT_FOUND(false),
        /** 出站网络类（DNS / 连接拒绝 / 超时）——可重试。 */
        NETWORK(true),
        /** 其它。 */
        UNKNOWN(true);

        private final boolean selfHealing;

        Kind(boolean selfHealing) {
            this.selfHealing = selfHealing;
        }

        /** 重试是否可能自愈；false ⇒ 建分支链路应一次即判配置类失败。 */
        public boolean nonSelfHealing() {
            return !selfHealing;
        }
    }

    private GitTransportErrors() {
    }

    /**
     * 归因一个远端通讯异常（含 cause 链）。
     *
     * @return 永不为 null；无法识别时 {@link Kind#UNKNOWN}
     */
    public static Kind classify(Throwable error) {
        if (error == null) {
            return Kind.UNKNOWN;
        }
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            Kind byType = byType(t);
            if (byType != null) {
                return byType;
            }
            if (t == error && GitCredentialsProvider.isAuthenticationFailure(t)) {
                return Kind.AUTH_FAILED;
            }
            Kind byMessage = byMessage(t.getMessage());
            if (byMessage != null) {
                return byMessage;
            }
        }
        return Kind.UNKNOWN;
    }

    private static Kind byType(Throwable t) {
        if (t instanceof UnknownHostException || t instanceof ConnectException
                || t instanceof SocketTimeoutException || t instanceof NoRouteToHostException) {
            return Kind.NETWORK;
        }
        String name = t.getClass().getSimpleName().toLowerCase(Locale.ROOT);
        if (name.contains("notauthorized") || name.contains("authentication")) {
            return Kind.AUTH_FAILED;
        }
        if (name.contains("noremoterepository") || name.contains("repositorynotfound")) {
            return Kind.REPO_NOT_FOUND;
        }
        if (name.contains("invalidpktlen")) {
            // 非 git 协议响应：多半是未认证被重定向到登录页（Argo 同款结论）
            return Kind.AUTH_FAILED;
        }
        return null;
    }

    private static Kind byMessage(String rawMessage) {
        if (rawMessage == null || rawMessage.isBlank()) {
            return null;
        }
        String m = rawMessage.toLowerCase(Locale.ROOT);
        if (m.contains("not authorized") || m.contains("authentication is required")
                || m.contains("authentication failed") || m.contains("invalid credentials")
                || m.contains("401") || m.contains("403")
                || m.contains("could not read username") || m.contains("access denied")
                || m.contains("check repository authentication")
                // 非 git 协议响应（如 200 + 登录页 HTML）在 JGit 里表现为 pkt-len 解析失败
                || m.contains("invalid pkt-len") || m.contains("invalidpktlen")) {
            return Kind.AUTH_FAILED;
        }
        if (m.contains("not found") || m.contains("does not appear to be a git repository")
                || m.contains("repository not found") || m.contains("404")) {
            return Kind.REPO_NOT_FOUND;
        }
        if (m.contains("unknown host") || m.contains("could not resolve host")
                || m.contains("connection refused") || m.contains("connection reset")
                || m.contains("timed out") || m.contains("no route to host")
                || m.contains("network is unreachable")) {
            return Kind.NETWORK;
        }
        return null;
    }
}