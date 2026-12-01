package com.helloai.api.dto.requirement;

import lombok.Data;

import java.util.List;

/** 仓库修改意图分析请求：对选中的会话消息做一次意图判定。 */
@Data
public class GitIntentRequest {

    /** 勾选的消息 id；null = 全选（兼容旧前端）。 */
    private List<Long> selectedMessageIds;
}