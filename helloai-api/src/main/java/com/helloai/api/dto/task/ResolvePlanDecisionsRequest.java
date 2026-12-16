package com.helloai.api.dto.task;

import lombok.Data;

import java.util.List;

/**
 * 方案审阅阶段处理高影响未决项的请求体。
 */
@Data
public class ResolvePlanDecisionsRequest {

    private List<Decision> decisions;

    @Data
    public static class Decision {
        /** 需求规格的 `UNK-xxx` */
        private String requirementRef;
        /** DECISION / ASSUMPTION */
        private String mode;
        /** 用户填写的事实、决策或接受的假设 */
        private String answer;
        /** 依据 / 理由（可空） */
        private String reason;
    }
}
