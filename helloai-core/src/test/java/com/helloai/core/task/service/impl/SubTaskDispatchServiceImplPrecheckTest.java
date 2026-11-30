package com.helloai.core.task.service.impl;

import com.helloai.core.agent.runtime.git.GitDispatchPreparer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 派发前置分类（`GT-5` / `GT-7`）：决定失败后落 {@code BLOCKED} 还是留 {@code PENDING}。
 *
 * <p>这条判据不依赖整条派发链，单独钉住即可——它分错的后果是孤儿巡检每 5 分钟撞一次
 * 同一条错（把配置类当瞬态）或该重试的不重试（把瞬态当配置类）。</p>
 */
@DisplayName("派发前置分类（GT-5 / GT-7）")
class SubTaskDispatchServiceImplPrecheckTest {

    @Test
    @DisplayName("★GT-7：远端分支连试达阈值 ⇒ precheck（落 BLOCKED 等人工）")
    void remoteBranchUnavailableIsPrecheck() {
        assertThat(SubTaskDispatchServiceImpl.isPrecheckFailure(
                GitDispatchPreparer.Status.REMOTE_BRANCH_UNAVAILABLE)).isTrue();
    }

    @Test
    @DisplayName("配置禁忌 / 未声明起点 ⇒ precheck（既有两类不得被新状态挤掉）")
    void existingPrecheckStatusesStay() {
        assertThat(SubTaskDispatchServiceImpl.isPrecheckFailure(
                GitDispatchPreparer.Status.ENV_UNSUPPORTED)).isTrue();
        assertThat(SubTaskDispatchServiceImpl.isPrecheckFailure(
                GitDispatchPreparer.Status.START_POINT_UNDECIDED)).isTrue();
    }

    @Test
    @DisplayName("瞬态失败 / 白名单拒绝 ⇒ 非 precheck（留 PENDING 可重试）")
    void transientAndRejectedAreNotPrecheck() {
        assertThat(SubTaskDispatchServiceImpl.isPrecheckFailure(
                GitDispatchPreparer.Status.FAILED)).isFalse();
        assertThat(SubTaskDispatchServiceImpl.isPrecheckFailure(
                GitDispatchPreparer.Status.REJECTED)).isFalse();
    }
}