package com.helloai.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 外部 git 门控只对「验证代码/工作区产物」的 acceptanceCommand 启用的判据。 */
@DisplayName("AcceptanceCommand#verifiesCode")
class AcceptanceCommandVerifiesCodeTest {

    @Test
    @DisplayName("文件/构建断言 ⇒ true")
    void codeAssertionsAreRecognized() {
        assertThat(AcceptanceCommand.parse(java.util.Map.of(
                "cmd", "test -f gt9d-probe.txt && cat gt9d-probe.txt")).verifiesCode()).isTrue();
        assertThat(AcceptanceCommand.parse(java.util.Map.of(
                "cmd", "mvn -B test -DskipTests=false")).verifiesCode()).isTrue();
    }

    @Test
    @DisplayName("纯 git / 勘察命令 ⇒ false（不能被分支就绪门误拦）")
    void pureGitProbeIsNotCodeVerification() {
        assertThat(AcceptanceCommand.parse(java.util.Map.of(
                "cmd", "git rev-parse --show-toplevel && test -d .git")).verifiesCode()).isFalse();
    }
}