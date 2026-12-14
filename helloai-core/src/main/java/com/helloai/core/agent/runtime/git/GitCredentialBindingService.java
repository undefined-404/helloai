package com.helloai.core.agent.runtime.git;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.helloai.common.base.BizException;
import com.helloai.common.crypto.CredentialCryptoService;
import com.helloai.core.agent.mapper.GitCredentialBindingMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.Objects;

/**
 * 用户自带 Git 凭证的绑定与解析（`G-060`）。
 *
 * <p><b>解析优先级</b>：会话绑定 → 用户默认 → {@code null}（由调用方回落平台设置页 / 环境变量）。
 * 绑定按 {@code repo_url} 精确匹配：换仓库不复用旧 token（跨仓泄露防护）。
 *
 * <p><b>密文边界</b>：本服务只做 AES 加解密；明文仅在 {@link Bound} 里短暂存在，
 * 由调用方（预检 / 签发）直接使用，不得落日志、不得进消息正文或 LLM prompt。</p>
 */
@Slf4j
@Service
public class GitCredentialBindingService {

    private final GitCredentialBindingMapper mapper;
    private final CredentialCryptoService cryptoService;

    public GitCredentialBindingService(GitCredentialBindingMapper mapper,
                                       CredentialCryptoService cryptoService) {
        this.mapper = mapper;
        this.cryptoService = cryptoService;
    }

    /**
     * 绑定到会话（覆盖同一 owner + 会话 + 仓库的旧绑定）。
     *
     * @param saveAsUserDefault 同时写一份用户默认凭据（按 owner + repo 复用）
     */
    public Bound bindConversation(Long conversationId, Long ownerId, String repoUrl,
                                  String username, String token, boolean saveAsUserDefault) {
        String url = requireRepoUrl(repoUrl);
        String user = username == null ? null : username.trim();
        String secret = token == null ? "" : token.trim();
        if (secret.isEmpty()) {
            throw new BizException("Git token 不能为空");
        }
        upsert(ownerId, GitCredentialBinding.SCOPE_CONVERSATION, conversationId, url, user, secret);
        if (saveAsUserDefault) {
            upsert(ownerId, GitCredentialBinding.SCOPE_USER, 0L, url, user, secret);
        }
        log.info("会话级 Git 凭证已绑定: conversationId={}, ownerId={}, host={}, savedAsDefault={}",
                conversationId, ownerId, hostOf(url), saveAsUserDefault);
        return new Bound(user, secret, "conversation");
    }

    /**
     * 解析可用凭据：会话绑定 → 用户默认。
     *
     * @return 未命中返回 {@code null}（调用方回落到平台设置页 / 环境变量 / 匿名）
     */
    public Bound resolve(Long conversationId, Long ownerId, String repoUrl) {
        String url = normalize(repoUrl);
        if (url == null) {
            return null;
        }
        if (conversationId != null) {
            GitCredentialBinding bound = find(GitCredentialBinding.SCOPE_CONVERSATION, conversationId, url);
            if (bound != null) {
                return toBound(bound, "conversation");
            }
        }
        if (ownerId != null) {
            GitCredentialBinding bound = find(GitCredentialBinding.SCOPE_USER, 0L, url);
            if (bound != null && Objects.equals(bound.getOwnerId(), ownerId)) {
                return toBound(bound, "user");
            }
        }
        return null;
    }

    /**
     * 把「用户默认」凭据物化成本会话绑定（`G-059` 确认 YES 时调用）。
     *
     * <p>为什么必须物化：平台 clone / 建分支只按**会话绑定**解析（不携带 owner），
     * 若只存在于 USER 默认，会判「未绑定」而拒绝；确认时复制一份密文到会话作用域，
     * 之后整条 git 链都能解析到。</p>
     *
     * @return true = 物化成功（或已有会话绑定）；false = 没有可继承的用户默认
     */
    public boolean ensureConversationBinding(Long conversationId, Long ownerId, String repoUrl) {
        String url = normalize(repoUrl);
        if (conversationId == null || ownerId == null || url == null) {
            return false;
        }
        if (find(GitCredentialBinding.SCOPE_CONVERSATION, conversationId, url) != null) {
            return true;
        }
        GitCredentialBinding userDefault = find(GitCredentialBinding.SCOPE_USER, 0L, url);
        if (userDefault == null || !Objects.equals(userDefault.getOwnerId(), ownerId)) {
            return false;
        }
        GitCredentialBinding row = new GitCredentialBinding();
        row.setOwnerId(ownerId);
        row.setScope(GitCredentialBinding.SCOPE_CONVERSATION);
        row.setRefId(conversationId);
        row.setRepoUrl(url);
        row.setHost(userDefault.getHost());
        row.setUsername(userDefault.getUsername());
        row.setEncryptedToken(userDefault.getEncryptedToken());
        mapper.insert(row);
        log.info("已从用户默认凭据物化会话绑定: conversationId={}, host={}", conversationId, userDefault.getHost());
        return true;
    }

