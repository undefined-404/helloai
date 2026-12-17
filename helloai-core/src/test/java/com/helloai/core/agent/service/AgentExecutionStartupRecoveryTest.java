package com.helloai.core.agent.service;

import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.ExecutionStatus;
import com.helloai.common.util.HostNameUtils;
import com.helloai.core.agent.command.ExecutionResultHandler;
import com.helloai.core.agent.entity.AgentExecutionRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("FIX-5 内部执行启动恢复：仅收尾本实例内建 RUNNING 记录")
class AgentExecutionStartupRecoveryTest {

    @Mock
    private AgentExecutionRecordService recordService;
    @Mock
    private ExecutionResultHandler resultHandler;

    private static AgentExecutionRecord record(Long id, Long subTaskId, String worker,
                                               AgentAccessType accessType) {
        AgentExecutionRecord r = new AgentExecutionRecord();
        r.setId(id);
        r.setSubTaskId(subTaskId);
        r.setWorkerNode(worker);
        r.setAccessType(accessType);
        r.setStatus(ExecutionStatus.RUNNING);
        return r;
    }

    @Test
    @DisplayName("本实例内部记录先失败回写再 TIMEOUT；其他 worker 与外部 CLI 不碰")
    void recoversOnlyOwnInternalRunningRecords() {
        String ownWorker = HostNameUtils.getHostName();
        AgentExecutionRecord own = record(1L, 11L, ownWorker, AgentAccessType.API_KEY_LLM);
        AgentExecutionRecord legacy = record(2L, 12L, null, null);
        AgentExecutionRecord otherWorker = record(3L, 13L, ownWorker + "-other", AgentAccessType.API_KEY_LLM);
        AgentExecutionRecord external = record(4L, 14L, ownWorker, AgentAccessType.CLI_CLIENT);
        when(recordService.listByStatusStartedBefore(eq(ExecutionStatus.RUNNING), any(OffsetDateTime.class)))
                .thenReturn(List.of(own, legacy, otherWorker, external));

        new AgentExecutionStartupRecovery(recordService, resultHandler).run(null);

        verify(resultHandler).handleFailure(eq(11L), any(), eq(1L), any());
        verify(resultHandler).handleFailure(eq(12L), any(), eq(2L), any());
        verify(recordService).markTimeout(1L);
        verify(recordService).markTimeout(2L);
        verify(resultHandler, never()).handleFailure(eq(13L), any(), anyLong(), any());
        verify(resultHandler, never()).handleFailure(eq(14L), any(), anyLong(), any());
        verify(recordService, never()).markTimeout(3L);
        verify(recordService, never()).markTimeout(4L);
    }
}
