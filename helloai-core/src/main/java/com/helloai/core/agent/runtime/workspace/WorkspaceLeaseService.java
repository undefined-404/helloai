package com.helloai.core.agent.runtime.workspace;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.helloai.common.config.WorkspaceLeaseProperties;
import com.helloai.core.agent.mapper.WorkspaceLeaseMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.lang.management.ManagementFactory;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 工作区串行租约（`GT-14-C`，V167 {@code workspace_lease}）。
 *
 * <p><b>唯一写入方</b>：准入（acquire）、续租（renew）、软删释放（release / expireStale）都收口在
 * 本类，上层（task 域队列服务 / 派发闸门 / 对账任务）只表达意图，不直接拼 SQL。</p>
 *
 * <p><b>抢占语义（D2 不让位）</b>：同一 workspace 同时最多一条有效租约（部分唯一索引保证）；
 * 抢不到就是抢不到——{@link #acquire} 返回 {@code false}，调用方把任务置 {@code QUEUED}
 * 等待，而不是强制接管。唯一例外是「已到期但还没被巡检回收」的租约：它已失去续租，
 * 在本方法内先软删再重新抢占，避免巡检周期（30s）成为准入延迟。</p>
 *
 * <p><b>{@code holder} 记的是进程标识</b>（{@code pid@host}），只供排障看「是哪个实例持有的」；
 * 业务归属永远看 {@code task_id}。</p>
 */
@Slf4j
@Service
public class WorkspaceLeaseService {

    private final WorkspaceLeaseMapper mapper;
    private final WorkspaceLeaseProperties properties;

    /** 进程标识（排障用，不参与判定）。 */
    private final String holder;

    public WorkspaceLeaseService(WorkspaceLeaseMapper mapper, WorkspaceLeaseProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
        this.holder = ManagementFactory.getRuntimeMXBean().getName();
    }

    /**
     * 抢占工作区执行权（幂等：本任务已持有时续租并返回 {@code true}）。
     *
     * @return true = 本任务持有租约；false = 被别的任务持有（调用方应置 QUEUED）
     */
    public boolean acquire(Long workspaceId, Long taskId) {
        if (workspaceId == null || taskId == null) {
            return false;
        }
        OffsetDateTime now = OffsetDateTime.now();
        WorkspaceLease existing = mapper.selectActiveByWorkspace(workspaceId);
        if (existing != null) {
            if (taskId.equals(existing.getTaskId())) {
                mapper.renew(workspaceId, taskId, now.plusSeconds(ttlSeconds()));
                return true;
            }
            if (existing.getExpiresAt() != null && existing.getExpiresAt().isAfter(now)) {
                return false;
            }
            // 已到期但巡检尚未回收：先软删再抢，避免巡检周期成为准入延迟
            mapper.releaseById(existing.getId(), "lease_expired");
            log.info("回收过期租约并重新抢占: workspaceId={}, expiredTaskId={}, newTaskId={}",
                    workspaceId, existing.getTaskId(), taskId);
        }
        mapper.insertIfAbsent(IdWorker.getId(), workspaceId, taskId, holder,
                now.plusSeconds(ttlSeconds()));
        WorkspaceLease held = mapper.selectActiveByWorkspace(workspaceId);
        return held != null && taskId.equals(held.getTaskId());
    }

    /** 续租（心跳）；租约已被释放时返回 {@code false}（调用方不应据此改状态，仅留痕）。 */
    public boolean renew(WorkspaceLease lease) {
        if (lease == null || lease.getWorkspaceId() == null || lease.getTaskId() == null) {
            return false;
        }
        return mapper.renew(lease.getWorkspaceId(), lease.getTaskId(),
                OffsetDateTime.now().plusSeconds(ttlSeconds())) > 0;
    }

    /**
     * 软删释放。
     *
     * @param reason 释放原因（落 {@code release_reason}；人工强制释放必须由调用方校验非空）
     */
    public boolean release(Long leaseId, String reason) {
        if (leaseId == null) {
            return false;
        }
        return mapper.releaseById(leaseId, reason) > 0;
    }

    /** TTL 回收：到期未续租的有效租约软删。 */
    public int expireStale() {
        return mapper.expireStale();
    }

    public WorkspaceLease findActiveByTask(Long taskId) {
        return taskId == null ? null : mapper.selectActiveByTask(taskId);
    }

    public WorkspaceLease findActiveByWorkspace(Long workspaceId) {
        return workspaceId == null ? null : mapper.selectActiveByWorkspace(workspaceId);
    }

    /** 有效租约（按到期升序，供巡检续租 / 补偿释放）。 */
    public List<WorkspaceLease> listActive(int limit) {
        int cap = limit <= 0 ? properties.getBatchLimit() : limit;
        return mapper.selectActive(cap);
    }

    private long ttlSeconds() {
        long ttl = properties.getTtlSeconds();
        return ttl > 0 ? ttl : 600L;
    }
}
