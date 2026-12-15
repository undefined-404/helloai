package com.helloai.core.agent.runtime.git;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 四值交付闸门（`B4-2` / Q4）：verified == reviewed == published == candidate；
 * 文档档跳过 verified，其余三值仍等值。
 */
@DisplayName("DeliveryShaGate（B4-2 四值交付断言）")
class DeliveryShaGateTest {

    private static final String CANDIDATE = "1111111111111111111111111111111111111111";
    private static final String OTHER = "2222222222222222222222222222222222222222";
    private static final String TIP = "3333333333333333333333333333333333333333";

    @Test
    @DisplayName("★S1: candidateReady — candidate 非空且（verified 相等 或 NOT_APPLICABLE 且 verified 为空）")
    void candidateReadyHandlesDocKind() {
        assertThat(DeliveryShaGate.candidateReady(null, CANDIDATE, "PASSED")).isFalse();
        assertThat(DeliveryShaGate.candidateReady(" ", CANDIDATE, "PASSED")).isFalse();
        assertThat(DeliveryShaGate.candidateReady(CANDIDATE, CANDIDATE, "PASSED")).isTrue();
        assertThat(DeliveryShaGate.candidateReady(CANDIDATE, CANDIDATE, "NOT_APPLICABLE")).isTrue();
        assertThat(DeliveryShaGate.candidateReady(CANDIDATE, null, "NOT_APPLICABLE")).isTrue();
        assertThat(DeliveryShaGate.candidateReady(CANDIDATE, " ", "NOT_APPLICABLE")).isTrue();
        assertThat(DeliveryShaGate.candidateReady(CANDIDATE, null, "PASSED")).isFalse();
        assertThat(DeliveryShaGate.candidateReady(CANDIDATE, null, null)).isFalse();
        assertThat(DeliveryShaGate.candidateReady(CANDIDATE, OTHER, "NOT_APPLICABLE")).isFalse();
        assertThat(DeliveryShaGate.candidateReady(CANDIDATE, OTHER, "PASSED")).isFalse();
        assertThat(DeliveryShaGate.candidateReady(null, null, "NOT_APPLICABLE")).isFalse();
    }

    @Test
    @DisplayName("四值等值 ⇒ 放行")
    void allFourEqualAllows() {
        DeliveryShaGate.Decision d = DeliveryShaGate.judge(
                CANDIDATE, CANDIDATE, CANDIDATE, CANDIDATE, CANDIDATE, true);
        assertThat(d.publishable()).isTrue();
        assertThat(d.blockReason()).isNull();
    }

