package com.helloai.core.planner.policy;

import java.util.List;

/**
 * 规划输入区中的 Plan 快照（`RT-5`）。
 *
 * <p>首版不新建 Plan 表 / 实体；快照落 {@code task.context.changePlan}，包含
 * {@code specSource}、{@code planVersion}、证据摘要与方案本体（含 openDecisions）。
 * 失败时不落库：只有拆解成功后才写快照。</p>
 */
public record PlanSnapshot(
        String specSource,
        int planVersion,
        Evidence evidence,
        ChangePlan plan) {

    /**
     * 证据摘要而非证据全文；完整 EvidencePack 仍在 workspace_recon。
     *
     * @param status  READY / PARTIAL / NONE（NONE = 非 GIT 或缺仓库证据）
     * @param missing 缺失项列表
     */
    public record Evidence(String baseSha, String status, List<String> missing) {
    }
}
