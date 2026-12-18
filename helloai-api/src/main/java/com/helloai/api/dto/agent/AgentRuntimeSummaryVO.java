package com.helloai.api.dto.agent;

import lombok.Data;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * Agent 详情页的运行健康与调度容量摘要（只读）。
 *
 * <p>全部字段取自现有 Agent 实体与 ConcurrencyQuotaService 的口径：配额 =
 * ACTIVE 值班租约的 maxConcurrent &gt; capabilities.maxConcurrentTasks 显式值 &gt; null（不限制）；
 * 占用 = 在飞子任务数（ASSIGNED / IN_PROGRESS / REWORK）。本对象不做任何写操作。</p>
 */
@Data
public class AgentRuntimeSummaryVO {
    /* ── 健康与失败 ── */
    private Integer consecutiveFailureCount;
    private Integer retryCount;
    private Integer continuationCount;
    private Integer recoveryCount;
    private OffsetDateTime lastFailureTime;
    private OffsetDateTime lastFallbackTime;

    /* ── N11 阈值（展示用配置，只读） ── */
    private boolean fallbackEnabled;
    private Integer failureThreshold;
    private Integer cooldownMinutes;

    /* ── 调度容量 ── */
    private Integer quota;
    private Integer inFlightCount;
    private Integer remainingQuota;
    /** 额度为 null（未声明）时为 true（不限制）。 */
    private boolean unlimited;
    /** 额度来源：LEASE / CAPABILITY / UNLIMITED。 */
    private String quotaSource;
    /** 全局并发额度强制开关（helloai.dispatch.enforce-max-concurrent）；关闭时声明值不拦截派发。 */
    private boolean quotaEnforced;
    private AgentDutyLeaseVO activeLease;

    /* ── 登记元数据 ── */
    private Map<String, Object> capabilities;
    private Map<String, Object> labels;
}
