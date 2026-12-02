package com.helloai.core.planner.policy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SP-2 D10 方案门禁判定")
class ApproachCardPolicyTest {

    @Test
    @DisplayName("单方案 / 空方案 → 放行")
    void passesWhenLessThanTwoApproaches() {
        assertThat(ApproachCardPolicy.decide(0, null, false, false))
                .isEqualTo(ApproachCardPolicy.Decision.PASS);
        assertThat(ApproachCardPolicy.decide(1, RequirementPackage.SOURCE_LLM_INFERRED, false, false))
                .isEqualTo(ApproachCardPolicy.Decision.PASS);
    }

    @Test
    @DisplayName("多方案 + 推断选择 + 无用户选择 + 无既往卡 → 转方案卡")
    void forcesCardForInferredSelection() {
        assertThat(ApproachCardPolicy.decide(2, RequirementPackage.SOURCE_LLM_INFERRED, false, false))
                .isEqualTo(ApproachCardPolicy.Decision.FORCE_CARD);
        assertThat(ApproachCardPolicy.decide(3, null, false, false))
                .isEqualTo(ApproachCardPolicy.Decision.FORCE_CARD);
    }

    @Test
    @DisplayName("用户已选（快照存在）→ 放行")
    void passesWhenUserSelectionExists() {
        assertThat(ApproachCardPolicy.decide(3, RequirementPackage.SOURCE_LLM_INFERRED, true, false))
                .isEqualTo(ApproachCardPolicy.Decision.PASS);
        assertThat(ApproachCardPolicy.decide(3, RequirementPackage.SOURCE_USER_SELECTED, true, false))
                .isEqualTo(ApproachCardPolicy.Decision.PASS);
    }

    @Test
    @DisplayName("用户自定义方案 → 放行")
    void passesForUserCustom() {
        assertThat(ApproachCardPolicy.decide(3, RequirementPackage.SOURCE_USER_CUSTOM, false, false))
                .isEqualTo(ApproachCardPolicy.Decision.PASS);
    }

    @Test
    @DisplayName("USER_SELECTED 无 payload → 只走既有告警，不在本门禁拦截")
    void passesForUserSelectedWithoutSnapshot() {
        assertThat(ApproachCardPolicy.decide(3, RequirementPackage.SOURCE_USER_SELECTED, false, false))
                .isEqualTo(ApproachCardPolicy.Decision.PASS);
    }

    @Test
    @DisplayName("同一会话已有方案卡 → 放行，防无限拦截")
    void passesWhenPriorCardExists() {
        assertThat(ApproachCardPolicy.decide(3, RequirementPackage.SOURCE_LLM_INFERRED, false, true))
                .isEqualTo(ApproachCardPolicy.Decision.PASS);
    }
}
