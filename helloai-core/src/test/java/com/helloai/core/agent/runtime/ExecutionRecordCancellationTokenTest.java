package com.helloai.core.agent.runtime;

import com.helloai.common.constant.ExecutionStatus;
import com.helloai.core.agent.entity.AgentExecutionRecord;
import com.helloai.core.agent.service.AgentExecutionRecordService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("FIX-5 执行记录级取消令牌")
class ExecutionRecordCancellationTokenTest {

    @Mock
    private AgentExecutionRecordService recordService;

    private static AgentExecutionRecord record(ExecutionStatus status) {
        AgentExecutionRecord r = new AgentExecutionRecord();
        r.setId(456L);
        r.setStatus(status);
        return r;
    }

    @Test
    @DisplayName("记录仍 RUNNING：不取消")
    void runningIsNotCancelled() {
        when(recordService.getById(456L)).thenReturn(record(ExecutionStatus.RUNNING));
        ExecutionRecordCancellationToken token =
                new ExecutionRecordCancellationToken(456L, recordService);

        assertThat(token.isCancelled()).isFalse();
        assertThat(token.reason()).isNotBlank();
    }

    @Test
    @DisplayName("记录已 TIMEOUT/被替代：下一次边界检查即取消，并带状态原因")
    void terminalRecordCancels() {
        when(recordService.getById(456L)).thenReturn(record(ExecutionStatus.TIMEOUT));
        ExecutionRecordCancellationToken token =
                new ExecutionRecordCancellationToken(456L, recordService);

        assertThat(token.isCancelled()).isTrue();
        assertThat(token.reason()).contains("TIMEOUT");
    }

    @Test
    @DisplayName("记录缺失：fail-close 取消；读库瞬时异常：本次不误杀")
    void missingFailsClosedButTransientErrorDoesNotKill() {
        when(recordService.getById(456L)).thenReturn(null)
                .thenThrow(new IllegalStateException("db down"));
        ExecutionRecordCancellationToken token =
                new ExecutionRecordCancellationToken(456L, recordService);

        assertThat(token.isCancelled()).isTrue();
        assertThat(token.reason()).contains("missing");
        assertThat(token.isCancelled()).isFalse();
    }
}
