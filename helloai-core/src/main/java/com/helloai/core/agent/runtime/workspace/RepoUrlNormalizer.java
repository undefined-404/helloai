package com.helloai.core.agent.runtime.workspace;

import java.net.URI;
import java.util.Locale;

/**
 * 仓库地址归一化（`GT-14` §3①-2）：project 去重键必须与写法无关。
 *
 * <p><b>为什么必须归一化</b>：同一仓库在输入侧至少有 {@code https://github.com/o/r.git}、
 * {@code https://GitHub.com/o/r/}、{@code git@github.com:o/r.git} 三种常见写法。直接用原文
 * 当唯一键，同一项目会建出多行 project / workspace，进而各自 clone 一份——正好违背
 * 「本机只保留一份代码」的不变量。</p>
 *
 * <p><b>归一化后的形态</b>：{@code https://{host}/{path}}——host 小写、去尾斜杠、去
 * {@code .git} 后缀、去 userinfo；ssh（{@code git@host:o/r} 与 {@code ssh://git@host/o/r}）
 * 统一转 https 形态。路径大小写保留（部分平台路径区分大小写）。</p>
 *
 * <p><b>不校验可达性 / 白名单</b>：本类只回答「两个地址是不是同一个」，网络与授权由
 * {@code GitRepoProvisioner} / 预检负责。非法输入返回 {@code null}（调用方 fail-close）。</p>
 */
public final class RepoUrlNormalizer {

    private RepoUrlNormalizer() {
    }

    /**
     * 归一化仓库地址。
     *
     * @param repoUrl 原始地址（空白 / 非法 ⇒ {@code null}）
     * @return {@code https://host/path} 形态；无法归一化 ⇒ {@code null}
     */
    public static String normalize(String repoUrl) {
        if (repoUrl == null || repoUrl.isBlank()) {
            return null;
        }
        String text = repoUrl.trim();
        // scp 形态：git@host:org/repo.git（可带其它 user@）
        if (!text.contains("://") && text.contains("@") && text.indexOf('@') < text.indexOf(':')) {
            int at = text.indexOf('@');
            int colon = text.indexOf(':', at);
            String host = text.substring(at + 1, colon);
            String path = text.substring(colon + 1);
            return build(host, path);
        }
        URI uri;
        try {
            uri = URI.create(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String host = uri.getHost();
        if (host == null) {
            return null;
        }
        int port = uri.getPort();
        String authority = port > 0 && port != 443 ? host + ":" + port : host;
        String path = uri.getPath();
        if (path == null || path.isBlank()) {
            return null;
        }
        return build(authority, path);
    }

    private static String build(String host, String rawPath) {
        String h = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) {
            return null;
        }
        String path = rawPath.trim();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path.endsWith(".git")) {
            path = path.substring(0, path.length() - ".git".length());
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (path.isEmpty()) {
            return null;
        }
        return "https://" + h + "/" + path;
    }
}
