package com.helloai.core.review.service;

import com.helloai.common.config.ReviewProperties;
import com.helloai.common.constant.AcceptanceKind;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.util.AcceptanceCommand;
import com.helloai.core.agent.runtime.git.AcceptanceVerifier;
import com.helloai.core.agent.runtime.git.GitDispatchPayload;
import com.helloai.core.task.port.SubTaskView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Set;

/**
 * reviewer 侧确定性复验（`GT-6②`）。
 *
 * <p><b>为什么不能只信 verdict</b>：verdict 是模型对 diff 的自述，模型可以读到「测试文件新增了」
 * 就判通过；而「这条命令在提交上真能跑通」是确定性事实。本服务把后者取回来，作为
 * 「通过」判定的独立证据。</p>
 *
 * <p><b>为什么复用 {@link AcceptanceVerifier} 而不是另建执行通道</b>：两者的输入（声明命令 +
 * cwd + spec）和失败语义（命令失败 / 环境不可用 / 未声明）完全相同，各写一套必然分叉；
 * 尤其 {@code ENVIRONMENT_UNAVAILABLE} 与 {@code FAILED} 的区分是「别把沙箱缺工具记成代码错」
 * 的唯一依据，分叉的代价是一次无意义返工。</p>
 *
 * <p><b>判定边界</b>：本服务只回答「命令跑没跑、过没过」，不替调用方决定处置。
 * 调用方按「reviewer 通过 + 命令失败 ⇒ 不可采信」处理；命令通过不额外加权
 * （reviewer 仍可基于其它理由驳回）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewVerificationService {

    /** 平台默认工作目录：声明这两个之一时按执行者 workDir 复验（规划器常写 `/workspace`）。 */
    private static final Set<String> PLATFORM_DEFAULT_CWDS =
            Set.of(AcceptanceCommand.DEFAULT_CWD, "/workspace");

    private final AcceptanceVerifier acceptanceVerifier;
    private final ReviewProperties reviewProperties;

    /**
     * 对子任务声明的验收命令做一次复验。
     *
     * <p>永不抛异常：复验是评审链路的附加证据，通道故障不应让「审核」本身失败；
     * 任何异常都降级为 {@code ENVIRONMENT_UNAVAILABLE}（不阻断通过）。</p>
     */
    public Outcome verify(SubTaskView subTask) {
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
        // 复验必须跑在执行者实际工作区：拆解侧未显式声明 cwd 时，命令会回落 /workspace/repo
        // （平台仓），而审核通过前平台仓还没有执行者的改动 ⇒ 复验必然失败（真机已复现）。
        command = withExecutorWorkDir(command, subTask);
        // 复验只在 command != null 时到达，kind 不参与判定；仍按声明值传入，避免两侧各写一份口径
        Object declaredKind = subTask.context() == null
                ? null : subTask.context().get(SubTaskContextKeys.ACCEPTANCE_KIND_DECLARED);
        AcceptanceKind kind = AcceptanceKind.parse(declaredKind instanceof String text ? text : null);
        try {
            // expectedSha=null：review 侧复验发生在合并之前，不参与发布前 sha 断言（GT-13②）
            AcceptanceVerifier.Result result = acceptanceVerifier.verify(
                    subTask.taskId(), subTask.id(), command, kind, null);
            log.info("reviewer 侧复验完成: subTaskId={}, status={}, exitCode={}, cmd={}",
                    subTask.id(), result.status(), result.exitCode(), result.command());
            return new Outcome(result.status(), result.message(), result.command(), result.exitCode());
        } catch (Exception e) {
            log.warn("reviewer 侧复验通道异常，按环境不可用降级（不阻断通过）: subTaskId={}, err={}",
                    subTask.id(), e.toString());
            return new Outcome(AcceptanceVerifier.Status.ENVIRONMENT_UNAVAILABLE,
                    "复验通道异常（未得到退出码）: " + e.getMessage(), command.cmd(), null);
        }
    }

    /**
     * 复验工作目录：平台默认目录（{@code /workspace/repo}、{@code /workspace}）覆盖为执行者
     * {@code workDir}；自定义子目录原样尊重。
     *
     * <p><b>为什么把 {@code /workspace} 也算默认</b>：规划器生成 `acceptanceCommand` 时常把
     * cwd 写成 {@code /workspace}（不是协议默认 {@code /workspace/repo}），但执行者实际落点是
     * {@code exec/s{sid}/repo}；不覆盖就会「文件确实写了、复验却找不到」。自定义子目录
     * （如 {@code /workspace/exec/s22/repo/sub}）仍保留声明值，避免误改有意的路径。</p>
     */
    private static AcceptanceCommand withExecutorWorkDir(AcceptanceCommand command, SubTaskView subTask) {
        if (!PLATFORM_DEFAULT_CWDS.contains(command.cwd())) {
            return command;
        }
        GitDispatchPayload dispatch = GitDispatchPayload.from(subTask.context() == null
                ? null : subTask.context().get(GitDispatchPayload.KEY));
        if (dispatch == null || dispatch.workDir() == null || dispatch.workDir().isBlank()) {
            return command;
        }
        return new AcceptanceCommand(command.cmd(), dispatch.workDir(), command.spec(),
                command.timeoutSeconds(), command.expectExitCode(), command.verifiesCodeDeclared());
    }

    /**
     * 复验结论。
     *
     * @param status   与 {@link AcceptanceVerifier.Status} 同义
     * @param message  人可读原因（进时间线 / 人工标记）
     * @param command  实际执行命令；未执行时为 {@code null}
     * @param exitCode 退出码；未真正执行时为 {@code null}（不要填 0）
     */
    public record Outcome(AcceptanceVerifier.Status status, String message,
                          String command, Integer exitCode) {

        /** 是否构成「reviewer 通过但平台实测失败」的冲突（只有这一档需要拦）。 */
        public boolean blocksPass() {
            return status == AcceptanceVerifier.Status.FAILED;
        }
    }
}