    /** 会话是否已为该仓库绑定凭据（预检据此放行非平台白名单仓库）。 */
    public boolean isBoundToConversation(Long conversationId, String repoUrl) {
        String url = normalize(repoUrl);
        return conversationId != null && url != null
                && find(GitCredentialBinding.SCOPE_CONVERSATION, conversationId, url) != null;
    }

    /**
     * 取命中的绑定行 id（`GT-14`：`project.credential_binding_id` 的唯一来源）。
     *
     * <p>优先级与 {@link #resolve} 一致：会话绑定 → 用户默认；但只返回 id，不解密明文。
     * 未命中返回 {@code null}——调用方据此 fail-close（项目级工作区不建半套 project）。</p>
     *
     * @param repoUrl 原始写法（trim 后精确匹配绑定表；绑定表不做归一化，调用方可再传归一化结果重试）
     */
    public Long findBindingId(Long conversationId, Long ownerId, String repoUrl) {
        String url = normalize(repoUrl);
        if (url == null) {
            return null;
        }
        GitCredentialBinding bound = conversationId == null ? null
                : find(GitCredentialBinding.SCOPE_CONVERSATION, conversationId, url);
        if (bound != null) {
            return bound.getId();
        }
        GitCredentialBinding userDefault = find(GitCredentialBinding.SCOPE_USER, 0L, url);
        if (userDefault != null && ownerId != null && Objects.equals(userDefault.getOwnerId(), ownerId)) {
            return userDefault.getId();
        }
        return null;
    }

    /** 解除会话绑定（不动用户默认）。 */
    public void unbindConversation(Long conversationId, String repoUrl) {
        String url = normalize(repoUrl);
        if (conversationId == null || url == null) {
            return;
        }
        mapper.delete(new LambdaQueryWrapper<GitCredentialBinding>()
                .eq(GitCredentialBinding::getScope, GitCredentialBinding.SCOPE_CONVERSATION)
                .eq(GitCredentialBinding::getRefId, conversationId)
                .eq(GitCredentialBinding::getRepoUrl, url));
        log.info("会话级 Git 凭证已解绑: conversationId={}, host={}", conversationId, hostOf(url));
    }

    private void upsert(Long ownerId, String scope, Long refId, String repoUrl,
                        String username, String plainToken) {
        GitCredentialBinding existing = mapper.selectOne(new LambdaQueryWrapper<GitCredentialBinding>()
                .eq(GitCredentialBinding::getOwnerId, ownerId)
                .eq(GitCredentialBinding::getScope, scope)
                .eq(GitCredentialBinding::getRefId, refId)
                .eq(GitCredentialBinding::getRepoUrl, repoUrl)
                .last("LIMIT 1"));
        String encrypted = "enc:" + cryptoService.encryptToBase64(plainToken);
        if (existing == null) {
            GitCredentialBinding row = new GitCredentialBinding();
            row.setOwnerId(ownerId);
            row.setScope(scope);
            row.setRefId(refId);
            row.setRepoUrl(repoUrl);
            row.setHost(hostOf(repoUrl));
            row.setUsername(username);
            row.setEncryptedToken(encrypted);
            mapper.insert(row);
        } else {
            existing.setHost(hostOf(repoUrl));
            existing.setUsername(username);
            existing.setEncryptedToken(encrypted);
            mapper.updateById(existing);
        }
    }

    private GitCredentialBinding find(String scope, Long refId, String repoUrl) {
        return mapper.selectOne(new LambdaQueryWrapper<GitCredentialBinding>()
                .eq(GitCredentialBinding::getScope, scope)
                .eq(GitCredentialBinding::getRefId, refId)
                .eq(GitCredentialBinding::getRepoUrl, repoUrl)
                .eq(GitCredentialBinding::getDeleted, 0)
                .last("LIMIT 1"));
    }

    private Bound toBound(GitCredentialBinding row, String authMode) {
        try {
            String token = cryptoService.decryptFromBase64(stripPrefix(row.getEncryptedToken()));
            return new Bound(row.getUsername(), token, authMode);
        } catch (Exception e) {
            log.warn("会话级 Git 凭证解密失败（按未绑定处理）: bindingId={}, err={}",
                    row.getId(), e.getMessage());
            return null;
        }
    }

    private static String stripPrefix(String value) {
        return value != null && value.startsWith("enc:") ? value.substring(4) : value;
    }

    private static String requireRepoUrl(String repoUrl) {
        String url = normalize(repoUrl);
        if (url == null) {
            throw new BizException("仓库地址不能为空");
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new BizException("仓库地址不合法: " + repoUrl);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new BizException("仅支持 https 仓库地址（凭证明文不得走 http）");
        }
        if (uri.getUserInfo() != null) {
            throw new BizException("仓库地址不得内嵌凭据（token 请填到独立输入框）");
        }
        return url;
    }

    private static String normalize(String repoUrl) {
        if (repoUrl == null || repoUrl.isBlank()) {
            return null;
        }
        return repoUrl.trim();
    }

    private static String hostOf(String repoUrl) {
        try {
            return URI.create(repoUrl).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 解析出的明文凭据（不落日志、不进消息）。
     *
     * @param authMode `conversation` / `user`
     */
    public record Bound(String username, String token, String authMode) {
    }
}