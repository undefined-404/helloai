package com.helloai.api.dto.requirement;

import lombok.Data;

import java.util.List;

/**
 * 转任务请求（消息级选择）。
 *
 * <p>{@code selectedMessageIds} 缺省 = 旧前端未做消息级选择（语义等同全选，不落
 * {@code task.context.sourceMessageIds}）；显式空数组 = 非法请求。选中消息只做记录与回溯，
 * 不改变需求包 / 终稿的组装来源。</p>
 */
@Data
public class FinalizeTaskRequest {

    /** 勾选的会话消息 id；null 表示未传（兼容旧前端）。 */
    private List<Long> selectedMessageIds;
}