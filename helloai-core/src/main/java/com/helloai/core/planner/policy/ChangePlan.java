package com.helloai.core.planner.policy;

import java.util.List;

/**
 * 方案层（`RT-5`）：回答「怎么做才满足需求」，不是任务列表。
 *
 * <p>本对象只承载 Planner LLM 生成的方案内容；`specSource` / `planVersion` / 证据摘要由
 * 平台随快照补充（见 {@link PlanSnapshot}），不会改写需求终稿或选择未采纳方案。</p>
 */
public record ChangePlan(
        String goal,
        List<String> nonGoals,
        String approach,
        List<ImpactedModule> impactedModules,
        List<ContractChange> contractChanges,
        List<Risk> risks,
        String verificationStrategy,
        List<OpenDecision> openDecisions) {

    /** 受影响模块 / 服务 / 文件范围；无证据时 evidenceRef 为空，由渲染 / 检查标为未知待查。 */
    public record ImpactedModule(String name, String impact, String evidenceRef) {
    }

    /** 接口 / 数据模型 / 迁移 / 错误码等跨边界变更。 */
    public record ContractChange(String kind, String description, String evidenceRef) {
    }

    /** 风险、前提或可能推翻方案的假设。 */
    public record Risk(String description, String mitigation, String evidenceRef) {
    }

    /** Plan 无法决定、需要用户拍板或后续验证的事项；requirementRef 可关联 UNK-xxx。 */
    public record OpenDecision(String question, String impact, String requirementRef) {
    }
}
