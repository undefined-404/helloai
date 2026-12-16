package com.helloai.core.planner.policy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PlatformInlineConstraintSanitizer（RT-7）")
class PlatformInlineConstraintSanitizerTest {

    private static final String PLATFORM_LINE =
            "验收命令不得包含 git（执行沙箱无 git），只断言文件与内容。";

    @Test
    @DisplayName("整行复制 → 剥离；剩余任务特有约束保留")
    void stripsWholeCopiedLine() {
        PlatformInlineConstraintSanitizer.Result result =
                PlatformInlineConstraintSanitizer.sanitize("任务特有约束：不要改对外接口。\n" + PLATFORM_LINE);

        assertThat(result.strippedCount()).isEqualTo(1);
        assertThat(result.constraints())
                .contains("任务特有约束：不要改对外接口")
                .doesNotContain("验收命令不得包含 git");
    }

    @Test
    @DisplayName("改写标点 / 空格后仍能识别核心句")
    void stripsPunctuationVariants() {
        PlatformInlineConstraintSanitizer.Result result = PlatformInlineConstraintSanitizer.sanitize(
                "验收命令不得包含 git(执行沙箱无 git),只断言文件与内容");

        assertThat(result.strippedCount()).isEqualTo(1);
        assertThat(result.constraints()).isEmpty();
        assertThat(PlatformInlineConstraintSanitizer.containsCopiedLine(
                "只允许改 src，验收命令不得包含 git(执行沙箱无 git),只断言文件与内容")).isTrue();
    }

    @Test
    @DisplayName("约束串内部分句复制 → 只剥离平台句，保留任务特有分句")
    void stripsPartialSentence() {
        PlatformInlineConstraintSanitizer.Result result = PlatformInlineConstraintSanitizer.sanitize(
                "任务特有约束：不要改接口；" + PLATFORM_LINE);

        assertThat(result.strippedCount()).isEqualTo(1);
        assertThat(result.constraints())
                .contains("任务特有约束：不要改接口")
                .doesNotContain("验收命令不得包含 git");
    }

    @Test
    @DisplayName("不误删任务特有约束")
    void doesNotRemoveTaskSpecificConstraint() {
        String taskConstraint = "只允许修改 src/main 下文件，不得改动对外接口语义";

        PlatformInlineConstraintSanitizer.Result result =
                PlatformInlineConstraintSanitizer.sanitize(taskConstraint);

        assertThat(result.strippedCount()).isZero();
        assertThat(result.constraints()).isEqualTo(taskConstraint);
    }
}
