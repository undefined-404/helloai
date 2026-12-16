package com.helloai.core.agent.runtime.recon;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.helloai.common.base.BaseEntity;
import com.helloai.core.shared.handler.PgJsonbTypeHandler;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;
import java.util.Map;

/**
 * 工作区仓库证据包缓存行（`RT-4`，V172）。
 *
 * <p>唯一键 {@code (workspace_id, base_sha) WHERE deleted = 0}；同一 base 命中即不再扫描，
 * base 前进自然生成新行，旧行保留。JSONB 字段必须用 {@link PgJsonbTypeHandler}。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("workspace_recon")
public class WorkspaceRecon extends BaseEntity {

    private Long workspaceId;

    private String baseSha;

    private String status;

    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private Map<String, Object> evidenceJson;

    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private List<String> missingJson;
}
