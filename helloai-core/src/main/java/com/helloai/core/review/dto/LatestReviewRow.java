package com.helloai.core.review.dto;

import java.time.OffsetDateTime;

/**
 * 任务级最新审查记录投影（交付面板读取用）。
 *
 * @param subTaskId       被审查子任务 ID
 * @param reviewerAgentId 审核者 Agent ID
 * @param result          审查结论原名（APPROVED / REJECTED / INCONCLUSIVE）
 * @param comment         审查评语
 * @param at              审查记录创建时间
 */
public record LatestReviewRow(Long subTaskId, Long reviewerAgentId, String result,
                              String comment, OffsetDateTime at) {
}
