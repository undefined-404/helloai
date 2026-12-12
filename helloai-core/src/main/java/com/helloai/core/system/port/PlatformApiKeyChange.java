package com.helloai.core.system.port;

/**
 * 平台级 API Key 操作结果只读快照。
 *
 * <p>`G-064` 单行覆盖模型后，主备切换 / 停用已退役，本快照目前只服务于**删除**：
 * {@code previousActiveId} 记录删除前谁是启用位，{@code activeId} 恒为 {@code null}
 * （删除即清空该 provider 的唯一生效 Key，不存在继任者）。</p>
 *
 * @param credentialId     本次操作的目标凭证 ID
 * @param fingerprint      目标凭证指纹（不可逆，24 字符）
 * @param previousActiveId 操作前的启用位 ID；此前无启用位时为 {@code null}
 * @param activeId         操作后的启用位 ID；单行删除后恒为 {@code null}
 * @see PlatformApiKeyView
 */
public record PlatformApiKeyChange(
        Long credentialId,
        String fingerprint,
        Long previousActiveId,
        Long activeId
) {
}
