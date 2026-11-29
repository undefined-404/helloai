package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.crypto.CredentialCryptoService;
import com.helloai.core.shared.util.SecretMask;
import com.helloai.core.system.service.SysConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * Git 仓库白名单与平台凭证的系统设置页存储（{@code sys_config} + AES-GCM）。
 *
 * <p><b>为什么不再写 application-local.yml</b>：具体仓库地址与远端令牌是「本机/本环境的事实」，
 * 写进随 git 提交的 profile 会把私仓地址固化成产品默认值，且令牌一旦以任何形态进配置就会被
 * 复制到 fork / 日志 / 打包产物里。仓库地址与用户名不是机密但属于环境事实，令牌是机密，
 * 两者都改由系统设置页写入：令牌以 {@code enc:} 前缀 AES 加密后落 {@code sys_config}，
 * 解密只用本地启动参数 {@code HELLOAI_CREDENTIAL_AES_KEY_BASE64} 一个来源。</p>
 *
 * <p><b>优先级</b>：设置页（DB）非空 ⇒ 只认 DB；DB 为空 ⇒ 回落 {@link GitProperties}（yml）。
 * 白名单「非空优先」而不是「两处并集」：两处并集会出现「我以为删掉了某仓库、它却还被 yml 放行」
 * 的隐性授权，安全边界上不可接受。</p>
 *
 * <p><b>凭证只发给白名单内且 host 匹配的仓库</b>：白名单是授权判据，凭证是认证素材，
 * 两者分离；但若把 Gitee 令牌发给白名单里另一个 host 的仓库，等于跨站泄露凭据，
 * 故 {@code git.credential.host} 非空时必须 host 一致。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GitRepoConfigStore {

    /** 白名单：逗号 / 分号 / 换行分隔；空串 = 回落到 yml，两处都空 = 全拒。 */
    public static final String KEY_ALLOWED_REPOSITORIES = "git.allowed.repositories";

    /** HTTP Basic 用户名（非机密）：Gitee 必须填真实用户名，GitHub/GitLab 可留空走 oauth2。 */
    public static final String KEY_USERNAME = "git.credential.username";

    /** 远端令牌：{@code enc:} + AES-GCM Base64；空串 = 清除（回落 yml / 匿名）。 */
    public static final String KEY_TOKEN = "git.credential.token";

    /** 令牌适用的 host（如 {@code gitee.com}）；空 = 不限制 host（仅对白名单内仓库生效）。 */
    public static final String KEY_HOST = "git.credential.host";

    private static final String ENCRYPTED_PREFIX = "enc:";

    private static final String DEFAULT_USERNAME = "oauth2";

    private final SysConfigService sysConfigService;
    private final CredentialCryptoService credentialCryptoService;
    private final GitProperties gitProperties;

    /**
     * 仓库是否允许代 clone / 发布。
     *
     * <p>设置页白名单非空时只认设置页；否则回落 yml。两处都空 ⇒ {@code false}（fail-close），
     * 与 {@link GitProperties#isAllowed(String)} 的既有口径一致。</p>
     */
    public boolean isAllowed(String repoUrl) {
        List<String> entries = allowedRepositories();
        if (!entries.isEmpty()) {
            for (String entry : entries) {
                if (GitProperties.entryMatches(repoUrl, entry)) {
                    return true;
                }
            }
            return false;
        }
        return gitProperties.isAllowed(repoUrl);
    }

    /**
     * 平台级凭证：仅对白名单内、host 匹配的仓库返回；未配置 / 未命中返回 {@code null}（匿名）。
     */
    public Credential resolveCredential(String repoUrl) {
        if (!isAllowed(repoUrl)) {
            return null;
        }
        String configuredHost = host();
        if (configuredHost != null && !hostMatches(repoUrl, configuredHost)) {
            return null;
        }
        String token = resolveToken();
        if (token == null || token.isBlank()) {
            return null;
        }
        String password = passwordOf(token);
        if (password.isBlank()) {
            log.warn("Git 凭证的密码段为空，按匿名访问: host={}", configuredHost);
            return null;
        }
        return new Credential(usernameOf(token), password);
    }

    /** 设置页是否已配置令牌（不返回明文）。 */
    public boolean isConfigured() {
        String token = resolveToken();
        return token != null && !token.isBlank();
    }

    /** 脱敏回显（设置页只读）。未配置返回 {@code null}，由调用方渲染「未配置」。 */
    public String maskedToken() {
        String token = resolveToken();
        return token == null || token.isBlank() ? null : SecretMask.mask(token);
    }

    public String username() {
        return trimToNull(sysConfigService.getValue(KEY_USERNAME));
    }

    public String host() {
        return trimToNull(sysConfigService.getValue(KEY_HOST));
    }

    /** 设置页白名单（已拆分；空表 = 未配置，调用方据此决定是否回落 yml）。 */
    public List<String> allowedRepositories() {
        return parseEntries(sysConfigService.getValue(KEY_ALLOWED_REPOSITORIES));
    }

    /**
     * 保存凭证明细。{@code plainToken} 为空白 ⇒ 清除令牌（用户名 / host 只在非 {@code null} 时更新，
     * 避免「只换 token」时把用户名清空）。
     */
    public void saveCredential(String plainToken, String username, String host) {
        String encrypted = plainToken == null || plainToken.isBlank()
                ? ""
                : ENCRYPTED_PREFIX + credentialCryptoService.encryptToBase64(plainToken.trim());
        sysConfigService.setValue(KEY_TOKEN, encrypted);
        if (username != null) {
            sysConfigService.setValue(KEY_USERNAME, username.trim());
        }
        if (host != null) {
            sysConfigService.setValue(KEY_HOST, host.trim());
        }
        log.info("Git 平台凭证已更新（系统设置页，token 加密存储）: configured={}, host={}",
                !encrypted.isEmpty(), host);
    }

    /** 保存白名单原文（逗号 / 分号 / 换行分隔）。空串 = 清除设置页白名单，回落 yml。 */
    public void saveAllowedRepositories(String raw) {
        sysConfigService.setValue(KEY_ALLOWED_REPOSITORIES, raw == null ? "" : raw.trim());
        log.info("Git 仓库白名单已更新（系统设置页）");
    }

    private String resolveToken() {
        String stored = sysConfigService.getValue(KEY_TOKEN);
        if (stored == null || stored.isBlank()) {
            return null;
        }
        if (stored.startsWith(ENCRYPTED_PREFIX)) {
            try {
                return credentialCryptoService.decryptFromBase64(stored.substring(ENCRYPTED_PREFIX.length()));
            } catch (Exception e) {
                // 解密失败多半是 AES 密钥切换（local ↔ dev）；按未配置处理，由匿名访问的报错暴露
                log.warn("Git 凭证解密失败（AES 密钥与写入时不匹配？），按未配置处理: err={}", e.getMessage());
                return null;
            }
        }
        return stored;
    }

    /** 令牌值支持 {@code username:token} 形态；含冒号时用户名从令牌里取，覆盖配置项。 */
    private String usernameOf(String token) {
        int colon = token.indexOf(':');
        if (colon > 0) {
            return token.substring(0, colon);
        }
        String configured = username();
        return configured != null ? configured : DEFAULT_USERNAME;
    }

    private static String passwordOf(String token) {
        int colon = token.indexOf(':');
        return colon > 0 ? token.substring(colon + 1) : token;
    }

    private static boolean hostMatches(String repoUrl, String host) {
        try {
            String actual = URI.create(repoUrl).getHost();
            return actual != null && actual.equalsIgnoreCase(host);
        } catch (Exception e) {
            return false;
        }
    }

    private static List<String> parseEntries(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> entries = new ArrayList<>();
        for (String part : raw.split("[\\s,;]+")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                entries.add(trimmed);
            }
        }
        return entries;
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** 解析后的平台凭证（不含任何可进日志的掩码逻辑；调用方负责日志脱敏）。 */
    public record Credential(String username, String token) {
    }
}