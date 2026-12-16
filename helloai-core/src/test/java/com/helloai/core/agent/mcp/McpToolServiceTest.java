package com.helloai.core.agent.mcp;

import com.helloai.common.constant.AgentDutyLeaseStatus;
import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentEventType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.AgentStatus;
import com.helloai.common.constant.AttachmentStatus;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.core.agent.command.ExecutionPart;
import com.helloai.core.agent.command.ExecutionResultHandler;
import com.helloai.core.agent.command.ExecutionResultReport;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.entity.AgentDutyLease;
import com.helloai.core.agent.entity.AgentInbox;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.port.AttachmentPort;
import com.helloai.core.agent.port.ConversationMediaRefPort;
import com.helloai.core.agent.port.AttachmentRef;
import com.helloai.core.agent.port.SubTaskClaimConstraint;
import com.helloai.core.agent.port.SubTaskCommandPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.port.TaskRunningSpecPort;
import com.helloai.core.agent.port.TaskTimelinePort;
import com.helloai.core.agent.port.UncertaintySnapshot;
import com.helloai.core.agent.service.HeartbeatService;
import com.helloai.core.agent.service.AgentDutyLeaseService;
import com.helloai.core.agent.service.McpToolService;
import com.helloai.core.agent.service.McpAgentReportService;
import com.helloai.core.agent.service.McpReadModelService;
import com.helloai.core.agent.service.McpTaskClaimService;
import com.helloai.core.agent.service.impl.McpAgentReportServiceImpl;
import com.helloai.core.agent.runtime.git.GitBoundarySyncService;
import com.helloai.core.agent.service.impl.SubmissionActivityRecorder;
import com.helloai.core.agent.service.impl.McpReadModelServiceImpl;
import com.helloai.core.agent.service.impl.McpTaskClaimServiceImpl;
import com.helloai.core.agent.service.impl.McpToolServiceImpl;
import com.helloai.core.agent.skill.SkillPackageCatalog;
import com.helloai.core.system.service.LlmProviderModelQueryService;
import com.helloai.core.agent.service.AgentInboxService;
import com.helloai.core.agent.service.AgentMcpServerService;
import com.helloai.core.agent.service.ActivityLogService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.AgentExecutionRecordService;
import com.helloai.core.agent.service.ConversationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * pullTasks 撤销标记单元测试：
 * 曾分配给我但已转移的子任务打 reassigned=true + currentAgentId，未转移不打标。
 * <p>pullTasks includeRead/summary/read 透传 + getDepsSummary 依赖产出摘要。</p>
 * <p>checkIn 租约信息透传 / checkOut 幂等三态（CLOSED/EXPIRED/NONE）/ heartbeat 剩余 TTL。</p>
 * <p>pullTasks deadline 透传为 ISO8601 带时区偏移（Z 或 ±HH:MM），null=无时限。</p>
 * <p>除 checkIn/checkOut 外任一工具调用自动续租——
 * 有 ACTIVE 租约时调 adaptiveRenew 按当前状态动态计算续租窗口（在跑任务最大窗口、
 * 空闲按表现分动态窗口），无租约不自动打卡；续租失败不阻断工具调用。</p>
 * <p>P2：checkIn 技能上报——与 agent.skills 取并集（同义词归一 + 去重 +
 * 只增不减），未上报/合并失败不阻断打卡。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("McpToolService 值班租约与收件箱工具")
class McpToolServiceTest {

    private static final long AGENT_ID = 1L;
    private static final long TASK_ID = 100L;
    private static final long SUB_TASK_ID = 5L;
    private static final long OTHER_AGENT = 999L;

    @Mock private AgentService agentService;
    @Mock private AgentInboxService agentInboxService;
    @Mock private GitBoundarySyncService gitBoundarySyncService;
    @Mock private AgentMcpServerService agentMcpServerService;
    @Mock private SubTaskQueryPort subTaskQueryPort;
    @Mock private GitTaskContextPort gitTaskContextPort;
    @Mock private SubTaskCommandPort subTaskCommandPort;
    @Mock private HeartbeatService heartbeatService;
    @Mock private AttachmentPort attachmentPort;
    /** G-051：读模型新增的输入附件作用域端口（本测试不涉及输入件，仅满足构造）。 */
    @Mock private ConversationMediaRefPort conversationMediaRefPort;
    @Mock private AgentExecutionRecordService agentExecutionRecordService;
    @Mock private ExecutionResultHandler executionResultHandler;
    @Mock private AgentEventRecorder agentEventRecorder;
    @Mock private AgentDutyLeaseService agentDutyLeaseService;
    @Mock private TaskRunningSpecPort taskRunningSpecPort;
    @Mock private TaskTimelinePort taskTimelinePort;
    /** `QA-M9-03`：checkIn 自报技能的能力校验依赖。 */
    @Mock private SkillPackageCatalog skillPackageCatalog;
    @Mock private LlmProviderModelQueryService llmProviderModelQueryService;

    /** 活动日志（2026-10-18：提交结果后平台兜底补写，构造器新增依赖）。 */
    @Mock
    private ActivityLogService activityLogService;

    /** 活动日志独立事务写入器（2026-10-21：REQUIRES_NEW，避免写失败污染提交事务）。 */
    @Mock
    private SubmissionActivityRecorder submissionActivityRecorder;

    /** 对话流写入（2026-11-12：自报阻塞补对话结论，构造器新增依赖）。 */
    @Mock
    private ConversationService conversationService;

    private McpToolService mcpToolService;

