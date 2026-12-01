package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.TaskTimelinePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 远端任务分支记账（`GT-7`）：{@code KEY_READY} 只在<b>真拿到 sha</b> 时写。
 *
 * <p>「成功但 sha 为空」是唯一会把任务静默卡死的形态：写进 {@code KEY_READY=null}
 * 等于没写，却会顺手清掉意图——job 不再重扫，派发前置永远判未就绪，且没有任何报错。
 * 本类钉住这三条分支：成功 / 成功但空 sha / 失败。</p>
 */
@DisplayName("远端任务分支记账（GT-7）")
class GitRemoteBranchPreparerTest {

    private static final long TASK_ID = 7L;

    private final GitTaskContextPort contextPort = mock(GitTaskContextPort.class);
    private final GitBoundarySyncService boundarySyncService = mock(GitBoundarySyncService.class);
    private final TaskTimelinePort timelinePort = mock(TaskTimelinePort.class);
    private final GitRemoteBranchPreparer preparer;
    private Map<String, Object> lastPatch;

    GitRemoteBranchPreparerTest() {
        GitProperties properties = new GitProperties();
        properties.setEnabled(true);
        this.preparer = new GitRemoteBranchPreparer(
                properties, contextPort, boundarySyncService, timelinePort);
    }

    @BeforeEach
    void setUp() {
        Map<String, Object> context = new HashMap<>();
        context.put(GitRemoteBranchIntent.KEY_INTENT, "2026-11-30T00:00:00Z");
        context.put(GitRemoteBranchIntent.KEY_FAILURES, 1);
        when(contextPort.findContext(TASK_ID)).thenReturn(context);
        doAnswer(invocation -> {
            Map<String, Object> patch = invocation.getArgument(1);
            lastPatch = new HashMap<>(patch);
            return null;
        }).when(contextPort).patchContext(eq(TASK_ID), anyMap());
    }

