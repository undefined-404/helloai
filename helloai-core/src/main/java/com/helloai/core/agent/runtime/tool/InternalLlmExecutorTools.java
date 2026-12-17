package com.helloai.core.agent.runtime.tool;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.ManualInterventionReasons;
import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.common.util.ExecutorSandboxSpec;
import com.helloai.core.agent.runtime.git.ExecutorCommitCoordinator;
import com.helloai.core.agent.runtime.git.GitInvocationGuard;
import com.helloai.core.agent.port.AttachmentPort;
import com.helloai.core.agent.port.AttachmentRef;
import com.helloai.core.agent.port.ChatAttachmentMediaPort;
import com.helloai.core.agent.port.ConversationMediaRefPort;
import com.helloai.core.agent.port.MediaRef;
import com.helloai.core.agent.port.SubTaskCommandPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.service.ConversationService;
import com.helloai.core.agent.runtime.sandbox.ExecuteResponse;
import com.helloai.core.agent.runtime.sandbox.SandboxArtifact;
import com.helloai.core.agent.runtime.sandbox.SandboxCallLedger;
import com.helloai.core.agent.runtime.sandbox.SandboxCallOrigin;
import com.helloai.core.agent.runtime.sandbox.SandboxExecutionService;
import com.helloai.core.agent.runtime.sandbox.SkillInstallResult;
import com.helloai.core.agent.runtime.sandbox.StagedPathUtil;
import com.helloai.core.agent.runtime.sandbox.impl.SkillExecutionSupport;
import com.helloai.core.agent.service.McpToolService;
import com.helloai.core.agent.service.SkillArtifactExportService;
import com.helloai.core.agent.skill.AgentSkillSpecService;
import com.helloai.core.agent.skill.SkillPackage;
import com.helloai.core.agent.tool.ToolContext;
import com.helloai.core.agent.tool.ToolDefinition;
import com.helloai.core.agent.tool.ToolInvocationContext;
import com.helloai.core.agent.tool.ToolRegistry;
import com.helloai.core.shared.util.AttachmentContentPolicy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内部 LLM 执行者（{@code API_KEY_LLM}）的<b>进程内工具通道</b>（REF-8.1 M1）。
 *
 * <p><b>为什么存在</b>：内部执行走进程内 {@code AgentLoop}、无 MCP session（{@code McpAuthContext} 无 sessionId），
 * 注入 {@link McpMcpServer} 的 13 个 {@code @Tool} 必 401（L3 P1-1 根因）。本类提供不依赖 session 鉴权的进程内
 * {@code @Tool}，复用 {@link McpToolService} 纯 {@code agentId} 入参方法，只暴露内部执行者需要的子集。</p>
 *
 * <p><b>暴露边界（REF-8.1）</b>：工具名带 {@code internal_} 前缀与外部 MCP 区分；读型（detail/deps/status）
 * 复用 {@link McpToolService} 同名方法原生透传；{@code register_output_attachment} 走 {@link AttachmentPort#register}
 * 仅登记附件、<b>不触发状态机</b>（最终结果由 {@code ExecutionResultHandler} source=INTERNAL 统一回写）。
 * <b>不</b>暴露 {@code submitResult}（与 INTERNAL 双写冲突）/ {@code uploadArtifact}（与平台自动物化重复）/
 * 生命周期工具（{@code claimSubTask}/{@code heartbeat}/{@code checkIn}/{@code checkOut}/{@code pullTasks}，
 * 服务外部轮询上岗，与内部已派单场景冲突）。</p>
 *
 * <p><b>接入</b>：经独立 {@link ToolCallbackProvider} 注册进 spring-ai（与 {@code McpToolConfig.mcpToolCallbacks()} 并存），
 * 工具名进 {@link ToolRegistry} 目录；内部 LLM 授权集（{@code AgentMcpServerServiceImpl} 的 {@code API_KEY_LLM} 分支）
 * 返回这些名字，模型经 {@code RuntimeTurnExecutor} 的 {@code resolve} 看到并调用。</p>
 *
 * <p><b>鉴权纪律（REF-8.1 A1）</b>：本类<b>不</b>做 {@code McpAuthContext.requireAuthId}——{@code agentId/subTaskId}
 * 由 {@code RuntimeTurnExecutor} 在 {@code agentLoop.run()} 前经 {@link com.helloai.core.agent.tool.ToolInvocationContext}
 * 绑定，{@code ToolCallbackToolExecutor} 调用前<b>带外注入</b>（{@code internal_} 前缀 + schema 字段门控，注入值覆盖模型所给值）。
 * 故 {@code @ToolParam} 均标 {@code required=false}（平台自动注入、保留字段位供落点，不要求模型提供）。</p>
 *
 * <p><b>强制闸门（REF-8.1 A1）</b>：每个方法入口先 {@link #requireInternalChain()}，未绑定执行链上下文即拒绝，
 * 一律用<b>绑定的</b> {@code agentId/subTaskId}（不信任入参）。兜底「{@code internal_} 工具曾因单 provider 合并进入外部
 * {@code tools/list}」：外部持牌方即便看到工具名也无法执行，消除跨 agent 读子任务/读任意附件/往他人子任务登记产物的越权面。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InternalLlmExecutorTools {

    private final McpToolService mcpToolService;
    private final AttachmentPort attachmentPort;
    /** 技能解析服务（REF-8.3：全量目录 + 惰性加载）；走 {@code getPackage} / {@code loadBody}。 */
    private final AgentSkillSpecService agentSkillSpecService;
    /** 子任务命令端口（REF-8.1.1：自报阻塞 → {@code block} + 人工介入标记）。 */
    private final SubTaskCommandPort subTaskCommandPort;
    /** 沙箱执行通道（S-7，沙箱执行链设计方案 §3.3）：{@code internal_run_in_sandbox} 的底层执行。 */
    private final SandboxExecutionService sandboxExecutionService;
    /** 技能执行编排（`SKX-8`）：{@code internal_run_skill} 的「解析包 → 注入 → 在技能根执行」。 */
    private final SkillExecutionSupport skillExecutionSupport;
    /** 产物落地（`SKX-11`）：{@code internal_export_artifact} 的「沙箱字节 → 对象存储 → 附件登记」。 */
    private final SkillArtifactExportService skillArtifactExportService;
    /** 对话流写入（LOG-20261112）：自报阻塞后在执行对话流补一条结论，避免执行轮只挂请求、无结论。 */
    private final ConversationService conversationService;
    /** 沙箱调用台账（`SL-5`）：{@code internal_list_sandbox_calls} 的只读事实源。 */
    private final SandboxCallLedger sandboxCallLedger;
    /**
     * 工具注册表（MA-5）：{@code internal_load_tool} 经 {@code resolve} 取「与模型可见同源」的生效描述。
     *
     * <p><b>为什么用 {@link ObjectProvider} 而非直接注入</b>：{@code McpToolConfig.internalToolCallbacks()}
     * 的 {@code @Bean} 依赖本组件，而 {@link ToolRegistryImpl} 又经字段注入 {@link InternalToolCallbacks}
     * （= 本组件的回调集合）——直接构造注入 {@link ToolRegistry} 会形成创建期循环依赖。
     * {@code ObjectProvider} 构造期零解析、调用期 {@link #getIfAvailable()} 惰性取，环被打破；
     * 与既有先例（{@code ToolRegistryImpl} / {@code RuntimeTurnExecutor} 对
     * {@code InternalToolCallbacks} 的字段注入绕环）同思路。</p>
     */
    private final ObjectProvider<ToolRegistry> toolRegistryProvider;
    /**
     * 约束文档目录（`G-037` 任务约束类型化试点）：{@code internal_list_constraint_docs} /
     * {@code internal_load_constraint_doc} 的白名单事实源（manifest + docRoot 解析，fail-open）。
     */
    private final com.helloai.core.shared.constraint.ConstraintDocCatalog constraintDocCatalog;
    /**
     * 子任务只读查询端口（`G-051`）：注入会话输入附件时需要 {@code taskId} 与 {@code sub_task.context}，
     * 二者都在快照里。走端口而非直接注入 {@code SubTaskService}，维持 {@code agent} 域不反向依赖 {@code task}。
     */
    private final SubTaskQueryPort subTaskQueryPort;
    /**
     * 会话附件作用域端口（`G-051`）：回答「本子任务作用域内有哪些会话输入附件」。
     *
     * <p>作用域键（{@code sub_task.context} 里的声明、{@code task.context.conversationId}）的解析留在
     * planner 域实现里，本域只拿到引用清单——同一事实不建第二事实源（判据 4）。</p>
     */
    private final ConversationMediaRefPort conversationMediaRefPort;
    /** 会话附件字节端口（`G-051`）：与视觉通道共用同一实现，注入侧不再自造一套对象存储读取。 */
    private final ChatAttachmentMediaPort chatAttachmentMediaPort;
    /**
     * 任务仓库定位（`GT-3`）：{@code internal_load_constraint_doc} 的 {@code repoPath} 通道
     * 需要知道「当前任务的仓库在哪个宿主目录」；与 git 审计工具共用同一份解析
     * （{@code GitWorkspaceLocator}），不在此处重算。
     */
    private final com.helloai.core.agent.runtime.git.GitWorkspaceLocator gitWorkspaceLocator;

    /** `GT-4②`：执行中途按阶段代提交（与执行结束的最终提交共用同一路径）。 */
    private final ExecutorCommitCoordinator commitCoordinator;

    /** 自报阻塞前置：必须先读过子任务详情（知情拒绝闸门，见 {@code internal_report_blocked}）。 */
    private static final String TOOL_GET_SUB_TASK_DETAIL = "internal_get_sub_task_detail";
    /** 阻塞原因最短长度（防敷衍式「做不到」）。 */
    private static final int MIN_BLOCKED_REASON_CHARS = 10;

    /** 显式选择执行规格（如 java）且调用方未给超时时的默认值：覆盖 Maven 首次依赖下载。 */
    private static final int DEFAULT_EXECUTOR_SPEC_TIMEOUT_SECONDS = 1_800;

    /** 有界取全工具单次输出上限（`RV-12`）：与 {@code ToolResultPruner} 阈值一致，避免二次裁剪。 */
    public static final int RANGE_MAX_CHARS = 8_192;
    /** 摘要工具头部字符数（`RV-12`）。 */
    public static final int DIGEST_HEAD_CHARS = 4_096;
    /** 摘要工具尾部字符数（`RV-12`）。 */
    public static final int DIGEST_TAIL_CHARS = 1_024;
    /** 区间工具默认长度。 */
    private static final int RANGE_DEFAULT_CHARS = 4_096;
    /** 区间工具头部元数据预留（保证「元数据 + 正文」不超过 {@link #RANGE_MAX_CHARS}）。 */
    private static final int RANGE_HEADER_RESERVE_CHARS = 80;

    /** 台账查询默认条数（`SL-5`）：覆盖一个子任务的常规验证次数，又不至于一次拉爆上下文。 */
    private static final int DEFAULT_SANDBOX_CALL_LIST_LIMIT = 20;
    /** 台账查询条数上限（`SL-5`）：模型要求更多时钳制到本值。 */
    private static final int MAX_SANDBOX_CALL_LIST_LIMIT = 50;

    /**
     * 产物正文内联上限（<b>字符</b>，`SL-3` 起按字符计）：超过则只内联前 N 个字符并标 {@code truncated}。
     *
     * <p><b>必须按字符而非字节</b>：旧实现拿 {@code artifact.size()}（字节）比本常量，中文 UTF-8 3 字节/字
     * ⇒ 数千汉字正文被误判「过大不内联」，正好卡在验收正文区间。8000 字符够覆盖回执 JSON / 短日志 / 错误栈，
     * 又不至于让大 HTML 全文吃掉上下文预算。</p>
     */
    private static final int MAX_INLINE_ARTIFACT_CHARS = 8_000;

    /**
     * 人工介入原因码（写入 {@code context.manualIntervention}）。
     *
     * <p>取值收敛到 {@link ManualInterventionReasons#EXECUTOR_REPORTED_BLOCKED}（叶子域唯一事实源）：
     * 该码同时被 task 域 BLOCKED 自动重派巡检消费（据此区分「能力不足」与「等人工」），
     * 两处若各写字面量，任一处漂移都会让判定静默失效。</p>
     */
    private static final String BLOCKED_REASON_CODE = ManualInterventionReasons.EXECUTOR_REPORTED_BLOCKED;

    /**
     * 查询当前子任务详情（执行内容 / 交付物 / 验收标准 / 执行约束 / 不确定性申报 / 前置附件）。
     *
     * <p>等价于外部 MCP 的 {@code getSubTaskDetail}，但走进程内、无 session 鉴权。</p>
     *
     * @param agentId   内部执行链鉴定的执行者 Agent ID（进程内可信注入）
     * @param subTaskId 目标子任务 ID
     * @return 子任务详情（含 attachments 附件清单）
     */
    @Tool(name = "internal_get_sub_task_detail", description = """
            【何时使用】内部执行者开工 / 执行中需要查看当前子任务的完整内容时调用：拿执行内容、交付物要求、
            验收标准、执行约束、不确定性申报，以及产物附件 / 输入附件两份清单。
            【Gotchas】
            - 必须是平台已派单给本执行者的子任务（状态 ASSIGNED / IN_PROGRESS）
            - 返回值不含附件字节，仅有附件标识；产物件读正文用 internal_read_attachment，
              要在沙箱里执行附件用 internal_stage_attachment_to_sandbox
            - **`attachments` 与 `inputAttachments` 是两回事**：前者是本子任务自己产出的东西（origin=artifact），
              后者是用户在本任务关联会话里上传、且拆解时把本子任务划进作用域的输入件（origin=input）。
              输入件通常不在 attachments 里，别因为 attachments 为空就断定拿不到输入文件
            - 与外部 get_sub_task_detail 同源，进程内直连，无需 MCP 会话
            【相关工具】internal_get_deps_summary / internal_read_attachment / internal_stage_attachment_to_sandbox
            """)
    public Object internalGetSubTaskDetail(
            @ToolParam(description = "内部执行链鉴定的执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "目标子任务 ID（平台自动注入，无需填写）", required = false) Long subTaskId) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        // REF-8.1.1：登记「本链读过任务详情」——internal_report_blocked 的知情拒绝闸门据此判定
        ToolInvocationContext.markCalled(TOOL_GET_SUB_TASK_DETAIL);
        // `G-051`：内部链额外下发输入附件清单（外部 MCP 通道拿不到该表字节，故不下发以免误导）
        return mcpToolService.getSubTaskDetailForInternal(ids.agentId(), ids.subTaskId());
    }

    /**
     * 查询当前任务的前置依赖产出摘要（谁未完成、哪些已产出、内容是否可读）。
     *
     * @param agentId   执行者 Agent ID
     * @param subTaskId 当前子任务 ID
     * @return 前置依赖汇总（ready / notReadyCount / deps 明细）
     */
    @Tool(name = "internal_get_deps_summary", description = """
            【何时使用】执行前需要确认前置依赖是否就绪、各前置产出了什么时调用。
            【Gotchas】
            - ready=false 且 degraded=false 表示前置尚未产出，content 为空是预期而非异常
            - content 是「截断过的文本」：被截掉的部分与二进制附件在文本通道里看不见，
              要拿原件请读 `deps[].attachments`（含 attachmentId / fileName / loadable）
            - `deps[].attachments` 的 attachmentId 可直接喂给 internal_read_attachment_range 定点续读，
              或 internal_stage_attachment_to_sandbox（默认 origin=artifact）注入沙箱实测
            - 与外部 get_deps_summary 同源，进程内直连
            【相关工具】internal_get_sub_task_detail / internal_read_attachment / internal_stage_attachment_to_sandbox
            """)
    public Object internalGetDepsSummary(
            @ToolParam(description = "执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "当前子任务 ID（平台自动注入，无需填写）", required = false) Long subTaskId) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        return mcpToolService.getDepsSummary(ids.agentId(), ids.subTaskId());
    }

    /**
     * 查询执行者自身状态（管理态 / 在线态）。
     *
     * @param agentId 执行者 Agent ID
     * @return Agent 状态摘要
     */
    @Tool(name = "internal_get_agent_status", description = """
            【何时使用】需要确认自身 Agent 状态（ACTIVE / DISABLED、在线态）时调用。
            【Gotchas】
            - 与外部 get_agent_status 同源，进程内直连
            """)
    public Object internalGetAgentStatus(
            @ToolParam(description = "执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId) {
        return mcpToolService.getAgentStatus(requireInternalChain().agentId());
    }

    /**
     * 登记一个产出附件（受控交付登记，<b>不触发状态机流转</b>，REF-8.2 写产物目录的受控版）。
     *
     * <p>内部执行者在循环内产出<b>独立交付文件</b>时登记为当前子任务产物附件。仅登记元数据
     * （走 {@link AttachmentPort#register} 的归属校验 + 地址白名单 + 同名字去活），<b>不</b>推进状态——
     * 最终提交由 {@code ExecutionResultHandler}（source=INTERNAL）循环结束后统一回写
     * （故不暴露 {@code uploadArtifact}/{@code submitResult}，见类 javadoc 边界）。</p>
     *
     * @param agentId   执行者 Agent ID
     * @param subTaskId 目标子任务 ID
     * @param fileName  文件名
     * @param mimeType  文件 MIME 类型（空则回退 octet-stream）
     * @param fileSize  文件字节数（空则 0）
     * @param storageUrl 产物存储地址（受控白名单内的对象地址）
     * @return 新登记的附件 ID（不为空）
     */
    @Tool(name = "internal_register_output_attachment", description = """
            【何时使用】内部执行者在本轮循环中产出了一个独立交付文件，需要登记为当前子任务的产物附件时调用。
            【Gotchas】
            - 本工具只登记附件元数据，不会提交任务、不会触发状态流转；任务最终提交由平台在循环结束后统一处理
            - storageUrl 必须在平台受控存储地址白名单内，否则 400
            - 用于登记"正文之外"的独立交付文件；若交付物就是你的正文输出，无需调用本工具（平台会自动物化）
            【相关工具】internal_get_sub_task_detail
            """)
    public Object internalRegisterOutputAttachment(
            @ToolParam(description = "执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "目标子任务 ID（平台自动注入，无需填写）", required = false) Long subTaskId,
            @ToolParam(description = "文件名", required = true) String fileName,
            @ToolParam(description = "文件 MIME 类型（可空）", required = false) String mimeType,
            @ToolParam(description = "文件字节数（可空）", required = false) Long fileSize,
            @ToolParam(description = "产物存储地址（受控白名单内）", required = true) String storageUrl) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        Long attachmentId = attachmentPort.register(
                ids.agentId(), ids.subTaskId(), fileName,
                mimeType != null ? mimeType : "application/octet-stream",
                fileSize != null ? fileSize : 0L,
                storageUrl);
        return java.util.Map.of("attachmentId", attachmentId, "subTaskId", ids.subTaskId());
    }

    /**
     * 自报阻塞（REF-8.1.1：「做不到」的结构化通道）。
     *
     * <p><b>为什么存在</b>：此前内部工具面无「做不到」出口，模型只能把「做不到」写进正文，
     * 而正文被物化成交付物进评审必被打回（`prompts/subtask-review.md:51-52` fail-close）⇒ 返工至死信
     * （`LOG-20261012-007`）；外部通道有 {@code reportBlocked}，内部缺等价物。</p>
     *
     * <p><b>形状</b>（借鉴 DSH {@code update_goal.blocked}，研究文档 §1.5.3）：结构化原因 →
     * ⓐ {@code BLOCKED}（{@link SubTaskCommandPort#block}，内含 PLANNER 通知）+ ⓑ 人工介入标记
     * （{@link SubTaskCommandPort#markManualIntervention}，防兜底反复重派）。阻塞生效后 INTERNAL 回写因
     * 「状态非 IN_PROGRESS」被 {@code ExecutionResultHandler} 丢弃 ⇒ <b>不再进入评审</b>。</p>
     *
     * <p><b>防滥用 = 知情拒绝</b>：必须先调过 {@code internal_get_sub_task_detail}（看过要求）才许报阻塞，
     * 原因 &ge; 10 字。不采用 DSH 的「先耗 N 轮再许拒绝」——本域一次执行只有一条链，耗轮会把「一两轮就看清做不到」
     * 的诚实情形拖长，与收敛意图相反。</p>
     *
     * @param agentId 执行者 Agent ID（平台自动注入）
     * @param reason  阻塞原因：缺什么 / 已试过什么 / 需要什么才能继续
     * @return 阻塞结果（状态 + 提示）
     */
    @Tool(name = "internal_report_blocked", description = """
            【何时使用】确认自己**没有能力**完成本子任务时调用（最后一手）：所需输入 / 原始附件不可得、
            需要本机环境（shell/文件/服务）而你没有、验收要求的证据无论如何拿不到。
            【Gotchas】
            - 调用前**必须**先 internal_get_sub_task_detail 看过任务要求（未看过即调用会被拒绝）
            - 报阻塞后子任务转 BLOCKED 并标记人工介入，**不再进入评审**——不要再用正文硬写「做不到」充当交付物
            - reason 必须写清「缺什么 / 试过什么 / 需要什么才能继续」，敷衍或过短会被拒绝
            - 有能力尝试就先尝试：这是最后一手，不要一遇困难就报阻塞
            【相关工具】internal_get_sub_task_detail / internal_get_deps_summary
            """)
    public Object internalReportBlocked(
            @ToolParam(description = "执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "阻塞原因：缺什么 / 已试过什么 / 需要什么才能继续", required = true) String reason) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        if (!ToolInvocationContext.hasCalled(TOOL_GET_SUB_TASK_DETAIL)) {
            throw new BizException("报阻塞前必须先调用 " + TOOL_GET_SUB_TASK_DETAIL
                    + " 了解任务要求（知情拒绝闸门：不清楚要求就不算「做不到」）");
        }
        String trimmed = reason == null ? "" : reason.trim();
        if (trimmed.length() < MIN_BLOCKED_REASON_CHARS) {
            throw new BizException("阻塞原因过短（至少 " + MIN_BLOCKED_REASON_CHARS
                    + " 字）：请写清「缺什么 / 试过什么 / 需要什么才能继续」");
        }
        subTaskCommandPort.block(ids.subTaskId(), trimmed, ids.agentId());
        Map<String, Object> extra = new java.util.HashMap<>();
        extra.put("reason", trimmed);
        extra.put("agentId", ids.agentId());
        subTaskCommandPort.markManualIntervention(ids.subTaskId(), BLOCKED_REASON_CODE, extra);
        // LOG-20261112：补对话结论（sub_task_execute_blocked）。阻塞后状态非 IN_PROGRESS，
        // 循环结束的 INTERNAL 回写会被 ExecutionResultHandler 在 status 守卫处丢弃、不再写对话；
        // 故结论在此自报出口补写，避免执行轮只挂请求行悬空。best-effort + REQUIRES_NEW，失败不阻断。
        try {
            conversationService.addMessage(ids.subTaskId(), ids.agentId(), "assistant", "agent",
                    "执行阻塞（需人工介入）：" + trimmed, TimelineEventCode.SUB_TASK_EXECUTE_BLOCKED.code());
        } catch (Exception e) {
            log.warn("自报阻塞对话结论写入失败（不阻断阻塞主链路）: subTaskId={}, err={}",
                    ids.subTaskId(), e.getMessage());
        }
        log.info("内部执行者自报阻塞: agentId={}, subTaskId={}, reason={}",
                ids.agentId(), ids.subTaskId(), trimmed);
        return Map.of("subTaskId", ids.subTaskId(), "status", "BLOCKED", "manualIntervention", true,
                "note", "已转入人工介入，本轮产出不再进入评审");
    }

    /**
     * 读取一个平台可读产物的附件正文（字节 → UTF-8 文本；<b>仅文本族</b>）。
     *
     * <p>走 {@link AttachmentPort#loadContent} 读原始字段正文，补「只能吃平台预内联摘要、
     * 接错需读原附件任务时无能为力」的缺口（{@code LOG-20261011-007}）。</p>
     *
     * <p><b>`G-055` ②：非文本件先分流、不无差别解码</b>。原实现是
     * {@code new String(loadContent(id), UTF_8)} 一条直路——图片产物被解成乱码回给模型，
     * 既污染上下文、又让模型以为「附件内容就是这样」。现在先按
     * {@code AttachmentContentPolicy.isTextual} 正面判定文本族，非文本返可读拒绝文案并指路。</p>
     *
     * <p><b>为什么判定用 {@code isTextual} 而不是只判 {@code isMedia}</b>：媒体族（图片）
     * 只是这个缺陷<b>被抓到的物证</b>；{@code application/pdf}、{@code application/zip} 等
     * 非文本二进制走的是同一条无差别解码路径、症状完全相同。只堵 media 会让同类缺陷
     * 换个 MIME 继续存在，而且没人会再报一次。判据本身取自共享口径（报告链 / 核验链同一份），
     * 不在此另写扩展名表（判据 4）。</p>
     *
     * <p><b>为什么非文本件不读字节就直接返回</b>：「这份附件不是文本」的结论只依赖 MIME / 扩展名，
     * 与字节内容无关；先 {@code findRef} 判定再决定是否 {@code loadContent}，
     * 省掉一次对象存储往返（同 {@code McpReadModelServiceImpl} 的「图片根本不读字节」口径）。</p>
     *
     * @param agentId      执行者 Agent ID
     * @param attachmentId 附件主键
     * @return 文本附件返回正文（UTF-8 解码）；非文本附件返回可读拒绝文案（含指路）；
     *         不可读或不存在时抛异常
     */
    @Tool(name = "internal_read_attachment", description = """
            【何时使用】需要读取当前子任务或其前置产物的**文本**附件正文（原始字段内容）时调用。
            【Gotchas】
            - 只能读 platform 可读（loadable=true）的附件；只服务文本族（md/txt/csv/json/代码等）
            - **图片 / 音频 / 视频 / PDF 等二进制件不在本工具范围**：不返回乱码，而是返回
              `nonTextual=true` 的说明与替代路径（沙箱注入后按字节处理，或直接看媒体通道送进来的图）
            - 建议先调 internal_get_sub_task_detail 拿到附件清单与 attachmentId
            【相关工具】internal_get_sub_task_detail / internal_attachment_digest
            """)
    public Object internalReadAttachment(
            @ToolParam(description = "执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "附件主键（来自 internal_get_sub_task_detail 的 attachments）", required = true) Long attachmentId) {
        requireInternalChain();
        AttachmentRef ref = attachmentPort.findRef(attachmentId);
        if (ref != null && !isTextualAttachment(ref)) {
            return nonTextualRefusal(attachmentId, ref, NON_TEXTUAL_READ_NOTE);
        }
        byte[] content = attachmentPort.loadContent(attachmentId);
        return new String(content, java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * 附件摘要（`RV-12`）：总字符数 + sha256 + 头尾片段，总输出 ≤ {@link #RANGE_MAX_CHARS}。
     *
     * <p>解决 {@code internal_read_attachment} 的大文件被 {@code ToolResultPruner} 剪到约 5k 后
     * 模型无法判断「全文多大、首尾是什么」的问题；一次调用即得可引用的文件指纹。</p>
     *
     * <p><b>`G-055` ②：头尾片段只对文本族产出</b>。原实现把任意字节按 UTF-8 解码后切头尾——
     * 图片的「头 4096 字符」是一串替换符乱码，模型据此可能写出「内容已核对」的伪结论。
     * 现在 {@code bytes / sha256} 仍然<b>对任何文件都给</b>（这两个量本来就是字节级的，
     * 也正是对账要用的），只有 {@code chars / [HEAD] / [TAIL]} 收窄到文本族；
     * 非文本件改为结构化说明 + 指路，而不是伪造一段「正文」。</p>
     *
     * @param attachmentId 附件主键
     * @return 摘要文本（文本族含头尾片段；非文本族只含字节级指纹 + 说明）
     */
    @Tool(name = "internal_attachment_digest", description = """
            【何时使用】需要快速了解一个附件的大小、内容指纹与头尾片段时调用（尤其大 CSV / 日志）。
            【Gotchas】
            - 文本附件返回头 4096 + 尾 1024 字符，不返回全文；看中段请用 internal_read_attachment_range
            - chars 按 Unicode 码点计数；sha256 按 UTF-8 字节计算
            - **图片 / 音频 / 视频 / PDF 等二进制件**：只返回 bytes 与 sha256（字节级对账仍可用），
              不给 head/tail 文本（那会是乱码），返回里 nonTextual=true
            【相关工具】internal_read_attachment / internal_read_attachment_range
            """)
    public Object internalAttachmentDigest(
            @ToolParam(description = "附件主键（来自 internal_get_sub_task_detail 的 attachments）", required = true) Long attachmentId) {
        requireInternalChain();
        AttachmentRef ref = attachmentPort.findRef(attachmentId);
        // 摘要的工具语义就是字节级对账：`bytes / sha256` 对任何文件都成立，故先读字节；
        // 但**解码**只对文本族做——那是 `G-055` ② 的缺陷本体。
        byte[] bytes = attachmentPort.loadContent(attachmentId);
        String sha256 = StagedPathUtil.sha256Hex(bytes);
        if (ref != null && !isTextualAttachment(ref)) {
            LinkedHashMap<String, Object> refused =
                    nonTextualRefusal(attachmentId, ref, NON_TEXTUAL_DIGEST_NOTE);
            refused.put("bytes", bytes.length);
            refused.put("sha256", sha256);
            return refused;
        }
        String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        int chars = text.codePointCount(0, text.length());
        String head = prefixByCodePoints(text, DIGEST_HEAD_CHARS);
        String tail = suffixByCodePoints(text, DIGEST_TAIL_CHARS);
        StringBuilder sb = new StringBuilder();
        sb.append("[ATTACHMENT_DIGEST] id=").append(attachmentId)
                .append(" chars=").append(chars)
                .append(" bytes=").append(bytes.length)
                .append(" sha256=").append(sha256)
                .append('\n').append("[HEAD]\n").append(head)
                .append('\n').append("[TAIL]\n").append(tail);
        return sb.toString();
    }

    /**
     * 附件区间读取（`RV-12`）：按码点偏移读取指定长度，单次输出 ≤ {@link #RANGE_MAX_CHARS}。
     *
     * <p><b>`G-055` ②：码点偏移只对文本族有意义</b>。原实现先 {@code new String(bytes, UTF_8)}
     * 再按码点切片——对图片而言「第 1000 个码点起 4096 个字符」是一段替换符，
     * 模型拿到的既不是图也不是文，还会因为 {@code chars} 有值而以为读到了真实内容。
     * 非文本件改为结构化说明 + 指路，不产生伪切片。</p>
     *
     * @param attachmentId 附件主键
     * @param offset       码点偏移（≥0；越界自动夹到文件尾部）
     * @param length       读取长度（缺省 4096，上限 8,192，下限 1）
     * @return {@code [RANGE]} 元数据行 + 切片正文（非文本族返回结构化说明）
     */
    @Tool(name = "internal_read_attachment_range", description = """
            【何时使用】文本附件被截断、需要读中段或按偏移续读时调用（尤其大 CSV 的行数核对）。
            【Gotchas】
            - offset / length 均按 Unicode 码点计；单次最多约 8000 字符，超出请按返回的 next 续读
            - 附件必须平台可读；不可读时抛异常
            - **只服务文本族**：图片 / 音频 / 视频 / PDF 等返回 nonTextual=true 与替代路径，
              不会给出乱码切片（码点偏移对二进制没有意义）
            【相关工具】internal_attachment_digest / internal_read_attachment
            """)
    public Object internalReadAttachmentRange(
            @ToolParam(description = "附件主键（来自 internal_get_sub_task_detail 的 attachments）", required = true) Long attachmentId,
            @ToolParam(description = "起始码点偏移（从 0 开始）", required = true) Long offset,
            @ToolParam(description = "读取长度（可空，默认 4096）", required = false) Long length) {
        requireInternalChain();
        if (offset == null || offset < 0) {
            throw new BizException("offset 必须为非负整数");
        }
        if (length != null && length < 1) {
            throw new BizException("length 必须为正整数");
        }
        AttachmentRef ref = attachmentPort.findRef(attachmentId);
        if (ref != null && !isTextualAttachment(ref)) {
            return nonTextualRefusal(attachmentId, ref, NON_TEXTUAL_READ_NOTE);
        }
        byte[] bytes = attachmentPort.loadContent(attachmentId);
        String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        int chars = text.codePointCount(0, text.length());
        int requested = length == null ? RANGE_DEFAULT_CHARS : (int) Math.min(Integer.MAX_VALUE, length);
        int maxContent = Math.max(1, RANGE_MAX_CHARS - RANGE_HEADER_RESERVE_CHARS);
        int wanted = Math.max(1, Math.min(requested, maxContent));
        int start = (int) Math.min(offset, chars);
        int actual = Math.min(wanted, chars - start);
        int startChar = text.offsetByCodePoints(0, start);
        int endChar = text.offsetByCodePoints(startChar, actual);
        String slice = text.substring(startChar, endChar);
        int next = start + actual;
        return "[RANGE] id=" + attachmentId + " chars=" + chars + " offset=" + start
                + " length=" + actual + " next=" + next + "\n" + slice;
    }

    /**
     * 附件惰性注入沙箱（`RV-14`）：把 MinIO 附件字节写入<b>当前调用者自己的</b>
     * 沙箱容器，供随后 {@code internal_run_in_sandbox} 实测执行（脚本可执行性验证 / 数据处理）。
     *
     * <p><b>为什么 lazy stage-in</b>：附件事实源在对象存储，沙箱易失且任务终态即销毁——执行时的沙箱审核时已不存在，
     * 注入只能在「需要实测的那个 turn 内」现场完成，不应让沙箱陪任务跨天存活（双事实源 + 生命周期无解）。</p>
     *
     * <p><b>归属硬校验</b>：仅注入<b>本任务内</b>子任务的有效附件（{@link AttachmentPort#listActiveByTask} 命中），
     * 越权 id 拒绝——比 read 类软约束更严，因写入将变成可执行内容。作用域从「本子任务」放宽到「本任务」
     * （`G-034` 剩余项①）与产品既有可见性口径同源：{@code AttachmentVisibilityPolicy} 的 {@code TASK}
     * 分支本就是「根任务 Task-Team 成员可读该任务下任意附件」；注入白名单比读取面更窄会让
     * 「把上游产物注入来交叉验证」永远走不通。跨任务仍 fail-close。返回 {@code sha256} 与
     * {@code internal_attachment_digest} 同源（UTF-8 字节 SHA-256）可对账，证明内容是 MinIO 原件、注入环节未掉包。</p>
     *
     * <p><b>`G-051`：输入件与产物件在沙箱通道上同权</b>。此前本工具只认 {@code attachment}
     * （子任务产物表），而用户在需求对话里上传的输入件在 {@code chat_attachment}（planner 域），
     * 于是「视觉通道能看到像素、沙箱通道拿不到字节」——拆解一旦把「用脚本取图的主色」写成子任务步骤，
     * 该子任务<b>必然</b>走不通（真机表现：模型试了 5 个 id 全被拒，最终 {@code BLOCKED}）。
     * 现在由 {@code origin} 显式选择来源：</p>
     *
     * <ul>
     *   <li>{@code artifact}（默认）：本子任务的有效产物附件（原行为不变）；</li>
     *   <li>{@code input}：本子任务<b>声明的作用域</b>内的会话输入附件——白名单取自
     *       {@code sub_task.context} 的附件声明（与 `G-042` 视觉通道同一份声明），
     *       <b>未声明即一律拒绝、绝不回落会话全量</b>（写进沙箱的字节会变成可执行内容，
     *       白名单缺失时放行等于任何子任务都能注入用户上传的任意文件）。</li>
     * </ul>
     *
     * <p><b>★为什么用显式 {@code origin} 而不是「两张表都试一遍」</b>：两表主键空间独立，
     * 同一个数字在两边都可能存在且指向不同文件（{@link MediaRef.Source} 已把这条写死）。
     * 试探式加载会静默注入错文件，而这里注入的东西随后会被<b>执行</b>。</p>
     *
     * @param agentId      执行者 Agent ID（平台自动注入）
     * @param subTaskId    目标子任务 ID（平台自动注入）
     * @param attachmentId 附件主键（按 {@code origin} 解释归属哪张表）
     * @param origin       附件来源：{@code artifact}（默认）/ {@code input}
     * @return {staged, path, size, sha256, fileName, origin, note}
     */
    @Tool(name = "internal_stage_attachment_to_sandbox", description = """
            【何时使用】需要在沙箱里**执行**某个附件时调用：先注入，再用 internal_run_in_sandbox 跑它
            （Reviewer 实测脚本可执行性；执行者拿产物做二次加工）。
            【关键认知】
            - 附件在平台对象存储里，**不在沙箱**——`find`/`ls`/`cat` 在沙箱里永远找不到附件，
              必须经本工具注入后才能按路径引用
            - 注入目标是你**自己**的沙箱容器，随后你的 run_in_sandbox 命令即可看到该文件
            - 返回的 sha256 与 internal_attachment_digest 一致，证明内容就是平台原件、未被掉包
            【附件来源（origin）】
            - `artifact`（默认）：**本任务内**产出的附件（本子任务自己的，或上游/同任务其它子任务的产出）。
              本子任务清单见 internal_get_sub_task_detail 的 `attachments`；
              上游产出见 internal_get_deps_summary 的 `deps[].attachments`（含 attachmentId 与 loadable）
            - `input`：用户在本任务关联会话里上传、且**拆解时已把本子任务划进作用域**的输入附件，
              清单见 internal_get_sub_task_detail 的 `inputAttachments`（含图片 / 文档 / 数据文件）
            - 两张表主键各自独立，**必须显式指定来源**，不要拿一个 id 反复试
            【Gotchas】
            - 越权 id 一律拒绝：产物件只认**本任务**（不跨任务）；输入件只认本子任务声明的清单
              （未声明 ⇒ 一件都不给，不会回落成「整个会话」）
            - **驳回后上一轮产物会整体失效**（ACTIVE→INACTIVE）：返工轮次请用本轮新登记的 id，
              不要沿用上一轮报告里引用的 id，否则会得到「不再属于本任务的有效产物」
            - 注入上游产物时返回值会带 `sourceSubTaskId`，据此确认「这份证据出自哪个子任务」
            - 输入件落盘路径带 `input-` 前缀（`/tmp/staged/input-<id>-<文件名>`），与产物件不会互相覆盖
            - 同名附件重复注入是覆盖语义，天然可重入；沙箱随任务终态销毁，注入不跨任务残留
            - 产物超过沙箱写入失败时返回 staged=false 与原因，请改用 internal_read_attachment_range 分段核对
            【相关工具】internal_get_sub_task_detail / internal_run_in_sandbox / internal_attachment_digest
            """)
    public Object internalStageAttachmentToSandbox(
            @ToolParam(description = "执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "目标子任务 ID（平台自动注入，无需填写）", required = false) Long subTaskId,
            @ToolParam(description = "附件主键（按 origin 解释归属：artifact=任务产出 / input=会话输入）", required = true) Long attachmentId,
            @ToolParam(description = "附件来源：artifact=本任务内任一子任务的产物（默认）；input=本子任务作用域内的会话输入附件", required = false) String origin) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        StageSource source = StageSource.parse(origin);
        String fileName;
        byte[] bytes;
        String path;
        Long sourceSubTaskId = null;
        if (source == StageSource.INPUT) {
            // 输入件：先作用域白名单（越权即拒）→ 再读字节 → 落盘路径带 input- 前缀
            MediaRef ref = resolveInputScopedRef(ids.subTaskId(), attachmentId);
            fileName = ref.fileName();
            try {
                bytes = chatAttachmentMediaPort.loadChatAttachmentContent(attachmentId);
            } catch (RuntimeException e) {
                // 端口契约本就会抛 BizException；补上「哪张表、哪一条」，否则模型只看到「附件不存在」，
                // 不知道该换来源还是该报告阻塞
                throw new BizException("会话输入附件读取失败（可能已删除或存储不可用）: attachmentId="
                        + attachmentId + "，原因: " + e.getMessage());
            }
            path = StagedPathUtil.pathOfInput(attachmentId, fileName);
        } else {
            // 归属硬校验：本**任务**内任一子任务的有效产物附件（`G-034` 剩余项①）。
            // 判据从「本子任务」放宽到「本任务」，理由是产品口径本就如此：
            // AttachmentVisibilityPolicy 的 TASK 分支 = 根任务 Task-Team 成员可读该任务下任意附件；
            // 若注入白名单比读取面更窄，「注入上游产物来交叉验证」这条最需要证据的路径永远走不通
            // （真机症状：reviewer/执行者只能 find 白跑，或凭截断文本凭空重建上游文档）。
            // 仍严格 fail-close：只白名单本任务，绝不跨任务。
            Long ownerTaskId = resolveTaskIdForAttachmentScope(ids);
            AttachmentRef ref = attachmentPort.listActiveByTask(ownerTaskId).stream()
                    .filter(a -> a.id().equals(attachmentId))
                    .findFirst()
                    .orElseThrow(() -> new BizException(
                            "附件不再属于本任务的有效产物，拒绝注入: attachmentId=" + attachmentId
                                    + "。常见原因是该子任务被驳回后旧轮产物已整体失效"
                                    + "（invalidateBySubTask 把 ACTIVE 全部置 INACTIVE），"
                                    + "此时应看本轮新登记的产物，而不是复用上一轮的数字；"
                                    + "也可能是 id 抄错或跨任务越权"
                                    + "（有效清单见 internal_get_sub_task_detail 的 attachments / "
                                    + "internal_get_deps_summary 的 deps[].attachments；"
                                    + "若目标是用户上传的会话输入件，请传 origin=input）"));
            if (!ref.contentLoadable()) {
                throw new BizException("附件平台不可直读（非受控存储地址），无法注入: attachmentId=" + attachmentId);
            }
            fileName = ref.fileName();
            bytes = attachmentPort.loadContent(attachmentId);
            path = StagedPathUtil.pathOf(attachmentId, fileName);
            // 回带来源子任务：模型据此判断「这是上游的产出、不是我的」，也便于核对 deps 清单
            sourceSubTaskId = ref.subTaskId();
        }
        boolean ok = sandboxExecutionService.writeArtifact(ids.subTaskId(), path, bytes);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("staged", ok);
        out.put("path", ok ? path : null);
        out.put("size", bytes.length);
        out.put("sha256", StagedPathUtil.sha256Hex(bytes));
        out.put("fileName", fileName);
        out.put("origin", source.wireName);
        if (sourceSubTaskId != null && !sourceSubTaskId.equals(ids.subTaskId())) {
            // 只在「不是你自己的产物」时给这个字段：它是跨子任务证据的标识，
            // 对自己的文件回一个等于 subTaskId 的值只会让模型误以为清单里多了一行。
            out.put("sourceSubTaskId", sourceSubTaskId);
        }
        out.put("note", ok
                ? "已注入你的沙箱，可用 internal_run_in_sandbox 按绝对路径执行/校验；sha256 可与 internal_attachment_digest 对账"
                : "沙箱写入失败（沙箱未启用或句柄不可用）；可改用 internal_read_attachment_range 分段核对附件内容");
        return out;
    }

    /**
     * 解析「产物附件归属作用域」用的 taskId（`G-034` 剩余项①）。
     *
     * <p>优先用 {@link ToolInvocationContext.Ids#taskId()}（`SL-8` 起执行链本就绑定）；
     * 未绑定时回退查一次子任务快照。二者都没有 ⇒ 抛错：<b>不允许</b>在未知归属时放行，
     * 那会把白名单退化成空条件（判据 9：约束必须 fail-close）。</p>
     */
    private Long resolveTaskIdForAttachmentScope(ToolInvocationContext.Ids ids) {
        if (ids.taskId() != null) {
            return ids.taskId();
        }
        SubTaskSnapshot snapshot = subTaskQueryPort.findById(ids.subTaskId());
        if (snapshot == null || snapshot.taskId() == null) {
            throw new BizException("无法确定当前子任务的所属任务，拒绝按任务级白名单注入附件: subTaskId="
                    + ids.subTaskId());
        }
        return snapshot.taskId();
    }

    /**
     * 按本子任务声明的输入附件作用域解析引用，越权即拒（`G-051`）。
     *
     * <p><b>为什么在工具里查一次 {@code sub_task} 快照</b>：作用域解析需要 {@code taskId} 与
     * {@code sub_task.context}，二者都在快照里，而 {@code ToolInvocationContext} 只绑定了
     * {@code agentId/subTaskId}。一次主键读的成本，远小于「让 agent 域自己解析 planner 的键名」的
     * 架构代价（那会多出一处对 {@code conversationId} / 附件声明键的依赖）。</p>
     *
     * <p><b>拒绝文案要能自救</b>：模型看到「不在作用域内」时需要知道下一步（换来源 / 报告阻塞），
     * 故文案里带上「清单在哪、产物该用哪个 origin」，而不是只给一句「拒绝」。</p>
     */
    private MediaRef resolveInputScopedRef(Long subTaskId, Long attachmentId) {
        SubTaskSnapshot subTask = subTaskQueryPort.findById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在，无法判定输入附件作用域: subTaskId=" + subTaskId);
        }
        return conversationMediaRefPort
                .listScopedInputAttachments(subTask.taskId(), subTaskId, subTask.context())
                .stream()
                .filter(ref -> ref.attachmentId() != null && ref.attachmentId().equals(attachmentId))
                .findFirst()
                .orElseThrow(() -> new BizException(
                        "附件不在本子任务的输入附件作用域内，拒绝注入: attachmentId=" + attachmentId
                                + "（作用域清单见 internal_get_sub_task_detail 的 inputAttachments；"
                                + "若目标是子任务产物请用 origin=artifact）"));
    }

    /**
     * 注入来源（`G-051`）：显式声明，不做「两张表都试」。
     *
     * <p>未知取值<b>直接报错</b>而不是静默按 {@code artifact} 处理：拼错 {@code input}
     * （如 {@code inputs}）若回落成 {@code artifact}，模型看到的是「附件不属于当前子任务」，
     * 会去换 id 而不是改参数——把一次参数错误变成一串无效工具轮次（判据 10：显式声明按原始字符串判，不靠兜底）。</p>
     */
    private enum StageSource {
        /** 本子任务产出的附件（task 域 {@code attachment}）。 */
        ARTIFACT("artifact"),
        /** 本子任务作用域内的会话输入附件（planner 域 {@code chat_attachment}）。 */
        INPUT("input");

        private final String wireName;

        StageSource(String wireName) {
            this.wireName = wireName;
        }

        static StageSource parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return ARTIFACT;
            }
            String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
            for (StageSource value : values()) {
                if (value.wireName.equals(normalized)) {
                    return value;
                }
            }
            throw new BizException("origin 取值非法: " + raw + "（只允许 artifact / input）");
        }
    }

    /** 注入文件名消毒与 SHA-256 已抽公共：{@link com.helloai.core.agent.runtime.sandbox.StagedPathUtil}（`RV-15` 起全仓唯一事实源）。 */

    private static String prefixByCodePoints(String text, int maxCodePoints) {
        int count = text.codePointCount(0, text.length());
        if (count <= maxCodePoints) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints));
    }

    private static String suffixByCodePoints(String text, int maxCodePoints) {
        int count = text.codePointCount(0, text.length());
        if (count <= maxCodePoints) {
            return text;
        }
        return text.substring(text.offsetByCodePoints(0, count - maxCodePoints));
    }

    /** SHA-256 已抽公共：{@link com.helloai.core.agent.runtime.sandbox.StagedPathUtil#sha256Hex}。 */

    /**
     * 列出平台全部可调用技能（REF-8.3 全量目录注入，对齐 DSH {@code tool-skill} 全量目录 + 惰性加载）。
     *
     * <p>返回<b>全量健康技能目录</b>（{@code name + description} 封顶、不含正文），正文经 {@code internal_load_skill}
     * 惰性加载。区别于任务注入的「速览」（只见被要求命中的几个），本工具是模型可见的全量视野。</p>
     *
     * @return 技能目录列表（按技能 name 排序），每项含 name / version / description / requiredTools（缩写）
     */
    @Tool(name = "internal_list_skills", description = """
            【何时使用】需要了解平台有哪些可用技能，以判断当前任务该按哪个技能手段执行时调用。
            返回全量技能目录（名称 + 简介，不含正文）。
            【Gotchas】
            - 返回的是技能清单（name + description），任何一项的正文需调 internal_load_skill 按需加载
            - 只列健康技能；坏技能包不会出现
            【相关工具】internal_load_skill
            """)
    public Object internalListSkills() {
        requireInternalChain();
        List<SkillPackage> packages = agentSkillSpecService.listPackages();
        if (packages == null || packages.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> catalog = packages.stream()
                .sorted(Comparator.comparing(SkillPackage::name, Comparator.nullsLast(String::compareTo)))
                .map(pkg -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("name", pkg.name());
                    entry.put("version", pkg.version());
                    entry.put("description", truncateSkillDescription(pkg.description()));
                    // requiredTools 缩写（≤6 项，避免目录过长）：供模型判断该技能需哪个工具
                    List<String> tools = pkg.requiredTools();
                    entry.put("requiredTools", tools != null && tools.size() <= 6 ? tools
                            : (tools != null ? tools.subList(0, 6) : List.of()));
                    return entry;
                })
                .toList();
        return catalog;
    }

    /**
     * 惰性加载某个技能的完整正文（REF-8.3 progressive disclosure）。
     *
     * @param name 技能名（必须是 internal_list_skills 返回的准确 name）
     * @return 技能正文；技能不存在 / 不可读时返回 null
     */
    @Tool(name = "internal_load_skill", description = """
            【何时使用】在 internal_list_skills 看到技能后，需要读取某个技能的完整规范正文（怎么执行、边界、验收）时调用。
            【Gotchas】
            - name 必须是 internal_list_skills 返回的准确技能名（严格匹配，不归一化）
            - 返回正文可能较长；只读与当前任务相关的技能
            【相关工具】internal_list_skills
            """)
    public Object internalLoadSkill(
            @ToolParam(description = "技能名（来自 internal_list_skills）", required = true) String name) {
        requireInternalChain();
        return agentSkillSpecService.loadBody(name);
    }

    /**
     * 列出平台全部可引用的<b>约束文档目录</b>（`G-037`：目录 + 按需取，与技能目录同一范式）。
     *
     * <p>返回白名单目录（{@code ref} / {@code title} / {@code summary} / {@code sections} 元数据，
     * <b>不含正文</b>），正文经 {@code internal_load_constraint_doc} 按 {@code ref}+{@code scope}
     * 惰性加载。区别于任务注入的引用摘要（只见本任务声明的几条），本工具是模型可见的全量视野。</p>
     *
     * @return 约束文档目录列表（按登记顺序），每项含 ref / title / summary / sections（id + title）
     */
    @Tool(name = "internal_list_constraint_docs", description = """
            【何时使用】子任务的「约束文档引用」出现、或需要判断当前任务该按哪份项目契约（如代码规范）执行时调用。
            返回平台登记的约束文档目录（名称 + 摘要 + 章节清单，不含正文）。
            【Gotchas】
            - 返回的是目录，任何一份的章节正文需调 internal_load_constraint_doc 按需加载
            - ref 是白名单注册名，未登记即不可用
            - 条目带 sandboxPath / repoPath 时，表示规范副本在工作区内的相对位置（工作区根=/workspace；
              git 仓库场景为仓库内相对路径）——可在工作区直接 cat / grep；不含这两个字段的条目只能调
              internal_load_constraint_doc 读取（宿主路径对工作区不可见，不要尝试用任何绝对路径找文档）
            【相关工具】internal_load_constraint_doc
            """)
    public Object internalListConstraintDocs() {
        requireInternalChain();
        List<com.helloai.core.shared.constraint.ConstraintDocCatalog.ConstraintDocEntry> entries =
                constraintDocCatalog.list();
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> catalog = entries.stream().map(e -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("ref", e.ref());
            entry.put("title", e.title());
            entry.put("summary", e.summary());
            entry.put("sections", e.sections().stream()
                    .map(s -> Map.of("id", s.id(), "title", s.title()))
                    .toList());
            if (e.sandboxPath() != null && !e.sandboxPath().isBlank()) {
                entry.put("sandboxPath", e.sandboxPath());
            }
            if (e.repoPath() != null && !e.repoPath().isBlank()) {
                entry.put("repoPath", e.repoPath());
            }
            return entry;
        }).toList();
        return catalog;
    }

    /**
     * 按 {@code ref} + {@code scope} 读取约束文档章节正文（`G-037`：正文惰性取，白名单过滤，fail-open）。
     *
     * <p><b>与 {@link #internalLoadSkill} 的差异</b>：本工具按「章节子集」取（CODE_STYLE 151 章节，
     * 一个任务通常只需 2~3 节）；取不到时返回 {@code unavailable} 结构而非抛异常——模型据此知道
     * 约束不可用，可降级执行，不允许读文档把执行轮拖垮。</p>
     *
     * @param ref   约束文档注册名（必须是 {@code internal_list_constraint_docs} 返回的准确 ref）
     * @param scope 章节 id 子集（可选；空 = 整文档，非空 = 只取列出的章节以控 token）
     */
    @Tool(name = "internal_load_constraint_doc", description = """
            【何时使用】子任务的约束文档引用指明了 ref（+scope 章节）时，需要读取该约束文档的章节正文再开始执行时调用。
            【Gotchas】
            - ref 必须是 internal_list_constraint_docs 返回的准确 ref（白名单严格匹配，不归一化）
            - scope 为空 = 整文档；非空 = 只取列出的章节（省 token，通常 2~3 节足够）
            - 文件不可读 / 章节未命中时返回 {unavailable:true, reason}，按 reason 处理后仍可降级执行
            【相关工具】internal_list_constraint_docs
            """)
    public Object internalLoadConstraintDoc(
            @ToolParam(description = "约束文档 ref（来自 internal_list_constraint_docs）", required = true) String ref,
            @ToolParam(description = "章节 id 子集（可选；空 = 整文档）", required = false) List<String> scope) {
        com.helloai.core.agent.tool.ToolInvocationContext.Ids ids = requireInternalChain();
        // `GT-3`：优先读任务仓库里的规范（随分支版本一致），读不到回落平台版本（source 如实标注）
        java.nio.file.Path repoRoot = gitWorkspaceLocator.repoDir(ids.taskId());
        com.helloai.core.shared.constraint.ConstraintDocCatalog.ConstraintDocLoadResult result =
                constraintDocCatalog.load(ref, scope, repoRoot);
        if (result.unavailable()) {
            Map<String, Object> unavailable = new LinkedHashMap<>();
            unavailable.put("ref", result.ref());
            unavailable.put("unavailable", true);
            unavailable.put("reason", result.reason());
            return unavailable;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ref", result.ref());
        out.put("title", result.title());
        out.put("source", result.source());
        out.put("sections", result.sections().stream().map(s -> {
            Map<String, Object> section = new LinkedHashMap<>();
            section.put("id", s.id());
            section.put("title", s.title());
            section.put("content", s.content());
            return section;
        }).toList());
        return out;
    }

    /**
     * 按需加载某个工具的<b>完整描述</b>（MA-5「目录 + 按需取」第一步）。
     *
     * <p><b>为什么需要</b>：MA-5 目录装配（{@link com.helloai.core.agent.tool.ToolCatalogAssembler}）
     * 把模型可见列表里的描述截断到 160 字符以内——{@code internal_run_in_sandbox} /
     * {@code internal_run_skill} 这类工具的长描述（用法 / 约束 / Gotchas）无法在目录里完整呈现。
     * 本工具补「按需取全文」通道：模型在目录看到简介后，对<b>准备使用</b>的工具加载完整说明，
     * 与技能侧 {@code internal_list_skills} → {@code internal_load_skill} 已是同一范式。</p>
     *
     * <p><b>取数同源（不新开事实源）</b>：直接走 {@link ToolRegistry#resolve} 的单名字解析——
     * 与模型可见列表同一条链路，<b>条件可用摘除</b>（沙箱未启用时 {@code internal_run_in_sandbox}
     * 被摘除）与<b>动态描述重写</b>（声明者的描述优先）都如实复现：resolve 命中 ⇒ 返回生效描述；
     * resolve 落空 ⇒ 返回「不存在或当前不可用」提示（不编造描述）。</p>
     *
     * <p><b>turn 内缓存</b>：同一轮执行里重复加载同一工具直接命中
     * {@link ToolInvocationContext#cachedTool}（生命周期随 bind/unbind，不跨 turn 泄漏）。</p>
     *
     * @param name 工具名（须与目录中的名字<b>严格一致</b>；如 {@code internal_run_in_sandbox} / {@code web_search}）
     * @return 工具的生效完整描述；不存在或当前不可用时返回「不可用」提示
     */
    @Tool(name = "internal_load_tool", description = """
            【何时使用】记住某个工具的**完整用法**时调用：目录里看到的描述是 160 字符以内的简介，
            准备使用的工具请先加载全文（用法 / 约束 / Gotchas）。
            【Gotchas】
            - name 必须与目录中的工具名**严格一致**（如 internal_run_in_sandbox / web_search），不做归一化
            - 工具存在但**当前不可用**（如沙箱未启用时的 internal_run_in_sandbox）会返回「不可用」提示，
              此时不要调用它——它不是坏了，而是当前环境没有运行条件
            - 同轮内重复加载同一工具直接命中缓存，不重复解析
            【相关工具】internal_list_skills（技能目录）/ internal_load_skill（技能正文）
            """)
    public Object internalLoadTool(
            @ToolParam(description = "工具名（严格匹配，如 internal_run_in_sandbox）", required = true) String name) {
        requireInternalChain();
        if (name == null || name.isBlank()) {
            throw new BizException("工具名不能为空");
        }
        // ① turn 内缓存命中直接返回（同一轮重复加载不走 resolve）
        String cached = ToolInvocationContext.cachedTool(name);
        if (cached != null) {
            return cached;
        }
        // ② 惰性取注册表（ObjectProvider 构造期零解析，破内建循环依赖；目录降级 / 缺 bean 时给明确提示）
        ToolRegistry registry = toolRegistryProvider.getIfAvailable();
        if (registry == null) {
            return "[LOAD_TOOL] 工具注册表暂不可用（平台故障降级），请稍后重试";
        }
        // ③ 与模型可见同源：单名字 resolve（条件摘除 / 动态描述 / 未知跳过三态如实复现）。
        // ToolContext 只装配工具内建链手头已有的事实（accessType / requiredSkills 缺失 ⇒ 按 fail-open
        // 处理；internal_ 工具的可用性声明均不读这些字段，见 SandboxExecutionToolContributor /
        // SkillExecutionToolContributor——对内部面零影响）。
        ToolInvocationContext.Ids ids = ToolInvocationContext.current();
        ToolContext toolContext = new ToolContext(ids.agentId(), ids.taskId(), ids.subTaskId(),
                ids.round(), null, java.util.List.of());
        List<ToolDefinition> resolved = registry.resolve(List.of(name), toolContext);
        if (resolved == null || resolved.isEmpty()) {
            return "[LOAD_TOOL] 工具不存在或当前不可用: " + name
                    + "（沙箱类工具在沙箱未启用时不可见；技能类工具在无技能包入库时不可见）";
        }
        String description = resolved.get(0).description();
        // ④ 写入 turn 内缓存（null 描述不缓存，允许后续重试）
        ToolInvocationContext.cacheTool(name, description);
        return description;
    }

    /**
     * 在 OpenSandbox 沙箱内执行验证命令或脚本（S-8，沙箱执行链设计方案 §3.2）。
     *
     * <p><b>为什么存在</b>：自检（{@code REF-8.2.2} 验证证据围栏）与 Reviewer 核验（{@code subtask-review.md}）
     * 此前的「验证」只能是<b>声称</b>，平台无从核实、只能靠 {@code FinalReportFidelityChecker} 静态文本检查。
     * 本工具接成受控执行通道，模型在容器内实跑拿到 {@link com.helloai.core.agent.runtime.sandbox.ExecuteResponse}
     * 一手证据（stdout/stderr + exitCode + truncated），证据围栏从声称变实证。</p>
     *
     * <p><b>安全边界（§3.4）</b>：容器内执行——默认禁网（egress 白名单外不可达）、零平台凭据 env
     * （{@code credential=ISOLATED}）、文件系统/资源/进程隔离；<b>不</b>执行技能包正文（只执行传入命令/脚本）；
     * 沙箱未启用（{@code helloai.sandbox.opensandbox.enabled=false}）时经 {@code toolAvailability()} 从模型可见列表
     * <b>摘除</b>（fail-closed，不静默降级）。</p>
     *
     * @param agentId        执行者 Agent ID（平台自动注入）
     * @param subTaskId      目标子任务 ID（平台自动注入）
     * @param command        要在沙箱内执行的命令（bash -lc 语义）或脚本正文
     * @param timeoutSeconds 命令超时秒数（默认 300，上限 300；超出钳制到上限）
     * @return 统一执行结果 {output, exitCode, truncated}；exitCode=124 表示命令超时
     */
    @Tool(name = "internal_run_in_sandbox", description = """
            【何时使用】需要执行一段命令或脚本以验证产出时调用——自检：验证脚本跑通、命令输出与结论一致；
            Reviewer：验证脚本确实能通过目标验收标准。
            【工作区语义（重要）】
            - 命令默认在 `/workspace` 下执行：`./x.py` 与 `/workspace/x.py` 是**同一个文件**（cwd 已固定）
            - **同一任务内复用同一工作区**（不只是本子任务）：**子任务之间文件互相可见**，
              上游子任务写好的产物你这里直接能读到；同一子任务内的多次调用自然也是**上一轮的文件这一轮还在**
            - 因此改稿请对**已有文件**做**定点修改**（`sed -i` / `python` 改写某一段），
              **不要每轮把整篇内容重新写一遍**——整篇重写既浪费轮次，也会让内容在版本间漂移
            - 需要多步操作（写文件 → 校验）时，**写在同一条命令里**（`cat > f && wc -c f`）最稳
            - 建议把草稿放在固定路径（如 `/workspace/draft.md`）跨轮沿用；工作区在**任务终态**
              （完成 / 取消 / 删除）才销毁，中间等待审核不会丢
            - 命令**串行执行**；平台进程重启后工作区丢失（届时重新建）
            - **沙箱内文件不是交付物**：平台只采集**对话正文**，沙箱文件不会被采集、不进评审
            【抓取约束（2026-10-25 MiniMax 事故后增补）】
            - **curl 抓取最多 6 轮**：联网检索 / 逐页抓取**最多 6 轮**；第 6 轮后无论数据是否齐，
              都必须停止抓取、开始写正文——数据缺口写进 VERIFICATION 的 NEXT_STEPS 里说明
            - **按域名缓存**：同一域名（如 clickup.com）的页面**只抓一次**，后续引用已抓内容；
              不要反复抓同一页面的变体 URL（tinyurl / r.jina.ai 代理 / www 前缀穷举）
            - **链接抽查即可**：验收要求「N 条真实可打开来源」时，**抽查 2~3 条验证可达即可**，
              不必逐条 curl 验证——逐条验证会耗尽轮次
            【Gotchas】
            - 命令在 OpenSandbox 容器内执行：默认禁网（egress 白名单外不可达）、零平台凭据 env、
              文件系统/资源/进程受容器隔离——执行不可信脚本的安全边界
            - 平台按任务声明的执行规格选镜像：Java/Maven 任务会使用 java 规格（可跑 mvn，网络仅放行
              Maven Central），其余任务使用默认规格；Java 规格首次 `mvn` 依赖下载可能超过 300s
            - **平台禁止在沙箱内执行 git**（no-git 契约）：仓库状态 / 差异用 internal_git_status /
              internal_git_diff，提交用 internal_commit_stage 或平台自动代提交；不要尝试 git push
            - 返回 {output, exitCode, truncated}；exitCode=124 表示命令超时（默认 300s；显式规格如
              java 默认 1800s、上限 1800s），
              超时（124）与 SDK 异常（-1）都**不销毁容器**：工作区文件保留，可直接继续增量编辑
            - 同一沙箱内的命令**串行执行**，不会并发
            - 不能访问宿主文件系统 / 平台凭据 / 外部网络（白名单外）
            - 不执行技能包正文：只执行本调用传入的命令/脚本正文
            - 沙箱未启用时本工具不会出现（fail-closed，不静默降级）；输出超 100KB 会被截断并标注 truncated
            【相关工具】internal_get_sub_task_detail / internal_register_output_attachment
            """)
    public Object internalRunInSandbox(
            @ToolParam(description = "内部执行链鉴定的执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "目标子任务 ID（平台自动注入，无需填写）", required = false) Long subTaskId,
            @ToolParam(description = "要在沙箱内执行的命令（bash -lc 语义）或脚本正文", required = true) String command,
            @ToolParam(description = "命令超时秒数（默认 300；显式执行规格如 java 默认 1800，上限 1800）",
                    required = false) Integer timeoutSeconds) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        // `SL-4`：来源 = 执行者；轮次由执行链绑定（证据轮次优先 / 台账条目可被引用）。
        // `SL-10`：审查者身份（核验/终报告审查循环带出）→ REVIEWER 来源，工作区静态检查
        // 落到只读卷（写 /workspace 在容器层被拒），台账按来源区分 executor/reviewer 证据链。
        SandboxCallOrigin origin = ToolInvocationContext.currentReviewer()
                ? SandboxCallOrigin.REVIEWER : SandboxCallOrigin.EXECUTOR;
        if (GitInvocationGuard.contains(command)) {
            log.info("internal_run_in_sandbox 拦截 git 调用: subTaskId={}", ids.subTaskId());
            return new ExecuteResponse("平台禁止在沙箱内执行 git 命令（no-git 契约）；"
                    + "请用 internal_git_status / internal_git_diff 查看状态与差异，"
                    + "提交用 internal_commit_stage 或平台自动代提交，不要执行 git push。",
                    ExecuteResponse.EXIT_CODE_ERROR, false);
        }
        // 执行规格只对执行者生效；reviewer 仍走默认只读规格（验收机才是代码验收的权威）。
        String executorSpec = origin == SandboxCallOrigin.EXECUTOR
                ? resolveExecutorSpecName(ids.subTaskId()) : null;
        Integer effectiveTimeout = timeoutSeconds;
        if (executorSpec != null && (effectiveTimeout == null || effectiveTimeout <= 0)) {
            // Java/Maven 首次依赖下载远超 300s；显式规格下默认给足，调用方仍可显式传更小值。
            effectiveTimeout = DEFAULT_EXECUTOR_SPEC_TIMEOUT_SECONDS;
        }
        if (executorSpec != null) {
            return sandboxExecutionService.executeWithSpecName(ids.subTaskId(), executorSpec, command,
                    effectiveTimeout, origin, ids.round());
        }
        return sandboxExecutionService.execute(ids.subTaskId(), null, command, effectiveTimeout,
                origin, ids.round());
    }

    /**
     * 解析本子任务的内部执行规格名（显式 {@code executorSpec} 优先，缺失回落验收命令规格）。
     *
     * <p>查询失败 / 快照缺失时回落默认规格，保持既有链路可用；显式声明却查不到配置由沙箱层
     * 返回 {@code EXIT_CODE_SPEC_NOT_FOUND}，不会静默跑到 Python 镜像里。</p>
     */
    private String resolveExecutorSpecName(Long subTaskId) {
        if (subTaskId == null) {
            return null;
        }
        SubTaskSnapshot subTask;
        try {
            subTask = subTaskQueryPort.findById(subTaskId);
        } catch (Exception e) {
            log.warn("读取内部执行规格失败，按默认规格执行: subTaskId={}, err={}",
                    subTaskId, e.getMessage());
            return null;
        }
        return subTask == null ? null : ExecutorSandboxSpec.resolveName(subTask.context());
    }

    /**
     * `GT-4②`：执行中途按阶段代提交当前工作区改动。
     *
     * <p><b>它不是最终交付</b>：最终提交由平台在执行结束时自动完成；本工具只让 reviewer 在中途
     * 看到「已经保存过哪些阶段」。提交目标固定为执行者分支，不接受分支名 / 凭据参数，
     * 也不允许 reviewer 调用。</p>
     *
     * @param agentId   执行者 Agent ID（平台自动注入）
     * @param subTaskId 目标子任务 ID（平台自动注入）
     * @param note      本阶段改动说明（必填，一句话；超过 72 字截断）
     * @param paths     本阶段改动文件路径（逗号分隔，可选；仅供登记，不参与提交决策）
     * @return {status, sha, branch, registered}；status=COMMITTED / UNCHANGED / FAILED / NOT_APPLICABLE
     */
    @Tool(name = "internal_commit_stage", description = """
            【何时使用】git 任务执行到**阶段性节点**（写完一组文件 / 完成一个步骤）时调用，
            把当前工作区的改动保存为一个阶段提交，供 reviewer 看到进度与改动说明。
            【不要滥用】它不是最终交付：最终提交由平台在执行结束时自动完成；
            一次任务建议 1~5 次，note 必须说明「这一阶段做了什么」。
            【限制】只对声明了 gitDispatch 的子任务有效；分支由平台决定（执行者分支），
            不接受分支名 / 凭据参数；平台禁止在沙箱内执行 git（no-git 契约）。
            【返回】{status, sha, branch, registered}；status=COMMITTED 表示已提交，
            UNCHANGED 表示本阶段无改动，FAILED 表示提交失败（原因见 message），
            NOT_APPLICABLE 表示非 git 任务。
            【相关工具】internal_run_in_sandbox / internal_git_diff
            """)
    public Object internalCommitStage(
            @ToolParam(description = "执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "目标子任务 ID（平台自动注入，无需填写）", required = false) Long subTaskId,
            @ToolParam(description = "本阶段改动说明（一句话，必填）", required = true) String note,
            @ToolParam(description = "本阶段改动文件路径（逗号分隔，可选）", required = false) String paths) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        if (ids.reviewer()) {
            throw new BizException(400, "reviewer 不执行代码提交");
        }
        SubTaskSnapshot subTask = subTaskQueryPort.findById(ids.subTaskId());
        if (subTask == null) {
            throw new BizException(400, "子任务不存在: " + ids.subTaskId());
        }
        String subject = commitSubject(note);
        ExecutorCommitCoordinator.Outcome outcome = commitCoordinator.commitStaged(
                ids.taskId(), ids.subTaskId(), ids.agentId(), subTask.context(), subject, null);
        if (outcome.status() == ExecutorCommitCoordinator.Status.NOT_APPLICABLE) {
            return Map.of("status", "NOT_APPLICABLE", "message", "非 git 任务，无需阶段提交");
        }
        if (outcome.committed()) {
            boolean registered = true;
            try {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("sha", outcome.sha());
                entry.put("branch", outcome.branch());
                entry.put("note", subject);
                entry.put("paths", commitPaths(paths));
                entry.put("at", java.time.OffsetDateTime.now().toString());
                // 逻辑定位而非对象存储地址：代码文件集的权威副本就是执行者分支上的 commit
                entry.put("storageUrl", "commit:" + outcome.branch() + "@" + outcome.sha());
                subTaskCommandPort.appendCodeCommit(ids.subTaskId(), entry);
            } catch (Exception e) {
                // 登记是旁挂观测：提交已成功，不能因登记失败让模型以为提交没做
                registered = false;
                log.warn("阶段提交登记失败（提交已成功）: subTaskId={}, err={}",
                        ids.subTaskId(), e.toString());
            }
            return Map.of("status", "COMMITTED", "sha", outcome.sha(),
                    "branch", outcome.branch(), "registered", registered);
        }
        return Map.of("status", outcome.status().name(),
                "message", outcome.message() == null ? "" : outcome.message());
    }

    /** 阶段提交说明：折叠空白、限 72 字（与平台代提交的 subject 上限一致）。 */
    private static String commitSubject(String note) {
        String normalized = note == null ? "" : note.replaceAll("\\s+", " ").trim();
        if (normalized.isEmpty()) {
            throw new BizException(400, "note 不能为空：阶段提交必须说明改了什么");
        }
        return normalized.length() <= 72 ? normalized : normalized.substring(0, 72);
    }

    /** 阶段改动路径：逗号分隔、去重、单条限 200 字、最多 50 条（仅供登记，不参与提交决策）。 */
    private static List<String> commitPaths(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .limit(50)
                .map(s -> s.length() <= 200 ? s : s.substring(0, 200))
                .toList();
    }

    /**
     * 列出本子任务最近的沙箱调用记录（`SL-5`，只读）。
     *
     * <p>{@code EVIDENCE} 引用台账 {@code callId}，模型收尾轮未必记得历史轮 ID；无查询通道则凭记忆填
     * （{@code self_reported_mismatch}）或放弃证据（真实执行被判 MISSING）。读内存台账快照，
     * 不执行命令、不占沙箱槽、不消耗收尾轮预算。</p>
     *
     * @param agentId   执行者 Agent ID（平台自动注入）
     * @param subTaskId 目标子任务 ID（平台自动注入）
     * @param limit     返回最近条数（空 ⇒ 默认 20；钳制到 1~50）
     * @return {count, calls:[{callId, command, exitCode, truncated, origin, round, at}]}（按时间升序）
     */
    @Tool(name = "internal_list_sandbox_calls", description = """
            【何时使用】需要在 EVIDENCE 里引用一手证据，或需要回忆本子任务之前跑过哪些命令时调用。
            只读内存台账：不执行命令、不占沙箱、不消耗任何预算。
            【返回】{count, calls:[{callId, command, exitCode, truncated, origin, round, at}]}，按时间升序（最近的在后）。
            - callId：证据引用坐标——EVIDENCE 只填 {"kind":"sandbox_exec","callId":"c17"} 即可，
              命令 / 退出码 / 截断标志以平台台账为准，不要自行改写
            - origin：executor（执行者）/ reviewer（核验者）/ platform（平台内部）——自审证据应引用 executor 条目
            - round：该条命令所在的执行轮次
            【Gotchas】
            - 台账只存命令前缀（最多 200 字符），不存完整输出；要看输出请重跑或读产物
            - 台账是进程内内存，平台重启即清空；沙箱未启用时本工具不会出现（fail-closed）
            【相关工具】internal_run_in_sandbox / internal_run_skill
            """)
    public Object internalListSandboxCalls(
            @ToolParam(description = "内部执行链鉴定的执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "目标子任务 ID（平台自动注入，无需填写）", required = false) Long subTaskId,
            @ToolParam(description = "返回最近多少条（默认 20，上限 50）", required = false) Integer limit) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        int effectiveLimit = limit == null
                ? DEFAULT_SANDBOX_CALL_LIST_LIMIT
                : Math.max(1, Math.min(limit, MAX_SANDBOX_CALL_LIST_LIMIT));
        List<SandboxCallLedger.Entry> entries = sandboxCallLedger.recent(ids.subTaskId(), effectiveLimit);
        List<Map<String, Object>> calls = new ArrayList<>(entries.size());
        for (SandboxCallLedger.Entry entry : entries) {
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("callId", entry.callId());
            call.put("command", entry.command());
            call.put("exitCode", entry.exitCode());
            call.put("truncated", entry.truncated());
            call.put("origin", entry.origin());
            call.put("round", entry.round());
            call.put("at", entry.at() == null ? null : entry.at().toString());
            calls.add(call);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", calls.size());
        result.put("calls", calls);
        return result;
    }

    /**
     * 在沙箱内按<b>已入库技能包</b>执行命令（`SKX-8`）。
     *
     * <p><b>为什么不让模型自己 {@code npm install}</b>：沙箱默认禁出网（`SKX-5` 起显式 {@code deny}）拿不到包；
     * 即便能出网，运行时下游下载不可复现（换个上游版本就失败）。本工具把包变成平台<b>构建产物</b>：
     * 随 jar 固化、版本可追溯、注入幂等（`SKX-6`）。命令在容器内执行（{@code filesystem=ISOLATED}、零凭据 env、
     * egress deny、不共享 app env/网络/文件系统），跑的是平台自己的包而非任意下载物 ⇒ <b>不碰宿主</b>。</p>
     *
     * @param agentId        执行者 Agent ID（平台自动注入）
     * @param subTaskId      目标子任务 ID（平台自动注入）
     * @param skillName      技能包名（须为已入库包，见 internal_list_skills / 平台内置名）
     * @param command        在技能根目录下执行的命令（如 {@code node bin/archify.mjs doctor}）
     * @param timeoutSeconds 超时秒数（默认 300，上限 300）
     * @return {skill, skillDir, installed{files,bytes,skipped}, output, exitCode, truncated}
     */
    @Tool(name = "internal_run_skill", description = """
            【何时使用】需要用平台已入库的技能包（当前：archify，架构图/流程图等图表产出）做实际产出或自检时调用。
            本工具会自动完成「把技能包放进容器」这一步（幂等，已装则秒级跳过），然后在**技能根目录**下执行你的命令。
            【工作区与命令语义】
            - 命令等价于在技能根目录执行：`cd /workspace/skills/<技能名> && <你的命令>`，
              所以技能自带 CLI 按相对路径写即可，如 `node bin/archify.mjs validate sequence in.json --json`
            - 与 internal_run_in_sandbox **共用同一容器**：同一任务内（跨子任务）的文件互相可见、
              跨调用保留，命令串行执行
            - 平台已自动导出 `TMPDIR=/workspace/tmp`（技能工具的临时目录需要）
            - 返回 {skill, skillDir, installed, output, exitCode, truncated}；exitCode=124 表示超时
            【三条硬边界】
            - 只能跑**平台已入库的技能包**（构建产物），不接受任意脚本/二进制，也不联网下载
            - **沙箱内文件不是交付物**：平台只采集对话正文；需要把产物字节拿回来核对（sha256/大小/片段）
              用 internal_read_artifact，路径用绝对路径（如 /workspace/out/x.html）
            - 平台不自持浏览器：技能里的 `browser-check` / 截图类子命令**不可用**（不装 Chromium），
              视觉复核须由人做；`--no-browser` / 跳过浏览器检查的参数按技能文档使用
            【Gotchas】
            - 命令在 OpenSandbox 容器内执行：默认禁网、零平台凭据、文件系统受隔离
            - 首次调用会注入技能包（约 2s，含建容器）；同任务后续调用毫秒级
            - 输出超 100KB 会被截断并标注 truncated
            【相关工具】internal_read_artifact / internal_run_in_sandbox / internal_get_sub_task_detail
            """)
    public Object internalRunSkill(
            @ToolParam(description = "内部执行链鉴定的执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "目标子任务 ID（平台自动注入，无需填写）", required = false) Long subTaskId,
            @ToolParam(description = "技能包名（已入库的技能，如 archify）", required = true) String skillName,
            @ToolParam(description = "在技能根目录下执行的命令（bash -lc 语义）", required = true) String command,
            @ToolParam(description = "命令超时秒数（默认 300，上限 300）", required = false) Integer timeoutSeconds) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        SkillExecutionSupport.SkillTarget target = skillExecutionSupport.resolve(skillName);
        if (target == null) {
            throw new BizException("技能未入库: " + skillName + "（可用: "
                    + skillExecutionSupport.availableSkillNames() + "）——技能包只能来自平台构建产物，不能现场下载");
        }
        SkillInstallResult install = skillExecutionSupport.ensureInstalled(ids.subTaskId(), target);
        if (!install.success()) {
            throw new BizException("技能包注入失败（" + target.label() + "）: " + install.message());
        }
        // MA-3：执行身份四元组显式传下去落台账——agentId / taskId 此前在这里被丢弃，
        // 导致「哪个 Agent、在哪个任务下跑的这次技能」事后查不到
        ExecuteResponse response = skillExecutionSupport.run(
                SkillExecutionSupport.SkillRunContext.ofSubTask(
                        ids.subTaskId(), ids.taskId(), ids.agentId(), ids.round()),
                target, command, timeoutSeconds);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("skill", target.label());
        result.put("skillDir", install.targetDir());
        result.put("installed", Map.of(
                "files", install.fileCount(),
                "bytes", install.totalBytes(),
                "skipped", install.skipped()));
        result.put("output", response.output());
        result.put("exitCode", response.exitCode());
        result.put("truncated", response.truncated());
        result.put("callId", response.callId());
        return result;
    }

    /**
     * 按<b>指定路径</b>回读沙箱内的产物字节摘要（`SKX-7` / `SKX-8`）。
     *
     * <p><b>为什么有这条通道</b>：产物在容器里、平台只采集对话正文，模型「声称」的大小/内容无从核实。
     * 本工具接出「回读 + 算 sha256」，让回执 {@code artifact.sha256} 与平台实际读到的字节对账（声称变实证）。</p>
     *
     * <p>内联按<b>字符</b>计（`SL-3`，上限 {@link #MAX_INLINE_ARTIFACT_CHARS}）：超出截断并置 {@code truncated=true}，
     * 完整字节用 {@code size}/{@code sha256} 对账或传更小 {@code maxBytes}。</p>
     *
     * @param agentId  执行者 Agent ID（平台自动注入）
     * @param subTaskId 目标子任务 ID（平台自动注入）
     * @param path     容器内绝对路径（如 {@code /workspace/out/archify.html}）
     * @param maxBytes 回读上限字节数（空/≤0 ⇒ 默认 4MB；超限读前 N 字节并标 truncated）
     * @return {path, mime, size, sha256, truncated, content}（content 至多 8000 字符，超出部分截断）
     */
    @Tool(name = "internal_read_artifact", description = """
            【何时使用】需要核对沙箱内某个产物文件的实际字节（大小 / sha256 / 小文件正文）时调用——
            例如技能 CLI 回执里给了 artifact.sha256，你要证明「回读到的确实是同一份」。
            【Gotchas】
            - path 必须是**容器内绝对路径**（如 /workspace/out/archify.html），不接受相对路径
            - 命令超时（exitCode=124）**不会**重建沙箱，工作区与产物都还在；只有传输层异常
              重建容器、或任务终态回收后才读不到旧文件（此时返回「产物不存在」）
            - 超过 maxBytes 会截断并标 truncated=true：**截断结果的 sha256 只代表片段**，
              不能拿去和完整文件的回执比对
            - 超过约 8000 **字符**的产物只内联前 8000 字符并标 truncated=true：**截断结果的 sha256
              只代表片段**，完整字节用 size / sha256 对账，或传更小的 maxBytes
            【相关工具】internal_run_skill / internal_run_in_sandbox
            """)
    public Object internalReadArtifact(
            @ToolParam(description = "内部执行链鉴定的执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "目标子任务 ID（平台自动注入，无需填写）", required = false) Long subTaskId,
            @ToolParam(description = "容器内绝对路径（如 /workspace/out/archify.html）", required = true) String path,
            @ToolParam(description = "回读上限字节数（空 ⇒ 默认 4MB）", required = false) Integer maxBytes) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        SandboxArtifact artifact = sandboxExecutionService.readArtifact(
                ids.subTaskId(), path, maxBytes == null ? 0 : maxBytes);
        if (artifact == null) {
            throw new BizException("产物不存在或不可读: " + path
                    + "（须为容器内绝对路径；容器重建或任务回收后旧文件会消失）");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", artifact.path());
        result.put("mime", artifact.mime());
        result.put("size", artifact.size());
        result.put("sha256", artifact.sha256());
        String full = artifact.text();
        String text = inlineArtifactText(full);
        // truncated 合并两种来源：① 读字节时超 maxBytes 被截；② 本次内联按字符上限截断
        result.put("truncated", artifact.truncated() || text.length() < full.length());
        result.put("content", text);
        return result;
    }

    /**
     * 截出可内联的正文（`SL-3` 纯函数，便于单测）：按<b>字符</b>上限截断，不切断代理对。
     *
     * @param text 完整正文（{@code null} ⇒ 空串）
     * @return 不超过 {@value #MAX_INLINE_ARTIFACT_CHARS} 字符的正文
     */
    static String inlineArtifactText(String text) {
        if (text == null || text.length() <= MAX_INLINE_ARTIFACT_CHARS) {
            return text == null ? "" : text;
        }
        int end = MAX_INLINE_ARTIFACT_CHARS;
        // 截断点落在一对代理字符中间时退一格，避免产生半个码点（JSON 序列化后会变乱码）
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    /**
     * 把沙箱内的产物导出为当前子任务的<b>可下载附件</b>（`SKX-11`）。
     *
     * <p>{@link #internalReadArtifact} 只把字节读进本次调用（平台对账、模型自检），用户界面看不到，
     * 且沙箱文件随任务终态销毁＝没交付。本工具补最后一段：沙箱字节 → 对象存储 → 附件表，用户可直接下载。</p>
     *
     * <p><b>与 {@code internal_register_output_attachment} 分工</b>：那个要求调用方自己给 {@code storageUrl}
     * （外部执行者已上传好的场景）；本工具只吃容器路径、由平台搬运字节，故技能产物必须走本工具。</p>
     *
     * @param agentId   执行者 Agent ID（平台自动注入）
     * @param subTaskId 目标子任务 ID（平台自动注入）
     * @param path      容器内绝对路径（如 {@code /workspace/out/archify.html}）
     * @param fileName  附件文件名（空 ⇒ 取路径的文件名部分）
     * @return {attachmentId, fileName, mime, size, sha256, note}
     */
    @Tool(name = "internal_export_artifact", description = """
            【何时使用】技能/脚本产出了**要给用户看的文件**（如 archify 生成的 HTML 图表）时调用：
            把沙箱内的产物落地成当前子任务的附件，用户即可在界面上直接下载。
            【关键区别】
            - internal_read_artifact 只是**你自己看**（核对大小/哈希/片段），产物仍在容器里、随任务终态销毁
            - internal_export_artifact 是**交付给用户**（写对象存储 + 登记附件），会出现在子任务附件列表
            - 两个都要时先 export 再 read（或反之），互相不影响
            【Gotchas】
            - path 必须是**容器内绝对路径**；沙箱在**任务终态**被回收，**必须在同一轮执行内导出**
            - 产物超过单文件上限（默认 5MB）会被**拒绝**（不会导出截断版）——请让技能输出更精简的产物
            - fileName 可省略，默认取路径的文件名；同名重复导出会把旧版本置为历史版本
            - 导出成功即表示平台已能读到该文件；返回值里的 sha256 可与技能 CLI 回执对账
            【相关工具】internal_run_skill / internal_read_artifact / internal_get_sub_task_detail
            """)
    public Object internalExportArtifact(
            @ToolParam(description = "内部执行链鉴定的执行者 Agent ID（平台自动注入，无需填写）", required = false) Long agentId,
            @ToolParam(description = "目标子任务 ID（平台自动注入，无需填写）", required = false) Long subTaskId,
            @ToolParam(description = "容器内绝对路径（如 /workspace/out/archify.html）", required = true) String path,
            @ToolParam(description = "附件文件名（可空，默认取路径的文件名）", required = false) String fileName) {
        ToolInvocationContext.Ids ids = requireInternalChain();
        SkillArtifactExportService.ExportResult result =
                skillArtifactExportService.export(ids.agentId(), ids.subTaskId(), path, fileName);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attachmentId", result.attachmentId());
        out.put("fileName", result.fileName());
        out.put("mime", result.mimeType());
        out.put("size", result.size());
        out.put("sha256", result.sha256());
        out.put("note", "已登记为子任务附件，用户可在附件列表直接下载");
        return out;
    }

    /** 非文本族拒绝文案里「本体读取」那条的指路（{@code internal_read_attachment} / {@code _range} 共用）。 */
    private static final String NON_TEXTUAL_READ_NOTE = """
            本工具只读文本正文，不把二进制字节当文本解码。要处理这份文件请改用：
            ① internal_stage_attachment_to_sandbox 注入到你的沙箱，再用脚本按字节解析（图片可提取尺寸/像素，PDF 用工具解）；
            ② 若它本就是作为视觉输入给模型的图片，直接看随消息送进来的图即可，不必读字节。""";

    /** 非文本族拒绝文案里「摘要」那条的指路（{@code internal_attachment_digest} 用）。 */
    private static final String NON_TEXTUAL_DIGEST_NOTE = """
            本工具只对文本类附件产出字符数与头尾片段（二进制没有「头 4096 字符」这个概念）。
            字节级对账仍可用本返回里的 bytes / sha256；要按内容处理请用
            internal_stage_attachment_to_sandbox 注入沙箱后由脚本解析。""";

    /**
     * 附件是否文本族（`G-055` ② 的唯一判据入口）。
     *
     * <p>直接复用 {@code AttachmentContentPolicy.isTextual}（报告链 / 核验链同一份口径），
     * 不在此另写扩展名表——同一事实写两份，漂移那天就是「一处认文本、一处当二进制」（判据 4）。</p>
     *
     * @param ref 附件快照
     * @return true=可按文本读取；false=二进制 / 媒体族，应走拒绝 + 指路
     */
    private static boolean isTextualAttachment(AttachmentRef ref) {
        return AttachmentContentPolicy.isTextual(ref.mimeType(), ref.fileName());
    }

    /**
     * 非文本附件的结构化拒绝返回（`G-055` ②）。
     *
     * <p><b>为什么返回 Map 而不是抛异常</b>：这不是「工具坏了」，而是「这个工具不适用」——
     * 抛异常会让分类为 ERROR 回喂模型（{@code ChatModelToolLoop} 拼 {@code "ERROR: "} 前缀），
     * 模型容易理解成「平台故障、重试也许就好」，于是换 id 反复试。结构化返回带
     * {@code nonTextual=true} 与指路字段，模型一眼能选对下一步。</p>
     *
     * @param attachmentId 附件主键
     * @param ref          附件快照（提供名称/MIME 供模型确认「拒的是哪一份」）
     * @param note         该工具对应的指路文案
     * @return 可直接序列化回模型的返回体
     */
    private static LinkedHashMap<String, Object> nonTextualRefusal(
            Long attachmentId, AttachmentRef ref, String note) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("attachmentId", attachmentId);
        out.put("fileName", ref.fileName());
        out.put("mimeType", ref.mimeType());
        out.put("nonTextual", true);
        out.put("note", note);
        return out;
    }

    /**
     * 强制闸门（REF-8.1 A1）：本类工具<b>仅</b>可由平台内部执行链调用。
     *
     * <p>判定依据 = {@link ToolInvocationContext} 是否绑定（只有 {@code RuntimeTurnExecutor}
     * 在 {@code agentLoop.run()} 期间绑定）。外部 MCP 调用方（含经 {@code tools/call} 的
     * 持牌 agent）无绑定 ⇒ 一律拒绝，且<b>不使用</b>调用方传入的 {@code agentId / subTaskId}。</p>
     *
     * @return 绑定的执行者标识（agentId 非空）
     * @throws BizException 未绑定执行链上下文（外部 / 越权调用）
     */
    private static ToolInvocationContext.Ids requireInternalChain() {
        ToolInvocationContext.Ids ids = ToolInvocationContext.current();
        if (ids == null || ids.agentId() == null) {
            throw new BizException("internal 工具仅可由平台内部执行链调用（缺少执行链上下文）");
        }
        return ids;
    }

    /** 技能描述封顶（目录注入防刷屏，与 DSH 的 description 封顶同构）。 */
    private static String truncateSkillDescription(String description) {
        if (description == null) {
            return "";
        }
        return description.length() <= 300 ? description : description.substring(0, 300) + "…";
    }
}
