package com.helloai.core.agent.runtime.git;

import com.helloai.common.constant.AcceptanceKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * `GT-13①` 发布闸门：同一验收结论在代码档 / 文档档下结论相反。
 *
 * <p><b>本类的核心是「规则表只有一份」</b>：`D4`（代码任务没写测试不许发）与文档档放行
 * 必须由同一个判定同时看到「验收结论」与「任务性质」；任何一档漏判都会让「没写测试」
 * 要么被静默放行，要么让所有文档类子任务都发不出去。</p>
 */
class PublishGateTest {

    private static AcceptanceVerifier.Result result(AcceptanceVerifier.Status status) {
        return new AcceptanceVerifier.Result(status, "msg", null, null, null);
    }

    @Test
    @DisplayName("代码档 + PASSED ⇒ 放行")
    void codePassedPublishes() {
        PublishGate.Decision d = PublishGate.judge(
                result(AcceptanceVerifier.Status.PASSED), AcceptanceKind.AUTOMATED, true);
        assertThat(d.publishable()).isTrue();
        assertThat(d.blockReason()).isNull();
    }

    @Test
    @DisplayName("★代码档 + NOT_DECLARED ⇒ 拦，原因是补声明（不是 FAILED / 不是环境）")
    void codeUndeclaredBlocksAsNotDeclared() {
        PublishGate.Decision d = PublishGate.judge(
                result(AcceptanceVerifier.Status.NOT_DECLARED), AcceptanceKind.AUTOMATED, true);
        assertThat(d.publishable()).isFalse();
        assertThat(d.blockReason()).isEqualTo(PublishGate.BlockReason.NOT_DECLARED);
    }

    @Test
    @DisplayName("★文档档 + NOT_APPLICABLE ⇒ 放行（文档类本来就不需要验收机）")
    void docNotApplicablePublishes() {
        PublishGate.Decision d = PublishGate.judge(
                result(AcceptanceVerifier.Status.NOT_APPLICABLE), AcceptanceKind.STRUCTURAL, false);
        assertThat(d.publishable()).isTrue();
    }

    @Test
    @DisplayName("REVIEWED / ATTESTED + NOT_APPLICABLE ⇒ 同属文档档，放行")
    void reviewedAndAttestedAreDocGrade() {
        assertThat(PublishGate.judge(result(AcceptanceVerifier.Status.NOT_APPLICABLE),
                AcceptanceKind.REVIEWED, false).publishable()).isTrue();
        assertThat(PublishGate.judge(result(AcceptanceVerifier.Status.NOT_APPLICABLE),
                AcceptanceKind.ATTESTED, false).publishable()).isTrue();
    }

    @Test
    @DisplayName("★文档档 + NOT_APPLICABLE 但 verifiesCode=true ⇒ 反被当成代码档拦下")
    void docKindWithVerifiesCodeIsCodeGrade() {
        PublishGate.Decision d = PublishGate.judge(
                result(AcceptanceVerifier.Status.NOT_APPLICABLE), AcceptanceKind.STRUCTURAL, true);
        assertThat(d.publishable()).isFalse();
        assertThat(d.blockReason()).isEqualTo(PublishGate.BlockReason.NOT_DECLARED);
    }

    @Test
    @DisplayName("★任意档 + ENVIRONMENT_UNAVAILABLE ⇒ 一律拦（含超时 / 通道错误）")
    void environmentAlwaysBlocks() {
        for (AcceptanceKind kind : AcceptanceKind.values()) {
            PublishGate.Decision d = PublishGate.judge(
                    result(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE), kind, false);
            assertThat(d.publishable()).as(kind.name()).isFalse();
            assertThat(d.blockReason()).isEqualTo(PublishGate.BlockReason.ENVIRONMENT_UNAVAILABLE);
        }
    }

    @Test
    @DisplayName("★NOT_EXECUTED ⇒ 按环境不可用拦（已声明但平台没跑成，不是代码问题）")
    void notExecutedBlocksAsEnvironment() {
        PublishGate.Decision d = PublishGate.judge(
                result(AcceptanceVerifier.Status.NOT_EXECUTED), AcceptanceKind.AUTOMATED, true);
        assertThat(d.publishable()).isFalse();
        assertThat(d.blockReason()).isEqualTo(PublishGate.BlockReason.ENVIRONMENT_UNAVAILABLE);
    }

    @Test
    @DisplayName("FAILED ⇒ 拦（无论代码 / 文档档，命令失败就是失败）")
    void failedBlocksAnyKind() {
        assertThat(PublishGate.judge(result(AcceptanceVerifier.Status.FAILED),
                AcceptanceKind.AUTOMATED, true).blockReason()).isEqualTo(PublishGate.BlockReason.FAILED);
        assertThat(PublishGate.judge(result(AcceptanceVerifier.Status.FAILED),
                AcceptanceKind.REVIEWED, false).blockReason()).isEqualTo(PublishGate.BlockReason.FAILED);
    }

    @Test
    @DisplayName("★结论缺失 / NOT_APPLICABLE 落在代码档 ⇒ fail-close（无 default 放行分支）")
    void missingOrMismatchedFailsClosed() {
        assertThat(PublishGate.judge(null, AcceptanceKind.AUTOMATED, true).blockReason())
                .isEqualTo(PublishGate.BlockReason.ENVIRONMENT_UNAVAILABLE);
        assertThat(PublishGate.judge(result(AcceptanceVerifier.Status.NOT_APPLICABLE),
                AcceptanceKind.AUTOMATED, true).blockReason())
                .isEqualTo(PublishGate.BlockReason.NOT_DECLARED);
    }

    @Test
    @DisplayName("kind 缺省（null）按 AUTOMATED = 代码档处理")
    void nullKindIsCodeGrade() {
        assertThat(PublishGate.judge(result(AcceptanceVerifier.Status.NOT_APPLICABLE), null, false)
                .publishable()).isFalse();
        assertThat(PublishGate.judge(result(AcceptanceVerifier.Status.PASSED), null, false)
                .publishable()).isTrue();
    }
}
