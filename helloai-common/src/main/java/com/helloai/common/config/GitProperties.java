package com.helloai.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * git 能力集成配置（`GT-1`）。
 *
 * <p>对应前缀 {@code helloai.git}。新能力默认关闭（{@code enabled=false}），开启后才由
 * `GT-2` 的平台代 clone 链路消费。</p>
 *
 * <p><b>★白名单空表 = 全拒（fail-close）。</b>这是刻意的：一个「没配就放行」的白名单
 * 看起来有、实际没有。配错时的症状是「clone 请求被拒」——一眼能看出来；
 * 反过来若空表放行，症状是「谁都能拉任意仓库」，而且<b>永远不会有报错</b>。
 * 同一条纪律已在 OpenSandbox 的 {@code allowed_host_paths} 上实测过（`GT-0` ④：
 * 空列表全拒、白名单外返回 {@code HOST_PATH_NOT_ALLOWED} 并列出当前前缀）。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "helloai.git")
public class GitProperties {

    /** 是否启用 git 能力集成（默认 false：clone 链路落地前不开放任何入口）。 */
    private boolean enabled = false;

    /**
     * 允许平台代 clone 的仓库地址白名单。
     *
     * <p><b>两种写法，二选一</b>：</p>
     * <ul>
     *   <li>以 {@code /} 结尾 ⇒ <b>前缀匹配</b>（{@code https://gitee.com/acme/} 覆盖该组织下全部仓库）；</li>
     *   <li>否则 ⇒ <b>精确匹配</b>（只放行这一个仓库）。</li>
     * </ul>
     *
     * <p><b>刻意不支持 {@code *} / {@code ?} 通配</b>：通配符的写法太多，而白名单写错一个字符
     * 就等于把任意仓库放进来；两种形态已覆盖真实需求，且规则本身能被一眼读对。
     * 比对前两边都会做同一套规范化（去首尾空白 / 去末尾 {@code .git} 与 {@code /} / host 段小写），
     * 见 {@link #isAllowed(String)}。</p>
     */
    private List<String> allowedRepositories = new ArrayList<>();

    /**
     * agent 工作区的 clone 深度（默认 1）。
     *
     * <p>`GT-0` ③ 实测：本仓全量 118MB / 8.9s，{@code --depth 1} 101MB / 6.5s。浅克隆的价值是
     * <b>首次 clone 快 2.4s</b>，<b>不是省空间</b>（工作区一份不少，总收益仅 14%）。
     * 故 agent 工作区取 1；<b>合并点（`GT-8` 的本地 bare 仓）必须全量</b>——浅克隆下
     * {@code merge-base} 返回 RC=1、merge 报 {@code refusing to merge unrelated histories}。</p>
     */
    private int cloneDepth = 1;

    /**
     * 下发给外部 CLI agent 的 Git 凭证有效期（分钟，`GT-7③`）。默认 15。
     *
     * <p><b>它约束的是「平台授权的展示时窗」，不是远端令牌本身的有效期</b>：Gitee 等托管方没有
     * 通用的短时令牌签发 API，平台无法让一个长期令牌「15 分钟后在远端失效」。此值用于：
     * ① 响应里告诉 agent 何时应丢弃该凭证；② 平台按它记审计。真正吊销只能靠系统设置页
     * 轮换 / 清除令牌——这一点必须在接入文档里写明，不能让人误以为 TTL 等于远端吊销。</p>
     */
    private int credentialTtlMinutes = 15;

    /**
     * 凭证预检（设置页「测试连接」）的单次 {@code ls-remote} 超时（秒）。默认 10。
     *
     * <p><b>为什么单独一个值</b>：预检是管理员点按的即时动作，不能让一个卡死的远端
     * 把 HTTP 线程占住；而建分支 / fetch 的耗时口径不同（有补偿任务、可续轮），
     * 不能共用。参照 Argo CD 的 {@code ARGOCD_GIT_REQUEST_TIMEOUT}（默认 15s）取更紧的 10s。</p>
     */
    private int probeTimeoutSeconds = 10;

    /**
     * 平台代 commit 使用的作者名（`GT-4`）。
     *
     * <p><b>它<b>不</b>表示「谁改的代码」</b>：执行者身份写在 commit trailer {@code Agent-Id} 里
     * （见 {@code GitTrailers}），author 只表达「这条提交是平台代为写入的」。两者混用会让
     * 「内部 LLM 的提交看起来像某个外部 agent 提交的」，反过来也成立。</p>
     */
    private String commitUserName = "HelloAI Executor";

    /** 平台代 commit 使用的作者邮箱（与 {@link #commitUserName} 同属「平台代写」标记）。 */
    private String commitUserEmail = "helloai@localhost";

