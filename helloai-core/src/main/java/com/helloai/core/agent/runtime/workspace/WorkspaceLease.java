package com.helloai.core.agent.runtime.workspace;

import com.baomidou.mybatisplus.annotation.TableName;
import com.helloai.common.base.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.OffsetDateTime;

/**
 * 串行租约（`G-066` / `GT-14`，V167）：同一 workspace 同时最多一条有效租约。
 *
 * <p><b>为什么单独一表</b>：租约要保留历史（谁何时持有、为何释放）；写进 workspace 行会被覆盖。
 * <b>释放语义</b>：软删（{@code deleted=1}）+ {@code release_reason}，人工强制释放必须填原因
 * （{@code D2}：不可让位）。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("workspace_lease")
public class WorkspaceLease extends BaseEntity {

    private Long workspaceId;

    /** 持有执行权的任务（业务归属）。 */
    private Long taskId;

    /** 持有者标识（实例/进程），供排障；不是业务归属。 */
    private String holder;

    /** 租约到期时刻；巡检按本列回收。 */
    private OffsetDateTime expiresAt;

    private OffsetDateTime heartbeatAt;

    /** 释放原因（软删时填写；人工强制释放必填）。 */
    private String releaseReason;
}
