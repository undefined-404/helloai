package com.helloai.core.agent.runtime;

import com.helloai.common.constant.ExecutionStatus;
import com.helloai.core.agent.entity.AgentExecutionRecord;
import com.helloai.core.agent.runtime.cancel.CancellationToken;
import com.helloai.core.agent.service.AgentExecutionRecordService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 以 agent_execution_record 为跨实例事实源的取消令牌（FIX-5）。
 *
 * <p>超时补偿/人工中止/新尝试将旧记录置为非 RUNNING 后，旧运行的循环在每个模型与工具
 * 边界读取该状态并协作式停止；不再依赖进程内 static map（见 CancellationToken 注释）。</p>
 */
@Slf4j
@RequiredArgsConstructor
public final class ExecutionRecordCancellationToken implements CancellationToken {

    private final Long recordId;
    private final AgentExecutionRecordService recordService;
    private volatile String lastReason = "execution record no longer RUNNING";

    @Override
    public boolean isCancelled() {
        try {
            AgentExecutionRecord record = recordService.getById(recordId);
            if (record != null && record.getStatus() == ExecutionStatus.RUNNING) {
                return false;
            }
            lastReason = "execution record " + recordId + " is "
                    + (record == null ? "missing" : record.getStatus()) + ", not RUNNING";
            return true;
        } catch (Exception e) {
            // 读状态失败不因瞬时 DB 故障误杀正在有效推进的执行；最终结果仍由记录 CAS 把关。
            log.warn("读取执行记录取消状态失败（本次不取消，等待下一次边界重试）: recordId={}, err={}",
                    recordId, e.getMessage());
            return false;
        }
    }

    @Override
    public String reason() {
        return lastReason;
    }
}