    /**
     * 平台连远端用的凭证（`GT-7`）——<b>只存引用，不存明文</b>。
     *
     * <p><b>为什么不是「配一个全局 token」</b>：同一个平台可能同时连 Gitee、GitHub、内网 GitLab，
     * 各家的账号体系与权限边界不同。全局单值会让「给 A 仓库配的 token 顺手能读 B 仓库」，
     * 而那是一条没有报错的越权。故按前缀分条，每条自带账号。</p>
     *
     * <p><b>为什么密钥走环境变量而不是密文进库</b>：`credential_vault.credential_type` 的
     * CHECK 约束目前只允许 {@code API_KEY}（{@code V14}），要存 git token 得先扩枚举与约束；
     * 而本项的真实需求是「让平台能连私有仓库」，不是「让 token 可在线轮换」。
     * 环境变量引用已能满足，且与既有 {@code PlatformProviderConfigServiceImpl} 的
     * {@code secretRef} 范式一致——<b>密钥绝不进 {@code application.yml}</b>。
     * 将来需要在线轮换时，扩展点是 {@code CredentialType} 加枚举值 + 本类的 {@code secretRef}
     * 改成查库，而不是改这个配置结构。</p>
     *
     * <p><b>空表 = 匿名访问</b>（不是全拒）：公开仓库照常可用，私有仓库由远端返回
     * {@code Authentication is required}。这与 {@link #allowedRepositories} 的「空表全拒」
     * 不同，因为那是<b>授权</b>判据（放开即越权），这只是<b>认证</b>素材（缺了会失败但不会误放行）。</p>
     */
    private List<Credential> credentials = new ArrayList<>();

    /** 任务级交付锁租约参数（B4-2 / B-3）；默认值写在代码里，不落 yml。 */
    private Lock lock = new Lock();

    /**
     * 交付锁租约配置。
     *
     * <p>默认：TTL 900s（覆盖验收 300s + 合并/发布余量）、抢锁轮询 500ms、
     * 抢锁总等待 900000ms（15min）。超时由调用方 fail-close（不发布）。</p>
     */
    @Data
    public static class Lock {

        /** 租约有效期（秒）。 */
        private long ttlSeconds = 900;

        /** 被占用时的轮询间隔（毫秒）。 */
        private long pollIntervalMs = 500;

        /** 单次 `withTaskLock` 最长等待（毫秒）；超时抛 TASK_LOCK_TIMEOUT。 */
        private long acquireTimeoutMs = 900_000;
    }

    /**
     * 单条远端凭证。
     *
     * @see #credentials
     */
    @Data
    public static class Credential {

        /**
         * 该凭证适用的仓库地址前缀（{@code /} 结尾）或精确地址。
         *
         * <p>匹配口径与 {@link #isAllowed(String)} <b>同源</b>（同一个 {@code normalize} + 同一条
         * 「前缀 or 精确」规则）：两处若用不同规则，会出现「白名单放行了、却找不到对应凭证」，
         * 症状是公开仓库正常、私有仓库报认证失败——排查时会先怀疑 token 本身。</p>
         */
        private String urlPrefix;

        /**
         * 密钥所在的环境变量名（<b>不是密钥本身</b>）。
         *
         * <p>变量值两种写法：纯 token，或 {@code username:token}（含冒号时后者优先，
         * {@link #username} 被忽略）。后者用于「账号不能猜」的托管（如 Gitee 需真实用户名）。</p>
         */
        private String secretRef;

        /**
         * HTTP Basic 的用户名（非机密，可写在 yml）。
         *
         * <p>默认 {@code oauth2}：GitHub / GitLab 的个人访问令牌都接受这个占位用户名；
         * Gitee 需真实用户名，故须显式配——<b>不按 host 猜</b>，猜错的症状是
         * 「token 明明有效却认证失败」，而错误信息里不会提到用户名。</p>
         */
        private String username = "oauth2";
    }

