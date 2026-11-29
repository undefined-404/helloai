package com.helloai.core.agent.runtime.git;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link StartPointPolicy} 单测（`GT-11`）。
 *
 * <p>核心不是「映射对不对」，而是<b>人工触发的两个原因不给默认值</b>：给默认值不会报错，
 * 只会产生一批「看起来在返工、其实在错误基线上接着改」的任务。故这里用
 * {@link EnumSource} 遍历全部原因，断言「枚举里每个值都被显式处理」——
 * 将来加一个新触发原因，这个测试会提醒你它还没分档。</p>
 */
@DisplayName("StartPointPolicy（GT-11）")
class StartPointPolicyTest {

    @Test
    @DisplayName("未跑完的两种原因都从上次 HEAD 接着做")
    void shouldContinueForIncompleteWork() throws Exception {
        assertThat(StartPointPolicy.resolve(StartTrigger.LEASE_TIMEOUT, null)).isEqualTo(StartFrom.CONTINUE);
        assertThat(StartPointPolicy.resolve(StartTrigger.AGENT_OFFLINE, null)).isEqualTo(StartFrom.CONTINUE);
    }

    @Test
    @DisplayName("审核驳回从任务基线重来（不继承被否的实现）")
    void shouldStartFreshOnReviewRejection() throws Exception {
        assertThat(StartPointPolicy.resolve(StartTrigger.REVIEW_REJECTED, null)).isEqualTo(StartFrom.FRESH);
    }

    @Test
    @DisplayName("★人工触发没有默认值：不猜，直接拒绝")
    void shouldRefuseToGuessForManualTriggers() {
        assertThatThrownBy(() -> StartPointPolicy.resolve(StartTrigger.MANUAL_REWORK, null))
                .isInstanceOf(StartPointPolicy.StartPointUnresolvedException.class)
                .hasMessageContaining("MANUAL_REWORK")
                .hasMessageContaining("显式指定");
        assertThatThrownBy(() -> StartPointPolicy.resolve(StartTrigger.MANUAL_REDISPATCH, null))
                .isInstanceOf(StartPointPolicy.StartPointUnresolvedException.class)
                .hasMessageContaining("MANUAL_REDISPATCH");
    }

    @Test
    @DisplayName("人工给了显式起点就放行（CONTINUE / FRESH 都行）")
    void shouldAcceptExplicitChoiceForManualTriggers() throws Exception {
        assertThat(StartPointPolicy.resolve(StartTrigger.MANUAL_REWORK, StartFrom.CONTINUE))
                .isEqualTo(StartFrom.CONTINUE);
        assertThat(StartPointPolicy.resolve(StartTrigger.MANUAL_REDISPATCH, StartFrom.FRESH))
                .isEqualTo(StartFrom.FRESH);
    }

    @Test
    @DisplayName("显式值恒优先（人裁定覆盖机器推断）")
    void explicitShouldOverrideMachineDefault() throws Exception {
        assertThat(StartPointPolicy.resolve(StartTrigger.LEASE_TIMEOUT, StartFrom.FRESH))
                .isEqualTo(StartFrom.FRESH);
        assertThat(StartPointPolicy.resolve(StartTrigger.REVIEW_REJECTED, StartFrom.CONTINUE))
                .isEqualTo(StartFrom.CONTINUE);
    }

    @Test
    @DisplayName("null 触发原因被拒（无法判断是没干完还是干错了）")
    void shouldRejectNullTrigger() {
        assertThatThrownBy(() -> StartPointPolicy.resolve(null, null))
                .isInstanceOf(StartPointPolicy.StartPointUnresolvedException.class);
    }

    @ParameterizedTest
    @EnumSource(StartTrigger.class)
    @DisplayName("★新增触发原因必须落档：每个枚举值要么有默认值、要么必须显式给")
    void everyTriggerMustBeClassified(StartTrigger trigger) {
        try {
            StartFrom resolved = StartPointPolicy.resolve(trigger, null);
            assertThat(resolved).isNotNull();
        } catch (StartPointPolicy.StartPointUnresolvedException e) {
            // 允许「必须显式」这一类，但消息里必须点名是哪个触发原因，否则调用方无从下手
            assertThat(e.getMessage()).contains(trigger.name());
        }
    }
}
