package com.helloai.api.dto.requirement;

import lombok.Data;

import java.util.List;

/** 工作台「转任务」请求：把助理会话按勾选的消息转成需求会话。 */
@Data
public class AssistantTaskConvertRequest {

    /** 勾选的消息 id；null = 旧前端未传（沿用「最近若干条」行为）。 */
    private List<Long> selectedMessageIds;
}