package com.helloai.core.task.support;

import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.agent.runtime.git.GitExecutorBranchCleanupService;
import com.helloai.core.task.port.TaskGitDeliveryView;
import com.helloai.core.task.service.TaskGitDeliveryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 最终报告最终交付事实快照渲染测试（最高优先级事实源）。 */
@DisplayName("最终报告最终交付事实快照")
class FinalReportDeliveryFactsServiceTest {

    private TaskGitDeliveryService deliveryService;
    private FinalReportDeliveryFactsService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        deliveryService = mock(TaskGitDeliveryService.class);
        ObjectProvider<TaskGitDeliveryService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(deliveryService);
        service = new FinalReportDeliveryFactsService(provider);
    }

    @Test
    @DisplayName("包含最终分支/HEAD/基线/变更文件/验收/人工签收/清理状态，并显式披露 HEAD 与收口边界差异")
    void shouldRenderAuthoritativeDeliveryFactsIncludingHeadBoundaryMismatch() {
        TaskGitDeliveryView view = new TaskGitDeliveryView(
                7L, "trade-cloud", DeliveryState.HUMAN_ACCEPTED, true,
                new TaskGitDeliveryView.Workspace("trade-cloud", "https://gitee.com/x/trade-cloud",
                        1L, 2L, "E:/ws/repo", "master", "helloai/t7",
                        "d55216c", "fix: strict validation", "2026-12-17T18:00:00+08:00",
                        null, null, null),
                new TaskGitDeliveryView.Changes("ade19bc", "cc60b7e", 2,
                        List.of(new TaskGitDeliveryView.FileChange(
                                "src/Foo.java", "MODIFY", 10, 2, false, "huge diff should not appear")),
                        List.of(new TaskGitDeliveryView.Commit(
                                "abcdef1234567890", 21L, "dev", "fix: strict validation", "t"))),
                new TaskGitDeliveryView.Acceptance(AcceptanceKind.AUTOMATED, "mvn test", "PASSED",
                        0, 123L, "sandbox", "2026-12-17T16:00:00+08:00",
                        "cc60b7e", "cc60b7e", "MATCH", "tests passed",
                        new TaskGitDeliveryView.Reviewer("APPROVED", "reviewer-1",
                                "2026-12-17T16:01:00+08:00", "符合要求")),
                "git fetch origin", new TaskGitDeliveryView.Actions(false, false, false, true, null),
                List.of("历史告警"), List.of(new TaskGitDeliveryView.SubTaskSummary(
                        21L, "严格校验", SubTaskStatus.DONE, AcceptanceKind.AUTOMATED, "PASSED",
                        "APPROVED", "cc60b7e", "cc60b7e")));
        when(deliveryService.getForInternal(7L)).thenReturn(view);

        String facts = service.build(7L, Map.of(
                GitExecutorBranchCleanupService.STATUS_KEY, GitExecutorBranchCleanupService.STATUS_DONE));

        assertThat(facts)
                .contains("最终交付事实快照（服务端生成；最高优先级")
                .contains("交付状态：HUMAN_ACCEPTED")
                .contains("任务交付分支：helloai/t7")
                .contains("任务基线 baseSha：ade19bc")
                .contains("最近平台边界收口 SHA：cc60b7e")
                .contains("当前任务分支 HEAD：d55216c")
                .contains("当前 HEAD 与最近平台边界收口是否一致：不一致")
                .contains("不得把当前 HEAD 的补充内容写成已经平台验收/审核的事实")
                .contains("验收状态：PASSED")
                .contains("最新审核结论：APPROVED")
                .contains("执行者分支清理状态：DONE")
                .contains("MODIFY src/Foo.java (+10/-2)")
                .contains("abcdef123456 subTaskId=21 fix: strict validation")
                .contains("#21 严格校验")
                .contains("历史告警")
                .doesNotContain("huge diff should not appear");
    }

    @Test
    @DisplayName("清理失败时如实展示错误，不把清理写成成功")
    void shouldRenderCleanupFailure() {
        when(deliveryService.getForInternal(7L)).thenReturn(minimalView());
        String facts = service.build(7L, Map.of(
                GitExecutorBranchCleanupService.STATUS_KEY, GitExecutorBranchCleanupService.STATUS_FAILED,
                GitExecutorBranchCleanupService.ERROR_KEY, "archive tag conflict"));

        assertThat(facts).contains("FAILED").contains("archive tag conflict");
    }

    @Test
    @DisplayName("无视图/不可用：明确声明不可用，不编造交付分支")
    void shouldFailOpenWithExplicitUnavailableText() {
        when(deliveryService.getForInternal(7L)).thenReturn(null);

        String facts = service.build(7L, Map.of());

        assertThat(facts).contains("无 Git 交付视图").doesNotContain("helloai/t7");
    }

    private static TaskGitDeliveryView minimalView() {
        return new TaskGitDeliveryView(
                7L, "trade-cloud", DeliveryState.READY_FOR_HUMAN, true,
                new TaskGitDeliveryView.Workspace("trade-cloud", "url", 1L, 2L,
                        "path", "master", "helloai/t7", "abc123", "subject", "at", null, null, null),
                new TaskGitDeliveryView.Changes("base", "abc123", 0, List.of(), List.of()),
                null, null, new TaskGitDeliveryView.Actions(false, false, false, false, null),
                List.of(), List.of());
    }
}
