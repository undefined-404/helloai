package com.helloai.core.system.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.CredentialAuditAction;
import com.helloai.common.constant.CredentialOwnerType;
import com.helloai.common.constant.CredentialStatus;
import com.helloai.common.constant.CredentialType;
import com.helloai.common.crypto.CredentialCryptoService;
import com.helloai.core.system.entity.CredentialAuditLog;
import com.helloai.core.system.entity.CredentialVault;
import com.helloai.core.system.port.CredentialSecret;
import com.helloai.core.system.port.PlatformApiKeyChange;
import com.helloai.core.system.port.PlatformApiKeyView;
import com.helloai.core.system.mapper.CredentialVaultMapper;
import com.helloai.core.system.service.CredentialAuditService;
import com.helloai.core.system.service.CredentialVaultService;
import com.helloai.core.shared.util.SecretMask;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 凭证保险库服务实现。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CredentialVaultServiceImpl extends ServiceImpl<CredentialVaultMapper, CredentialVault> implements CredentialVaultService {

    private final CredentialAuditService credentialAuditService;
    private final CredentialCryptoService credentialCryptoService;

    /** 平台级凭证的固定 {@code owner_id} 占位值（见 {@code CredentialOwnerType#PLATFORM}）。 */
    private static final Long PLATFORM_OWNER_ID = 0L;

    /**
     * 查询 Agent 的当前启用 API Key 凭证。
     */
    @Override
    public CredentialVault getActiveAgentApiKey(Long agentId, String provider) {
        return getActiveApiKey(CredentialOwnerType.AGENT, agentId, provider);
    }

    /**
     * 查询平台级（PLATFORM/ownerId=0）的当前启用 API Key 凭证。
     *
     * <p>平台级凭证按 provider 唯一（owner_type=PLATFORM、owner_id=0），
     * 由 {@code PlatformProviderConfigService} 读取，替代 yml 启动期一次性绑定。</p>
     */
    @Override
    public CredentialVault getActivePlatformApiKey(String provider) {
        return getActiveApiKey(CredentialOwnerType.PLATFORM, 0L, provider);
    }

    // ── 只读快照变体（RM5 批 3）：语义与 getActive* 逐字一致，仅投影解密所需字段 ──

    @Override
    public CredentialSecret getActiveAgentApiKeySecret(Long agentId, String provider) {
        return toSecret(getActiveAgentApiKey(agentId, provider));
    }

    @Override
    public CredentialSecret getActivePlatformApiKeySecret(String provider) {
        return toSecret(getActivePlatformApiKey(provider));
    }

    /** 凭证实体 → 解密素材快照（null 透传，最小投影）。 */
    private static CredentialSecret toSecret(CredentialVault vault) {
        return vault == null ? null : new CredentialSecret(vault.getEncryptedValue(), vault.getSecretRef());
    }

    private CredentialVault getActiveApiKey(CredentialOwnerType ownerType, Long ownerId, String provider) {
        // 显式 baseMapper + LambdaQueryWrapper：规避 lambdaQuery() chain 在隔离测试环境下
        // 的 MybatisMapperProxy 解析限制（MP 3.5.9）
        return baseMapper.selectOne(new LambdaQueryWrapper<CredentialVault>()
                .eq(CredentialVault::getOwnerType, ownerType)
                .eq(CredentialVault::getOwnerId, ownerId)
                .eq(provider != null && !provider.isBlank(), CredentialVault::getProvider, provider)
                .eq(CredentialVault::getCredentialType, CredentialType.API_KEY)
                .eq(CredentialVault::getStatus, CredentialStatus.ACTIVE)
                .orderByDesc(CredentialVault::getCreateTime)
                .last("LIMIT 1"));
    }

    /**
     * 查询平台级全部凭证记录（不含加密值明文），供管理端脱敏展示。
     */
    @Override
    public List<CredentialVault> listPlatformCredentials() {
        return lambdaQuery()
                .eq(CredentialVault::getOwnerType, CredentialOwnerType.PLATFORM)
                .eq(CredentialVault::getOwnerId, 0L)
                .list();
    }

    /**
     * 判断平台级是否已配置启用态凭证。
     */
    @Override
    public boolean hasActivePlatformCredential(String provider) {
        return getActivePlatformApiKey(provider) != null;
    }

    /**
     * 查询 Agent 的全部凭证记录（不含加密值明文）。
     *
     * <p>按 §6.3 分层红线从 CredentialController 收口。</p>
     */
    @Override
    public List<CredentialVault> listAgentCredentials(Long agentId) {
        return lambdaQuery()
                .eq(CredentialVault::getOwnerType, CredentialOwnerType.AGENT)
                .eq(CredentialVault::getOwnerId, agentId)
                .list();
    }

    /**
     * 判断 Agent 当前是否已绑定启用态托管凭证。
     */
    @Override
    public boolean hasActiveAgentCredential(Long agentId) {
        return lambdaQuery()
                .eq(CredentialVault::getOwnerType, CredentialOwnerType.AGENT)
                .eq(CredentialVault::getOwnerId, agentId)
                .eq(CredentialVault::getStatus, CredentialStatus.ACTIVE)
                .count() > 0;
    }

    /**
     * 以最小 upsert 方式保存 Agent 的 API Key 凭证。
     *
     * <p>先只支持单条启用态记录；后续多 Provider / 多版本轮换再继续扩展。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public CredentialVault saveAgentApiKeyCredential(Long agentId, String provider,
                                                     String encryptedValue, String secretRef,
                                                     OffsetDateTime expiresAt,
                                                     String remark, String fingerprint) {
        return saveApiKeyCredential(CredentialOwnerType.AGENT, agentId, provider,
                encryptedValue, secretRef, expiresAt, remark, fingerprint);
    }

    /**
     * 以最小 upsert 方式保存平台级 API Key 凭证（ownerId 固定占位 0）。
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public CredentialVault savePlatformApiKeyCredential(String provider,
                                                        String encryptedValue, String secretRef,
                                                        String remark, String fingerprint) {
        return saveApiKeyCredential(CredentialOwnerType.PLATFORM, 0L, provider,
                encryptedValue, secretRef, null, remark, fingerprint);
    }

    private CredentialVault saveApiKeyCredential(CredentialOwnerType ownerType, Long ownerId,
                                                 String provider,
                                                 String encryptedValue, String secretRef,
                                                 OffsetDateTime expiresAt,
                                                 String remark, String fingerprint) {
        lambdaUpdate()
                .eq(CredentialVault::getOwnerType, ownerType)
                .eq(CredentialVault::getOwnerId, ownerId)
                .eq(CredentialVault::getProvider, provider)
                .eq(CredentialVault::getCredentialType, CredentialType.API_KEY)
                .eq(CredentialVault::getStatus, CredentialStatus.ACTIVE)
                .set(CredentialVault::getStatus, CredentialStatus.DISABLED)
                .update();

        CredentialVault vault = new CredentialVault();
        vault.setOwnerType(ownerType);
        vault.setOwnerId(ownerId);
        vault.setProvider(provider);
        vault.setCredentialType(CredentialType.API_KEY);
        vault.setEncryptedValue(encryptedValue);
        vault.setSecretRef(secretRef);
        vault.setStatus(CredentialStatus.ACTIVE);
        vault.setExpireTime(expiresAt);
        vault.setRemark(remark);
        vault.setFingerprint(fingerprint);
        save(vault);
        // 绑定/保存动作审计（同事务，fail-close——审计失败整体回滚）
        recordAudit(vault, CredentialAuditAction.BIND, CredentialAuditAction.OPERATOR_ADMIN,
                "save/bind credential");
        return vault;
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public CredentialVault saveAgentApiKeyCredential(Long agentId, String provider,
                                                     String encryptedValue, String secretRef,
                                                     String remark, String fingerprint) {
        return saveAgentApiKeyCredential(agentId, provider, encryptedValue, secretRef, null,
                remark, fingerprint);
    }

    /**
     * 轮换 Agent 的 API Key 凭证：旧凭证 → EXPIRED，新凭证 → ACTIVE。
     *
     * <p>AgentHub 轮换语义：</p>
     * <ul>
     *   <li>旧 ACTIVE 凭证标为 {@code EXPIRED}（非 DISABLED），
     *       区分"人为停用"和"自动轮换"</li>
     *   <li>新建 ACTIVE 凭证，在 remark 中记录 rotated_from_id 审计链</li>
     *   <li>事务内保证一致性：旧凭证过期 + 新凭证创建原子完成</li>
     * </ul>
     *
     * @param agentId        Agent ID
     * @param provider       LLM Provider
     * @param encryptedValue 新凭证加密值
     * @param secretRef      新凭证 Secret 引用
     * @param remark         审计备注
     * @return 新创建的 ACTIVE 凭证
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public CredentialVault rotateAgentApiKey(Long agentId, String provider,
                                             String encryptedValue, String secretRef,
                                             String remark, String fingerprint) {
        return rotateApiKey(CredentialOwnerType.AGENT, agentId, provider,
                encryptedValue, secretRef, remark, fingerprint);
    }

    /**
     * 轮换平台级 API Key 凭证：**原地覆盖当前 ACTIVE 行**，ownerId 固定占位 0。
     *
     * <p>`G-064` 用户裁定：平台每个 provider 只保留一把 Key，轮换多少次都只更新同一行，
     * 不再产生 EXPIRED 历史行；无 ACTIVE 行（首次保存）时插入一行 ACTIVE。
     * 因此不存在「历史行挡路」的恢复互锁（`G-063`）。Agent 级轮换语义不受影响。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public CredentialVault rotatePlatformApiKey(String provider,
                                                String encryptedValue, String secretRef,
                                                String remark, String fingerprint) {
        CredentialVault active = getActiveApiKey(CredentialOwnerType.PLATFORM, PLATFORM_OWNER_ID, provider);
        String finalRemark = remark != null ? remark : "credential rotation";

        if (active == null) {
            CredentialVault created = new CredentialVault();
            created.setOwnerType(CredentialOwnerType.PLATFORM);
            created.setOwnerId(PLATFORM_OWNER_ID);
            created.setProvider(provider);
            created.setCredentialType(CredentialType.API_KEY);
            created.setEncryptedValue(encryptedValue);
            created.setSecretRef(secretRef);
            created.setStatus(CredentialStatus.ACTIVE);
            created.setRemark(finalRemark);
            created.setFingerprint(fingerprint);
            save(created);
            recordAudit(created, CredentialAuditAction.ROTATE, CredentialAuditAction.OPERATOR_ADMIN,
                    finalRemark);
            log.info("平台级 API Key 首次落库: provider={}, id={}, fingerprint={}",
                    provider, created.getId(), fingerprint);
            return created;
        }

        String previousFingerprint = active.getFingerprint();
        boolean ok = lambdaUpdate()
                .eq(CredentialVault::getId, active.getId())
                .eq(CredentialVault::getStatus, CredentialStatus.ACTIVE)
                .set(CredentialVault::getEncryptedValue, encryptedValue)
                .set(CredentialVault::getSecretRef, secretRef)
                .set(CredentialVault::getFingerprint, fingerprint)
                .set(CredentialVault::getRemark, finalRemark)
                .update();
        if (!ok) {
            throw new BizException("平台级 API Key 轮换冲突（CAS）: provider=" + provider);
        }
        active.setEncryptedValue(encryptedValue);
        active.setSecretRef(secretRef);
        active.setFingerprint(fingerprint);
        active.setRemark(finalRemark);
        recordAudit(active, CredentialAuditAction.ROTATE, CredentialAuditAction.OPERATOR_ADMIN,
                "in-place rotate (id=" + active.getId() + ", previousFingerprint=" + previousFingerprint + ")");
        log.info("平台级 API Key 已原地覆盖: provider={}, id={}, fingerprint={}",
                provider, active.getId(), fingerprint);
        return active;
    }

    private CredentialVault rotateApiKey(CredentialOwnerType ownerType, Long ownerId,
                                         String provider,
                                         String encryptedValue, String secretRef,
                                         String remark, String fingerprint) {
        CredentialVault oldVault = getActiveApiKey(ownerType, ownerId, provider);

        if (oldVault != null) {
            lambdaUpdate()
                    .eq(CredentialVault::getId, oldVault.getId())
                    .set(CredentialVault::getStatus, CredentialStatus.EXPIRED)
                    .set(CredentialVault::getRemark,
                            (oldVault.getRemark() != null ? oldVault.getRemark() + " | " : "")
                                    + "rotated at " + OffsetDateTime.now())
                    .update();
        }

        String finalRemark = remark != null ? remark : "credential rotation";
        if (oldVault != null) {
            finalRemark = finalRemark + " | rotated_from_id=" + oldVault.getId();
        }

        CredentialVault newVault = new CredentialVault();
        newVault.setOwnerType(ownerType);
        newVault.setOwnerId(ownerId);
        newVault.setProvider(provider);
        newVault.setCredentialType(CredentialType.API_KEY);
        newVault.setEncryptedValue(encryptedValue);
        newVault.setSecretRef(secretRef);
        newVault.setStatus(CredentialStatus.ACTIVE);
        newVault.setRemark(finalRemark);
        newVault.setFingerprint(fingerprint);
        save(newVault);
        // 轮换动作审计（同事务；detail 记录 rotated_from_id 审计链）
        recordAudit(newVault, CredentialAuditAction.ROTATE, CredentialAuditAction.OPERATOR_ADMIN,
                oldVault != null ? "rotated_from_id=" + oldVault.getId() : "first credential");
        return newVault;
    }

    // ── 平台级 Key：列表 / 删除（`G-064` 单行覆盖模型）─────────────────────

    /**
     * 列出某 provider 下平台级 API Key 条目快照（不含密文）。
     *
     * <p>`G-064` 后平台 Key 单行覆盖，正常只有一条 ACTIVE；仍按状态排序是为了让
     * 升级前的历史 EXPIRED 行排到末位（不做数据迁移，靠展示顺序弱化）。</p>
     */
    @Override
    public List<PlatformApiKeyView> listPlatformApiKeyViews(String provider) {
        if (provider == null || provider.isBlank()) {
            return List.of();
        }
        List<CredentialVault> rows = baseMapper.selectList(new LambdaQueryWrapper<CredentialVault>()
                .eq(CredentialVault::getOwnerType, CredentialOwnerType.PLATFORM)
                .eq(CredentialVault::getOwnerId, PLATFORM_OWNER_ID)
                .eq(CredentialVault::getProvider, provider)
                .eq(CredentialVault::getCredentialType, CredentialType.API_KEY));
        return rows.stream()
                .sorted(Comparator
                        .comparingInt((CredentialVault row) -> statusRank(row.getStatus()))
                        .thenComparing(CredentialVault::getCreateTime,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(CredentialVault::getId,
                                Comparator.nullsLast(Comparator.naturalOrder())))
                .map(this::toPlatformApiKeyView)
                .toList();
    }

    /**
     * 删除平台级 API Key（软删）。
     *
     * <p>`G-064` 单行模型：删除即清空该 provider 的唯一生效 Key，provider 回到「未配置」，
     * 可重新保存一把。备位顶替已随 `M-8` 主备退役，不再存在。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public PlatformApiKeyChange deletePlatformApiKeyCredential(Long credentialId, String provider,
                                                               String operator) {
        CredentialVault target = requirePlatformApiKeyCredential(credentialId, provider);
        CredentialStatus originalStatus = target.getStatus();
        // @TableLogic 软删：UPDATE credential_vault SET deleted = 1 WHERE id = ? AND deleted = 0
        removeById(credentialId);
        recordAudit(target, CredentialAuditAction.DELETE, normalizeOperator(operator),
                "soft delete (status at delete=" + originalStatus.name() + ", single-row model)");
        log.info("平台级 API Key 已删除: provider={}, id={}, wasActive={}",
                provider, credentialId, originalStatus == CredentialStatus.ACTIVE);
        return new PlatformApiKeyChange(credentialId, target.getFingerprint(),
                originalStatus == CredentialStatus.ACTIVE ? credentialId : null, null);
    }

    /**
     * 取平台级 API Key 凭证并校验归属 / provider（跨 provider 误操作是真实风险，故 fail-close）。
     *
     * <p>软删行读不到（{@code @TableLogic} 使 {@code getById} 自动带 {@code deleted = 0}）
     * ⇒ 已删除凭证自然被判为「不存在」。</p>
     */
    private CredentialVault requirePlatformApiKeyCredential(Long credentialId, String provider) {
        CredentialVault row = getById(credentialId);
        if (row == null) {
            throw new BizException("凭证不存在: id=" + credentialId);
        }
        if (row.getOwnerType() != CredentialOwnerType.PLATFORM
                || !PLATFORM_OWNER_ID.equals(row.getOwnerId())
                || row.getCredentialType() != CredentialType.API_KEY) {
            throw new BizException("仅支持平台级 API Key 凭证: id=" + credentialId);
        }
        if (provider == null || provider.isBlank() || !provider.equals(row.getProvider())) {
            throw new BizException("凭证与 Provider 不匹配，禁止跨 Provider 操作: id=" + credentialId
                    + ", 期望=" + provider + ", 实际=" + row.getProvider());
        }
        return row;
    }

    /** 列表排序档位：启用位在前，其次历史备位，再次轮换淘汰的历史行（未知状态排最后）。 */
    private static int statusRank(CredentialStatus status) {
        if (status == CredentialStatus.ACTIVE) {
            return 0;
        }
        if (status == CredentialStatus.DISABLED) {
            return 1;
        }
        if (status == CredentialStatus.EXPIRED) {
            return 2;
        }
        return 3;
    }

    private PlatformApiKeyView toPlatformApiKeyView(CredentialVault row) {
        return new PlatformApiKeyView(row.getId(), row.getStatus(), row.getFingerprint(),
                maskOrNull(row), row.getCreateTime(), row.getRemark());
    }

    /**
     * 行内脱敏（best-effort）：密文不可解 / 无密文（{@code secretRef} 型）⇒ {@code null}，不阻断列表。
     *
     * <p>单行失败只 WARN：列表的可用性不应被
     * 某一行密钥的历史遗留问题拖垮（例如轮换过 AES 主密钥后的旧行）。</p>
     */
    private String maskOrNull(CredentialVault row) {
        String cipher = row.getEncryptedValue();
        if (cipher == null || cipher.isBlank()) {
            return null;
        }
        try {
            return SecretMask.mask(credentialCryptoService.decryptFromBase64(cipher));
        } catch (RuntimeException e) {
            log.warn("平台级 Key 行内脱敏失败（跳过该行脱敏值，不阻断列表）: id={}, reason={}",
                    row.getId(), e.getMessage());
            return null;
        }
    }

    private static String normalizeOperator(String operator) {
        return operator != null && !operator.isBlank() ? operator : CredentialAuditAction.OPERATOR_ADMIN;
    }

    /**
     * 人工停用凭证（N-004 收口）。
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public CredentialVault revokeCredential(Long id, String operator) {
        CredentialVault vault = getById(id);
        if (vault == null) {
            throw new BizException("凭证不存在，禁止停用: id=" + id);
        }
        if (vault.getStatus() == CredentialStatus.EXPIRED) {
            throw new BizException("EXPIRED 凭证为轮换淘汰终态，不可逆，禁止停用: id=" + id);
        }
        // `G-064` 平台级 Key 已收敛为单行覆盖：停用 / 顶替语义退役，
        // 旧通用端点 POST /api/credentials/revoke/{id} 也不得绕过（规则须全路径强制）
        if (vault.getOwnerType() == CredentialOwnerType.PLATFORM
                && vault.getCredentialType() == CredentialType.API_KEY) {
            throw new BizException("平台级 API Key 为单行覆盖模型，不支持停用；"
                    + "请改用删除（清空当前 Key）或直接保存新 Key 覆盖: id=" + id);
        }
        boolean ok = lambdaUpdate()
                .eq(CredentialVault::getId, id)
                .in(CredentialVault::getStatus,
                        List.of(CredentialStatus.ACTIVE, CredentialStatus.DISABLED))
                .set(CredentialVault::getStatus, CredentialStatus.DISABLED)
                .update();
        if (!ok) {
            throw new BizException("凭证状态冲突，停用失败（CAS）: id=" + id);
        }
        recordAudit(vault, CredentialAuditAction.REVOKE,
                operator != null ? operator : CredentialAuditAction.OPERATOR_ADMIN,
                "manual revoke (status=" + vault.getStatus().name() + ")");
        vault.setStatus(CredentialStatus.DISABLED);
        return vault;
    }

    /**
     * 过期扫描：ACTIVE 且 expire_time < now 的凭证批量置为 EXPIRED。
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public int expireOverdue(int batchLimit) {
        if (batchLimit <= 0) {
            return 0;
        }
        List<CredentialVault> overdue = baseMapper.selectList(new LambdaQueryWrapper<CredentialVault>()
                .eq(CredentialVault::getStatus, CredentialStatus.ACTIVE)
                .isNotNull(CredentialVault::getExpireTime)
                .lt(CredentialVault::getExpireTime, OffsetDateTime.now())
                .orderByAsc(CredentialVault::getExpireTime)
                .last("LIMIT " + batchLimit));
        int count = 0;
        for (CredentialVault vault : overdue) {
            boolean ok = lambdaUpdate()
                    .eq(CredentialVault::getId, vault.getId())
                    .eq(CredentialVault::getStatus, CredentialStatus.ACTIVE)
                    .set(CredentialVault::getStatus, CredentialStatus.EXPIRED)
                    .set(CredentialVault::getRemark, appendRemark(vault, "expired at " + OffsetDateTime.now()))
                    .update();
            if (ok) {
                recordAudit(vault, CredentialAuditAction.EXPIRE,
                        CredentialAuditAction.OPERATOR_SYSTEM,
                        "expire_time elapsed (expiresAt=" + vault.getExpireTime() + ")");
                count++;
            }
        }
        return count;
    }

    /**
     * 分页查询凭证操作审计。
     */
    @Override
    public IPage<CredentialAuditLog> listAudits(Long credentialId, CredentialOwnerType ownerType,
                                                Long ownerId, long page, long size) {
        return credentialAuditService.listAudits(credentialId, ownerType, ownerId, page, size);
    }

    /**
     * 审计落点：与凭证主操作同事务（审计失败整体回滚，fail-close）。
     */
    private void recordAudit(CredentialVault vault, String action, String operator, String detail) {
        credentialAuditService.record(vault.getId(), vault.getOwnerType(), vault.getOwnerId(),
                vault.getProvider(), action, operator, detail);
    }

    private String appendRemark(CredentialVault vault, String segment) {
        return (vault.getRemark() != null && !vault.getRemark().isBlank())
                ? vault.getRemark() + " | " + segment
                : segment;
    }
}