    /**
     * 该仓库地址是否被允许代 clone。
     *
     * <p><b>注意 {@code enabled=false} 时不看白名单</b>：本方法只回答「地址在白名单内吗」，
     * 「功能开没开」是另一个判断——两者分开，调用方才能给出不同的拒绝原因
     * （「功能未启用」vs「该仓库不在白名单」），排障时这两句话的下一步动作完全不同。</p>
     *
     * @param repoUrl 待判定地址；null / 空白 ⇒ false
     * @return 是否命中白名单；白名单为空恒 false（fail-close）
     */
    public boolean isAllowed(String repoUrl) {
        if (allowedRepositories == null || allowedRepositories.isEmpty()) {
            return false;
        }
        for (String entry : allowedRepositories) {
            if (entryMatches(repoUrl, entry)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 单条白名单条目是否命中仓库地址（<b>规则唯一实现</b>）。
     *
     * <p>yml 白名单与系统设置页白名单（{@code sys_config}）共用这一条判据：两处各写一套
     * 会出现「设置页放行了、yml 不认」或反过来的分叉，且这类分叉只在特定条目形态
     * （前缀 vs 精确）下暴露。</p>
     */
    public static boolean entryMatches(String repoUrl, String entry) {
        if (repoUrl == null || entry == null || entry.isBlank()) {
            return false;
        }
        String candidate = normalize(repoUrl);
        String normalized = normalize(entry);
        if (candidate.isEmpty() || normalized.isEmpty()) {
            return false;
        }
        // 「是否前缀条目」这个信息在 normalize 里被吃掉了，故从原串取
        return matches(candidate, normalized, entry.trim().endsWith("/"));
    }

    /**
     * 找出适用于该仓库地址的凭证（`GT-7`）。
     *
     * <p><b>匹配规则与 {@link #isAllowed} 逐字同源</b>（同一个 {@link #normalize}、同一个
     * {@link #matches}）：两处若各写一套，会出现「白名单放行了却找不到凭证」——公开仓库照常，
     * 私有仓库报认证失败，而排障时会先怀疑 token 本身（错的方向）。</p>
     *
     * <p><b>多条命中时取最长前缀</b>：配置了组织级 {@code https://gitee.com/acme/} 与
     * 仓库级 {@code https://gitee.com/acme/secret-repo} 两条时，后者更具体，应胜出。
     * 取「先配的」会让结果依赖 yml 里的书写顺序——同一个配置换个顺序行为就变，这类不确定
     * 在排障时几乎无法复现。</p>
     *
     * @param repoUrl 仓库地址
     * @return 命中的凭证；没配 / 都不命中 ⇒ {@code null}（调用方按匿名访问处理）
     */
    public Credential findCredential(String repoUrl) {
        String candidate = normalize(repoUrl);
        if (candidate.isEmpty() || credentials == null || credentials.isEmpty()) {
            return null;
        }
        Credential best = null;
        int bestLength = -1;
        for (Credential credential : credentials) {
            if (credential == null || credential.getUrlPrefix() == null
                    || credential.getUrlPrefix().isBlank()) {
                continue;
            }
            String normalized = normalize(credential.getUrlPrefix());
            if (normalized.isEmpty()) {
                continue;
            }
            boolean prefixEntry = credential.getUrlPrefix().trim().endsWith("/");
            if (!matches(candidate, normalized, prefixEntry)) {
                continue;
            }
            // 最长前缀胜出：精确命中的 normalized 长度即 candidate 长度，恒不短于前缀条目
            if (normalized.length() > bestLength) {
                best = credential;
                bestLength = normalized.length();
            }
        }
        return best;
    }

    /** 白名单与凭证共用的单条匹配判据（<b>唯一实现</b>，改规则只改这里）。 */
    private static boolean matches(String candidate, String normalizedEntry, boolean prefixEntry) {
        return prefixEntry
                ? candidate.equals(normalizedEntry) || candidate.startsWith(normalizedEntry + "/")
                : candidate.equals(normalizedEntry);
    }

    /**
     * URL 规范化：去首尾空白 → 去末尾 {@code /} → 去末尾 {@code .git} → 再去末尾 {@code /} →
     * <b>host 段转小写</b>。
     *
     * <p><b>只转 host、path 保持原样</b>：host 大小写不敏感是 URL 规范的明文规定；path 是否敏感
     * 由服务端决定（Gitee 实际不敏感，别的托管可能敏感），<b>不在这里替它下结论</b>——
     * 猜错的后果是放行一个不该放行的仓库（安全边界失效）或拒绝一个本该放行的（功能不可用），
     * 两种都比「要求用户按服务端的真实大小写填」更糟。</p>
     *
     * <p>去 {@code .git} 是必要的：同一个人写 {@code .../helloai} 和 {@code .../helloai.git}
     * 指同一个仓库，不去就会得到「白名单配了却不生效」的诡异体验。</p>
     */
    static String normalize(String url) {
        if (url == null) {
            return "";
        }
        String s = stripTrailingSlashes(url.trim());
        if (s.toLowerCase(Locale.ROOT).endsWith(".git")) {
            s = stripTrailingSlashes(s.substring(0, s.length() - 4));
        }
        int schemeEnd = s.indexOf("://");
        if (schemeEnd < 0) {
            return s;
        }
        int hostStart = schemeEnd + 3;
        int pathStart = s.indexOf('/', hostStart);
        int hostEnd = pathStart < 0 ? s.length() : pathStart;
        // scheme 与 host 都转小写：两者按 URL 规范都不区分大小写（path 不转，见方法注释）
        return s.substring(0, schemeEnd).toLowerCase(Locale.ROOT)
                + "://"
                + s.substring(hostStart, hostEnd).toLowerCase(Locale.ROOT)
                + s.substring(hostEnd);
    }

    private static String stripTrailingSlashes(String value) {
        String s = value;
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
