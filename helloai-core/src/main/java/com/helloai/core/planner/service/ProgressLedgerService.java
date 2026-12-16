package com.helloai.core.planner.service;

import com.helloai.core.planner.port.ProgressLedgerView;

/**
 * `RT-9` ProgressLedger 只读投影：需求 → 任务 → 验收结果 / 证据 / 派生任务。
 *
 * <p>不新建文件账本、表或状态；结果按现有任务 / 子任务、审查摘要、派生任务与 Plan 快照
 * 实时计算。读取不推进任何状态、不自动触发派生 / 重构。</p>
 */
public interface ProgressLedgerService {

    ProgressLedgerView getByTaskId(Long taskId);
}
