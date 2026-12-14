package com.helloai.core.task.listener;

import com.helloai.core.shared.event.WorkspaceQueueResumeEvent;
import com.helloai.core.task.service.TaskWorkspaceQueueService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * `GT-14-D` 监听器只负责「异常不穿透」：循环继续语义在 service 层
 * （`TaskWorkspaceQueueServiceImplTest#dispatchResumed_firstSubTaskThrows_secondStillDispatched`）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("WorkspaceQueueResumeListener —— 异步派发兜底")
class WorkspaceQueueResumeListenerTest {

    @Mock
    private TaskWorkspaceQueueService taskWorkspaceQueueService;

    private WorkspaceQueueResumeListener listener;

    @BeforeEach
    void setUp() {
        listener = new WorkspaceQueueResumeListener(taskWorkspaceQueueService);
    }

    @Test
    @DisplayName("onResumed：service 抛异常被吞掉；空事件 / 空 taskId 零调用")
    void onResumed_serviceThrows_swallowed() {
        WorkspaceQueueResumeEvent event = new WorkspaceQueueResumeEvent(7L, 1L, "manual_release");
        doThrow(new RuntimeException("clone failed")).when(taskWorkspaceQueueService).dispatchResumed(7L);

        assertThatCode(() -> listener.onResumed(event)).doesNotThrowAnyException();
        verify(taskWorkspaceQueueService).dispatchResumed(7L);

        listener.onResumed(null);
        listener.onResumed(new WorkspaceQueueResumeEvent(null, 1L, "x"));
        verifyNoMoreInteractions(taskWorkspaceQueueService);
    }
}
