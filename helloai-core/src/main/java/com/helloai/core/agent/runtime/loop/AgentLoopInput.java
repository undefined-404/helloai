package com.helloai.core.agent.runtime.loop;

import com.helloai.common.constant.AgentAccessType;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.runtime.cancel.CancellableChatModel;
import com.helloai.core.agent.runtime.cancel.CancellableToolExecutor;
import com.helloai.core.agent.runtime.cancel.LoopCancellation;
import com.helloai.core.agent.tool.ToolExecutor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.content.Media;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;

/**
 * Agent 循环输入（P0-C）。
 *
 * <p>一次 Agent Turn 循环的完整输入：模型 + 提示词 + 允许调用的工具回调（调用方已按
 * 启用工具名过滤，模型可见其 schema）+ 工具执行回路 + 事件定位与记录器 + 多模态媒体。
 * provider 无关——只依赖 spring-ai {@link ChatModel} 契约。</p>
 *
 * <p><b>★多模态咽喉（`VU-1`）</b>：{@link #media} 是全平台<b>唯一</b>把图片送进模型的地方——
 * 与 {@code cancellation} 同理，循环是「消息最终成型」的唯一位置，任何调用方都无法绕过。
 * 若改为「各调用方自建带图的 {@code Prompt}」，就会重现已登记缺陷模式「规则存在 ≠ 全路径强制」。
 * <b>媒体为空时循环必须走改造前的原始装配路径</b>（{@code new UserMessage(text)}），
 * 这是「零媒体零变化」的实现约束，见 {@code ChatModelToolLoop}。</p>
 *
 * <p><b>★可取消性装配点（REF-8.6）</b>：{@code cancellation} 非「不限」时，本记录的
 * <b>紧凑构造器</b>会把 {@code chatModel} / {@code toolExecutor} 包上取消装饰器
 * （{@link CancellableChatModel} / {@link CancellableToolExecutor}）。
 * 这里是全平台把可取消性装进循环的<b>唯一咽喉</b>——任何调用方（现有两个 + 未来新增）
 * <b>都无法绕过</b>；若改为「各调用方自行包装饰器」，就会重现已登记缺陷模式
 * 「<b>规则存在 ≠ 全路径强制</b>」（调用方漏包 ⇒ 取消静默失效）。
 * 循环本体（{@code ChatModelToolLoop}）因此一行不改（§10.8 红线：不动循环逻辑、只动入参 / 出口）。</p>
 *
 * <p><b>边界</b>：协作式取消——检查点＝每次模型调用前后 + 每次工具调用前（覆盖循环内全部动作
 * 类型）；在途 HTTP 请求本身不打断（{@code ChatModel} 契约无 signal 通道）。详见
 * {@link com.helloai.core.agent.runtime.cancel.CancellationToken}。</p>
 *
 * @param chatModel            底层模型（spring-ai 契约，不可空）
 * @param systemPrompt         系统提示词（可空，按空串处理）
 * @param userPrompt           用户提示词（可空，按空串处理）
 * @param toolExecutor 工具执行回路（不可空）
 * @param enabledToolCallbacks 允许循环调用的工具回调（可空/空 = 循环内无工具）
 * @param maxIterations        LLM 调用轮数硬上限（null/&lt;=0 时取 {@link #DEFAULT_MAX_ITERATIONS}）
 * @param runId                Run 标识（事件定位，ADR-001）
 * @param taskId               主任务 ID（可空）
 * @param subTaskId            子任务 ID（可空）
 * @param turn                 Turn 序号（从 1 起）
 * @param agentId              执行 Agent ID（可空）
 * @param eventRecorder        事件记录器（可空：不记录 TOOL_CALL 事件）
 * @param loopCheckpointListener 循环进度回调（可空：不落循环检查点）
 * @param accessType           接入类型（REF-8.4 ② 收尾轮 internal-only 门控；null = 非内部）
 * @param cancellation         可取消上下文（REF-8.6；null = {@link LoopCancellation#none()} 不限）
 * @param scene                业务面场景标识（{@code AgentTask.context.scene} 透传；null = 子任务执行链）。
 *                             `TD-9` 事故修复：{@code FinalReportFenceHook} 收尾轮只对
 *                             子任务执行链生效，业务面循环（planner_decompose / subtask_review /
 *                             task_final_report / task_final_report_review，产出为 JSON 结构化结果）
 *                             不得追加 VERIFICATION 围栏——场景判定经本字段透传。
 * @param media                随首条 user 消息发送的多模态媒体（`VU-1`；null/空 = 纯文本，行为与改造前逐字一致）。
 *                             <b>传 {@link Media} 而非字节 / 附件 ID</b>：媒体读取与 MIME 判定属装配层职责
 *                             （装配层持有 {@code AttachmentPort}、能按 {@code AttachmentRef.contentLoadable}
 *                             判定可读性），循环本体只负责「把已有的媒体放进消息」——若在此处接附件端口，
 *                             循环就要依赖跨域契约，破坏「provider 无关 + 无业务数据访问」的边界。
 *                             元素为 Spring AI 契约类型而非本平台自制类型：循环的目标就是喂给
 *                             {@code ChatModel}，中间再套一层只会多一次无意义转换（§2.3 禁止无谓抽象）。
 */
