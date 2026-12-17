package com.helloai.core.agent.service;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.ExecutionStatus;
import com.helloai.common.util.HostNameUtils;
import com.helloai.core.agent.command.ExecutionResultHandler;
import com.helloai.core.agent.entity.AgentExecutionRecord;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * FIX-5：本实例启动后收尾遗留的内部 RUNNING 执行记录。
 *
 * <p>PENDING 不在这里处理：它对应的命令仍可被 Event/Poller/MQ 正常消费，贸然终止会丢任务。
 * 只处理本实例 worker_node（或历史空值）且 access_type 为平台内部的 RUNNING 记录：
 * 先按当前持有者失败回写（让子任务走既有 BLOCKED/重派链），再以 TIMEOUT CAS 终结记录。
 * 其他实例/外部 CLI 的记录不碰。</p>
 */
@Slf4j
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
@RequiredArgsConstructor
public class AgentExecutionStartupRecovery implements ApplicationRunner {

    private final AgentExecutionRecordService recordService;
    private final ExecutionResultHandler resultHandler;

    @Override
    public void run(ApplicationArguments args) {
        String currentWorker = HostNameUtils.getHostName();
        List<AgentExecutionRecord> running;
        try {
            running = recordService.listByStatusStartedBefore(ExecutionStatus.RUNNING, OffsetDateTime.now());
        } catch (Exception e) {
            log.error("启动执行恢复扫描失败（不阻断启动）: worker={}, err={}", currentWorker, e.getMessage());
            return;
        }
        if (running == null || running.isEmpty()) {
            return;
        }
        int recovered = 0;
        for (AgentExecutionRecord record : running) {
            if (record == null || record.getId() == null || record.getSubTaskId() == null) {
                continue;
            }
            if (record.getAccessType() != null && record.getAccessType() != AgentAccessType.API_KEY_LLM) {
                continue;
            }
            if (record.getWorkerNode() != null && !currentWorker.equals(record.getWorkerNode())) {
                continue;
            }
            try {
                resultHandler.handleFailure(record.getSubTaskId(), record.getAgentId(), record.getId(),
                        new BizException("服务重启导致内部执行中断（recordId=" + record.getId() + "），旧尝试已作废"));
                boolean terminalized = recordService.markTimeout(record.getId());
                recovered++;
                log.warn("启动恢复处理遗留 RUNNING: recordId={}, subTaskId={}, worker={}, terminalized={}",
                        record.getId(), record.getSubTaskId(), record.getWorkerNode(), terminalized);
            } catch (Exception e) {
                log.error("启动恢复处理执行记录失败（下次补偿/人工继续）: recordId={}, subTaskId={}",
                        record.getId(), record.getSubTaskId(), e);
            }
        }
        if (recovered > 0) {
            log.warn("启动执行恢复完成: worker={}, recovered={}", currentWorker, recovered);
        }
    }
}