    @BeforeEach
    void setUp() {
        // RM9-a（2026-10-16）：门面 + 三职责类。手工装配包内 @Service 图，保持「被测对象
        // 仍可经接口调用」的既有口径（所有断言都走 McpToolService 接口）。
        McpReadModelService readModelService = new McpReadModelServiceImpl(
                subTaskQueryPort, taskRunningSpecPort, attachmentPort, agentExecutionRecordService,
                conversationMediaRefPort);
        McpAgentReportService agentReportService = new McpAgentReportServiceImpl(
                agentService, heartbeatService, agentDutyLeaseService, attachmentPort,
                executionResultHandler, activityLogService, submissionActivityRecorder,
                subTaskQueryPort, subTaskCommandPort, agentExecutionRecordService,
                conversationService,
                skillPackageCatalog, llmProviderModelQueryService, agentInboxService,
                gitBoundarySyncService);
        McpTaskClaimService taskClaimService = new McpTaskClaimServiceImpl(
                agentService, agentInboxService, agentMcpServerService, subTaskQueryPort,
                subTaskCommandPort, gitTaskContextPort, heartbeatService, agentEventRecorder, taskTimelinePort,
                readModelService, agentExecutionRecordService);
        mcpToolService = new McpToolServiceImpl(
                agentService, agentMcpServerService, heartbeatService, agentDutyLeaseService,
                taskClaimService, agentReportService, readModelService);

        Agent agent = new Agent();
        agent.setId(AGENT_ID);
        agent.setStatus(AgentStatus.ACTIVE);
        lenient().when(agentService.getById(AGENT_ID)).thenReturn(agent);
        lenient().when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("pullTasks"))).thenReturn(true);
        lenient().when(agentMcpServerService.getParamConstraints(eq(AGENT_ID), eq("pullTasks"))).thenReturn(null);
        lenient().when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("getDepsSummary"))).thenReturn(true);
        lenient().when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("checkIn"))).thenReturn(true);
        lenient().when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("checkOut"))).thenReturn(true);
        lenient().when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("heartbeat"))).thenReturn(true);
        lenient().when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("startSubTask"))).thenReturn(true);
        lenient().when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("cancelSubTask"))).thenReturn(true);
    }

    private AgentInbox subTaskInbox(Long refId) {
        AgentInbox inbox = new AgentInbox();
        inbox.setId(refId);
        inbox.setEventType("sub_task.reassigned");
        inbox.setTitle("任务已改派");
        inbox.setRefType("sub_task");
        inbox.setRefId(refId);
        inbox.setPriority("HIGH");
        return inbox;
    }

    private SubTaskSnapshot subTask(Long assignedAgentId) {
        return SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .assignedAgentId(assignedAgentId)
                .build();
    }

    @Test
    @DisplayName("子任务已转移给其他 Agent：reassigned=true + currentAgentId 指向新执行者")
    void shouldMarkReassignedWhenAgentChanged() {
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of(subTaskInbox(SUB_TASK_ID)));
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(subTask(OTHER_AGENT));

        McpToolService.PullTasksResult result = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        McpToolService.PullTasksResult.Message msg = result.getMessages().get(0);
        assertThat(msg.getReassigned()).isTrue();
        assertThat(msg.getCurrentAgentId()).isEqualTo(OTHER_AGENT);
        // 常规字段不受影响
        assertThat(msg.getSubTaskId()).isEqualTo(SUB_TASK_ID);
        assertThat(msg.getType()).isEqualTo("sub_task.reassigned");
    }

    @Test
    @DisplayName("子任务仍在本 Agent 名下：reassigned 保持 null（不下发标记）")
    void shouldNotMarkWhenAgentUnchanged() {
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of(subTaskInbox(SUB_TASK_ID)));
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID));

        McpToolService.PullTasksResult result = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        McpToolService.PullTasksResult.Message msg = result.getMessages().get(0);
        assertThat(msg.getReassigned()).isNull();
        assertThat(msg.getCurrentAgentId()).isNull();
    }

    @Test
    @DisplayName("子任务执行者已清空（回收）：reassigned=true + currentAgentId 为 null")
    void shouldMarkReassignedWhenAgentCleared() {
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of(subTaskInbox(SUB_TASK_ID)));
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(subTask(null));

        McpToolService.PullTasksResult result = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        McpToolService.PullTasksResult.Message msg = result.getMessages().get(0);
        assertThat(msg.getReassigned()).isTrue();
        assertThat(msg.getCurrentAgentId()).isNull();
    }

    // ══════════════════════════════════════════════════════════════
    //  getAgentStatus：REST 别名通道工具对齐
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("getAgentStatus：返回管理态/在线态字段（REST 别名复用）")
    void shouldReturnAgentStatus() {
        Agent agent = new Agent();
        agent.setId(AGENT_ID);
        agent.setName("测试Agent");
        agent.setStatus(AgentStatus.ACTIVE);
        when(agentService.getById(AGENT_ID)).thenReturn(agent);
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("getAgentStatus"))).thenReturn(true);
        when(heartbeatService.checkOnlineStatus(agent)).thenReturn(com.helloai.common.constant.AgentOnlineStatus.ONLINE);

        McpToolService.GetAgentStatusResult result = mcpToolService.getAgentStatus(AGENT_ID);

        assertThat(result.getAgentId()).isEqualTo(AGENT_ID);
        assertThat(result.getName()).isEqualTo("测试Agent");
        assertThat(result.getStatus()).isEqualTo("ACTIVE");
        assertThat(result.getComputedOnlineStatus()).isEqualTo("ONLINE");
        assertThat(result.getServerTime()).isNotNull();
    }

    // ══════════════════════════════════════════════════════════════
    //  pullTasks includeRead/summary/read 透传
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("pullTasks 默认（3 参）：仅未读，summary/read 透传且 read=false")
    void shouldReturnUnreadOnlyByDefault() {
        AgentInbox inbox = subTaskInbox(SUB_TASK_ID);
        inbox.setSummary("审查未通过，评分 3/5");
        inbox.setIsRead(0);
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of(inbox));
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID));

        McpToolService.PullTasksResult result = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        McpToolService.PullTasksResult.Message msg = result.getMessages().get(0);
        assertThat(msg.getSummary()).isEqualTo("审查未通过，评分 3/5");
        assertThat(msg.getRead()).isFalse();
        // includeRead=false 不触发已读查询
        org.mockito.Mockito.verify(agentInboxService, org.mockito.Mockito.never())
                .getRecentRead(eq(AGENT_ID), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    @DisplayName("pullTasks includeRead=true：未读优先 + 已读按 read_time 倒序补齐配额，read=true 打标")
    void shouldAppendRecentReadWhenIncludeRead() {
        AgentInbox unread = subTaskInbox(SUB_TASK_ID);
        unread.setSummary("审查未通过，评分 2/5");
        unread.setIsRead(0);
        AgentInbox read = subTaskInbox(6L);
        read.setSummary("审查通过，评分 5/5");
        read.setIsRead(1);
        when(agentInboxService.getUnread(AGENT_ID, 5)).thenReturn(List.of(unread));
        when(agentInboxService.getRecentRead(AGENT_ID, 4)).thenReturn(List.of(read));
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID));
        when(subTaskQueryPort.findById(6L)).thenReturn(subTask(AGENT_ID));

        McpToolService.PullTasksResult result = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 5, true);

        assertThat(result.getMessages()).hasSize(2);
        McpToolService.PullTasksResult.Message first = result.getMessages().get(0);
        assertThat(first.getMessageId()).isEqualTo("inbox-" + SUB_TASK_ID);
        assertThat(first.getRead()).isFalse();
        McpToolService.PullTasksResult.Message second = result.getMessages().get(1);
        assertThat(second.getMessageId()).isEqualTo("inbox-6");
        assertThat(second.getRead()).isTrue();
        assertThat(second.getSummary()).isEqualTo("审查通过，评分 5/5");
    }

    @Test
    @DisplayName("pullTasks：deadline 透传为 ISO8601 带时区偏移，无 deadline 透传 null")
    void shouldPassDeadlineWithIsoOffset() {
        SubTaskSnapshot withDeadline = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .assignedAgentId(AGENT_ID)
                .deadline(OffsetDateTime.now().plusHours(2))
                .build();
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of(subTaskInbox(SUB_TASK_ID)));
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(withDeadline);

        McpToolService.PullTasksResult result = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        McpToolService.PullTasksResult.Message msg = result.getMessages().get(0);
        assertThat(msg.getDeadline()).isNotNull();
        // ISO8601 带时区偏移（Z 或 ±HH:MM 后缀），外部 Agent 按绝对时刻解析不误判
        assertThat(msg.getDeadline()).matches("\\d{4}-\\d{2}-\\d{2}T.*(Z|[+-]\\d{2}:\\d{2})$");

        // 无 deadline 时透传 null（=无时限）
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID));
        McpToolService.PullTasksResult noSla = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);
        assertThat(noSla.getMessages().get(0).getDeadline()).isNull();
    }

    @Test
    @DisplayName("pullTasks：每条消息按 eventType 映射 wakeReason（Paperclip 阶段一·2）")
    void shouldMapWakeReasonPerMessage() {
        AgentInbox assigned = subTaskInbox(SUB_TASK_ID);
        assigned.setEventType("sub_task.assigned");
        AgentInbox rejected = subTaskInbox(6L);
        rejected.setEventType("sub_task.rejected");
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of(assigned, rejected));
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID));
        when(subTaskQueryPort.findById(6L)).thenReturn(subTask(AGENT_ID));

        McpToolService.PullTasksResult result = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        assertThat(result.getMessages()).hasSize(2);
        assertThat(result.getMessages().get(0).getWakeReason()).isEqualTo("issue_assigned");
        assertThat(result.getMessages().get(1).getWakeReason()).isEqualTo("retry");
    }

    @Test
    @DisplayName("pullTasks：未知 eventType 兜底为 continuation（Paperclip 阶段一·2）")
    void shouldDefaultUnknownEventTypeToContinuation() {
        AgentInbox unknown = subTaskInbox(SUB_TASK_ID);
        unknown.setEventType("sub_task.approved");
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of(unknown));
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID));

        McpToolService.PullTasksResult result = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        assertThat(result.getMessages().get(0).getWakeReason()).isEqualTo("continuation");
    }

    // ══════════════════════════════════════════════════════════════
    //  getDepsSummary 前置产出摘要
    //  ══════════════════════════════════════════════════════════════

    private SubTaskSnapshot taskWithDeps(Long id, List<Long> deps) {
        return SubTaskSnapshot.builder()
                .id(id)
                .taskId(100L)
                .title("当前任务")
                .dependsOn(deps)
                .build();
    }

    @Test
    @DisplayName("getDepsSummary：无依赖返回 depCount=0 非错误")
    void shouldReturnEmptyWhenNoDeps() {
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(taskWithDeps(SUB_TASK_ID, List.of()));

        McpToolService.GetDepsSummaryResult result = mcpToolService.getDepsSummary(AGENT_ID, SUB_TASK_ID);

        assertThat(result.getDepCount()).isZero();
        assertThat(result.getDeps()).isEmpty();
        assertThat(result.getDegraded()).isFalse();
    }

    @Test
    @DisplayName("getDepsSummary：有依赖时返回执行记录摘要 + 物化附件内容，loadedCount 正确")
    void shouldLoadDepSummaryAndContent() {
        SubTaskSnapshot current = taskWithDeps(SUB_TASK_ID, List.of(11L));
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(current);

        SubTaskSnapshot dep = SubTaskSnapshot.builder()
                .id(11L)
                .title("前置任务A")
                .status(SubTaskStatus.DONE)
                .build();
        when(subTaskQueryPort.listByIds(List.of(11L))).thenReturn(List.of(dep));

        when(taskRunningSpecPort.findExecutionSummary(100L, 11L)).thenReturn("已交付接口契约");

        AttachmentRef attachment = new AttachmentRef(21L, null, null, null, null,
                AttachmentStatus.ACTIVE, true);
        when(attachmentPort.listActive(11L)).thenReturn(List.of(attachment));
        when(attachmentPort.loadContent(21L)).thenReturn("物化产出内容".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        McpToolService.GetDepsSummaryResult result = mcpToolService.getDepsSummary(AGENT_ID, SUB_TASK_ID);

        assertThat(result.getDepCount()).isEqualTo(1);
        assertThat(result.getLoadedCount()).isEqualTo(1);
        assertThat(result.getTruncatedCount()).isZero();
        McpToolService.GetDepsSummaryResult.DepItem item = result.getDeps().get(0);
        assertThat(item.getSubTaskId()).isEqualTo(11L);
        assertThat(item.getTitle()).isEqualTo("前置任务A");
        assertThat(item.getStatus()).isEqualTo("DONE");
        assertThat(item.getSummary()).isEqualTo("已交付接口契约");
        // P-1 修复：附件正文带来源标题行（fileName 为空时回退 attachment-{id}）
        assertThat(item.getContent()).isEqualTo("【文件：attachment-21】\n物化产出内容");
        assertThat(item.getTruncated()).isNull();
        // G-034 剩余项①：deps 必须下发附件 id（否则消费方只能对着截断文本猜，
        // 猜不到就 find / 白跑或凭空重建上游文档）
        assertThat(item.getAttachments()).hasSize(1);
        McpToolService.AttachmentItem ai = item.getAttachments().get(0);
        assertThat(ai.getAttachmentId()).isEqualTo(21L);
        // fileName 原样透传（该附件本身没登记文件名 ⇒ null）；可寻址名见 content 的 【文件：attachment-21】
        assertThat(ai.getFileName()).isNull();
        assertThat(ai.getLoadable()).isTrue();
        assertThat(ai.getStatus()).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("getDepsSummary：前置无附件时 deps[].attachments 为空列表（绝不为 null）")
    void shouldExposeEmptyAttachmentListWhenDepHasNoArtifact() {
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(taskWithDeps(SUB_TASK_ID, List.of(11L)));
        when(subTaskQueryPort.listByIds(List.of(11L))).thenReturn(List.of(
                SubTaskSnapshot.builder().id(11L).title("空产出").status(SubTaskStatus.DONE).build()));
        when(attachmentPort.listActive(11L)).thenReturn(List.of());

        McpToolService.GetDepsSummaryResult result = mcpToolService.getDepsSummary(AGENT_ID, SUB_TASK_ID);

        // 「空列表 = 尚未产出附件」是消费方可判读的事实，null 会让它无法区分「没查」和「没有」
        assertThat(result.getDeps().get(0).getAttachments()).isNotNull().isEmpty();
    }

    @Test
    @DisplayName("getDepsSummary：前置有附件时 deps[].attachments 给出 id/fileName/loadable（G-034 剩余项①）")
    void shouldExposeDepAttachmentIdsSoConsumerCanReadOrStageThem() {
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(taskWithDeps(SUB_TASK_ID, List.of(11L)));
        when(subTaskQueryPort.listByIds(List.of(11L))).thenReturn(List.of(
                SubTaskSnapshot.builder().id(11L).title("有产出").status(SubTaskStatus.DONE).build()));
        when(attachmentPort.listActive(11L)).thenReturn(List.of(
                new AttachmentRef(77L, "schema.sql", "sql", "text/plain", 105L,
                        AttachmentStatus.ACTIVE, true, 11L)));

        McpToolService.GetDepsSummaryResult result = mcpToolService.getDepsSummary(AGENT_ID, SUB_TASK_ID);

        List<McpToolService.AttachmentItem> items = result.getDeps().get(0).getAttachments();
        // 不给 id 则消费方既不能 internal_read_attachment_range 续读、也不能 stage 进沙箱实测，
        // 只能对着被截断的 content 猜（真机症状：find / 白跑，或凭空重建上游文档）
        assertThat(items).hasSize(1);
        assertThat(items.get(0).getAttachmentId()).isEqualTo(77L);
        assertThat(items.get(0).getFileName()).isEqualTo("schema.sql");
        assertThat(items.get(0).getLoadable()).isTrue();
        assertThat(items.get(0).getStatus()).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("getDepsSummary：单条内容超预算 → 逐附件配额渲染截断并打标 truncated=true（R2 行为）")
    void shouldTruncateLongContent() {
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(taskWithDeps(SUB_TASK_ID, List.of(11L)));
        SubTaskSnapshot dep = SubTaskSnapshot.builder()
                .id(11L)
                .title("前置任务B")
                .build();
        when(subTaskQueryPort.listByIds(List.of(11L))).thenReturn(List.of(dep));

        AttachmentRef attachment = new AttachmentRef(22L, null, null, null, null,
                AttachmentStatus.ACTIVE, true);
        when(attachmentPort.listActive(11L)).thenReturn(List.of(attachment));
        when(attachmentPort.loadContent(22L)).thenReturn("x".repeat(70000).getBytes(java.nio.charset.StandardCharsets.UTF_8));

        McpToolService.GetDepsSummaryResult result = mcpToolService.getDepsSummary(AGENT_ID, SUB_TASK_ID);

        assertThat(result.getTruncatedCount()).isEqualTo(1);
        McpToolService.GetDepsSummaryResult.DepItem item = result.getDeps().get(0);
        assertThat(item.getTruncated()).isTrue();
        // R2 修复（审计 §15.4）：附件路径走 UpstreamAttachmentRenderer 逐附件配额渲染——
        // 单附件独享预算（64000 − 预留 2×13+84=110 = 63890），无换行可回退 → 硬切 63890，
        // [TRUNCATED] 标注补 file= 字段（与核验侧同口径）
        assertThat(item.getContent())
                .startsWith("【文件：attachment-22】\n")
                // 2026-10-10 起标注行含可寻址 ref（id=<attachmentId>）；63866 = 原 63890 − 24
                //（每附件开销预留 84→108，为 id= 字段让位）
                .contains("[TRUNCATED] file=attachment-22 id=22 shown=63866 total=70000 reason=dep_content_limit")
                .doesNotContain("x".repeat(63891));
    }

    @Test
    @DisplayName("getDepsSummary：多附件正序拼接（最早创建在前，各带来源标题行）——P-1 修复")
    void shouldConcatenateAllAttachmentsInCreationOrder() {
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(taskWithDeps(SUB_TASK_ID, List.of(11L)));
        SubTaskSnapshot dep = SubTaskSnapshot.builder()
                .id(11L)
                .title("前置任务D")
                .build();
        when(subTaskQueryPort.listByIds(List.of(11L))).thenReturn(List.of(dep));

        // listActive 按 createTime 倒序返回：附录（晚创建）在前、主文件（早创建）在后；
        // 修复前只注入倒序第一个（附录），修复后正序拼接全部
        AttachmentRef appendix = new AttachmentRef(31L, "appendix.md", null, null, null,
                AttachmentStatus.ACTIVE, true);
        AttachmentRef main = new AttachmentRef(30L, "main.md", null, null, null,
                AttachmentStatus.ACTIVE, true);
        when(attachmentPort.listActive(11L)).thenReturn(List.of(appendix, main));
        when(attachmentPort.loadContent(31L)).thenReturn("附录正文".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        when(attachmentPort.loadContent(30L)).thenReturn("主文件正文".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        McpToolService.GetDepsSummaryResult result = mcpToolService.getDepsSummary(AGENT_ID, SUB_TASK_ID);

        String content = result.getDeps().get(0).getContent();
        assertThat(content)
                .startsWith("【文件：main.md】\n主文件正文")
                .contains("【文件：appendix.md】\n附录正文");
        assertThat(content.indexOf("main.md")).isLessThan(content.indexOf("appendix.md"));
    }

    @Test
    @DisplayName("getDepsSummary：收集异常降级返回 degraded=true，不阻断调用")
    void shouldDegradeOnCollectFailure() {
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(taskWithDeps(SUB_TASK_ID, List.of(11L)));
        when(subTaskQueryPort.listByIds(List.of(11L))).thenThrow(new RuntimeException("db down"));

        McpToolService.GetDepsSummaryResult result = mcpToolService.getDepsSummary(AGENT_ID, SUB_TASK_ID);

        assertThat(result.getDegraded()).isTrue();
        assertThat(result.getDeps()).isEmpty();
        assertThat(result.getDepCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("getDepsSummary：无物化附件时回退 context.lastExecution.output 原始产出")
    void shouldFallbackToExecutionOutput() {
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(taskWithDeps(SUB_TASK_ID, List.of(11L)));
        SubTaskSnapshot dep = SubTaskSnapshot.builder()
                .id(11L)
                .title("前置任务C")
                .context(Map.of("lastExecution", Map.of("output", "执行输出摘要")))
                .build();
        when(subTaskQueryPort.listByIds(List.of(11L))).thenReturn(List.of(dep));
        when(attachmentPort.listActive(11L)).thenReturn(List.of());

        McpToolService.GetDepsSummaryResult result = mcpToolService.getDepsSummary(AGENT_ID, SUB_TASK_ID);

        assertThat(result.getLoadedCount()).isEqualTo(1);
        assertThat(result.getDeps().get(0).getContent()).contains("执行输出摘要");
    }

    @Test
    @DisplayName("getDepsSummary：前置未全部 DONE → ready=false + notReadyCount=1 + loaded=false（P1-3）")
    void shouldReportNotReadyWhenDependencyNotDone() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("getDepsSummary"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(taskWithDeps(SUB_TASK_ID, List.of(11L)));
        SubTaskSnapshot dep = SubTaskSnapshot.builder()
                .id(11L)
                .title("前置任务D")
                .status(SubTaskStatus.IN_PROGRESS)
                .build();
        when(subTaskQueryPort.listByIds(List.of(11L))).thenReturn(List.of(dep));
        when(attachmentPort.listActive(11L)).thenReturn(List.of());

        McpToolService.GetDepsSummaryResult result = mcpToolService.getDepsSummary(AGENT_ID, SUB_TASK_ID);

        assertThat(result.getReady()).isFalse();
        assertThat(result.getNotReadyCount()).isEqualTo(1);
        assertThat(result.getDegraded()).isFalse();
        McpToolService.GetDepsSummaryResult.DepItem item = result.getDeps().get(0);
        assertThat(item.getLoaded()).isFalse();
        assertThat(item.getContentChars()).isZero();
    }

    @Test
    @DisplayName("getDepsSummary：全部前置 DONE → ready=true + notReadyCount=0（P1-3）")
    void shouldReportReadyWhenAllDepsDone() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("getDepsSummary"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(taskWithDeps(SUB_TASK_ID, List.of(11L)));
        SubTaskSnapshot dep = SubTaskSnapshot.builder()
                .id(11L)
                .title("前置任务E")
                .status(SubTaskStatus.DONE)
                .build();
        when(subTaskQueryPort.listByIds(List.of(11L))).thenReturn(List.of(dep));
        when(attachmentPort.listActive(11L)).thenReturn(List.of());

        McpToolService.GetDepsSummaryResult result = mcpToolService.getDepsSummary(AGENT_ID, SUB_TASK_ID);

        assertThat(result.getReady()).isTrue();
        assertThat(result.getNotReadyCount()).isZero();
        assertThat(result.getDeps().get(0).getLoaded()).isFalse();
    }

    // ══════════════════════════════════════════════════════════════
    //  checkIn/checkOut/heartbeat 值班租约语义对称
    //  ══════════════════════════════════════════════════════════════

    private AgentDutyLease lease(Long id, AgentDutyLeaseStatus status, OffsetDateTime expireTime, String sessionId) {
        AgentDutyLease lease = new AgentDutyLease();
        lease.setId(id);
        lease.setAgentId(AGENT_ID);
        lease.setSessionId(sessionId);
        lease.setWorkMode("AUTO");
        lease.setMaxConcurrent(3);
        lease.setStatus(status);
        lease.setExpireTime(expireTime);
        return lease;
    }

    @Test
    @DisplayName("checkIn：leaseId/sessionId/workMode/maxConcurrent/expiresAt 同步返回（子任务1）")
    void shouldReturnLeaseInfoOnCheckIn() {
        OffsetDateTime expiresAt = OffsetDateTime.now().plusMinutes(30);
        AgentDutyLease lease = lease(11L, AgentDutyLeaseStatus.ACTIVE, expiresAt, "uuid-abc");
        when(agentDutyLeaseService.resolveTtlMinutes(eq(AGENT_ID), eq(30))).thenReturn(30);
        when(agentDutyLeaseService.startLease(eq(AGENT_ID), eq("AUTO"), eq(3), eq(30))).thenReturn(lease);

        McpToolService.CheckInResult result = mcpToolService.checkIn(AGENT_ID, "AUTO", 3, 30);

        assertThat(result.isOk()).isTrue();
        assertThat(result.getLeaseId()).isEqualTo(11L);
        assertThat(result.getSessionId()).isEqualTo("uuid-abc");
        assertThat(result.getWorkMode()).isEqualTo("AUTO");
        assertThat(result.getMaxConcurrent()).isEqualTo(3);
        assertThat(result.getExpiresAt()).isEqualTo(expiresAt.toString());
        // 4 参（未上报技能）不触发合并
        assertThat(result.getMergedSkills()).isNull();
    }

    // ══════════════════════════════════════════════════════════════
    //  P2checkIn 技能上报：与 agent.skills 取并集（只增不减）
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("checkIn 技能上报：同义词归一 + 去重后与既有 skills 取并集（P2 §6.115）")
    void shouldMergeReportedSkillsIntoAgentSkills() {
        OffsetDateTime expiresAt = OffsetDateTime.now().plusMinutes(30);
        AgentDutyLease lease = lease(11L, AgentDutyLeaseStatus.ACTIVE, expiresAt, "uuid-abc");
        when(agentDutyLeaseService.resolveTtlMinutes(eq(AGENT_ID), eq(30))).thenReturn(30);
        when(agentDutyLeaseService.startLease(eq(AGENT_ID), eq("AUTO"), eq(3), eq(30))).thenReturn(lease);
        Agent agent = new Agent();
        agent.setId(AGENT_ID);
        agent.setStatus(AgentStatus.ACTIVE);
        agent.setSkills(List.of("shell"));
        when(agentService.getById(AGENT_ID)).thenReturn(agent);

        McpToolService.CheckInResult result = mcpToolService.checkIn(
                AGENT_ID, "AUTO", 3, 30, List.of("bash", "Shell", "eng-code-review", " "));

        // 同义词归一（bash→shell）+ 去重 + 保序，与既有并集只增不减
        assertThat(result.getMergedSkills()).containsExactly("shell", "eng-code-review");
        verify(agentService).updateById(agent);
    }

    @Test
    @DisplayName("checkIn 技能上报：未上报时 mergedSkills=null 且不写库（P2 §6.115）")
    void shouldNotMergeWhenNoSkillsReported() {
        OffsetDateTime expiresAt = OffsetDateTime.now().plusMinutes(30);
        AgentDutyLease lease = lease(11L, AgentDutyLeaseStatus.ACTIVE, expiresAt, "uuid-abc");
        when(agentDutyLeaseService.resolveTtlMinutes(eq(AGENT_ID), eq(30))).thenReturn(30);
        when(agentDutyLeaseService.startLease(eq(AGENT_ID), eq("AUTO"), eq(3), eq(30))).thenReturn(lease);

        McpToolService.CheckInResult result = mcpToolService.checkIn(AGENT_ID, "AUTO", 3, 30, null);

        assertThat(result.isOk()).isTrue();
        assertThat(result.getMergedSkills()).isNull();
        verify(agentService, never()).updateById(any());
    }

    @Test
    @DisplayName("checkIn 技能上报：上报技能已全部存在时不写库但回显完整列表（P2 §6.115）")
    void shouldNotWriteWhenNoNewSkills() {
        OffsetDateTime expiresAt = OffsetDateTime.now().plusMinutes(30);
        AgentDutyLease lease = lease(11L, AgentDutyLeaseStatus.ACTIVE, expiresAt, "uuid-abc");
        when(agentDutyLeaseService.resolveTtlMinutes(eq(AGENT_ID), eq(30))).thenReturn(30);
        when(agentDutyLeaseService.startLease(eq(AGENT_ID), eq("AUTO"), eq(3), eq(30))).thenReturn(lease);
        Agent agent = new Agent();
        agent.setId(AGENT_ID);
        agent.setStatus(AgentStatus.ACTIVE);
        agent.setSkills(List.of("shell", "eng-code-review"));
        when(agentService.getById(AGENT_ID)).thenReturn(agent);

        McpToolService.CheckInResult result = mcpToolService.checkIn(
                AGENT_ID, "AUTO", 3, 30, List.of("powershell"));

        // powershell 归一到 shell（既有），无新增：不写库，但回显合并后的完整列表
        assertThat(result.getMergedSkills()).containsExactly("shell", "eng-code-review");
        verify(agentService, never()).updateById(any());
    }

    @Test
    @DisplayName("checkIn 技能上报：合并失败（DB 异常）不阻断打卡，mergedSkills=null（P2 §6.115）")
    void shouldNotBlockCheckInWhenMergeFails() {
        OffsetDateTime expiresAt = OffsetDateTime.now().plusMinutes(30);
        AgentDutyLease lease = lease(11L, AgentDutyLeaseStatus.ACTIVE, expiresAt, "uuid-abc");
        when(agentDutyLeaseService.resolveTtlMinutes(eq(AGENT_ID), eq(30))).thenReturn(30);
        when(agentDutyLeaseService.startLease(eq(AGENT_ID), eq("AUTO"), eq(3), eq(30))).thenReturn(lease);
        Agent agent = new Agent();
        agent.setId(AGENT_ID);
        agent.setStatus(AgentStatus.ACTIVE);
        // 第一次 getById 供 assertAgentActive，第二次（合并阶段）抛异常模拟 DB 故障
        when(agentService.getById(AGENT_ID))
                .thenReturn(agent)
                .thenThrow(new RuntimeException("db down"));

        McpToolService.CheckInResult result = mcpToolService.checkIn(
                AGENT_ID, "AUTO", 3, 30, List.of("eng-code-review"));

        assertThat(result.isOk()).isTrue();
        assertThat(result.getLeaseId()).isEqualTo(11L);
        assertThat(result.getMergedSkills()).isNull();
        verify(agentService, never()).updateById(any());
    }

    @Test
    @DisplayName("checkOut：正常签退后 currentStatus=CLOSED 且带租约事实（子任务2）")
    void shouldReturnClosedStatusOnCheckOut() {
        when(agentDutyLeaseService.closeLease(eq(AGENT_ID), eq("shutdown"))).thenReturn(1);
        OffsetDateTime expiresAt = OffsetDateTime.now().plusMinutes(30);
        AgentDutyLease latest = lease(11L, AgentDutyLeaseStatus.CLOSED, expiresAt, "uuid-abc");
        latest.setCloseReason("shutdown");
        when(agentDutyLeaseService.getLatestLease(AGENT_ID)).thenReturn(latest);

        McpToolService.CheckOutResult result = mcpToolService.checkOut(AGENT_ID, "shutdown");

        assertThat(result.isOk()).isTrue();
        assertThat(result.getClosedCount()).isEqualTo(1);
        assertThat(result.getCurrentStatus()).isEqualTo("CLOSED");
        assertThat(result.getLatestLeaseId()).isEqualTo(11L);
        assertThat(result.getLatestLeaseExpiresAt()).isEqualTo(expiresAt.toString());
        assertThat(result.getLatestLeaseClosedReason()).isEqualTo("shutdown");
    }

    @Test
    @DisplayName("checkOut 幂等：租约已过期返回 currentStatus=EXPIRED（子任务2）")
    void shouldReturnExpiredStatusWhenLeaseExpired() {
        when(agentDutyLeaseService.closeLease(eq(AGENT_ID), eq("shutdown"))).thenReturn(0);
        AgentDutyLease latest = lease(22L, AgentDutyLeaseStatus.EXPIRED,
                OffsetDateTime.now().minusMinutes(5), "uuid-expired");
        latest.setCloseReason("lease_expired");
        when(agentDutyLeaseService.getLatestLease(AGENT_ID)).thenReturn(latest);

        McpToolService.CheckOutResult result = mcpToolService.checkOut(AGENT_ID, "shutdown");

        assertThat(result.isOk()).isTrue();
        assertThat(result.getClosedCount()).isZero();
        assertThat(result.getCurrentStatus()).isEqualTo("EXPIRED");
        assertThat(result.getLatestLeaseId()).isEqualTo(22L);
        assertThat(result.getLatestLeaseClosedReason()).isEqualTo("lease_expired");
    }

    @Test
    @DisplayName("checkOut 幂等：从未打卡返回 currentStatus=NONE（子任务2）")
    void shouldReturnNoneWhenNeverCheckedIn() {
        when(agentDutyLeaseService.closeLease(eq(AGENT_ID), eq("manual_close"))).thenReturn(0);
        when(agentDutyLeaseService.getLatestLease(AGENT_ID)).thenReturn(null);

        McpToolService.CheckOutResult result = mcpToolService.checkOut(AGENT_ID, null);

        assertThat(result.isOk()).isTrue();
        assertThat(result.getClosedCount()).isZero();
        assertThat(result.getCurrentStatus()).isEqualTo("NONE");
        assertThat(result.getLatestLeaseId()).isNull();
        assertThat(result.getLatestLeaseExpiresAt()).isNull();
    }

    @Test
    @DisplayName("heartbeat：持有 ACTIVE 租约时返回 onDuty/leaseId/leaseExpiresAt/remainingTtlSeconds（子任务3）")
    void shouldReturnRemainingTtlWhenActiveLease() {
        OffsetDateTime expiresAt = OffsetDateTime.now().plusMinutes(10);
        AgentDutyLease active = lease(33L, AgentDutyLeaseStatus.ACTIVE, expiresAt, "uuid-active");
        when(agentDutyLeaseService.getActiveLease(AGENT_ID)).thenReturn(active);

        McpToolService.HeartbeatResult result = mcpToolService.heartbeat(AGENT_ID);

        assertThat(result.isOk()).isTrue();
        assertThat(result.getOnDuty()).isTrue();
        assertThat(result.getLeaseId()).isEqualTo(33L);
        assertThat(result.getLeaseExpiresAt()).isEqualTo(expiresAt.toString());
        // plusMinutes(10) 后剩余 TTL 应落在 (540, 600] 秒区间
        assertThat(result.getRemainingTtlSeconds()).isGreaterThan(540L).isLessThanOrEqualTo(600L);
    }

    @Test
    @DisplayName("heartbeat：无 ACTIVE 租约时 onDuty=false 且 remainingTtlSeconds=0（子任务3）")
    void shouldReturnOffDutyWhenNoActiveLease() {
        when(agentDutyLeaseService.getActiveLease(AGENT_ID)).thenReturn(null);

        McpToolService.HeartbeatResult result = mcpToolService.heartbeat(AGENT_ID);

        assertThat(result.isOk()).isTrue();
        assertThat(result.getOnDuty()).isFalse();
        assertThat(result.getLeaseId()).isNull();
        assertThat(result.getLeaseExpiresAt()).isNull();
        assertThat(result.getRemainingTtlSeconds()).isZero();
    }

    @Test
    @DisplayName("heartbeat：有未读收件箱（sub_task.assigned）→ wakeReason=issue_assigned（Paperclip 阶段一·2）")
    void shouldReportIssueAssignedWakeReason() {
        when(agentDutyLeaseService.getActiveLease(AGENT_ID)).thenReturn(null);
        AgentInbox assigned = subTaskInbox(SUB_TASK_ID);
        assigned.setEventType("sub_task.assigned");
        when(agentInboxService.getUnread(AGENT_ID, 1)).thenReturn(List.of(assigned));

        McpToolService.HeartbeatResult result = mcpToolService.heartbeat(AGENT_ID);

        assertThat(result.getWakeReason()).isEqualTo("issue_assigned");
    }

    @Test
    @DisplayName("heartbeat：有未读收件箱（sub_task.rejected）→ wakeReason=retry（Paperclip 阶段一·2）")
    void shouldReportRetryWakeReason() {
        when(agentDutyLeaseService.getActiveLease(AGENT_ID)).thenReturn(null);
        AgentInbox rejected = subTaskInbox(SUB_TASK_ID);
        rejected.setEventType("sub_task.rejected");
        when(agentInboxService.getUnread(AGENT_ID, 1)).thenReturn(List.of(rejected));

        McpToolService.HeartbeatResult result = mcpToolService.heartbeat(AGENT_ID);

        assertThat(result.getWakeReason()).isEqualTo("retry");
    }

    @Test
    @DisplayName("heartbeat：有未读收件箱（sub_task.review）→ wakeReason=comment_mentioned（Paperclip 阶段一·2）")
    void shouldReportCommentMentionedWakeReason() {
        when(agentDutyLeaseService.getActiveLease(AGENT_ID)).thenReturn(null);
        AgentInbox review = subTaskInbox(SUB_TASK_ID);
        review.setEventType("sub_task.review");
        when(agentInboxService.getUnread(AGENT_ID, 1)).thenReturn(List.of(review));

        McpToolService.HeartbeatResult result = mcpToolService.heartbeat(AGENT_ID);

        assertThat(result.getWakeReason()).isEqualTo("comment_mentioned");
    }

    @Test
    @DisplayName("heartbeat：有未读收件箱（task.created 等兜底）→ wakeReason=continuation（Paperclip 阶段一·2）")
    void shouldReportContinuationWakeReason() {
        when(agentDutyLeaseService.getActiveLease(AGENT_ID)).thenReturn(null);
        AgentInbox created = subTaskInbox(SUB_TASK_ID);
        created.setEventType("task.created");
        when(agentInboxService.getUnread(AGENT_ID, 1)).thenReturn(List.of(created));

        McpToolService.HeartbeatResult result = mcpToolService.heartbeat(AGENT_ID);

        assertThat(result.getWakeReason()).isEqualTo("continuation");
    }

    @Test
    @DisplayName("heartbeat：无未读收件箱 → wakeReason=none（Paperclip 阶段一·2）")
    void shouldReportNoneWakeReasonWhenNoUnread() {
        when(agentDutyLeaseService.getActiveLease(AGENT_ID)).thenReturn(null);
        when(agentInboxService.getUnread(AGENT_ID, 1)).thenReturn(List.of());

        McpToolService.HeartbeatResult result = mcpToolService.heartbeat(AGENT_ID);

        assertThat(result.getWakeReason()).isEqualTo("none");
    }

    @Test
    @DisplayName("heartbeat：读收件箱异常 → wakeReason=none 降级，不影响心跳主链（观测面字段）")
    void shouldDegradeWakeReasonToNoneWhenInboxReadFails() {
        when(agentDutyLeaseService.getActiveLease(AGENT_ID)).thenReturn(null);
        when(agentInboxService.getUnread(AGENT_ID, 1)).thenThrow(new RuntimeException("db down"));

        McpToolService.HeartbeatResult result = mcpToolService.heartbeat(AGENT_ID);

        assertThat(result.isOk()).isTrue();
        assertThat(result.getWakeReason()).isEqualTo("none");
    }

    @Test
    @DisplayName("业务工具调用（pullTasks）触发自适应续约")
    void shouldAutoRenewLeaseOnBusinessToolCall() {
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of());

        mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        // E1 起续租窗口由 adaptiveRenew 动态计算（在跑/空闲 + 表现分），不再沿用原 TTL
        verify(agentDutyLeaseService).adaptiveRenew(AGENT_ID);
    }

    @Test
    @DisplayName("G-015 B1：持 ACTIVE 租约时只读工具调用顺带刷 last_seen_time（seen）")
    void shouldRefreshLastSeenWhenLeaseActive() {
        AgentDutyLease active = lease(
                33L, AgentDutyLeaseStatus.ACTIVE, OffsetDateTime.now().plusMinutes(30), "uuid-active");
        when(agentDutyLeaseService.adaptiveRenew(AGENT_ID)).thenReturn(active);
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of());

        mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        // 只读工具此前只续租约不刷 last_seen_time → 租约 ACTIVE 与 dbOnlineStatus OFFLINE 并存
        verify(heartbeatService, times(1)).seen(AGENT_ID);
    }

    @Test
    @DisplayName("G-015 B1：heartbeat 已显式 seen()，续租路径不重复刷 last_seen_time")
    void shouldNotDoubleRefreshSeenOnHeartbeat() {
        AgentDutyLease active = lease(
                33L, AgentDutyLeaseStatus.ACTIVE, OffsetDateTime.now().plusMinutes(30), "uuid-active");
        when(agentDutyLeaseService.adaptiveRenew(AGENT_ID)).thenReturn(active);
        when(agentDutyLeaseService.getActiveLease(AGENT_ID)).thenReturn(active);

        mcpToolService.heartbeat(AGENT_ID);

        verify(heartbeatService, times(1)).seen(AGENT_ID);
    }

    @Test
    @DisplayName("heartbeat 顺带自适应续约，返回续租后剩余 TTL")
    void shouldAutoRenewLeaseOnHeartbeatAndReportPostRenewTtl() {
        OffsetDateTime start = OffsetDateTime.now().minusMinutes(30);
        OffsetDateTime expire = OffsetDateTime.now().plusMinutes(30);
        AgentDutyLease active = lease(33L, AgentDutyLeaseStatus.ACTIVE, expire, "uuid-active");
        active.setStartTime(start);
        when(agentDutyLeaseService.getActiveLease(AGENT_ID)).thenReturn(active);

        McpToolService.HeartbeatResult result = mcpToolService.heartbeat(AGENT_ID);

        verify(agentDutyLeaseService).adaptiveRenew(AGENT_ID);
        assertThat(result.isOk()).isTrue();
        assertThat(result.getOnDuty()).isTrue();
        // 续租窗口 30 分钟 → 剩余 TTL 应接近 1800s
        assertThat(result.getRemainingTtlSeconds()).isGreaterThan(1700L).isLessThanOrEqualTo(1800L);
    }

    @Test
    @DisplayName("无 ACTIVE 租约时续租路径安全 no-op（adaptiveRenew 返回 null，工具调用不受影响）")
    void shouldNotRenewLeaseWithoutActiveLease() {
        // 无租约不自动打卡的语义由 adaptiveRenew 内部保证（返回 null 不续约），
        // McpToolService 只负责顺带调用，不自行判断租约存在性
        when(agentDutyLeaseService.adaptiveRenew(AGENT_ID)).thenReturn(null);
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of());

        McpToolService.PullTasksResult result = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        assertThat(result.getMessages()).isEmpty();
        verify(agentDutyLeaseService).adaptiveRenew(AGENT_ID);
    }

    @Test
    @DisplayName("续租异常不阻断工具调用（pullTasks 仍正常返回）")
    void shouldKeepToolResultWhenRenewFails() {
        when(agentInboxService.getUnread(AGENT_ID, 10)).thenReturn(List.of(subTaskInbox(SUB_TASK_ID)));
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(subTask(AGENT_ID));
        when(agentDutyLeaseService.adaptiveRenew(AGENT_ID)).thenThrow(new RuntimeException("renew failed"));

        McpToolService.PullTasksResult result = mcpToolService.pullTasks(AGENT_ID, "EXECUTOR", 10);

        assertThat(result.getMessages()).hasSize(1);
        assertThat(result.getMessages().get(0).getMessageId()).isEqualTo("inbox-" + SUB_TASK_ID);
    }

    @Test
    @DisplayName("认领成功：记录 AGENT_STARTED 事件（外部执行 Turn 起点，G-006 C2）")
    void shouldRecordAgentStartedOnClaimSuccess() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);

        SubTaskSnapshot pending = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .status(SubTaskStatus.PENDING)
                .build();
        SubTaskSnapshot claimed = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.IN_PROGRESS)
                .version(2)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(pending, claimed);
        when(subTaskQueryPort.isReady(SUB_TASK_ID)).thenReturn(true);
        when(subTaskCommandPort.claimAtomic(SUB_TASK_ID, AGENT_ID)).thenReturn(true);

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isTrue();
        // run-{taskId}-1 / turn=1（无 rework/attempt 增量）→ 坐标与内部 Turn 同型
        verify(agentEventRecorder).record(
                eq("run-" + TASK_ID + "-1"),
                eq(TASK_ID), eq(SUB_TASK_ID), eq(1), eq(0),
                eq(AgentEventType.AGENT_STARTED), eq(AGENT_ID),
                eq(Map.of("scenario", "claim")));
    }

    @Test
    @DisplayName("git 任务 gitDispatch 未写入：拒绝 claim，避免绕过派发前置")
    void gitTaskWithoutDispatchCannotBeClaimed() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);
        SubTaskSnapshot pending = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .status(SubTaskStatus.PENDING)
                .context(Map.of())
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(pending);
        when(subTaskQueryPort.isReady(SUB_TASK_ID)).thenReturn(true);
        when(gitTaskContextPort.findContextText(TASK_ID, "repoUrl"))
                .thenReturn("https://gitee.com/acme/repo");

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isFalse();
        assertThat(result.getReason()).isEqualTo("git_dispatch_not_ready");
        verify(subTaskCommandPort, never()).claimAtomic(SUB_TASK_ID, AGENT_ID);
    }

    @Test
    @DisplayName("★已 ASSIGNED 的 git 任务 gitDispatch 未就绪：认领即开工同样被拒")
    void assignedGitTaskWithoutDispatchCannotStartOnClaim() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);
        SubTaskSnapshot assigned = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.ASSIGNED)
                .version(2)
                .context(Map.of())
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(assigned);
        when(gitTaskContextPort.findContextText(TASK_ID, "repoUrl"))
                .thenReturn("https://gitee.com/acme/repo");

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isFalse();
        assertThat(result.getReason()).isEqualTo("git_dispatch_not_ready");
        verify(subTaskCommandPort, never()).start(SUB_TASK_ID);
    }

    @Test
    @DisplayName("★startSubTask 对 git 任务同样要求 gitDispatch 就绪")
    void startSubTaskRejectsWhenDispatchNotReady() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("startSubTask"))).thenReturn(true);
        SubTaskSnapshot assigned = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.ASSIGNED)
                .version(2)
                .context(Map.of())
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(assigned);
        when(gitTaskContextPort.findContextText(TASK_ID, "repoUrl"))
                .thenReturn("https://gitee.com/acme/repo");

        McpToolService.StartSubTaskResult result = mcpToolService.startSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isStarted()).isFalse();
        assertThat(result.getReason()).isEqualTo("git_dispatch_not_ready");
        verify(subTaskCommandPort, never()).start(SUB_TASK_ID);
    }

    @Test
    @DisplayName("已归属自己（ASSIGNED）幂等认领：不重复埋点，但顺带推进 IN_PROGRESS（防超时回收）")
    void shouldNotRecordEventOnIdempotentClaim() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);

        SubTaskSnapshot mine = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.ASSIGNED)
                .version(2)
                .build();
        SubTaskSnapshot started = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.IN_PROGRESS)
                .version(3)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(mine, started);

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isTrue();
        assertThat(result.getVersion()).isEqualTo(3);
        // ★修复断言：ASSIGNED 幂等分支必须推进 IN_PROGRESS，否则会被超时巡检误收
        verify(subTaskCommandPort).start(SUB_TASK_ID);
        verifyNoInteractions(agentEventRecorder);
    }

    @Test
    @DisplayName("已归属自己（IN_PROGRESS）幂等认领：不重复推进状态（start 不二次调用）")
    void shouldNotReStartWhenAlreadyInProgress() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);

        SubTaskSnapshot inProgress = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.IN_PROGRESS)
                .version(5)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(inProgress);

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isTrue();
        assertThat(result.getVersion()).isEqualTo(5);
        // 已是 IN_PROGRESS 不应再次 start（避免无谓的状态机/乐观锁写）
        verify(subTaskCommandPort, never()).start(SUB_TASK_ID);
        verifyNoInteractions(agentEventRecorder);
    }

    @Test
    @DisplayName("他人已认领：认领未成功不埋点")
    void shouldNotRecordEventWhenClaimedByOther() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);

        SubTaskSnapshot others = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .assignedAgentId(OTHER_AGENT)
                .status(SubTaskStatus.PENDING)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(others);

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isFalse();
        assertThat(result.getReason()).isEqualTo("already_claimed_by_other");
        verifyNoInteractions(agentEventRecorder);
    }

    @Test
    @DisplayName("事件记录失败：write-only 降级不阻断认领")
    void shouldNotFailClaimWhenEventRecordThrows() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);

        SubTaskSnapshot pending = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .status(SubTaskStatus.PENDING)
                .build();
        SubTaskSnapshot claimed = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.IN_PROGRESS)
                .version(3)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(pending, claimed);
        when(subTaskQueryPort.isReady(SUB_TASK_ID)).thenReturn(true);
        when(subTaskCommandPort.claimAtomic(SUB_TASK_ID, AGENT_ID)).thenReturn(true);
        doThrow(new RuntimeException("event db down"))
                .when(agentEventRecorder)
                .record(any(), any(), any(), anyInt(), anyInt(), any(), any(), any());

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isTrue();
        assertThat(result.getVersion()).isEqualTo(3);
    }

    // ══════════════════════════════════════════════════════════════
    //  getSubTaskDetail 子任务详情（验收标准 / 执行边界下发）
    //  ══════════════════════════════════════════════════════════════

    private SubTaskSnapshot detailedSubTask(Long assignedAgentId, SubTaskStatus status) {
        return SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(assignedAgentId)
                .status(status)
                .title("示例子任务")
                .content("执行内容与边界")
                .deliverable("交付物")
                .acceptance("验收标准：运行 X 输出 Y")
                .constraints("不得修改对外接口签名")
                .context(Map.of(
                        SubTaskContextKeys.REQUIREMENT_REFS, List.of("R-001", "AC-001"),
                        SubTaskContextKeys.PLAN_REFS, Map.of("planVersion", 2, "baseSha", "abc123"),
                        SubTaskContextKeys.EVIDENCE_REFS, List.of("abc:pom.xml:1"),
                        SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED, "AUTOMATED",
                        SubTaskContextKeys.ACCEPTANCE_COMMAND, Map.of("cmd", "mvn test", "verifiesCode", true)))
                .priority("HIGH")
                .reworkCount(1)
                .uncertainties(List.of(
                        new UncertaintySnapshot("UNCONFIRMED", "存量调用方是否受影响未确认", false)))
                .dependsOn(List.of(11L))
                .build();
    }

    @Test
    @DisplayName("getSubTaskDetail：本人名下子任务返回全文，技能为合并清单")
    void shouldReturnFullDetailForAssignedSubTask() throws Exception {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("getSubTaskDetail"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID))
                .thenReturn(detailedSubTask(AGENT_ID, SubTaskStatus.IN_PROGRESS));
        when(subTaskQueryPort.mergeSkills(SUB_TASK_ID)).thenReturn(List.of("eng-doc-standard", "shell"));

        McpToolService.SubTaskDetail detail = mcpToolService.getSubTaskDetail(AGENT_ID, SUB_TASK_ID);

        assertThat(detail.getSubTaskId()).isEqualTo(SUB_TASK_ID);
        assertThat(detail.getTaskId()).isEqualTo(TASK_ID);
        // A-3（ADR-009 §8.7）：conversationGroupId = taskId 最小投影（对外 A2A 面映射为 contextId）
        assertThat(detail.getConversationGroupId()).isEqualTo(TASK_ID);
        // wire 契约：Java 字段用内部名，JSON 键必须是 A2A 契约名 contextId
        // （不加 @JsonProperty 时序列化结果是 conversationGroupId，文档说的「对外保名」在 wire 上就不成立）
        String wire = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(detail);
        assertThat(wire).contains("\"contextId\":" + TASK_ID);
        assertThat(wire).doesNotContain("conversationGroupId");
        assertThat(detail.getContent()).isEqualTo("执行内容与边界");
        assertThat(detail.getDeliverable()).isEqualTo("交付物");
        assertThat(detail.getAcceptance()).isEqualTo("验收标准：运行 X 输出 Y");
        assertThat(detail.getAcceptanceKind()).isEqualTo("AUTOMATED");
        assertThat(detail.getAcceptanceCommand()).containsEntry("cmd", "mvn test");
        assertThat(detail.getRequirementRefs()).containsExactly("R-001", "AC-001");
        assertThat(detail.getPlanRefs().getPlanVersion()).isEqualTo(2);
        assertThat(detail.getPlanRefs().getBaseSha()).isEqualTo("abc123");
        assertThat(detail.getEvidenceRefs()).containsExactly("abc:pom.xml:1");
        assertThat(detail.getConstraints()).isEqualTo("不得修改对外接口签名");
        assertThat(detail.getUncertainties()).extracting(UncertaintySnapshot::kind)
                .containsExactly("UNCONFIRMED");
        assertThat(detail.getRequiredSkills()).containsExactly("eng-doc-standard", "shell");
        assertThat(detail.getPriority()).isEqualTo("HIGH");
        assertThat(detail.getStatus()).isEqualTo("IN_PROGRESS");
        assertThat(detail.getContract()).isFalse();
        assertThat(detail.getDependsOn()).containsExactly(11L);
        assertThat(detail.getReworkCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("getSubTaskDetail：未分配且 PENDING（可认领）放行；mergeSkills 返回 null 回落空列表")
    void shouldAllowClaimablePendingSubTask() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("getSubTaskDetail"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID))
                .thenReturn(detailedSubTask(null, SubTaskStatus.PENDING));

        McpToolService.SubTaskDetail detail = mcpToolService.getSubTaskDetail(AGENT_ID, SUB_TASK_ID);

        assertThat(detail.getSubTaskId()).isEqualTo(SUB_TASK_ID);
        assertThat(detail.getAcceptance()).isEqualTo("验收标准：运行 X 输出 Y");
        assertThat(detail.getRequiredSkills()).isEmpty();
    }

    @Test
    @DisplayName("getSubTaskDetail：已转给他人的子任务拒绝下发（不泄露在办任务）")
    void shouldRejectSubTaskAssignedToOtherAgent() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("getSubTaskDetail"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID))
                .thenReturn(detailedSubTask(OTHER_AGENT, SubTaskStatus.IN_PROGRESS));

        assertThatThrownBy(() -> mcpToolService.getSubTaskDetail(AGENT_ID, SUB_TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权查看该子任务");
    }

    @Test
    @DisplayName("getSubTaskDetail：子任务不存在抛 BizException")
    void shouldRejectMissingSubTask() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("getSubTaskDetail"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(null);

        assertThatThrownBy(() -> mcpToolService.getSubTaskDetail(AGENT_ID, SUB_TASK_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("子任务不存在");
    }

    @Test
    @DisplayName("claimSubTask：认领成功返回体内联子任务详情（验收标准随认领下发）")
    void shouldInlineDetailOnClaimSuccess() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);
        SubTaskSnapshot pending = detailedSubTask(null, SubTaskStatus.PENDING);
        SubTaskSnapshot claimed = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.ASSIGNED)
                .title("示例子任务")
                .content("执行内容与边界")
                .deliverable("交付物")
                .acceptance("验收标准：运行 X 输出 Y")
                .constraints("不得修改对外接口签名")
                .priority("HIGH")
                .reworkCount(1)
                .version(2)
                .uncertainties(List.of(
                        new UncertaintySnapshot("UNCONFIRMED", "存量调用方是否受影响未确认", false)))
                .dependsOn(List.of(11L))
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(pending, claimed);
        when(subTaskQueryPort.isReady(SUB_TASK_ID)).thenReturn(true);
        when(subTaskCommandPort.claimAtomic(SUB_TASK_ID, AGENT_ID)).thenReturn(true);

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isTrue();
        assertThat(result.getVersion()).isEqualTo(2);
        assertThat(result.getDetail()).isNotNull();
        assertThat(result.getDetail().getContent()).isEqualTo("执行内容与边界");
        assertThat(result.getDetail().getAcceptance()).isEqualTo("验收标准：运行 X 输出 Y");
        assertThat(result.getDetail().getConstraints()).isEqualTo("不得修改对外接口签名");
    }

    @Test
    @DisplayName("claimSubTask：前置未全部 DONE → claimed=false + dependency_not_ready（P0-1 依赖门禁）")
    void shouldRejectClaimWhenDependencyNotReady() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);
        SubTaskSnapshot pending = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .status(SubTaskStatus.PENDING)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(pending);
        when(subTaskQueryPort.isReady(SUB_TASK_ID)).thenReturn(false);

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isOk()).isTrue();
        assertThat(result.isClaimed()).isFalse();
        assertThat(result.getReason()).isEqualTo("dependency_not_ready");
        // 门禁为读侧前置校验：未就绪不得进入原子认领，也不得埋点
        verify(subTaskCommandPort, never()).claimAtomic(eq(SUB_TASK_ID), eq(AGENT_ID));
        verifyNoInteractions(agentEventRecorder);
    }

    @Test
    @DisplayName("claimSubTask：抢不到（已归属他人）不下发详情")
    void shouldNotLeakDetailWhenClaimLost() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID))
                .thenReturn(detailedSubTask(OTHER_AGENT, SubTaskStatus.IN_PROGRESS));

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isFalse();
        assertThat(result.getDetail()).isNull();
    }

    // ══════════════════════════════════════════════════════════════
    //  claimSubTask 认领准入闸门（P1 权限绕过修复）
    //  口径与自动派发链同源（白名单 + required_skills），此前 MCP 链未校验
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("claimSubTask：执行者白名单外 → claimed=false + not_in_executor_whitelist，不入原子认领并落拒绝事件")
    void shouldRejectClaimWhenAgentNotInExecutorWhitelist() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);
        SubTaskSnapshot pending = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .status(SubTaskStatus.PENDING)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(pending);
        // 白名单只钉 999，当前认领者 AGENT_ID=1 在白名单外
        when(subTaskQueryPort.claimConstraint(SUB_TASK_ID))
                .thenReturn(SubTaskClaimConstraint.of(List.of(OTHER_AGENT), List.of()));

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isOk()).isTrue();
        assertThat(result.isClaimed()).isFalse();
        assertThat(result.getReason()).isEqualTo("not_in_executor_whitelist");
        // 白名单外不得进入原子认领，也不得埋 AGENT_STARTED
        verify(subTaskCommandPort, never()).claimAtomic(eq(SUB_TASK_ID), eq(AGENT_ID));
        verifyNoInteractions(agentEventRecorder);
        // 可观测：拒绝必须落 timeline，否则前端「点了没反应」
        verify(taskTimelinePort).recordEvent(
                eq(TASK_ID), eq(SUB_TASK_ID), eq("sub_task_claim_rejected"),
                eq(AgentRole.SYSTEM), eq(AGENT_ID), anyMap());
    }

    @Test
    @DisplayName("claimSubTask：必需技能不匹配 → claimed=false + skill_not_matched")
    void shouldRejectClaimWhenSkillNotMatched() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);
        SubTaskSnapshot pending = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .status(SubTaskStatus.PENDING)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(pending);
        // 无白名单，但要求技能 eng-verification；setUp 的 Agent 无 skills ⇒ 不匹配
        when(subTaskQueryPort.claimConstraint(SUB_TASK_ID))
                .thenReturn(SubTaskClaimConstraint.of(List.of(), List.of("eng-verification")));

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isFalse();
        assertThat(result.getReason()).isEqualTo("skill_not_matched");
        verify(subTaskCommandPort, never()).claimAtomic(eq(SUB_TASK_ID), eq(AGENT_ID));
        verify(taskTimelinePort).recordEvent(
                eq(TASK_ID), eq(SUB_TASK_ID), eq("sub_task_claim_rejected"),
                eq(AgentRole.SYSTEM), eq(AGENT_ID), anyMap());
    }

    @Test
    @DisplayName("claimSubTask：无约束（claimConstraint 返回 null）→ 放行，正常原子认领")
    void shouldAllowClaimWhenNoConstraint() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);
        SubTaskSnapshot pending = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .status(SubTaskStatus.PENDING)
                .build();
        SubTaskSnapshot claimed = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.IN_PROGRESS)
                .version(2)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(pending, claimed);
        when(subTaskQueryPort.claimConstraint(SUB_TASK_ID)).thenReturn(null);
        when(subTaskQueryPort.isReady(SUB_TASK_ID)).thenReturn(true);
        when(subTaskCommandPort.claimAtomic(SUB_TASK_ID, AGENT_ID)).thenReturn(true);

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isClaimed()).isTrue();
        verify(subTaskCommandPort).claimAtomic(eq(SUB_TASK_ID), eq(AGENT_ID));
        verify(taskTimelinePort, never()).recordEvent(
                any(), any(), eq("sub_task_claim_rejected"), any(), any(), anyMap());
    }

    @Test
    @DisplayName("claimSubTask：原子占位失败且已被他人赋主 → already_claimed_by_other（Paperclip 409，勿重试换活）")
    void shouldSplitRaceReasonWhenStillPending() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);
        SubTaskSnapshot pending = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .status(SubTaskStatus.PENDING)
                .build();
        SubTaskSnapshot claimedByOther = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(OTHER_AGENT)
                .status(SubTaskStatus.ASSIGNED)
                .build();
        // 首次读取 = PENDING；claimAtomic 失败后重读：已被并发方赋主（assigned_agent_id 非空且非我）
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(pending, claimedByOther);
        when(subTaskQueryPort.claimConstraint(SUB_TASK_ID)).thenReturn(null);
        when(subTaskQueryPort.isReady(SUB_TASK_ID)).thenReturn(true);
        when(subTaskCommandPort.claimAtomic(SUB_TASK_ID, AGENT_ID)).thenReturn(false);

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isOk()).isTrue();
        assertThat(result.isClaimed()).isFalse();
        // 409 语义：已被他人抢占 → 客户端应换活，不得重试
        assertThat(result.getReason()).isEqualTo("already_claimed_by_other");
        // 归因不埋 AGENT_STARTED（未认领成功）
        verifyNoInteractions(agentEventRecorder);
    }

    @Test
    @DisplayName("claimSubTask：原子占位失败且状态已变（归属非他人）→ invalid_status:XXX（状态非法，勿盲目重试）")
    void shouldSplitRaceReasonWhenStatusChanged() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("claimSubTask"))).thenReturn(true);
        SubTaskSnapshot pending = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .status(SubTaskStatus.PENDING)
                .build();
        // 状态已变（DONE）但归属非他人（未分配）→ 非抢占，属「状态非法」类
        SubTaskSnapshot done = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(null)
                .status(SubTaskStatus.DONE)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(pending, done);
        when(subTaskQueryPort.claimConstraint(SUB_TASK_ID)).thenReturn(null);
        when(subTaskQueryPort.isReady(SUB_TASK_ID)).thenReturn(true);
        when(subTaskCommandPort.claimAtomic(SUB_TASK_ID, AGENT_ID)).thenReturn(false);

        McpToolService.ClaimSubTaskResult result = mcpToolService.claimSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isOk()).isTrue();
        assertThat(result.isClaimed()).isFalse();
        assertThat(result.getReason()).isEqualTo("invalid_status:DONE");
        verifyNoInteractions(agentEventRecorder);
    }

    // ══════════════════════════════════════════════════════════════
    //  getSubTaskDetail 附件可发现性（P1-4-b）
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("getSubTaskDetail：内联 ACTIVE 附件清单（P1-4-b 可发现性）")
    void shouldInlineActiveAttachmentsInDetail() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("getSubTaskDetail"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID))
                .thenReturn(detailedSubTask(AGENT_ID, SubTaskStatus.IN_PROGRESS));
        AttachmentRef attachment = new AttachmentRef(9001L, "报告.md", null, "text/markdown", 2048L,
                AttachmentStatus.ACTIVE, true);
        when(attachmentPort.listActive(SUB_TASK_ID)).thenReturn(List.of(attachment));

        McpToolService.SubTaskDetail detail = mcpToolService.getSubTaskDetail(AGENT_ID, SUB_TASK_ID);

        assertThat(detail.getAttachments()).hasSize(1);
        assertThat(detail.getAttachments().get(0).getAttachmentId()).isEqualTo(9001L);
        assertThat(detail.getAttachments().get(0).getFileName()).isEqualTo("报告.md");
        assertThat(detail.getAttachments().get(0).getLoadable()).isTrue();
        // P1-7：执行记录查询在 mock 下不可用（降级路径），contributors 至少含当前执行者
        assertThat(detail.getContributors()).contains(AGENT_ID);
    }

    @Test
    @DisplayName("getSubTaskDetail：无附件时返回空清单（不阻断详情下发）")
    void shouldReturnEmptyAttachmentsWhenNone() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("getSubTaskDetail"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID))
                .thenReturn(detailedSubTask(AGENT_ID, SubTaskStatus.IN_PROGRESS));
        when(attachmentPort.listActive(SUB_TASK_ID)).thenReturn(List.of());

        McpToolService.SubTaskDetail detail = mcpToolService.getSubTaskDetail(AGENT_ID, SUB_TASK_ID);

        assertThat(detail.getAttachments()).isEmpty();
    }

    // ══════════════════════════════════════════════════════════════
    //  startSubTask 开工/返工出口（P0-2）
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("startSubTask：归属者 REWORK → 推进 IN_PROGRESS（P0-2 返工出口）")
    void shouldStartReworkSubTaskByOwner() {
        SubTaskSnapshot rework = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.REWORK)
                .version(7)
                .build();
        SubTaskSnapshot started = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.IN_PROGRESS)
                .version(8)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(rework, started);

        McpToolService.StartSubTaskResult result = mcpToolService.startSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isOk()).isTrue();
        assertThat(result.isStarted()).isTrue();
        assertThat(result.getStatus()).isEqualTo("IN_PROGRESS");
        assertThat(result.getVersion()).isEqualTo(8);
        verify(subTaskCommandPort).start(eq(SUB_TASK_ID));
    }

    @Test
    @DisplayName("startSubTask：非归属者被拒（not_task_owner），不得推进状态")
    void shouldRejectStartWhenNotOwner() {
        SubTaskSnapshot others = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .assignedAgentId(OTHER_AGENT)
                .status(SubTaskStatus.REWORK)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(others);

        McpToolService.StartSubTaskResult result = mcpToolService.startSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isOk()).isFalse();
        assertThat(result.isStarted()).isFalse();
        assertThat(result.getReason()).isEqualTo("not_task_owner");
        verify(subTaskCommandPort, never()).start(eq(SUB_TASK_ID));
    }

    @Test
    @DisplayName("startSubTask：已是 IN_PROGRESS 幂等返回成功")
    void shouldReturnIdempotentWhenAlreadyInProgress() {
        SubTaskSnapshot running = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.IN_PROGRESS)
                .version(9)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(running);

        McpToolService.StartSubTaskResult result = mcpToolService.startSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isOk()).isTrue();
        assertThat(result.isStarted()).isTrue();
        verify(subTaskCommandPort, never()).start(eq(SUB_TASK_ID));
    }

    @Test
    @DisplayName("startSubTask：非法状态（如 DONE）被拒（invalid_status）")
    void shouldRejectStartWhenInvalidStatus() {
        SubTaskSnapshot done = SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.DONE)
                .build();
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(done);

        McpToolService.StartSubTaskResult result = mcpToolService.startSubTask(AGENT_ID, SUB_TASK_ID);

        assertThat(result.isOk()).isFalse();
        assertThat(result.getReason()).isEqualTo("invalid_status:DONE");
        verify(subTaskCommandPort, never()).start(eq(SUB_TASK_ID));
    }

    // ══════════════════════════════════════════════════════════════
    //  submitResult：外部执行者 token 回报（B5.1 / G-008 盲区收口）
    //  ══════════════════════════════════════════════════════════════

    private SubTaskSnapshot inProgressSubTask() {
        return SubTaskSnapshot.builder()
                .id(SUB_TASK_ID)
                .taskId(TASK_ID)
                .assignedAgentId(AGENT_ID)
                .status(SubTaskStatus.IN_PROGRESS)
                .build();
    }

    @Test
    @DisplayName("submitResult：外部执行者回报 tokenUsage → 原样透传进 ExecutionResultReport（B5.1 成本观测数据前置）")
    void shouldPassReportedTokenUsageToHandler() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("submitResult"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(inProgressSubTask());
        ExecutionResultHandler.ExecutionResultApplyResult applied =
                new ExecutionResultHandler.ExecutionResultApplyResult();
        applied.setApplied(true);
        applied.setStatus("DONE");
        when(executionResultHandler.handleReport(any())).thenReturn(applied);

        McpToolService.SubmitResultResult result = mcpToolService.submitResult(
                AGENT_ID, SUB_TASK_ID, "rid-token", true, "产出正文", null, "stop", 12345, null);

        assertThat(result.isOk()).isTrue();
        assertThat(result.isAccepted()).isTrue();
        ArgumentCaptor<ExecutionResultReport> captor = ArgumentCaptor.forClass(ExecutionResultReport.class);
        verify(executionResultHandler).handleReport(captor.capture());
        ExecutionResultReport report = captor.getValue();
        // 外部 CLI_CLIENT 执行者的 token 全盲（G-008）在 B5.1 收口：回报值原样入链路
        assertThat(report.getTokenUsage()).isEqualTo(12345);
        assertThat(report.getSource()).isEqualTo("EXTERNAL");
        assertThat(report.getExecutorName()).isEqualTo("cli_client");
    }

    @Test
    @DisplayName("submitResult：被接受后平台自动补写 delivery 活动日志（不依赖 Agent 主动上报）")
    void shouldAutoRecordDeliveryActivityAfterAcceptedSubmission() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("submitResult"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(inProgressSubTask());
        ExecutionResultHandler.ExecutionResultApplyResult applied =
                new ExecutionResultHandler.ExecutionResultApplyResult();
        applied.setApplied(true);
        applied.setStatus("REVIEW");
        when(executionResultHandler.handleReport(any())).thenReturn(applied);

        mcpToolService.submitResult(
                AGENT_ID, SUB_TASK_ID, "rid-auto", true, "交付正文内容", null, "stop", null, null);

        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        // 2026-10-21：活动日志改为独立事务写入（REQUIRES_NEW），断言点随之下移到 Recorder
        verify(submissionActivityRecorder).recordInNewTx(eq(AGENT_ID), eq("delivery"), eq("INFO"),
                eq("platform"), eq(SUB_TASK_ID), detail.capture());
        verifyNoInteractions(activityLogService);
        assertThat(detail.getValue()).containsEntry("accepted", true);
        assertThat(detail.getValue()).containsEntry("resultId", "rid-auto");
        // 输出摘要截断入库（活动流是列表视图，不塞全文）
        assertThat(String.valueOf(detail.getValue().get("outputPreview"))).contains("交付正文内容");
    }

    @Test
    @DisplayName("submitResult：幂等重放不重复写活动日志（防活动流刷屏）")
    void shouldSkipActivityOnIdempotentReplay() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("submitResult"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(inProgressSubTask());
        ExecutionResultHandler.ExecutionResultApplyResult idem =
                new ExecutionResultHandler.ExecutionResultApplyResult();
        idem.setApplied(false);
        idem.setIdempotent(true);
        when(executionResultHandler.handleReport(any())).thenReturn(idem);

        mcpToolService.submitResult(
                AGENT_ID, SUB_TASK_ID, "rid-dup", true, "重复提交", null, "stop", null, null);

        // 2026-10-21：断言点随独立事务写入器下移——否则该断言恒真（假绿）
        verify(submissionActivityRecorder, never()).recordInNewTx(anyLong(), anyString(), anyString(),
                anyString(), any(), any());
    }

    @Test
    @DisplayName("submitResult：活动日志写失败不影响提交结果（best-effort 旁路）")
    void shouldNotFailSubmissionWhenActivityWriteFails() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("submitResult"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(inProgressSubTask());
        ExecutionResultHandler.ExecutionResultApplyResult applied =
                new ExecutionResultHandler.ExecutionResultApplyResult();
        applied.setApplied(true);
        applied.setStatus("REVIEW");
        when(executionResultHandler.handleReport(any())).thenReturn(applied);
        // void 方法不能用 when(...).thenThrow(...)，须用 doThrow(...).when(mock).xxx(...)
        doThrow(new RuntimeException("db down")).when(submissionActivityRecorder)
                .recordInNewTx(anyLong(), anyString(), anyString(), anyString(), any(), any());

        McpToolService.SubmitResultResult result = mcpToolService.submitResult(
                AGENT_ID, SUB_TASK_ID, "rid-err", true, "正文", null, "stop", null, null);

        assertThat(result.isOk()).isTrue();
        assertThat(result.isAccepted()).isTrue();
    }

    @Test
    @DisplayName("submitResult：未回报 tokenUsage（null）→ 与旧协议行为完全一致（防回归）")
    void shouldKeepLegacyNullTokenUsageWhenNotReported() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("submitResult"))).thenReturn(true);
        when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(inProgressSubTask());
        ExecutionResultHandler.ExecutionResultApplyResult applied =
                new ExecutionResultHandler.ExecutionResultApplyResult();
        applied.setApplied(true);
        applied.setStatus("DONE");
        when(executionResultHandler.handleReport(any())).thenReturn(applied);

        mcpToolService.submitResult(
                AGENT_ID, SUB_TASK_ID, "rid-legacy", true, "产出正文", null, "stop", null, null);

        ArgumentCaptor<ExecutionResultReport> captor = ArgumentCaptor.forClass(ExecutionResultReport.class);
        verify(executionResultHandler).handleReport(captor.capture());
        assertThat(captor.getValue().getTokenUsage()).isNull();
    }

    // ──────────────────────────────────────────────────────────────
    //  submitResult.parts：协议适配层拒收（ADR-009 §8.6 用户口径①）
    //  落点判据：拒收必须在 McpToolServiceImpl（三通道公共入口），
    //  不许进 ExecutionResultHandler.handleReport（内外链共用点）。
    // ──────────────────────────────────────────────────────────────

    private static ExecutionPart partOf(String type, String text, String data) {
        ExecutionPart part = new ExecutionPart();
        part.setType(type);
        part.setText(text);
        part.setData(data);
        return part;
    }

    @Test
    @DisplayName("parts：file 分片 → 400 显式拒收（提示先 uploadArtifact，不静默丢弃）")
    void shouldRejectFilePart() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("submitResult"))).thenReturn(true);

        assertThatThrownBy(() -> mcpToolService.submitResult(AGENT_ID, SUB_TASK_ID, "rid-file",
                true, "正文", null, "stop", null,
                List.of(partOf(ExecutionPart.TYPE_FILE, null, null))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("file 分片")
                .hasMessageContaining("uploadArtifact");
    }

    @Test
    @DisplayName("parts：未知 type → 400（本批只收 text / data）")
    void shouldRejectUnknownPartType() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("submitResult"))).thenReturn(true);

        assertThatThrownBy(() -> mcpToolService.submitResult(AGENT_ID, SUB_TASK_ID, "rid-unknown",
                true, "正文", null, "stop", null,
                List.of(partOf("video", null, null))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("type 不支持");
    }

    @Test
    @DisplayName("parts：单分片正文超 64k → 400（超限拒收，不静默截断）")
    void shouldRejectOversizedPartBody() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("submitResult"))).thenReturn(true);
        String tooLong = "a".repeat(com.helloai.core.shared.util.AttachmentContentPolicy.OUTPUT_SUMMARY_LIMIT + 1);

        assertThatThrownBy(() -> mcpToolService.submitResult(AGENT_ID, SUB_TASK_ID, "rid-long",
                true, "正文", null, "stop", null,
                List.of(partOf(ExecutionPart.TYPE_TEXT, tooLong, null))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("超长");
    }

    @Test
    @DisplayName("parts：分片数超上限 → 400（防 JSONB 行失控）")
    void shouldRejectTooManyParts() {
        when(agentMcpServerService.isToolEnabled(eq(AGENT_ID), eq("submitResult"))).thenReturn(true);
        List<ExecutionPart> parts = new java.util.ArrayList<>();
        for (int i = 0; i <= ExecutionPart.MAX_PARTS; i++) {
            parts.add(partOf(ExecutionPart.TYPE_TEXT, "p" + i, null));
        }

        assertThatThrownBy(() -> mcpToolService.submitResult(AGENT_ID, SUB_TASK_ID, "rid-many",
                true, "正文", null, "stop", null, parts))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("parts 数量超限");
    }

    // ══════════════════════════════════════════════════════════════
    //  WakeReason.resolve 纯函数映射（Paperclip 阶段一·2）
    //  ══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("WakeReason.resolve：review.* 前缀 → comment_mentioned")
    void shouldMapReviewPrefixToCommentMentioned() {
        assertThat(McpToolService.WakeReason.resolve("review.requested")).isEqualTo("comment_mentioned");
        assertThat(McpToolService.WakeReason.resolve("review.commented")).isEqualTo("comment_mentioned");
    }

    @Test
    @DisplayName("WakeReason.resolve：reassigned → retry，null/空 → none")
    void shouldMapReassignedAndEmptyInputs() {
        assertThat(McpToolService.WakeReason.resolve("sub_task.reassigned")).isEqualTo("retry");
        assertThat(McpToolService.WakeReason.resolve(null)).isEqualTo("none");
        assertThat(McpToolService.WakeReason.resolve("")).isEqualTo("none");
        assertThat(McpToolService.WakeReason.resolve("  ")).isEqualTo("none");
    }

    // ══════════════════════════════════════════════════════════════
    //  cancelSubTask（ADR-009 A-1）：归属 + 非终态校验，失败抛 BizException(400)
    //  ══════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("cancelSubTask（ADR-009 A-1）")
    class CancelSubTask {

        private SubTaskSnapshot owned(SubTaskStatus status, int version) {
            return SubTaskSnapshot.builder()
                    .id(SUB_TASK_ID).taskId(TASK_ID).assignedAgentId(AGENT_ID)
                    .status(status).version(version).build();
        }

        @Test
        @DisplayName("成功：归属自己的 IN_PROGRESS → CANCELLED，委派 port.cancel 并回读最新 version")
        void cancelOwnedInProgress() {
            when(subTaskQueryPort.findById(SUB_TASK_ID))
                    .thenReturn(owned(SubTaskStatus.IN_PROGRESS, 3))
                    .thenReturn(owned(SubTaskStatus.CANCELLED, 4));

            McpToolService.CancelSubTaskResult r = mcpToolService.cancelSubTask(AGENT_ID, SUB_TASK_ID);

            assertThat(r.isOk()).isTrue();
            assertThat(r.getStatus()).isEqualTo("CANCELLED");
            assertThat(r.getVersion()).isEqualTo(4);
            assertThat(r.getAssignedAgent()).isEqualTo(AGENT_ID);
            assertThat(r.getSubTaskId()).isEqualTo(SUB_TASK_ID);
            verify(subTaskCommandPort).cancel(SUB_TASK_ID);
        }

        @Test
        @DisplayName("非终态（如 REVIEW）均可取消，合法性交由状态机裁决")
        void cancelNonTerminalDelegates() {
            when(subTaskQueryPort.findById(SUB_TASK_ID))
                    .thenReturn(owned(SubTaskStatus.REVIEW, 2))
                    .thenReturn(owned(SubTaskStatus.CANCELLED, 3));

            McpToolService.CancelSubTaskResult r = mcpToolService.cancelSubTask(AGENT_ID, SUB_TASK_ID);

            assertThat(r.isOk()).isTrue();
            verify(subTaskCommandPort).cancel(SUB_TASK_ID);
        }

        @Test
        @DisplayName("子任务不存在 → BizException(400)，不触达 port.cancel")
        void cancelNotFound() {
            when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(null);

            assertThatThrownBy(() -> mcpToolService.cancelSubTask(AGENT_ID, SUB_TASK_ID))
                    .isInstanceOf(BizException.class)
                    .hasFieldOrPropertyWithValue("code", 400)
                    .hasMessageContaining("子任务不存在");
            verify(subTaskCommandPort, never()).cancel(anyLong());
        }

        @Test
        @DisplayName("subTaskId=null → 400 子任务不存在，不触达 port.cancel")
        void cancelNullId() {
            assertThatThrownBy(() -> mcpToolService.cancelSubTask(AGENT_ID, null))
                    .isInstanceOf(BizException.class)
                    .hasFieldOrPropertyWithValue("code", 400)
                    .hasMessageContaining("子任务不存在");
            verify(subTaskCommandPort, never()).cancel(anyLong());
        }

        @Test
        @DisplayName("非归属者（他人名下）→ 400 无权取消，回显真实归属，不触达 port.cancel")
        void cancelNotOwner() {
            SubTaskSnapshot others = SubTaskSnapshot.builder()
                    .id(SUB_TASK_ID).assignedAgentId(OTHER_AGENT)
                    .status(SubTaskStatus.IN_PROGRESS).version(3).build();
            when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(others);

            assertThatThrownBy(() -> mcpToolService.cancelSubTask(AGENT_ID, SUB_TASK_ID))
                    .isInstanceOf(BizException.class)
                    .hasFieldOrPropertyWithValue("code", 400)
                    .hasMessageContaining("无权取消")
                    .hasMessageContaining(String.valueOf(OTHER_AGENT));
            verify(subTaskCommandPort, never()).cancel(anyLong());
        }

        @Test
        @DisplayName("未分配（assignedAgentId=null）→ 400 无权取消")
        void cancelUnassigned() {
            SubTaskSnapshot unassigned = SubTaskSnapshot.builder()
                    .id(SUB_TASK_ID).assignedAgentId(null)
                    .status(SubTaskStatus.PENDING).version(1).build();
            when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(unassigned);

            assertThatThrownBy(() -> mcpToolService.cancelSubTask(AGENT_ID, SUB_TASK_ID))
                    .isInstanceOf(BizException.class)
                    .hasFieldOrPropertyWithValue("code", 400)
                    .hasMessageContaining("无权取消");
            verify(subTaskCommandPort, never()).cancel(anyLong());
        }

        @Test
        @DisplayName("三终态（DONE/CANCELLED/DEAD_LETTER）→ 400 终态不能取消，不触达 port.cancel")
        void cancelTerminalStates() {
            for (SubTaskStatus terminal : List.of(SubTaskStatus.DONE, SubTaskStatus.CANCELLED, SubTaskStatus.DEAD_LETTER)) {
                when(subTaskQueryPort.findById(SUB_TASK_ID)).thenReturn(owned(terminal, 3));
                assertThatThrownBy(() -> mcpToolService.cancelSubTask(AGENT_ID, SUB_TASK_ID))
                        .isInstanceOf(BizException.class)
                        .hasFieldOrPropertyWithValue("code", 400)
                        .hasMessageContaining("终态子任务不能取消");
            }
            verify(subTaskCommandPort, never()).cancel(anyLong());
        }

        @Test
        @DisplayName("工具未启用 → 门面守卫拦截，不触达 port.cancel")
        void cancelToolDisabled() {
            when(agentMcpServerService.isToolEnabled(AGENT_ID, "cancelSubTask")).thenReturn(false);

            assertThatThrownBy(() -> mcpToolService.cancelSubTask(AGENT_ID, SUB_TASK_ID))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("工具未启用");
            verify(subTaskCommandPort, never()).cancel(anyLong());
        }
    }
}
