package com.helloai.api.support;

import com.helloai.api.dto.agent.AgentDetailVO;
import com.helloai.common.config.AgentDispatchProperties;
import com.helloai.common.config.AgentFallbackProperties;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentDutyLeaseStatus;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.AgentStatus;
import com.helloai.common.constant.ExecutionStatus;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TeamStatus;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Agent 详情页只读补充装配：数据口径必须复用既有服务，缺失数据不能伪造。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AdminAgentDetailEnrichmentAssembler 只读详情补充")
class AdminAgentDetailEnrichmentAssemblerTest {

    @Mock private TeamService teamService;
    @Mock private AgentQualityProfileService qualityProfileService;
    @Mock private ConcurrencyQuotaService concurrencyQuotaService;
    @Mock private AgentDutyLeaseService dutyLeaseService;
    @Mock private AgentExecutionRecordService executionRecordService;
    @Mock private SubTaskService subTaskService;

    private AdminAgentDetailEnrichmentAssembler assembler;

    @BeforeEach
    void setUp() {
        assembler = new AdminAgentDetailEnrichmentAssembler(
                teamService, qualityProfileService, concurrencyQuotaService, dutyLeaseService,
                executionRecordService, subTaskService,
                new AgentFallbackProperties(), new AgentDispatchProperties());
    }

    private Agent agent() {
        Agent a = new Agent();
        a.setId(7L);
        a.setName("外部执行者");
        a.setRole(AgentRole.EXECUTOR);
        a.setAccessType(AgentAccessType.CLI_CLIENT);
        a.setStatus(AgentStatus.ACTIVE);
        return a;
    }

    @Test
    @DisplayName("未声明并发额度 → unlimited=true、不显示为 0；默认失败阈值 3 / 冷却 10")
    void unimitedQuotaIsNotNullZero() {
        Agent a = agent();
        when(teamService.listMembershipsByAgent(7L)).thenReturn(List.of());
        when(dutyLeaseService.getActiveLease(7L)).thenReturn(null);
        when(concurrencyQuotaService.resolveQuota(7L)).thenReturn(null);
        when(concurrencyQuotaService.inFlightCount(7L)).thenReturn(2);
        when(qualityProfileService.getProfile(7L)).thenReturn(null);
        when(executionRecordService.listRecentByAgent(7L, 10)).thenReturn(List.of());

        AgentDetailVO vo = new AgentDetailVO();
        assembler.enrich(a, vo);

        assertThat(vo.getRuntime().getQuota()).isNull();
        assertThat(vo.getRuntime().isUnlimited()).isTrue();
        assertThat(vo.getRuntime().getQuotaSource()).isEqualTo("UNLIMITED");
        assertThat(vo.getRuntime().getRemainingQuota()).isNull();
        assertThat(vo.getRuntime().getInFlightCount()).isEqualTo(2);
        assertThat(vo.getRuntime().getFailureThreshold()).isEqualTo(3);
        assertThat(vo.getRuntime().getCooldownMinutes()).isEqualTo(10);
        assertThat(vo.getRuntime().isQuotaEnforced()).isTrue();
        assertThat(vo.getQuality().isAvailable()).isFalse();
        assertThat(vo.getQuality().getQualityScore()).isNull();
        assertThat(vo.getTeams()).isEmpty();
        assertThat(vo.getRecentExecutions()).isEmpty();
        verify(subTaskService, never()).listViewsByIds(anyCollection());
    }

    @Test
    @DisplayName("值班租约额度优先；剩余额度不为负；画像分区分首轮通过率与无数据")
    void leaseQuotaAndQuality() {
        Agent a = agent();
        a.setConsecutiveFailureCount(2);
        a.setRetryCount(1);
        a.setContinuationCount(3);
        a.setRecoveryCount(4);
        a.setCapabilities(Map.of("supportsMCP", true, "maxConcurrentTasks", 5));
        a.setLabels(Map.of("region", "hz"));
        AgentDutyLease lease = new AgentDutyLease();
        lease.setStatus(AgentDutyLeaseStatus.ACTIVE);
        lease.setWorkMode("DUTY");
        lease.setMaxConcurrent(2);
        lease.setExpireTime(OffsetDateTime.now().plusHours(1));
        when(dutyLeaseService.getActiveLease(7L)).thenReturn(lease);
        when(concurrencyQuotaService.resolveQuota(7L)).thenReturn(2);
        when(concurrencyQuotaService.inFlightCount(7L)).thenReturn(3);
        when(teamService.listMembershipsByAgent(7L)).thenReturn(List.of(
                new TeamMembershipView(11L, "前端组", TeamStatus.ACTIVE, AgentRole.EXECUTOR, 2)));
        AgentQualityProfile p = new AgentQualityProfile();
        p.setReviewedCount(8);
        p.setApprovedCount(6);
        p.setFirstReviewedCount(4);
        p.setFirstPassCount(3);
        p.setTotalScore(640);
        p.setReworkRoundSum(5);
        p.setIssueDefectStats(Map.of("MISSING_TEST", 2));
        p.setReviewerReviewedCount(1);
        p.setReviewerDisagreementCount(0);
        when(qualityProfileService.getProfile(7L)).thenReturn(p);
        when(qualityProfileService.computeQualityScore(7L)).thenReturn(77);
        when(executionRecordService.listRecentByAgent(7L, 10)).thenReturn(List.of());

        AgentDetailVO vo = new AgentDetailVO();
        assembler.enrich(a, vo);

        assertThat(vo.getRuntime().getQuotaSource()).isEqualTo("LEASE");
        assertThat(vo.getRuntime().getRemainingQuota()).isZero();
        assertThat(vo.getRuntime().getActiveLease().getMaxConcurrent()).isEqualTo(2);
        assertThat(vo.getRuntime().getRetryCount()).isEqualTo(1);
        assertThat(vo.getRuntime().getContinuationCount()).isEqualTo(3);
        assertThat(vo.getRuntime().getRecoveryCount()).isEqualTo(4);
        assertThat(vo.getRuntime().getCapabilities()).containsEntry("supportsMCP", true);
        assertThat(vo.getRuntime().getLabels()).containsEntry("region", "hz");
        assertThat(vo.getTeams()).singleElement().extracting("teamName").isEqualTo("前端组");
        assertThat(vo.getTeams().get(0).getSlotRole()).isEqualTo(AgentRole.EXECUTOR);
        assertThat(vo.getQuality().isAvailable()).isTrue();
        assertThat(vo.getQuality().getQualityScore()).isEqualTo(77);
        assertThat(vo.getQuality().getFirstPassRate()).isEqualTo(75);
        assertThat(vo.getQuality().getReviewedCount()).isEqualTo(8);
        assertThat(vo.getQuality().getIssueDefectStats()).containsEntry("MISSING_TEST", 2);
    }

