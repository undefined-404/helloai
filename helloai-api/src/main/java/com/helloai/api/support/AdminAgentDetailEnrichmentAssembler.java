package com.helloai.api.support;

import com.helloai.api.dto.agent.AgentDetailVO;
import com.helloai.api.dto.agent.AgentDutyLeaseVO;
import com.helloai.api.dto.agent.AgentQualitySummaryVO;
import com.helloai.api.dto.agent.AgentRecentExecutionVO;
import com.helloai.api.dto.agent.AgentRuntimeSummaryVO;
import com.helloai.api.dto.agent.AgentTeamMembershipVO;
import com.helloai.common.config.AgentFallbackProperties;
import com.helloai.common.config.AgentDispatchProperties;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.entity.AgentDutyLease;
import com.helloai.core.agent.entity.AgentExecutionRecord;
import com.helloai.core.agent.port.TeamMembershipView;
import com.helloai.core.agent.quality.entity.AgentQualityProfile;
import com.helloai.core.agent.quality.service.AgentQualityProfileService;
import com.helloai.core.agent.service.AgentDutyLeaseService;
import com.helloai.core.agent.service.AgentExecutionRecordService;
import com.helloai.core.agent.service.ConcurrencyQuotaService;
import com.helloai.core.agent.service.TeamService;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.service.SubTaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 管理端 Agent 详情补充装配（只读展示，不参与任何调度/写路径）。
 *
 * <p>此前详情接口只返回基础字段与积分/工作量统计，页面因此看不到在线态、Team 归属、
 * 能力与标签、失败计数、并发额度、质量画像和最近执行 —— 而这些事实都已存在于
 * Agent / Team / ConcurrencyQuotaService / AgentQualityProfile / AgentExecutionRecord。
 * 本装配器只读取并转成 API DTO，不改变调度语义，也不回写任何表。</p>
 *
 * <p>值口径一律沿用原服务：并发额度由 {@link ConcurrencyQuotaService#resolveQuota} 解析，
 * 质量分由 {@link AgentQualityProfileService#computeQualityScore} 计算，不在 API 层另算一套。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AdminAgentDetailEnrichmentAssembler {

    /** 最近执行展示条数；执行记录服务自身另有 50 条安全上限。 */
    static final int RECENT_EXECUTION_LIMIT = 10;

    private final TeamService teamService;
    private final AgentQualityProfileService qualityProfileService;
    private final ConcurrencyQuotaService concurrencyQuotaService;
    private final AgentDutyLeaseService dutyLeaseService;
    private final AgentExecutionRecordService executionRecordService;
    private final SubTaskService subTaskService;
    private final AgentFallbackProperties fallbackProperties;
    private final AgentDispatchProperties dispatchProperties;

    /**
     * 向详情 VO 补齐新增区块。基础字段仍由 Controller 既有映射写入，本方法不重写。
     */
    public void enrich(Agent agent, AgentDetailVO vo) {
        vo.setOnlineStatus(agent.getOnlineStatus());
        vo.setOfflineReason(agent.getOfflineReason());
        vo.setOfflineAt(agent.getOfflineTime());

        Long agentId = agent.getId();
        vo.setTeams(readOrEmpty("Team 归属", agentId, () -> buildTeams(agentId), List.of()));
        vo.setRuntime(readOrNull("运行健康", agentId, () -> buildRuntime(agent)));
        vo.setQuality(readOrNull("质量画像", agentId, () -> buildQuality(agentId)));
        vo.setRecentExecutions(readOrEmpty("最近执行", agentId,
                () -> buildRecentExecutions(agentId), List.of()));
    }

    /**
     * 展示补充数据单块失败只降级该区块，不让详情基础信息一起 500。
     */
    private <T> T readOrEmpty(String section, Long agentId,
                              java.util.function.Supplier<T> reader, T fallback) {
        T value = readOrNull(section, agentId, reader);
        return value == null ? fallback : value;
    }

    private <T> T readOrNull(String section, Long agentId, java.util.function.Supplier<T> reader) {
        try {
            return reader.get();
        } catch (Exception e) {
            log.warn("Agent 详情补充数据读取失败（仅降级该区块）: section={}, agentId={}, err={}",
                    section, agentId, e.getMessage());
            return null;
        }
    }

    private List<AgentTeamMembershipVO> buildTeams(Long agentId) {
        List<TeamMembershipView> memberships = teamService.listMembershipsByAgent(agentId);
        if (memberships == null || memberships.isEmpty()) {
            return List.of();
        }
        return memberships.stream().filter(Objects::nonNull).map(m -> {
            AgentTeamMembershipVO item = new AgentTeamMembershipVO();
            item.setTeamId(m.teamId());
            item.setTeamName(m.teamName());
            item.setTeamStatus(m.teamStatus());
            item.setSlotRole(m.slotRole());
            item.setWeight(m.weight());
            return item;
        }).toList();
    }

    private AgentRuntimeSummaryVO buildRuntime(Agent agent) {
        AgentRuntimeSummaryVO runtime = new AgentRuntimeSummaryVO();
        runtime.setConsecutiveFailureCount(agent.getConsecutiveFailureCount());
        runtime.setRetryCount(agent.getRetryCount());
        runtime.setContinuationCount(agent.getContinuationCount());
        runtime.setRecoveryCount(agent.getRecoveryCount());
        runtime.setLastFailureTime(agent.getLastFailureTime());
        runtime.setLastFallbackTime(agent.getLastFallbackTime());
        runtime.setFallbackEnabled(fallbackProperties.isEnabled());
        runtime.setFailureThreshold(fallbackProperties.getFailureThreshold());
        runtime.setCooldownMinutes(fallbackProperties.getCooldownMinutes());
        runtime.setCapabilities(agent.getCapabilities());
        runtime.setLabels(agent.getLabels());

        Long agentId = agent.getId();
        AgentDutyLease lease = dutyLeaseService.getActiveLease(agentId);
        Integer quota = concurrencyQuotaService.resolveQuota(agentId);
        int inFlight = concurrencyQuotaService.inFlightCount(agentId);
        runtime.setQuota(quota);
        runtime.setInFlightCount(inFlight);
        runtime.setUnlimited(quota == null);
        runtime.setRemainingQuota(quota == null ? null : Math.max(quota - inFlight, 0));
        runtime.setQuotaSource(resolveQuotaSource(lease, quota));
        runtime.setQuotaEnforced(dispatchProperties.isEnforceMaxConcurrent());
        runtime.setActiveLease(toLeaseVO(lease));
        return runtime;
    }

    private static String resolveQuotaSource(AgentDutyLease lease, Integer quota) {
        if (quota == null) {
            return "UNLIMITED";
        }
        if (lease != null && lease.getMaxConcurrent() != null) {
            return "LEASE";
        }
        return "CAPABILITY";
    }

    private static AgentDutyLeaseVO toLeaseVO(AgentDutyLease lease) {
        if (lease == null) {
            return null;
        }
        AgentDutyLeaseVO vo = new AgentDutyLeaseVO();
        vo.setStatus(lease.getStatus());
        vo.setWorkMode(lease.getWorkMode());
        vo.setMaxConcurrent(lease.getMaxConcurrent());
        vo.setStartTime(lease.getStartTime());
        vo.setExpireTime(lease.getExpireTime());
        return vo;
    }

    private AgentQualitySummaryVO buildQuality(Long agentId) {
        AgentQualitySummaryVO summary = new AgentQualitySummaryVO();
        AgentQualityProfile profile = qualityProfileService.getProfile(agentId);
        if (profile == null) {
            summary.setAvailable(false);
            return summary;
        }
        summary.setAvailable(true);
        summary.setReviewedCount(nz(profile.getReviewedCount()));
        summary.setApprovedCount(nz(profile.getApprovedCount()));
        summary.setFirstReviewedCount(nz(profile.getFirstReviewedCount()));
        summary.setFirstPassCount(nz(profile.getFirstPassCount()));
        summary.setReworkRoundSum(nz(profile.getReworkRoundSum()));
        summary.setReviewerReviewedCount(nz(profile.getReviewerReviewedCount()));
        summary.setReviewerDisagreementCount(nz(profile.getReviewerDisagreementCount()));
        int firstReviewed = nz(profile.getFirstReviewedCount());
        summary.setFirstPassRate(firstReviewed > 0
                ? nz(profile.getFirstPassCount()) * 100 / firstReviewed : null);
        summary.setIssueDefectStats(profile.getIssueDefectStats() == null
                ? Map.of() : new LinkedHashMap<>(profile.getIssueDefectStats()));
        summary.setQualityScore(qualityProfileService.computeQualityScore(agentId));
        summary.setUpdatedAt(profile.getUpdateTime());
        return summary;
    }

    private List<AgentRecentExecutionVO> buildRecentExecutions(Long agentId) {
        List<AgentExecutionRecord> records = executionRecordService.listRecentByAgent(
                agentId, RECENT_EXECUTION_LIMIT);
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        List<Long> subTaskIds = records.stream()
                .map(AgentExecutionRecord::getSubTaskId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, SubTaskView> views = Map.of();
        if (subTaskIds.isEmpty()) {
            // 无子任务（如待派发前即失败）：仅展示执行记录自身字段
        } else {
            try {
                views = subTaskService.listViewsByIds(subTaskIds).stream()
                        .filter(Objects::nonNull)
                        .filter(v -> v.id() != null)
                        .collect(Collectors.toMap(SubTaskView::id, Function.identity(), (a, b) -> a));
            } catch (Exception e) {
                // 执行记录本身仍应展示；子任务标题/归属取不到只降级为 null
                log.warn("Agent 详情最近执行的子任务标题补全失败: agentId={}, err={}",
                        agentId, e.getMessage());
            }
        }
        final Map<Long, SubTaskView> resolvedViews = views;
        return records.stream().filter(Objects::nonNull).map(r -> {
            AgentRecentExecutionVO item = new AgentRecentExecutionVO();
            item.setId(r.getId());
            item.setSubTaskId(r.getSubTaskId());
            SubTaskView view = r.getSubTaskId() == null ? null : resolvedViews.get(r.getSubTaskId());
            if (view != null) {
                item.setTaskId(view.taskId());
                item.setSubTaskTitle(view.title());
            }
            item.setStatus(r.getStatus());
            item.setAccessType(r.getAccessType());
            item.setTriggerType(r.getTriggerType());
            item.setWorkerNode(r.getWorkerNode());
            item.setRetryCount(r.getRetryCount());
            item.setTokenUsage(r.getTokenUsage());
            item.setCreateTime(r.getCreateTime());
            item.setStartTime(r.getStartTime());
            item.setEndTime(r.getEndTime());
            item.setLastProgressAt(r.getLastProgressAt());
            item.setErrorMsg(r.getErrorMsg());
            return item;
        }).toList();
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }
}
