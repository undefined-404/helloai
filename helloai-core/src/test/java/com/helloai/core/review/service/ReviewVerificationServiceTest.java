package com.helloai.core.review.service;

import com.helloai.common.config.ReviewProperties;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.core.agent.runtime.git.AcceptanceVerifier;
import com.helloai.core.task.port.SubTaskView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * reviewer 侧确定性复验（`GT-6②` / `B4-2`）单测。
 *
 * <p>本类钉的是「什么情况该拦、什么情况不该拦」：只有 {@code FAILED} 构成
 * 「模型说通过、平台实测失败」的冲突；未声明命令 / 环境不可用 / 开关关闭都必须放行，
 * 否则沙箱缺工具会被误记成代码错，触发无意义返工。B4-2 起复验对象改为候选工作区
 * （{@code verifyForCandidate}，expectedSha = candidateSha）。</p>
 */
@DisplayName("reviewer 侧复验（GT-6②）")
class ReviewVerificationServiceTest {

    private AcceptanceVerifier acceptanceVerifier;
    private ReviewProperties properties;
    private ReviewVerificationService service;

    @BeforeEach
    void setUp() {
        acceptanceVerifier = mock(AcceptanceVerifier.class);
        properties = new ReviewProperties();
        service = new ReviewVerificationService(acceptanceVerifier, properties);
    }

    @Test
    @DisplayName("未声明 acceptanceCommand ⇒ NOT_APPLICABLE，不调用执行通道")
    void noCommandIsNotApplicable() {
        ReviewVerificationService.Outcome outcome = service.verify(subTask(Map.of()));

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.NOT_APPLICABLE);
        assertThat(outcome.blocksPass()).isFalse();
        verify(acceptanceVerifier, never()).verifyForCandidate(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("命令通过 ⇒ PASSED，不构成冲突")
    void passedDoesNotBlock() {
        when(acceptanceVerifier.verifyForCandidate(eq(10L), eq(22L), any(), any(), eq("cand-1")))
                .thenReturn(new AcceptanceVerifier.Result(
                        AcceptanceVerifier.Status.PASSED, "ok", 0, "mvn test", "ok", "cand-1"));

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand(), "cand-1");

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.PASSED);
        assertThat(outcome.blocksPass()).isFalse();
        verify(acceptanceVerifier, never()).verify(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("命令失败 ⇒ FAILED，构成「通过但实测失败」的冲突")
    void failedBlocksPass() {
        when(acceptanceVerifier.verifyForCandidate(eq(10L), eq(22L), any(), any(), eq("cand-1")))
                .thenReturn(new AcceptanceVerifier.Result(
                        AcceptanceVerifier.Status.FAILED, "exit 1", 1, "mvn test", "boom", "cand-1"));

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand(), "cand-1");

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.FAILED);
        assertThat(outcome.blocksPass()).isTrue();
    }

    @Test
    @DisplayName("环境不可用 ⇒ 不构成冲突（沙箱缺工具不是代码错）")
    void environmentUnavailableDoesNotBlock() {
        when(acceptanceVerifier.verifyForCandidate(eq(10L), eq(22L), any(), any(), eq("cand-1")))
                .thenReturn(new AcceptanceVerifier.Result(
                        AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE, "no mvn", null, "mvn test", null));

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand(), "cand-1");

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
        assertThat(outcome.blocksPass()).isFalse();
    }

    @Test
    @DisplayName("开关关闭 ⇒ NOT_APPLICABLE，不调用执行通道")
    void disabledIsNotApplicable() {
        properties.setVerificationEnabled(false);

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand());

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.NOT_APPLICABLE);
        verify(acceptanceVerifier, never()).verifyForCandidate(any(), any(), any(), any(), any());
        verify(acceptanceVerifier, never()).verify(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("执行通道抛异常 ⇒ 降级 ENVIRONMENT_UNAVAILABLE，不抛给评审链路")
    void channelExceptionDegrades() {
        when(acceptanceVerifier.verifyForCandidate(eq(10L), eq(22L), any(), any(), eq("cand-1")))
                .thenThrow(new IllegalStateException("channel down"));

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand(), "cand-1");

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
        assertThat(outcome.blocksPass()).isFalse();
    }

    @Test
    @DisplayName("★B4-2：复验走候选验收（verifyForCandidate + candidateSha），不走旧 verify")
    void usesCandidateVerificationAndReportsCandidateSha() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put(SubTaskContextKeys.ACCEPTANCE_COMMAND, Map.of(
                "cmd", "test -f gt4-probe.txt", "spec", "maven"));
        ctx.put("gitDispatch", Map.of(
                "repoUrl", "https://gitee.com/acme/repo",
                "baseSha", "abc123",
                "branchName", "helloai/t10-s22-a1",
                "startFrom", "fresh",
                "workDir", "/workspace/exec/s22/repo"));
        SubTaskView subTask = new SubTaskView(22L, 10L, SubTaskStatus.REVIEW, null, 0,
                "写接口文档", "整理 REST 接口清单", "接口文档", "覆盖全部端点", null, ctx, List.of());
        ArgumentCaptor<AcceptanceCommand> captor = ArgumentCaptor.forClass(AcceptanceCommand.class);
        when(acceptanceVerifier.verifyForCandidate(eq(10L), eq(22L), captor.capture(), any(), eq("cand-sha")))
                .thenReturn(new AcceptanceVerifier.Result(
                        AcceptanceVerifier.Status.PASSED, "ok", 0, "test -f gt4-probe.txt", "ok", "cand-sha"));

        ReviewVerificationService.Outcome outcome = service.verify(subTask, "cand-sha");

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.PASSED);
        assertThat(captor.getValue().cmd()).isEqualTo("test -f gt4-probe.txt");
        assertThat(captor.getValue().spec()).isEqualTo("maven");
        verify(acceptanceVerifier).verifyForCandidate(eq(10L), eq(22L), any(), any(), eq("cand-sha"));
        verify(acceptanceVerifier, never()).verify(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("保留旧入口 verify(subTask) ⇒ 透传 candidateSha=null（不伪造候选绑定）")
    void legacyEntryDelegatesWithNullCandidate() {
        when(acceptanceVerifier.verifyForCandidate(eq(10L), eq(22L), any(), any(), eq(null)))
                .thenReturn(new AcceptanceVerifier.Result(
                        AcceptanceVerifier.Status.PASSED, "ok", 0, "mvn test", "ok"));

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand());

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.PASSED);
        verify(acceptanceVerifier).verifyForCandidate(eq(10L), eq(22L), any(), any(), eq(null));
    }

    private static SubTaskView subTaskWithCommand() {
        return subTask(Map.of(SubTaskContextKeys.ACCEPTANCE_COMMAND,
                Map.of("cmd", "mvn -B test -DskipTests=false", "spec", "maven",
                        "cwd", "/workspace/exec/s22/repo")));
    }

    private static SubTaskView subTask(Map<String, Object> context) {
        return new SubTaskView(22L, 10L, SubTaskStatus.REVIEW, null, 0, "写接口文档",
                "整理 REST 接口清单", "接口文档", "覆盖全部端点", null, context, List.of());
    }
}
