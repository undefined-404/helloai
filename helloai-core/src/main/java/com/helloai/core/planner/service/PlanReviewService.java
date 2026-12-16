package com.helloai.core.planner.service;

import com.helloai.core.planner.port.PlanReviewView;

/**
 * `RT-8` 草案页只读投影：Plan / 需求覆盖 / PlanCheck findings。
 *
 * <p>只读、不推进状态、不触发拆解；证据只返回摘要（baseSha / status / missing），
 * 不返回 EvidencePack 的源码、配置或凭据内容。</p>
 */
public interface PlanReviewService {

    PlanReviewView getByTaskId(Long taskId);
}
