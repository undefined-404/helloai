package com.helloai.core.planner.service;

import com.helloai.core.planner.port.PlanReviewView;

import java.util.List;

/**
 * `RT-7` 后续缺口：方案审阅阶段回答高影响未决项并写回任务规划输入。
 *
 * <p>用户决策 / 显式假设写入 {@code task.context.requirementPackage} 副本，并同步重建
 * {@code requirementSpec} 快照；不改写 {@code requirement_conversation.final_package}。
 * 写入后立即重新自检并返回新的只读审阅视图。</p>
 */
public interface PlanDecisionService {

    PlanReviewView resolve(Long taskId, List<Decision> decisions);

    /**
     * @param requirementRef 需求规格的 `UNK-xxx`
     * @param mode           DECISION / ASSUMPTION
     * @param answer         用户填写的事实、决策或接受的假设内容
     * @param reason         依据 / 理由（可空）
     */
    record Decision(String requirementRef, String mode, String answer, String reason) {
    }
}
