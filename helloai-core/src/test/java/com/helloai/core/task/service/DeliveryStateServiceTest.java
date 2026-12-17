package com.helloai.core.task.service;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.shared.event.TaskDeliveryReadyForHumanEvent;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.mapper.TaskMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * `GT-15` / `B4-1`：交付状态唯一写入服务——合法矩阵、非法拒绝、幂等、时间线 payload。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DeliveryStateService —— GT-15 交付状态唯一写点")
class DeliveryStateServiceTest {

    private static final Long TASK_ID = 100L;

    @Mock
    private TaskMapper taskMapper;
    @Mock
    private TaskTimelineService taskTimelineService;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private DeliveryStateService service;

    @BeforeEach
    void setUp() {
        service = new DeliveryStateService(taskMapper, taskTimelineService, eventPublisher);
    }

    static Stream<Arguments> legalTransitions() {
        return Stream.of(
                Arguments.of(DeliveryState.NOT_REQUIRED, DeliveryState.PREPARING),
                Arguments.of(DeliveryState.PREPARING, DeliveryState.EXECUTING),
                Arguments.of(DeliveryState.EXECUTING, DeliveryState.INTEGRATING),
                Arguments.of(DeliveryState.INTEGRATING, DeliveryState.VERIFYING),
                Arguments.of(DeliveryState.VERIFYING, DeliveryState.REVIEWING),
                Arguments.of(DeliveryState.REVIEWING, DeliveryState.READY_FOR_HUMAN),
                // 两条旧序兼容边（上线前在途）
                Arguments.of(DeliveryState.REVIEWING, DeliveryState.INTEGRATING),
                Arguments.of(DeliveryState.VERIFYING, DeliveryState.READY_FOR_HUMAN),
                Arguments.of(DeliveryState.READY_FOR_HUMAN, DeliveryState.HUMAN_ACCEPTED),
                Arguments.of(DeliveryState.READY_FOR_HUMAN, DeliveryState.REVIEWING),
                Arguments.of(DeliveryState.READY_FOR_HUMAN, DeliveryState.INTEGRATING),
                Arguments.of(DeliveryState.READY_FOR_HUMAN, DeliveryState.VERIFYING),
                Arguments.of(DeliveryState.NOT_REQUIRED, DeliveryState.DELIVERY_BLOCKED),
                Arguments.of(DeliveryState.PREPARING, DeliveryState.DELIVERY_BLOCKED),
                Arguments.of(DeliveryState.EXECUTING, DeliveryState.DELIVERY_BLOCKED),
                Arguments.of(DeliveryState.REVIEWING, DeliveryState.DELIVERY_BLOCKED),
                Arguments.of(DeliveryState.INTEGRATING, DeliveryState.DELIVERY_BLOCKED),
                Arguments.of(DeliveryState.VERIFYING, DeliveryState.DELIVERY_BLOCKED),
                Arguments.of(DeliveryState.READY_FOR_HUMAN, DeliveryState.DELIVERY_BLOCKED));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("legalTransitions")
    @DisplayName("合法迁移：定点写库一次 + 时间线一条，payload 固定 {from,to,reason}")
    void legalTransition_writesOnceAndRecordsTimeline(DeliveryState from, DeliveryState to) {
        when(taskMapper.selectById(TASK_ID)).thenReturn(task(from));
        when(taskMapper.updateDeliveryState(TASK_ID, to)).thenReturn(1);

        boolean moved = service.moveTo(TASK_ID, to, "test_reason");

        assertThat(moved).isTrue();
        verify(taskMapper).updateDeliveryState(TASK_ID, to);
        ArgumentCaptor<Map<String, Object>> payload = mapCaptor();
        verify(taskTimelineService).recordEvent(eq(TASK_ID), isNull(),
                eq(TimelineEventCode.TASK_DELIVERY_STATE_CHANGED.code()), eq(AgentRole.SYSTEM),
                isNull(), payload.capture());
        assertThat(payload.getValue()).containsOnlyKeys("from", "to", "reason");
        assertThat(payload.getValue())
                .containsEntry("from", from.name())
                .containsEntry("to", to.name())
                .containsEntry("reason", "test_reason");
    }

    @Test
    @DisplayName("幂等：已是目标态直接返回 false，不写库、不刷 update_time、不落时间线")
    void idempotent_sameState_noWriteNoTimeline() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(task(DeliveryState.REVIEWING));

        boolean moved = service.moveTo(TASK_ID, DeliveryState.REVIEWING, "repeat");

        assertThat(moved).isFalse();
        verify(taskMapper, never()).updateDeliveryState(anyLong(), any());
        verify(taskTimelineService, never()).recordEvent(anyLong(), any(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("吸收态 HUMAN_ACCEPTED：任何迁移都拒绝，不写库")
    void absorbingHumanAccepted_rejects() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(task(DeliveryState.HUMAN_ACCEPTED));

        assertThatThrownBy(() -> service.moveTo(TASK_ID, DeliveryState.DELIVERY_BLOCKED, "x"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法交付状态迁移");
        verify(taskMapper, never()).updateDeliveryState(anyLong(), any());
    }

    @Test
    @DisplayName("B4-1 吸收态 DELIVERY_BLOCKED：DELIVERY_BLOCKED -> EXECUTING 视为非法迁移")
    void blockedToExecuting_rejected() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(task(DeliveryState.DELIVERY_BLOCKED));

        assertThatThrownBy(() -> service.moveTo(TASK_ID, DeliveryState.EXECUTING, "rework"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法交付状态迁移");
        verify(taskMapper, never()).updateDeliveryState(anyLong(), any());
        verify(taskTimelineService, never()).recordEvent(anyLong(), any(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("非法跳步：PREPARING -> INTEGRATING 拒绝且不落时间线")
    void illegalSkip_rejected() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(task(DeliveryState.PREPARING));

        assertThatThrownBy(() -> service.moveTo(TASK_ID, DeliveryState.INTEGRATING, "skip"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法交付状态迁移");
        verify(taskMapper, never()).updateDeliveryState(anyLong(), any());
        verify(taskTimelineService, never()).recordEvent(anyLong(), any(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("B-1 新序：EXECUTING -> REVIEWING 已删除，拒绝且不落时间线")
    void executingToReviewing_rejected() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(task(DeliveryState.EXECUTING));

        assertThatThrownBy(() -> service.moveTo(TASK_ID, DeliveryState.REVIEWING, "old_order"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法交付状态迁移");
        verify(taskMapper, never()).updateDeliveryState(anyLong(), any());
        verify(taskTimelineService, never()).recordEvent(anyLong(), any(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("写库未命中（任务已删）：抛 400，不落时间线")
    void updateMiss_throwsWithoutTimeline() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(task(DeliveryState.VERIFYING));
        when(taskMapper.updateDeliveryState(TASK_ID, DeliveryState.REVIEWING)).thenReturn(0);

        assertThatThrownBy(() -> service.moveTo(TASK_ID, DeliveryState.REVIEWING, "review"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("写入未命中");
        verify(taskTimelineService, never()).recordEvent(anyLong(), any(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("moveIfRequired：无 repoUrl 的文档任务静默跳过，不写库")
    void moveIfRequired_documentTask_skipped() {
        Task doc = task(DeliveryState.NOT_REQUIRED);
        doc.setContext(Map.of("title", "doc"));
        when(taskMapper.selectById(TASK_ID)).thenReturn(doc);

        boolean moved = service.moveIfRequired(TASK_ID, DeliveryState.PREPARING, "workspace_binding");

        assertThat(moved).isFalse();
        verify(taskMapper, never()).updateDeliveryState(anyLong(), any());
        verify(taskTimelineService, never()).recordEvent(anyLong(), any(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("moveIfRequired：声明 repoUrl 的存量任务虽为 NOT_REQUIRED 占位也会推进")
    void moveIfRequired_repoTask_advancesFromPlaceholder() {
        Task repo = task(DeliveryState.NOT_REQUIRED);
        repo.setContext(Map.of("repoUrl", "https://gitee.com/acme/repo"));
        when(taskMapper.selectById(TASK_ID)).thenReturn(repo);
        when(taskMapper.updateDeliveryState(TASK_ID, DeliveryState.PREPARING)).thenReturn(1);

        boolean moved = service.moveIfRequired(TASK_ID, DeliveryState.PREPARING, "workspace_binding");

        assertThat(moved).isTrue();
        verify(taskMapper).updateDeliveryState(TASK_ID, DeliveryState.PREPARING);
    }

    @Test
    @DisplayName("迁移到 READY_FOR_HUMAN => 发布待签收事件（交给收尾判据重放）")
    void moveToReadyForHuman_publishesEvent() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(task(DeliveryState.REVIEWING));
        when(taskMapper.updateDeliveryState(TASK_ID, DeliveryState.READY_FOR_HUMAN)).thenReturn(1);

        service.moveTo(TASK_ID, DeliveryState.READY_FOR_HUMAN, "git_published");

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(event.capture());
        assertThat(event.getValue()).isInstanceOf(TaskDeliveryReadyForHumanEvent.class);
        assertThat(((TaskDeliveryReadyForHumanEvent) event.getValue()).getTaskId()).isEqualTo(TASK_ID);
    }

    @Test
    @DisplayName("非 READY_FOR_HUMAN 迁移不发布待签收事件")
    void otherTransition_doesNotPublishReadyEvent() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(task(DeliveryState.READY_FOR_HUMAN));
        when(taskMapper.updateDeliveryState(TASK_ID, DeliveryState.HUMAN_ACCEPTED)).thenReturn(1);

        service.moveTo(TASK_ID, DeliveryState.HUMAN_ACCEPTED, "HUMAN_ACCEPTED");

        verify(eventPublisher, never()).publishEvent(any(Object.class));
    }

    @Test
    @DisplayName("moveTo：任务不存在 => 400")
    void moveTo_missingTask_throws() {
        when(taskMapper.selectById(TASK_ID)).thenReturn(null);

        assertThatThrownBy(() -> service.moveTo(TASK_ID, DeliveryState.PREPARING, "x"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("任务不存在");
    }

    @Test
    @DisplayName("FIX-3：受控恢复专用出口仅允许 DELIVERY_BLOCKED -> READY_FOR_HUMAN，并写审计事件")
    void recoverBlockedToReadyWritesAuditAndPublishesEvent() {
        Task blocked = task(DeliveryState.DELIVERY_BLOCKED);
        blocked.setContext(Map.of("repoUrl", "https://example.com/repo.git"));
        when(taskMapper.selectById(TASK_ID)).thenReturn(blocked);
        when(taskMapper.updateDeliveryState(TASK_ID, DeliveryState.READY_FOR_HUMAN)).thenReturn(1);

        boolean recovered = service.recoverBlockedToReadyForHuman(TASK_ID, "RERUN_LATEST_PUBLISHED:abc");

        assertThat(recovered).isTrue();
        verify(taskMapper).updateDeliveryState(TASK_ID, DeliveryState.READY_FOR_HUMAN);
        ArgumentCaptor<Map<String, Object>> payload = mapCaptor();
        verify(taskTimelineService).recordEvent(eq(TASK_ID), isNull(),
                eq(TimelineEventCode.TASK_DELIVERY_STATE_CHANGED.code()), eq(AgentRole.SYSTEM),
                isNull(), payload.capture());
        assertThat(payload.getValue()).containsEntry("from", "DELIVERY_BLOCKED")
                .containsEntry("to", "READY_FOR_HUMAN")
                .containsEntry("reason", "RERUN_LATEST_PUBLISHED:abc");
        verify(eventPublisher).publishEvent(any(TaskDeliveryReadyForHumanEvent.class));
    }

    private static Task task(DeliveryState state) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setDeliveryState(state);
        return task;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<Map<String, Object>> mapCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
    }
}
