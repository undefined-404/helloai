package com.helloai.core.agent.runtime.git;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link BranchNaming} 单测（`GT-11`）。
 *
 * <p>这个类的价值全在「非法形态能被认出来」。所以重点不是「拼出来的名字对不对」，而是
 * <b>反例</b>：嵌套、`#`、字母后缀、尾随空格必须一条都过不了。否则序号推导会把别的东西当成
 * 自己的分支，或者漏认某条执行者分支——两种都会导致重号覆盖，且都不报错。</p>
 */
@DisplayName("BranchNaming（GT-11）")
class BranchNamingTest {

    // ---------------------------------------------------------------- 构造

    @Test
    @DisplayName("任务分支与执行者分支的形态")
    void shouldFormatBothKinds() {
        assertThat(BranchNaming.task(107)).isEqualTo("helloai/t107");
        assertThat(BranchNaming.executor(107, 5, 1)).isEqualTo("helloai/t107-s5-a1");
        assertThat(BranchNaming.executor(107, 5, 12)).isEqualTo("helloai/t107-s5-a12");
    }

    @Test
    @DisplayName("序号从 1 起：attempt=0 在构造期就拒绝（正则允许 0，语义不允许）")
    void shouldRejectZeroAttempt() {
        assertThatThrownBy(() -> BranchNaming.executor(107, 5, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("从 1 起");
    }

    @Test
    @DisplayName("非正 ID 早失败，不在 ref 里留 t0 / s0")
    void shouldRejectNonPositiveIds() {
        assertThatThrownBy(() -> BranchNaming.task(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BranchNaming.executor(1, 0, 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---------------------------------------------------------------- 合法性

    @Test
    @DisplayName("两种合法形态都通过")
    void shouldAcceptBothKinds() {
        assertThat(BranchNaming.isValid("helloai/t107")).isTrue();
        assertThat(BranchNaming.isValid("helloai/t107-s5-a1")).isTrue();
    }

    @Test
    @DisplayName("★嵌套形态必须被拒（原方案 master/subtask/#1-llm-deepseek 的两种坏形态）")
    void shouldRejectNestedAndHashForms() {
        assertThat(BranchNaming.isValid("helloai/t107/sub")).isFalse();
        assertThat(BranchNaming.isValid("helloai/t107-s5-a1/sub")).isFalse();
        assertThat(BranchNaming.isValid("master/subtask1127001")).isFalse();
        assertThat(BranchNaming.isValid("helloai/t107-s5-a1#1-llm-deepseek")).isFalse();
    }

    @Test
    @DisplayName("畸形执行者名一律被拒（缺段、字母序号、尾随空格、前缀不全）")
    void shouldRejectMalformedExecutorNames() {
        assertThat(BranchNaming.isValid("helloai/t107-s5")).isFalse();
        assertThat(BranchNaming.isValid("helloai/t107-a1")).isFalse();
        assertThat(BranchNaming.isValid("helloai/t107-s5-ax")).isFalse();
        assertThat(BranchNaming.isValid("helloai/t107-s5-a1 ")).isFalse();
        assertThat(BranchNaming.isValid("helloai/t107-s5-a1\n")).isFalse();
        assertThat(BranchNaming.isValid("t107-s5-a1")).isFalse();
        assertThat(BranchNaming.isValid("HelloAI/t107")).isFalse();
        assertThat(BranchNaming.isValid(null)).isFalse();
        assertThat(BranchNaming.isValid("")).isFalse();
    }

    // ---------------------------------------------------------------- 反向解析

    @Test
    @DisplayName("解析出三个分量")
    void shouldParseExecutorBranch() {
        Optional<BranchNaming.Parsed> parsed = BranchNaming.parse("helloai/t107-s5-a3");

        assertThat(parsed).isPresent();
        assertThat(parsed.get().taskId()).isEqualTo(107);
        assertThat(parsed.get().subTaskId()).isEqualTo(5);
        assertThat(parsed.get().attempt()).isEqualTo(3);
        assertThat(parsed.get().executor()).isTrue();
    }

    @Test
    @DisplayName("任务分支解析出 taskId，另两个分量为 null 且 executor()=false")
    void shouldParseTaskBranch() {
        Optional<BranchNaming.Parsed> parsed = BranchNaming.parse("helloai/t107");

        assertThat(parsed).isPresent();
        assertThat(parsed.get().taskId()).isEqualTo(107);
        assertThat(parsed.get().subTaskId()).isNull();
        assertThat(parsed.get().attempt()).isNull();
        assertThat(parsed.get().executor()).isFalse();
    }

    @Test
    @DisplayName("★反子串：t107 与 t1070 是两个任务，t1 与 t10 也是")
    void shouldNotMatchIdsBySubstring() {
        assertThat(BranchNaming.parse("helloai/t1070").orElseThrow().taskId()).isEqualTo(1070);
        assertThat(BranchNaming.parse("helloai/t107").orElseThrow().taskId()).isEqualTo(107);

        assertThat(BranchNaming.parse("helloai/t10-s1-a1").orElseThrow().taskId()).isEqualTo(10);
        assertThat(BranchNaming.parse("helloai/t1-s10-a1").orElseThrow().subTaskId()).isEqualTo(10);
    }

    @Test
    @DisplayName("派生链三层（t{X} → t{Y} → t{Z}）形态一致、互不误认")
    void shouldKeepDerivedChainDistinct() {
        BranchNaming.Parsed x = BranchNaming.parse("helloai/t900").orElseThrow();
        BranchNaming.Parsed y = BranchNaming.parse("helloai/t901").orElseThrow();
        BranchNaming.Parsed z = BranchNaming.parse("helloai/t902").orElseThrow();

        assertThat(x.taskId()).isEqualTo(900);
        assertThat(y.taskId()).isEqualTo(901);
        assertThat(z.taskId()).isEqualTo(902);
    }

    // ---------------------------------------------------------------- 打回标记

    @Test
    @DisplayName("打回 tag 落在 tag 命名空间，不进 helloai/ 分支前缀")
    void shouldBuildRejectedTagInTagNamespace() {
        assertThat(BranchNaming.rejectedTag("helloai/t107-s5-a1"))
                .isEqualTo("rejected/helloai/t107-s5-a1");
        // tag 名本身不是分支名，不该被 isValid 接受（避免有人拿它去建分支）
        assertThat(BranchNaming.isValid(BranchNaming.rejectedTag("helloai/t107-s5-a1"))).isFalse();
    }

    @Test
    @DisplayName("非法分支名不给打 tag（否则会在 tag 里留一个解析不了的怪名）")
    void shouldRejectTagForIllegalBranch() {
        assertThatThrownBy(() -> BranchNaming.rejectedTag("helloai/t1/sub"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("归档 tag 不属于分支命名空间，只接受执行者分支")
    void shouldBuildArchiveTagOnlyForExecutorBranch() {
        assertThat(BranchNaming.archiveTag("helloai/t107-s5-a1"))
                .isEqualTo("helloai-archive/t107-s5-a1");
        assertThat(BranchNaming.isValid(BranchNaming.archiveTag("helloai/t107-s5-a1"))).isFalse();
        assertThatThrownBy(() -> BranchNaming.archiveTag("helloai/t107"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
