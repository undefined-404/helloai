package com.helloai.core.task.port;

import com.helloai.common.constant.ReviewResult;

import java.time.OffsetDateTime;

/**
 * 任务级最新一条审查记录摘要（交付面板读取最近一次审核结论用）。
 *
 * @param subTaskId       被审查子任务 ID
 * @param reviewerAgentId 审核者 Agent ID（可为 null）
 * @param result          审查结论
 * @param comment         审查评语（可为 null）
 * @param at              审查记录创建时间（可为 null）
 */
public record LatestReview(Long subTaskId, Long reviewerAgentId, ReviewResult result,
                           String comment, OffsetDateTime at) {
}
