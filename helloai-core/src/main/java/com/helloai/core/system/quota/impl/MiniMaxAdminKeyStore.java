package com.helloai.core.system.quota.impl;

import com.helloai.common.crypto.CredentialCryptoService;
import com.helloai.core.shared.util.SecretMask;
import com.helloai.core.system.service.SysConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * MiniMax <b>Admin API Key</b> 存储（仅用于额度查询，不参与模型推理）。
 *
 * <p>MiniMax 的按量付费余额只能通过 Admin API {@code GET https://api.minimax.cn/v1/admin/balance}
 * 查询，鉴权用 <b>Admin API Key</b>（{@code MINIMAX_ADMIN_API_KEY}），与推理用的普通 API Key
 * 是两把不同的 Key，不能混用。此前额度模块用的 {@code /v1/token_plan/remains} 返回的是
 * Token Plan / M Plan 的窗口剩余百分比（5 小时 / 周），对按量付费 API Key 没有意义。</p>
 *
 * <p>存储：{@code sys_config["quota.minimax.admin-api-key"]}（{@code enc:}{AES-GCM-Base64} 加密，
 * 仿博查搜索 Key 的做法），blank 视为清除；未见配置时回落环境变量
 * {@code MINIMAX_ADMIN_API_KEY}（部署级兜底）。系统设置页已移除独立配置区，
 * 仅保留状态/保存后端口供兼容。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MiniMaxAdminKeyStore {

    /** sys_config 键名（系统设置 → 额度监控 写入）。 */
    public static final String CONFIG_KEY = "quota.minimax.admin-api-key";

    /** 部署级环境变量名（与 MiniMax Admin API 文档一致）。 */
    static final String ENV_NAME = "MINIMAX_ADMIN_API_KEY";

    private static final String ENCRYPTED_PREFIX = "enc:";

    private final SysConfigService sysConfigService;
    private final CredentialCryptoService credentialCryptoService;

    /** 解析 Admin API Key 明文；未配置返回空。 */
    public Optional<String> resolve() {
        String stored = sysConfigService.getValue(CONFIG_KEY);
        if (stored != null && !stored.isBlank()) {
            if (stored.startsWith(ENCRYPTED_PREFIX)) {
                try {
                    String plain = credentialCryptoService.decryptFromBase64(
                            stored.substring(ENCRYPTED_PREFIX.length()));
                    return (plain == null || plain.isBlank()) ? Optional.empty() : Optional.of(plain);
                } catch (Exception e) {
                    log.warn("MiniMax Admin API Key 解密失败，回退环境变量: {}", e.getMessage());
                }
            } else {
                return Optional.of(stored);
            }
        }
        String env = System.getenv(ENV_NAME);
        return (env == null || env.isBlank()) ? Optional.empty() : Optional.of(env);
    }

    /** 保存 Admin API Key：加密写 sys_config；blank 视为清除。 */
    public void save(String plainKey) {
        if (plainKey == null || plainKey.isBlank()) {
            sysConfigService.setValue(CONFIG_KEY, "");
            log.info("MiniMax Admin API Key 已清除（系统设置页）");
            return;
        }
        sysConfigService.setValue(CONFIG_KEY,
                ENCRYPTED_PREFIX + credentialCryptoService.encryptToBase64(plainKey.trim()));
        log.info("MiniMax Admin API Key 已更新（系统设置页，加密存储）");
    }

    /** 是否已配置（设置页状态展示用，不返回明文）。 */
    public boolean isConfigured() {
        return resolve().isPresent();
    }

    /** 脱敏回显（前 4 + … + 后 4）；未配置返回 null。 */
    public String masked() {
        return resolve().map(SecretMask::mask).orElse(null);
    }
}
