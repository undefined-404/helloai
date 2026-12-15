package com.helloai.core.review.service;

import com.helloai.common.config.ReviewProperties;
import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.core.agent.runtime.git.AcceptanceVerifier;
import com.helloai.core.task.port.SubTaskView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * reviewer 侧确定性复验（`GT-6②` / `B4-2`）：在独立候选工作区
 * {@code /workspace/integration/repo} 上复跑命令，expectedSha = candidateSha。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewVerificationService {

    private final AcceptanceVerifier acceptanceVerifier;
    private final ReviewProperties reviewProperties;

    public Outcome verify(SubTaskView subTask) {
        return verify(subTask, null);
    }

    public Outcome verify(SubTaskView subTask, String candidateSha) {
        if (!reviewProperties.isVerificationEnabled()) {
            return new Outcome(AcceptanceVerifier.Status.NOT_APPLICABLE,
                    "reviewer 侧复验未启用（helloai.review.verification-enabled=false）", null, null);
        }
        if (subTask == null || subTask.taskId() == null || subTask.id() == null) {
            return new Outcome(AcceptanceVerifier.Status.NOT_APPLICABLE,
                    "缺少任务 / 子任务标识，无法定位工作区", null, null);
        }
        AcceptanceCommand command = AcceptanceCommand.parse(subTask.context() == null
                ? null : subTask.context().get(AcceptanceCommand.CONTEXT_KEY));
        if (command == null) {
            return new Outcome(AcceptanceVerifier.Status.NOT_APPLICABLE,
                    "未声明 acceptanceCommand（sub_task.context." + AcceptanceCommand.CONTEXT_KEY
                            + "），reviewer 侧无确定性验证", null, null);
        }
        Object declaredKind = subTask.context() == null
                ? null : subTask.context().get(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED);
        AcceptanceKind kind = AcceptanceKind.parse(declaredKind instanceof String text ? text : null);
        try {
            AcceptanceVerifier.Result result = acceptanceVerifier.verifyForCandidate(
                    subTask.taskId(), subTask.id(), command, kind, candidateSha);
            log.info("reviewer 侧候选复验完成: subTaskId={}, candidateSha={}, status={}, exitCode={}, cmd={}",
                    subTask.id(), candidateSha, result.status(), result.exitCode(), result.command());
            return new Outcome(result.status(), result.message(), result.command(), result.exitCode());
        } catch (Exception e) {
            log.warn("reviewer 侧复验通道异常，按环境不可用降级（不阻断通过）: subTaskId={}, err={}",
                    subTask.id(), e.toString());
            return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                    "复验通道异常（未得到退出码）: " + e.getMessage(), command.cmd(), null);
        }
    }

    public record Outcome(AcceptanceVerifier.Status status, String message,
                          String command, Integer exitCode) {
        public boolean blocksPass() {
            return status == AcceptanceVerifier.Status.FAILED;
        }
    }
}