    @Test
    @DisplayName("候选缺失 ⇒ CANDIDATE_SHA_MISSING（优先于其它断言）")
    void missingCandidateBlocks() {
        assertThat(DeliveryShaGate.judge(null, CANDIDATE, CANDIDATE, CANDIDATE, CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.CANDIDATE_SHA_MISSING);
        assertThat(DeliveryShaGate.judge(" ", CANDIDATE, CANDIDATE, CANDIDATE, CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.CANDIDATE_SHA_MISSING);
    }

    @Test
    @DisplayName("tip 读不到 ⇒ TIP_UNREADABLE")
    void unreadableTipBlocks() {
        assertThat(DeliveryShaGate.judge(CANDIDATE, CANDIDATE, CANDIDATE, CANDIDATE, null, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.TIP_UNREADABLE);
        assertThat(DeliveryShaGate.judge(CANDIDATE, CANDIDATE, CANDIDATE, CANDIDATE, "", true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.TIP_UNREADABLE);
    }

    @Test
    @DisplayName("候选 != 任务分支 tip ⇒ CANDIDATE_TIP_MISMATCH")
    void candidateTipMismatchBlocks() {
        assertThat(DeliveryShaGate.judge(CANDIDATE, CANDIDATE, CANDIDATE, CANDIDATE, TIP, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.CANDIDATE_TIP_MISMATCH);
    }

    @Test
    @DisplayName("代码档 PASSED 缺 verifiedSha ⇒ VERIFIED_SHA_MISSING")
    void passedWithoutVerifiedBlocks() {
        assertThat(DeliveryShaGate.judge(CANDIDATE, null, CANDIDATE, CANDIDATE, CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.VERIFIED_SHA_MISSING);
        assertThat(DeliveryShaGate.judge(CANDIDATE, " ", CANDIDATE, CANDIDATE, CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.VERIFIED_SHA_MISSING);
    }

    @Test
    @DisplayName("verified != candidate ⇒ VERIFIED_SHA_MISMATCH")
    void verifiedMismatchBlocks() {
        assertThat(DeliveryShaGate.judge(CANDIDATE, OTHER, CANDIDATE, CANDIDATE, CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.VERIFIED_SHA_MISMATCH);
    }

    @Test
    @DisplayName("文档档跳过 verified，但 reviewed / published / candidate 仍须等值")
    void docKindSkipsVerifiedOnly() {
        assertThat(DeliveryShaGate.judge(CANDIDATE, null, CANDIDATE, CANDIDATE, CANDIDATE, false)
                .publishable()).isTrue();
        assertThat(DeliveryShaGate.judge(CANDIDATE, "", CANDIDATE, CANDIDATE, CANDIDATE, false)
                .publishable()).isTrue();
        assertThat(DeliveryShaGate.judge(CANDIDATE, null, OTHER, CANDIDATE, CANDIDATE, false)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.REVIEWED_SHA_MISMATCH);
        assertThat(DeliveryShaGate.judge(CANDIDATE, null, CANDIDATE, OTHER, CANDIDATE, false)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.PUBLISHED_SHA_MISMATCH);
    }

    @Test
    @DisplayName("reviewed 缺失 / 不等值 ⇒ 分档拦截")
    void reviewedMissingOrMismatchBlocks() {
        assertThat(DeliveryShaGate.judge(CANDIDATE, CANDIDATE, null, CANDIDATE, CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.REVIEWED_SHA_MISSING);
        assertThat(DeliveryShaGate.judge(CANDIDATE, CANDIDATE, " ", CANDIDATE, CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.REVIEWED_SHA_MISSING);
        assertThat(DeliveryShaGate.judge(CANDIDATE, CANDIDATE, OTHER, CANDIDATE, CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.REVIEWED_SHA_MISMATCH);
    }

    @Test
    @DisplayName("published 缺失 / 不等值 ⇒ 分档拦截")
    void publishedMissingOrMismatchBlocks() {
        assertThat(DeliveryShaGate.judge(CANDIDATE, CANDIDATE, CANDIDATE, null, CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.PUBLISHED_SHA_MISSING);
        assertThat(DeliveryShaGate.judge(CANDIDATE, CANDIDATE, CANDIDATE, "", CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.PUBLISHED_SHA_MISSING);
        assertThat(DeliveryShaGate.judge(CANDIDATE, CANDIDATE, CANDIDATE, OTHER, CANDIDATE, true)
                .blockReason()).isEqualTo(DeliveryShaGate.BlockReason.PUBLISHED_SHA_MISMATCH);
    }

    @Test
    @DisplayName("发布前闸门不要求 published，但 candidate / verified / reviewed 必须齐等")
    void prePublishGate() {
        assertThat(DeliveryShaGate.judgeBeforePublish(
                CANDIDATE, CANDIDATE, CANDIDATE, CANDIDATE, true).publishable()).isTrue();
        assertThat(DeliveryShaGate.judgeBeforePublish(
                CANDIDATE, null, CANDIDATE, CANDIDATE, true).blockReason())
                .isEqualTo(DeliveryShaGate.BlockReason.VERIFIED_SHA_MISSING);
        assertThat(DeliveryShaGate.judgeBeforePublish(
                CANDIDATE, CANDIDATE, OTHER, CANDIDATE, true).blockReason())
                .isEqualTo(DeliveryShaGate.BlockReason.REVIEWED_SHA_MISMATCH);
    }
}
