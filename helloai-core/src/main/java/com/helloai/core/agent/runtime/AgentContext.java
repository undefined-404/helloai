package com.helloai.core.agent.runtime;

import com.helloai.common.constant.AgentAccessType;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.runtime.loop.LoopCheckpointListener;
import lombok.Builder;
import lombok.Value;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.content.Media;

import java.util.Collections;
import java.util.List;

/**
 * Agent 运行时执行上下文（P0-B 扩展 Runtime 真身输入）。
 *
 * <p>一次 {@link AgentRuntime#execute} 的完整输入：Run/Turn/Step 定位 + 执行主体 + 能力（技能/工具）
 * + 事件记录器 + 执行环境 + 接入类型 + 提示词与底层模型（P0-B：Runtime 真身消费）。
 * 风格与旧执行链输入 {@code agent.domain.AgentTask} 一致：不可变值对象 + Builder。</p>
 *
 * <p>仅定义契约（供 C2 LegacyExecutorAdapter / C3 新 Runtime 实现消费），
 * 本上下文的生产方在双轨切换后才出现。</p>
 *
 * @see AgentRuntime
 */
@Value
@Builder
public class AgentContext {

    /** Run 标识（run-{taskId}-{roundNum}，ADR-001；与 B2 埋点同源，不可空）。 */
    String runId;

    /** 主任务 ID（可空：Run 级执行场景）。 */
    Long taskId;

    /** 子任务 ID（可空：Run/Task 级执行场景）。 */
    Long subTaskId;

    /** Turn 序号（一次 Agent 完整工作周期，从 1 起；与 {@code AgentEventContextResolver} 同语义）。 */
    int turn;

    /** Turn 内原子动作序号（从 0 起；0 表示非 Step 级事件）。 */
    int step;

    /** 执行 Agent ID（可空：未定 Agent 的场景）。 */
    Long agentId;

    /** 技能名列表（与 {@code AgentSelector.requiredSkills} 同表示；null/空 = 不限定）。 */
    @Builder.Default
    List<String> skills = Collections.emptyList();

    /** 启用工具名列表（与 {@code AgentMcpServerServiceImpl.getEnabledTools} 同表示；null/空 = 无工具）。 */
    @Builder.Default
    List<String> tools = Collections.emptyList();

    /** 事件记录器：执行过程事件经其落 append-only 事件流（B1 双写；按事件 write-only 纪律使用）。 */
    AgentEventRecorder eventRecorder;

    /**
     * 执行环境（坑 4 预留；显式供电）：由消费侧经
     * {@code ExecutionEnvironmentProvider.resolve(agent.accessType)} 解析注入
     * （RemoteAgentEnvironment / LocalProcessEnvironment，agent 域数据直读）；
     * accessType 为 null 或无命中时保持 null（语义兼容，用方不得依赖非 null）。
     */
    ExecutionEnvironment environment;

    /** 接入类型（P0-B：Runtime 真身沙箱解析输入；可空，null 时沙箱策略观测跳过）。 */
    AgentAccessType accessType;

    /** 系统提示词（P0-B：Runtime 真身经 AgentLoop 执行输入；可空，与 userPrompt 至少一者非空）。 */
    String systemPrompt;

    /** 用户提示词（P0-B：Runtime 真身经 AgentLoop 执行输入；可空，与 systemPrompt 至少一者非空）。 */
    String userPrompt;

    /** 底层模型（P0-B：Runtime 真身经 AgentLoop 执行输入；可空——缺失时 Runtime 真身契约化失败）。 */
    ChatModel chatModel;

    /**
     * 循环进度落库回调（P0-C checkpoint：Runtime 真身经 AgentLoop 每轮回调落库
     * {@code agent_session.snapshot.loop}；可空 = 不落检查点，与 eventRecorder 同为
     * write-only 旁路通道）。
     */
    LoopCheckpointListener loopCheckpointListener;

    /**
     * 子任务级轮次预算提示（`MA-10` 改动 2，来源 {@code sub_task.context.maxIterationsHint}）。
     *
     * <p><b>为什么在装配层解析、不在这里查库</b>：{@code sub_task.context} 的键名是字符串约定，
     * 若让执行器自己读，{@code RuntimeTurnExecutor} 就要持有子任务读端口——执行器边界是
     * 「只执行、不查业务数据」。装配层本来已经拿着 {@code SubTaskSnapshot}（快照含 {@code context}），
     * 零额外查询即可解析。</p>
     *
     * <p><b>可空</b>：{@code null} = 未给 hint / 给了非法值 ⇒ 回落接入类型分档默认，
     * 行为与改造前逐字一致。这里<b>只做解析不做钳制</b>——钳制属执行侧判据（上限来自配置，
     * 见 {@code RuntimeTurnExecutor#resolveMaxIterations}）。</p>
     */
    Integer maxIterationsHint;

    /**
     * 随首条 user 消息发送的多模态媒体（`VU-1`）；空 = 纯文本，行为与改造前逐字一致。
     *
     * <p><b>为什么类型是 Spring AI 的 {@link Media} 而非本域自制快照</b>：本上下文是
     * 「交给 {@code AgentLoop} 直接喂模型」的执行输入，媒体最终形态就是
     * {@code org.springframework.ai.content.Media}。中间再定义一个 {@code MediaRef} 只会
     * 在装配层多一次「快照 → Media」的无意义转换，且让循环要依赖两种类型（§2.3 禁止无谓抽象）。</p>
     *
     * <p><b>为什么不传字节 / 附件 ID</b>：读取字节与 MIME 判定属<b>装配层</b>职责——
     * 装配层持有 {@code AttachmentPort}、能按 {@code AttachmentRef.contentLoadable} 判可读性；
     * 执行器边界仍是「只执行、不查业务数据」（与 {@link #maxIterationsHint} 同一条纪律）。</p>
     *
     * <p><b>为什么 {@code @Builder.Default} 必须是不可变空表</b>：{@code null} 会迫使每个
     * 消费点各写一次 null 判断；空表让「无媒体」只有一种表意（同 {@code skills} / {@code tools}）。</p>
     */
    @Builder.Default
    List<Media> media = Collections.emptyList();

    /**
     * 当前执行记录 ID（FIX-5：记录级取消与进展归属）。
     * null 仅用于旧测试/非执行命令场景；真实内部命令由装配器从 ExecutionCommand 注入。
     */
    Long executionRecordId;

    /**
     * HRD-7：当前路由模型的上下文窗口（token）；null = 未解析到 / 回落全局配置。
     * 由装配层按 (provider, model) 从 {@code llm_provider_model} 读取后注入（执行器不查业务数据）。
     */
    Integer modelContextWindowTokens;

    /** HRD-7：当前路由模型的单次输出预留（token）；null = 按窗口比例估算。 */
    Integer modelMaxOutputTokens;
}
