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
 * reviewer 侧确定性复验（`GT-6②`）单测。
 *
 * <p>本类钉的是「什么情况该拦、什么情况不该拦」：只有 {@code FAILED} 构成
 * 「模型说通过、平台实测失败」的冲突；未声明命令 / 环境不可用 / 开关关闭都必须放行，
 * 否则沙箱缺工具会被误记成代码错，触发无意义返工。</p>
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
        verify(acceptanceVerifier, never()).verify(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("命令通过 ⇒ PASSED，不构成冲突")
    void passedDoesNotBlock() {
        when(acceptanceVerifier.verify(eq(10L), eq(22L), any(), any(), any()))
                .thenReturn(new AcceptanceVerifier.Result(
                        AcceptanceVerifier.Status.PASSED, "ok", 0, "mvn test", "ok"));

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand());

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.PASSED);
        assertThat(outcome.blocksPass()).isFalse();
    }

    @Test
    @DisplayName("命令失败 ⇒ FAILED，构成「通过但实测失败」的冲突")
    void failedBlocksPass() {
        when(acceptanceVerifier.verify(eq(10L), eq(22L), any(), any(), any()))
                .thenReturn(new AcceptanceVerifier.Result(
                        AcceptanceVerifier.Status.FAILED, "exit 1", 1, "mvn test", "boom"));

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand());

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.FAILED);
        assertThat(outcome.blocksPass()).isTrue();
    }

    @Test
    @DisplayName("环境不可用 ⇒ 不构成冲突（沙箱缺工具不是代码错）")
    void environmentUnavailableDoesNotBlock() {
        when(acceptanceVerifier.verify(eq(10L), eq(22L), any(), any(), any()))
                .thenReturn(new AcceptanceVerifier.Result(
                        AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE, "no mvn", null, "mvn test", null));

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand());

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
        assertThat(outcome.blocksPass()).isFalse();
    }

    @Test
    @DisplayName("开关关闭 ⇒ NOT_APPLICABLE，不调用执行通道")
    void disabledIsNotApplicable() {
        properties.setVerificationEnabled(false);

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand());

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.NOT_APPLICABLE);
        verify(acceptanceVerifier, never()).verify(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("执行通道抛异常 ⇒ 降级 ENVIRONMENT_UNAVAILABLE，不抛给评审链路")
    void channelExceptionDegrades() {
        when(acceptanceVerifier.verify(eq(10L), eq(22L), any(), any(), any()))
                .thenThrow(new IllegalStateException("channel down"));

        ReviewVerificationService.Outcome outcome = service.verify(subTaskWithCommand());

        assertThat(outcome.status()).isEqualTo(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE);
        assertThat(outcome.blocksPass()).isFalse();
    }

    @Test
    @DisplayName("cwd 缺省 ⇒ 回落到 gitDispatch.workDir（平台仓尚未含执行者改动）")
    void defaultsCwdToExecutorWorkDir() {
        String workDir = "/workspace/exec/s22/repo";
        Map<String, Object> ctx = new HashMap<>();
        ctx.put(SubTaskContextKeys.ACCEPTANCE_COMMAND, Map.of(
                "cmd", "test -f gt4-probe.txt", "spec", "maven"));
        ctx.put("gitDispatch", Map.of(
                "repoUrl", "https://gitee.com/acme/repo",
                "baseSha", "abc123",
                "branchName", "helloai/t10-s22-a1",
                "startFrom", "fresh",
                "workDir", workDir));
        SubTaskView subTask = new SubTaskView(22L, 10L, SubTaskStatus.REVIEW, null, 0,
                "写接口文档", "整理 REST 接口清单", "接口文档", "覆盖全部端点", null, ctx, List.of());
        ArgumentCaptor<AcceptanceCommand> captor = ArgumentCaptor.forClass(AcceptanceCommand.class);
        when(acceptanceVerifier.verify(eq(10L), eq(22L), captor.capture(), any(), any()))
                .thenReturn(new AcceptanceVerifier.Result(
                        AcceptanceVerifier.Status.PASSED, "ok", 0, "test -f gt4-probe.txt", "ok"));

        service.verify(subTask);

        assertThat(captor.getValue().cwd()).isEqualTo(workDir);
    }

    @Test
    @DisplayName("cwd 声明平台默认 /workspace ⇒ 同样回落到执行者 workDir（规划器常见写法）")
    void platformWorkspaceCwdFallsBackToExecutorWorkDir() {
        String workDir = "/workspace/exec/s22/repo";
        Map<String, Object> ctx = new HashMap<>();
        ctx.put(SubTaskContextKeys.ACCEPTANCE_COMMAND, Map.of(
                "cmd", "test -f gt4-probe.txt", "cwd", "/workspace"));
        ctx.put("gitDispatch", Map.of(
                "repoUrl", "https://gitee.com/acme/repo",
                "baseSha", "abc123",
                "branchName", "helloai/t10-s22-a1",
                "startFrom", "fresh",
                "workDir", workDir));
        SubTaskView subTask = new SubTaskView(22L, 10L, SubTaskStatus.REVIEW, null, 0,
                "写接口文档", "整理 REST 接口清单", "接口文档", "覆盖全部端点", null, ctx, List.of());
        ArgumentCaptor<AcceptanceCommand> captor = ArgumentCaptor.forClass(AcceptanceCommand.class);
        when(acceptanceVerifier.verify(eq(10L), eq(22L), captor.capture(), any(), any()))
                .thenReturn(new AcceptanceVerifier.Result(
                        AcceptanceVerifier.Status.PASSED, "ok", 0, "test -f gt4-probe.txt", "ok"));

        service.verify(subTask);

        assertThat(captor.getValue().cwd()).isEqualTo(workDir);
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