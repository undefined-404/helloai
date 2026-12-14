package com.helloai.core.agent.runtime.git;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 三 sha 交付闸门（`GT-13②`）的规则表。
 *
 * <p><b>本类钉的是「缺省不许放行」</b>：reviewedSha 缺失、tip 读不到都按违反处理；
 * verifiedSha 为空只对「未执行验收」的文档档放行——不能把这条省略推广到代码档。</p>
 */
@DisplayName("DeliveryShaGate（GT-13② 三 sha 断言）")
class DeliveryShaGateTest {

    private static final String VERIFIED = "1111111111111111111111111111111111111111";
    private static final String REVIEWED = "2222222222222222222222222222222222222222";
    private static final String TIP = "3333333333333333333333333333333333333333";

    @Test
    @DisplayName("verifiedSha == tip 且 reviewedSha 是祖先 ⇒ 放行")
    void allMatchedAllows() {
        DeliveryShaGate.Decision decision =
                DeliveryShaGate.judge(VERIFIED, REVIEWED, VERIFIED, true, true);

        assertThat(decision.publishable()).isTrue();
        assertThat(decision.blockReason()).isNull();
    }

    @Test
    @DisplayName("★verifiedSha != 发布时 tip ⇒ 拦（验收之后分支被推进）")
    void verifiedMismatchBlocks() {
        DeliveryShaGate.Decision decision =
                DeliveryShaGate.judge(VERIFIED, REVIEWED, TIP, true, true);

        assertThat(decision.publishable()).isFalse();
        assertThat(decision.blockReason())
                .isEqualTo(DeliveryShaGate.BlockReason.VERIFIED_SHA_MISMATCH);
        assertThat(decision.message()).contains(VERIFIED).contains(TIP);
    }

    @Test
    @DisplayName("文档档（命令未跑）：verifiedSha 为空 ⇒ 跳过等值断言，reviewedSha 是祖先仍放行")
    void docKindWithoutVerifiedShaAllows() {
        assertThat(DeliveryShaGate.judge(null, REVIEWED, TIP, true, false).publishable()).isTrue();
        assertThat(DeliveryShaGate.judge("  ", REVIEWED, TIP, true, false).publishable()).isTrue();
    }

    @Test
    @DisplayName("★代码档 PASSED 但 verifiedSha 为空 ⇒ 拦（不能借文档档分支放行）")
    void passedWithoutVerifiedShaBlocks() {
        DeliveryShaGate.Decision nullSha = DeliveryShaGate.judge(null, REVIEWED, TIP, true, true);
        DeliveryShaGate.Decision blankSha = DeliveryShaGate.judge("  ", REVIEWED, TIP, true, true);

        assertThat(nullSha.publishable()).isFalse();
        assertThat(nullSha.blockReason())
                .isEqualTo(DeliveryShaGate.BlockReason.VERIFIED_SHA_MISSING);
        assertThat(blankSha.blockReason())
                .isEqualTo(DeliveryShaGate.BlockReason.VERIFIED_SHA_MISSING);
    }

    @Test
    @DisplayName("★reviewedSha 缺失 ⇒ fail-close（不按放行处理）")
    void missingReviewedShaBlocks() {
        DeliveryShaGate.Decision nullSha = DeliveryShaGate.judge(VERIFIED, null, VERIFIED, true, true);
        DeliveryShaGate.Decision blankSha = DeliveryShaGate.judge(VERIFIED, "  ", VERIFIED, true, true);

        assertThat(nullSha.publishable()).isFalse();
        assertThat(nullSha.blockReason())
                .isEqualTo(DeliveryShaGate.BlockReason.REVIEWED_SHA_MISSING);
        assertThat(blankSha.blockReason())
                .isEqualTo(DeliveryShaGate.BlockReason.REVIEWED_SHA_MISSING);
    }

    @Test
    @DisplayName("★reviewedSha 不在 tip 祖先链上 ⇒ 拦（要发布的历史里没有审核过的提交）")
    void nonAncestorBlocks() {
        DeliveryShaGate.Decision decision =
                DeliveryShaGate.judge(VERIFIED, REVIEWED, VERIFIED, false, true);

        assertThat(decision.publishable()).isFalse();
        assertThat(decision.blockReason())
                .isEqualTo(DeliveryShaGate.BlockReason.REVIEWED_SHA_NOT_ANCESTOR);
    }

    @Test
    @DisplayName("发布时 tip 读不到 ⇒ fail-close，且原因是 TIP_UNREADABLE（不与 sha 不等混用）")
    void missingTipBlocks() {
        assertThat(DeliveryShaGate.judge(VERIFIED, REVIEWED, null, true, true).publishable()).isFalse();
        assertThat(DeliveryShaGate.judge(VERIFIED, REVIEWED, "", true, true).blockReason())
                .isEqualTo(DeliveryShaGate.BlockReason.TIP_UNREADABLE);
    }
}
