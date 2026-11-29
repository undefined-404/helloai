package com.helloai.api.dto.task;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class CreateTaskRequest {
    @NotBlank(message = "任务名称不能为空")
    private String title;
    private String description;

    /** 任务级 SLA 分钟数（可空，null=无时限；confirmPlan 时下发子任务 deadline）。 */
    private Integer slaMinutes;

    /**
     * 任务级 Agent 指定策略（透传；可空，null=不设置）。
     *
     * <p>键结构见 {@code TaskAgentPolicy}：plannerAgentId / executorAgentIds[] /
     * reviewerAgentId / fallbackPolicy / difficulty；编辑时传空 Map 表示清空。</p>
     */
    private Map<String, Object> agentPolicy;

    /**
     * 任务要求的能力列表（透传；可空，null=不设置；编辑时空列表表示清空）。
     *
     * <p>非空时执行者必须全部具备（AND 语义）。</p>
     */
    private List<String> requiredSkills;

    /**
     * 交付物原型（拆解维度，`TD-1`）：BUILD / DOCUMENT / RESEARCH / DATA / OPERATE / DECIDE。
     *
     * <p>可空，null 或空白=不修改该字段（局部更新语义）。人工编辑为权威输入，不做强校验；
     * 非法值由服务端回落 BUILD（{@code TaskArchetype.parse} 收口）。
     * 未走澄清链路的任务默认 BUILD，与改造前行为一致。</p>
     */
    private String taskArchetype;

    /**
     * 任务级上下文（可空；透传写入 {@code task.context}，见 {@code TaskContextKeys}）。
     *
     * <p><b>为什么要有这个字段</b>（`GT-5`）：在此之前<b>没有任何接口</b>能把「这个任务用哪个仓库」
     * 传进来——{@code task.context} 是只出不进的 JSONB，只能直接改库。而 {@code RepoDeclaration}
     * 与 {@code GitDispatchPreparer} 都以 {@code task.context.repoUrl} 为唯一入口，故缺这一环时
     * git 链路在 API 层面根本不可达（真机联调只能靠手工 UPDATE）。</p>
     *
     * <p><b>★这里是「白名单键」，不是自由透传</b>：{@code task.context} 上还有其它写方
     * （澄清链路写 {@code requirementPackage} / {@code conversationId}，推理链写
     * {@code executionEnv}，派发写 {@code gitDispatch}），允许调用方塞任意键会让「谁写的」
     * 无从追溯，且能直接伪造派发载荷（{@code gitDispatch} 一旦被伪造，执行方拿到的分支名
     * 与基线就不再由平台算出）。故只接受 {@link #ALLOWED_CONTEXT_KEYS} 里的键，其余<b>整单拒绝</b>
     * 而不是静默丢弃——静默丢弃会让调用方以为写进去了。</p>
     *
     * <p><b>为什么键名是扁平的四个</b>（{@code repoUrl} / {@code baseSha} / {@code branchName} /
     * {@code startFrom}）而不是复用 {@code executionEnv.repo}：两者<b>语义不同</b>，不是重复。
     * {@code executionEnv.repo}（{@link com.helloai.common.util.ExecutionEnv.Repo}）回答的是
     * 「执行环境里有没有代码、在哪」，它的 {@code baseRef} 是<b>运行时基线</b>（照哪个分支/tag 起环境）；
     * 本组四键回答的是「平台把仓库克隆到哪、从哪个 commit 算 diff、执行者往哪条分支写」。
     * 混用会让「代码基线」与「环境基线」被当成一件事——而它们跟 git 提交图无关。</p>
     */
    private Map<String, Object> context;

    /**
     * 允许经本接口写入 {@code task.context} 的键（其余一律拒绝）。
     *
     * <p>只放 <b>{@code RepoDeclaration} 认的四个键</b>。不放 {@code gitDispatch}（平台算出来的，
     * 调用方伪造即等于跳过分支计算）、不放 {@code executionEnv} / {@code requirementPackage}
     * （各有专门写方，抢写会与拆解链打架）。</p>
     *
     * <p><b>为什么这里写字面量而不引用 {@code RepoDeclaration} 的常量</b>：{@code RepoDeclaration}
     * 在 {@code core.agent.runtime.git}，属<b>运行时内部类型</b>；DTO 是对外契约层，引用它会把
     * 「内部实现换个包名」变成「对外契约变更」。两处字符串一致由
     * {@code CreateTaskRequestContextKeysTest} 的相等性断言守住——那条断言才是防分叉的地方，
     * 不是 import。</p>
     */
    public static final List<String> ALLOWED_CONTEXT_KEYS = List.of(
            "repoUrl", "baseSha", "branchName", "startFrom");
}