    @Test
    @DisplayName("成功且带 sha ⇒ 写 ready、清意图、失败计数归零")
    void successWithShaWritesReady() {
        when(boundarySyncService.ensureRemoteTaskBranch(eq(TASK_ID), isNull(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(new GitRemoteGateway.CreateBranchResult(
                        GitRemoteGateway.CreateBranchStatus.CREATED, "abc1234", "ok", null));

        assertThat(preparer.prepareOne(TASK_ID)).isTrue();

        assertThat(lastPatch).containsEntry(GitRemoteBranchIntent.KEY_READY, "abc1234");
        assertThat(lastPatch).containsEntry(GitRemoteBranchIntent.KEY_FAILURES, 0);
        // 清意图必须显式置 null（键在、值为 null），否则扫待办的 SQL 仍会命中
        assertThat(lastPatch).containsKey(GitRemoteBranchIntent.KEY_INTENT);
        assertThat(lastPatch.get(GitRemoteBranchIntent.KEY_INTENT)).isNull();
    }

    @Test
    @DisplayName("★成功但 sha 为空 ⇒ 不写 ready、不清意图、失败计数 +1")
    void successWithoutShaFallsBackToFailure() {
        when(boundarySyncService.ensureRemoteTaskBranch(eq(TASK_ID), isNull(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(new GitRemoteGateway.CreateBranchResult(
                        GitRemoteGateway.CreateBranchStatus.CREATED, "  ", "ok", null));

        assertThat(preparer.prepareOne(TASK_ID)).isFalse();

        // 核心断言：空 sha 绝不落 ready（落 null 等于没写，却会清掉意图 ⇒ 静默卡死）
        assertThat(lastPatch).doesNotContainKey(GitRemoteBranchIntent.KEY_READY);
        // 意图保留：patch 里不出现该键 = DB 里的旧意图不动，job 下一轮会重扫
        assertThat(lastPatch).doesNotContainKey(GitRemoteBranchIntent.KEY_INTENT);
        assertThat(lastPatch).containsEntry(GitRemoteBranchIntent.KEY_FAILURES, 2);
    }

    @Test
    @DisplayName("失败 ⇒ 不写 ready、失败计数 +1、意图保留")
    void failureIncrementsAndKeepsIntent() {
        when(boundarySyncService.ensureRemoteTaskBranch(eq(TASK_ID), isNull(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(new GitRemoteGateway.CreateBranchResult(
                        GitRemoteGateway.CreateBranchStatus.FAILED, null, "connection refused", null));

        assertThat(preparer.prepareOne(TASK_ID)).isFalse();

        assertThat(lastPatch).doesNotContainKey(GitRemoteBranchIntent.KEY_READY);
        assertThat(lastPatch).doesNotContainKey(GitRemoteBranchIntent.KEY_INTENT);
        assertThat(lastPatch).containsEntry(GitRemoteBranchIntent.KEY_FAILURES, 2);
        verify(timelinePort).recordEvent(eq(TASK_ID), isNull(),
                eq(TimelineEventCode.GIT_REMOTE_BRANCH_PREPARE_FAILED.code()),
                eq(AgentRole.SYSTEM), isNull(), any());
    }

    @Test
    @DisplayName("★认证失败（不自愈）⇒ 一次即达阈值 3，并落 lastError 供排障")
    void authFailureTripsThresholdImmediately() {
        when(boundarySyncService.ensureRemoteTaskBranch(eq(TASK_ID), isNull(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(GitRemoteGateway.CreateBranchResult.of(
                        GitRemoteGateway.CreateBranchStatus.FAILED,
                        "fetch 失败（凭证问题）: not authorized",
                        GitTransportErrors.Kind.AUTH_FAILED));

        assertThat(preparer.prepareOne(TASK_ID)).isFalse();

        // 当前失败计数 1：认证类不累计到 2，直接抬到阈值（不再白等两轮 30s）
        assertThat(lastPatch).containsEntry(GitRemoteBranchIntent.KEY_FAILURES,
                GitRemoteBranchIntent.CONFIG_FAILURE_THRESHOLD);
        assertThat(lastPatch).containsKey(GitRemoteBranchIntent.KEY_LAST_ERROR);
        @SuppressWarnings("unchecked")
        Map<String, Object> lastError = (Map<String, Object>) lastPatch.get(GitRemoteBranchIntent.KEY_LAST_ERROR);
        assertThat(lastError).containsEntry("kind", "AUTH_FAILED");
    }

    @Test
    @DisplayName("网络类失败仍按 3 次阈值：先 +1 等自愈（Argo 同口径）")
    void networkFailureKeepsIncrementalThreshold() {
        when(boundarySyncService.ensureRemoteTaskBranch(eq(TASK_ID), isNull(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(GitRemoteGateway.CreateBranchResult.of(
                        GitRemoteGateway.CreateBranchStatus.FAILED,
                        "fetch 失败: connection refused",
                        GitTransportErrors.Kind.NETWORK));

        assertThat(preparer.prepareOne(TASK_ID)).isFalse();

        assertThat(lastPatch).containsEntry(GitRemoteBranchIntent.KEY_FAILURES, 2);
        assertThat(lastPatch).containsKey(GitRemoteBranchIntent.KEY_LAST_ERROR);
    }

    @Test
    @DisplayName("意图已被消费 ⇒ 不调远端、不写账（幂等）")
    void consumedIntentIsNoOp() {
        Map<String, Object> consumed = new HashMap<>();
        consumed.put(GitRemoteBranchIntent.KEY_INTENT, null);
        when(contextPort.findContext(TASK_ID)).thenReturn(consumed);

        assertThat(preparer.prepareOne(TASK_ID)).isTrue();

        verify(boundarySyncService, never()).ensureRemoteTaskBranch(eq(TASK_ID), isNull(),
                org.mockito.ArgumentMatchers.any());
        verify(contextPort, never()).patchContext(eq(TASK_ID), anyMap());
    }
}