    @Test
    @DisplayName("首轮评审分母为 0 → 通过率 null 而不是 0%；画像存在仍可无质量分")
    void noFirstReviewMeansNullRate() {
        Agent a = agent();
        when(teamService.listMembershipsByAgent(7L)).thenReturn(List.of());
        when(concurrencyQuotaService.resolveQuota(7L)).thenReturn(5);
        when(concurrencyQuotaService.inFlightCount(7L)).thenReturn(1);
        AgentQualityProfile p = new AgentQualityProfile();
        p.setFirstReviewedCount(0);
        p.setFirstPassCount(0);
        when(qualityProfileService.getProfile(7L)).thenReturn(p);
        when(qualityProfileService.computeQualityScore(7L)).thenReturn(null);
        when(executionRecordService.listRecentByAgent(7L, 10)).thenReturn(List.of());

        AgentDetailVO vo = new AgentDetailVO();
        assembler.enrich(a, vo);

        assertThat(vo.getRuntime().getQuotaSource()).isEqualTo("CAPABILITY");
        assertThat(vo.getRuntime().getRemainingQuota()).isEqualTo(4);
        assertThat(vo.getQuality().isAvailable()).isTrue();
        assertThat(vo.getQuality().getFirstPassRate()).isNull();
        assertThat(vo.getQuality().getQualityScore()).isNull();
    }

    @Test
    @DisplayName("最近执行保留失败原因/token/状态，并用子任务视图补标题；缺失视图仅标题为空")
    void recentExecutionsMapFieldsAndSubTaskTitle() {
        Agent a = agent();
        when(teamService.listMembershipsByAgent(7L)).thenReturn(List.of());
        when(concurrencyQuotaService.resolveQuota(7L)).thenReturn(5);
        when(concurrencyQuotaService.inFlightCount(7L)).thenReturn(1);
        when(qualityProfileService.getProfile(7L)).thenReturn(null);
        AgentExecutionRecord r = new AgentExecutionRecord();
        r.setId(21L);
        r.setAgentId(7L);
        r.setSubTaskId(901L);
        r.setStatus(ExecutionStatus.FAILED);
        r.setRetryCount(1);
        r.setTokenUsage(1234);
        r.setErrorMsg("执行超时");
        AgentExecutionRecord r2 = new AgentExecutionRecord();
        r2.setId(20L);
        r2.setSubTaskId(902L);
        r2.setStatus(ExecutionStatus.SUCCESS);
        when(executionRecordService.listRecentByAgent(7L, 10)).thenReturn(List.of(r, r2));
        when(subTaskService.listViewsByIds(anyCollection())).thenReturn(List.of(
                new SubTaskView(901L, 55L, SubTaskStatus.REWORK, 7L, null, "修复登录",
                        null, null, null, null, null, List.of())));

        AgentDetailVO vo = new AgentDetailVO();
        assembler.enrich(a, vo);

        assertThat(vo.getRecentExecutions()).hasSize(2);
        assertThat(vo.getRecentExecutions().get(0).getSubTaskTitle()).isEqualTo("修复登录");
        assertThat(vo.getRecentExecutions().get(0).getTaskId()).isEqualTo(55L);
        assertThat(vo.getRecentExecutions().get(0).getErrorMsg()).isEqualTo("执行超时");
        assertThat(vo.getRecentExecutions().get(0).getTokenUsage()).isEqualTo(1234);
        assertThat(vo.getRecentExecutions().get(0).getStatus()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(vo.getRecentExecutions().get(1).getSubTaskTitle()).isNull();
    }

    @Test
    @DisplayName("单个补充区块查询异常 → 只降级该区块为 null，不阻断其余区块")
    void failureDegradesOnlyOneSection() {
        Agent a = agent();
        when(teamService.listMembershipsByAgent(7L)).thenThrow(new RuntimeException("db down"));
        when(concurrencyQuotaService.resolveQuota(7L)).thenReturn(5);
        when(concurrencyQuotaService.inFlightCount(7L)).thenReturn(0);
        when(qualityProfileService.getProfile(7L)).thenReturn(null);
        when(executionRecordService.listRecentByAgent(7L, 10)).thenReturn(List.of());

        AgentDetailVO vo = new AgentDetailVO();
        assembler.enrich(a, vo);

        assertThat(vo.getTeams()).isEmpty();
        assertThat(vo.getRuntime()).isNotNull();
        assertThat(vo.getQuality().isAvailable()).isFalse();
        assertThat(vo.getRecentExecutions()).isEmpty();
        assertThat(vo.getOnlineStatus()).isEqualTo(a.getOnlineStatus());
    }
}
