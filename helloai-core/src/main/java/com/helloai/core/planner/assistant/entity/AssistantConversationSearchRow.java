package com.helloai.core.planner.assistant.entity;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 工作台历史对话检索行投影（PA-18）。
 *
 * <p>由 `RequirementConversationMapper` 的检索/最近列表 SQL 直接映射，不做实体全列查询：
 * 列表只需要「标题 + 活动时间 + 最近消息摘要 + 命中类型」，用实体还会把 jsonb / 快照列一并拖出来。</p>
 */
@Data
public class AssistantConversationSearchRow {

    private Long id;

    private String title;

    private OffsetDateTime updateTime;

    /** 列表预览摘要（最近命中消息；仅标题命中时为最后一条消息）。 */
    private String snippet;

    /** TITLE / CONTENT；最近列表路径为 null。 */
    private String matchType;
}
