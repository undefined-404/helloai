package com.helloai.api.dto.agent;

import lombok.Data;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * Agent 详情页的质量画像摘要（agent_quality_profile 只读投影，不回写、不重算）。
 */
@Data
public class AgentQualitySummaryVO {
    /** 是否存在质量画像行；false 时其余计数均为 0/null。 */
    private boolean available;
    private Integer reviewedCount;
    private Integer approvedCount;
    private Integer firstReviewedCount;
    private Integer firstPassCount;
    /** 首轮通过率（0~100）；无首轮评审数据时为 null。 */
    private Integer firstPassRate;
    private Integer reworkRoundSum;
    private Map<String, Integer> issueDefectStats;
    private Integer reviewerReviewedCount;
    private Integer reviewerDisagreementCount;
    /** 0~100 的派生质量分；无画像或无评审数据时为 null。 */
    private Integer qualityScore;
    private OffsetDateTime updatedAt;
}