public record AgentLoopInput(
        ChatModel chatModel,
        String systemPrompt,
        String userPrompt,
        ToolExecutor toolExecutor,
        List<ToolCallback> enabledToolCallbacks,
        Integer maxIterations,
        String runId,
        Long taskId,
        Long subTaskId,
        int turn,
        Long agentId,
        AgentEventRecorder eventRecorder,
        LoopCheckpointListener loopCheckpointListener,
        AgentAccessType accessType,
        LoopCancellation cancellation,
        String scene,
        List<Media> media,
        Integer modelContextWindowTokens,
        Integer modelMaxOutputTokens) {

    /** 默认最大循环轮数（LLM 调用次数硬上限，防死循环）。 */
    public static final int DEFAULT_MAX_ITERATIONS = 5;

    /**
     * 内部 LLM 执行者（API_KEY_LLM）默认最大循环轮数（REF-8.2 分档的硬默认）。
     *
     * <p>内部执行者需多步调工具 / 读附件 / 写产物，档位高于外部一次性（5 轮）。
     * 配置项 {@code AgentExecutionProperties.internalMaxIterations}（默认 10）优先；
     * 本量作为配置缺失 / 非正时的回落硬默认，保证行为确定。独立命名避开
     * {@link #DEFAULT_MAX_ITERATIONS}（外部默认）以免语义混淆。</p>
     */
    public static final int DEFAULT_MAX_ITERATIONS_EXTRA = 10;

    public AgentLoopInput {
        if (maxIterations == null || maxIterations <= 0) {
            maxIterations = DEFAULT_MAX_ITERATIONS;
        }
        if (enabledToolCallbacks == null) {
            enabledToolCallbacks = List.of();
        }
        if (cancellation == null) {
            cancellation = LoopCancellation.none();
        }
        // `VU-1`：媒体空值归一化为不可变空表——让「无媒体」与「null」在消费侧（ChatModelToolLoop
        // 的 isEmpty 判定、事件里的 mediaCount）只有一种表意，不必两处各写一次 null 判断。
        if (media == null) {
            media = List.of();
        }
        // REF-8.6：唯一咽喉装配取消装饰器（详见类 javadoc）；不限时零包装（行为与改造前逐字一致）
        if (cancellation.active()) {
            if (chatModel != null) {
                chatModel = new CancellableChatModel(chatModel, cancellation.token());
            }
            if (toolExecutor != null) {
                toolExecutor = new CancellableToolExecutor(
                        toolExecutor, cancellation.token(), cancellation.toolTimeoutMillis());
            }
        }
    }

    /**
     * 兼容构造器（旧 16 参签名，`VU-1` 加入 {@link #media} 之前的主签名）：媒体缺省为空 ⇒
     * 纯文本行为与改造前<b>逐字一致</b>。
     *
     * <p><b>为什么必须显式补这一个</b>：record 主构造器一旦加参，旧 16 参签名即消失——
     * {@code RuntimeTurnExecutor} / {@code BusinessSurfaceLoopRunner} 两个生产调用点，以及
     * {@code FinalReportFenceHookTest} / {@code ChatModelToolLoopTest} 等 7 处测试辅助方法
     * 会<b>全部编译失败</b>。这是「加字段后全仓搜该类构造点」（判据 30）的机械后果，
     * 不是可选的兼容性修饰。</p>
     */
    public AgentLoopInput(ChatModel chatModel, String systemPrompt, String userPrompt,
                          ToolExecutor toolExecutor, List<ToolCallback> enabledToolCallbacks,
                          Integer maxIterations, String runId, Long taskId, Long subTaskId,
                          int turn, Long agentId, AgentEventRecorder eventRecorder,
                          LoopCheckpointListener loopCheckpointListener, AgentAccessType accessType,
                          LoopCancellation cancellation, String scene) {
        this(chatModel, systemPrompt, userPrompt, toolExecutor, enabledToolCallbacks, maxIterations,
                runId, taskId, subTaskId, turn, agentId, eventRecorder, loopCheckpointListener,
                accessType, cancellation, scene, null, null, null);
    }

    /**
     * HRD-7 兼容构造器（旧 17 参带 media 签名）：模型窗口 / 输出预留缺省 null ⇒ 回落全局配置，
     * 行为与改造前一致。
     */
    public AgentLoopInput(ChatModel chatModel, String systemPrompt, String userPrompt,
                          ToolExecutor toolExecutor, List<ToolCallback> enabledToolCallbacks,
                          Integer maxIterations, String runId, Long taskId, Long subTaskId,
                          int turn, Long agentId, AgentEventRecorder eventRecorder,
                          LoopCheckpointListener loopCheckpointListener, AgentAccessType accessType,
                          LoopCancellation cancellation, String scene, List<Media> media) {
        this(chatModel, systemPrompt, userPrompt, toolExecutor, enabledToolCallbacks, maxIterations,
                runId, taskId, subTaskId, turn, agentId, eventRecorder, loopCheckpointListener,
                accessType, cancellation, scene, media, null, null);
    }

    /**
     * 兼容构造器（旧 15 参签名，REF-8.6 时代末参为 {@link LoopCancellation}，无 scene）：
     * {@code LoopCancellationWiringTest} 等历史调用点零改动。scene 缺省 null =
     * 子任务执行链（对该类循环收尾轮仍生效，行为与 REF-8.6 时代逐字一致）。
     */
    public AgentLoopInput(ChatModel chatModel, String systemPrompt, String userPrompt,
                          ToolExecutor toolExecutor, List<ToolCallback> enabledToolCallbacks,
                          Integer maxIterations, String runId, Long taskId, Long subTaskId,
                          int turn, Long agentId, AgentEventRecorder eventRecorder,
                          LoopCheckpointListener loopCheckpointListener, AgentAccessType accessType,
                          LoopCancellation cancellation) {
        this(chatModel, systemPrompt, userPrompt, toolExecutor, enabledToolCallbacks, maxIterations,
                runId, taskId, subTaskId, turn, agentId, eventRecorder, loopCheckpointListener,
                accessType, cancellation, null);
    }

    /**
     * 兼容构造器（旧 14 参签名，可取消上下文缺省「不限」）：现有调用点零改动
     * ——REF-8.6 接入前只有执行链与业务面入口两处生产调用点，均在本批显式传
     * {@link LoopCancellation}；本构造器保留供单测 / 历史接点使用（行为与改造前逐字一致）。
     */
    public AgentLoopInput(ChatModel chatModel, String systemPrompt, String userPrompt,
                          ToolExecutor toolExecutor, List<ToolCallback> enabledToolCallbacks,
                          Integer maxIterations, String runId, Long taskId, Long subTaskId,
                          int turn, Long agentId, AgentEventRecorder eventRecorder,
                          LoopCheckpointListener loopCheckpointListener, AgentAccessType accessType) {
        this(chatModel, systemPrompt, userPrompt, toolExecutor, enabledToolCallbacks, maxIterations,
                runId, taskId, subTaskId, turn, agentId, eventRecorder, loopCheckpointListener,
                accessType, LoopCancellation.none(), null);
    }

    /**
     * 兼容构造器（旧 13 参签名，接入类型缺省 null = 非内部）：现有调用点
     * （单测/历史接点）零改动；REF-8.4 ② 收尾轮需显式传 {@link #accessType} 才触发 internal 门控。
     */
    public AgentLoopInput(ChatModel chatModel, String systemPrompt, String userPrompt,
                          ToolExecutor toolExecutor, List<ToolCallback> enabledToolCallbacks,
                          Integer maxIterations, String runId, Long taskId, Long subTaskId,
                          int turn, Long agentId, AgentEventRecorder eventRecorder,
                          LoopCheckpointListener loopCheckpointListener) {
        this(chatModel, systemPrompt, userPrompt, toolExecutor, enabledToolCallbacks, maxIterations,
                runId, taskId, subTaskId, turn, agentId, eventRecorder, loopCheckpointListener,
                null, LoopCancellation.none(), null);
    }

    /**
     * 兼容构造器（旧 12 参签名，既无循环进度回调也无接入类型）：现有调用点零改动。
     */
    public AgentLoopInput(ChatModel chatModel, String systemPrompt, String userPrompt,
                          ToolExecutor toolExecutor, List<ToolCallback> enabledToolCallbacks,
                          Integer maxIterations, String runId, Long taskId, Long subTaskId,
                          int turn, Long agentId, AgentEventRecorder eventRecorder) {
        this(chatModel, systemPrompt, userPrompt, toolExecutor, enabledToolCallbacks, maxIterations,
                runId, taskId, subTaskId, turn, agentId, eventRecorder, null, null,
                LoopCancellation.none(), null);
    }
}
