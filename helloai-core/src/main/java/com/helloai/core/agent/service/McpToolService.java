package com.helloai.core.agent.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.helloai.core.agent.command.ExecutionPart;
import com.helloai.core.agent.port.ConstraintRefSnapshot;
import com.helloai.core.agent.port.UncertaintySnapshot;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * MCP 工具核心逻辑。
 * 每个方法对应一个 MCP 工具，供 Controller（REST + JSON-RPC）统一调用。
 */
public interface McpToolService {

    /**
     * 唤醒原因（Paperclip 阶段一·2：wakeReason 写进响应体）。
     *
     * <p>外部 Agent 轮询 heartbeat / pullTasks 时，据此判断「自己为什么被唤醒」，
     * 避免领活后自行猜测该干什么而白跑一轮。字符串常量（与收件箱 eventType
     * 的字符串风格一致，避免枚举跨 JSON 序列化耦合）。</p>
     *
     * <p>映射口径（以收件箱未读消息的 eventType 为准，见
     * {@code McpAgentReportServiceImpl#resolveWakeReason} / {@code McpTaskClaimServiceImpl}）：</p>
     * <ul>
     *   <li>{@code issue_assigned} —— 有新任务派给本 Agent（{@code sub_task.assigned}）；</li>
     *   <li>{@code comment_mentioned} —— 被评论 / 审查请求（{@code review.requested} 等）；</li>
     *   <li>{@code retry} —— 失败重试 / 返工（{@code sub_task.rejected} / rework）；</li>
     *   <li>{@code continuation} —— 续跑 / 状态推进通知（其余事件类型兜底）；</li>
     *   <li>{@code none} —— 无未读消息（heartbeat 无待办时）。</li>
     * </ul>
     */
    final class WakeReason {
        public static final String ISSUE_ASSIGNED = "issue_assigned";
        public static final String COMMENT_MENTIONED = "comment_mentioned";
        public static final String RETRY = "retry";
        public static final String CONTINUATION = "continuation";
        public static final String NONE = "none";

        private WakeReason() {
            // 常量类：禁止实例化
        }

        /**
         * 由收件箱消息 {@code eventType} 解析唤醒原因（单一事实源）。
         *
         * <p>供 {@code McpAgentReportServiceImpl#heartbeat}（取首条未读）与
         * {@code McpTaskClaimServiceImpl#pullTasks}（逐条消息）共用，避免映射口径
         * 在两处散落 while/switch 漂移。</p>
         *
         * <p>映射口径（与既有投递事件字符串对齐，见
         * {@code SubTaskNotificationServiceImpl} / {@code ClarifyFinalizeServiceImpl}）：</p>
         * <ul>
         *   <li>{@code sub_task.assigned} → {@link #ISSUE_ASSIGNED}（新任务派发）；</li>
         *   <li>{@code sub_task.rejected} / {@code sub_task.reassigned} →
         *       {@link #RETRY}（失败返工 / 转移提示）；</li>
         *   <li>{@code sub_task.review} / {@code review.*} → {@link #COMMENT_MENTIONED}
         *       （审查请求 / 评论提及）；</li>
         *   <li>其余（{@code task.created} / {@code task.republished} /
         *       {@code sub_task.paused} / {@code sub_task.approved} /
         *       {@code sub_task.blocked} / {@code sub_task.unassigned} 等）
         *       → {@link #CONTINUATION}（续跑 / 状态推进通知兜底）；</li>
         *   <li>null / 空 → {@link #NONE}（无有效唤醒依据）。</li>
         * </ul>
         *
         * @param eventType 收件箱事件类型字符串（可为 null）
         * @return 唤醒原因常量；null/空输入返回 {@link #NONE}
         */
        public static String resolve(String eventType) {
            if (eventType == null || eventType.isBlank()) {
                return NONE;
            }
            switch (eventType) {
                case "sub_task.assigned":
                    return ISSUE_ASSIGNED;
                case "sub_task.rejected":
                case "sub_task.reassigned":
                    return RETRY;
                case "sub_task.review":
                    return COMMENT_MENTIONED;
                default:
                    // 其余事件（含 review.* 前缀）统一为续跑/状态推进
                    if (eventType.startsWith("review.")) {
                        return COMMENT_MENTIONED;
                    }
                    return CONTINUATION;
            }
        }
    }

    /** 拉取收件箱消息（含子任务通知摘要与已读状态）。 */
    PullTasksResult pullTasks(Long agentId, String role, int max);

    /** 拉取收件箱消息（includeRead=true 时返回已读消息）。 */
    PullTasksResult pullTasks(Long agentId, String role, int max, boolean includeRead);

    /** 确认收件箱消息（幂等）。 */
    AckResult ack(Long agentId, String messageId);

    /** 认领子任务（乐观锁防并发）。 */
    ClaimSubTaskResult claimSubTask(Long agentId, Long subTaskId);

    /**
     * 子任务开工：把已归属自己的 ASSIGNED / REWORK / PAUSED 子任务推进到 IN_PROGRESS。
     *
     * <p>P0-2 返工死锁修复：此前 REWORK 在外部 Agent 通道无任何出口——claimSubTask 要求
     * PENDING、submitResult 只放行 ASSIGNED/IN_PROGRESS、startById 需平台账号会话，
     * 被驳回的任务只能等人工放行。本工具为 Agent 通道补齐该状态转换出口。</p>
     *
     * <p>授权：仅子任务当前 assigned_agent 可调用（服务端取鉴权 agentId，不信任入参）；
     * 状态限 ASSIGNED / REWORK / PAUSED（三者 → IN_PROGRESS 均为状态机合法转换）。</p>
     */
    StartSubTaskResult startSubTask(Long agentId, Long subTaskId);

    /**
     * 取消子任务：把已归属自己的非终态子任务推进到 CANCELLED（ADR-009 A-1）。
     *
     * <p>补齐对外执行通道的操作级缺口——此前 executor 认领后卡死/放弃时，平台侧只能改库或等租约过期。
     * 状态机本就有 →CANCELLED 出边（10 个非终态全在），本工具只补 MCP 工具面入口，状态机零改动。</p>
     *
     * <p>授权：仅子任务当前 assigned_agent 可调用（服务端取鉴权 agentId，不信任入参）；
     * 状态须为非终态（DONE / CANCELLED / DEAD_LETTER 三终态拒绝）。失败显式抛
     * {@code BizException(400, ...)}（ADR §2.6 口径，与 startSubTask 的 reason 码模式不同是设计授权）。</p>
     */
    CancelSubTaskResult cancelSubTask(Long agentId, Long subTaskId);

    /** 心跳（含值班租约状态）。 */
    HeartbeatResult heartbeat(Long agentId);

    /** 上传产物附件登记。 */
    UploadArtifactResult uploadArtifact(Long agentId, Long subTaskId,
                                        String fileName, String mimeType,
                                        Long fileSize, String storageUrl);

    /**
     * 提交子任务执行结果（幂等）。
     *
     * @param tokenUsage 本轮执行消耗的 token 总数（可选）。外部执行者回报后进入平台成本观测链路
     *                   （{@code sub_task.context.lastExecution.tokens}）；为 null 时与旧协议行为完全一致
     *                   ——本参数是 B5「Fleet 成本选人」的数据前置（G-008 盲区收口）。
     * @param parts      结构化产物分片（可选，ADR-009 §8.6 方案 A）。非空时落
     *                   {@code lastExecution.parts}，{@code output} 退化为其纯文本投影；
     *                   为 null = 旧协议（自由文本），行为不变。
     *                   <b>第一批只收 text / data</b>：file 分片在协议适配层显式 400 拒收
     *                   （文件统一先 {@code uploadArtifact} 上传，再用 text 分片引用）。
     */
    SubmitResultResult submitResult(Long agentId, Long subTaskId, String resultId,
                                    Boolean success, String output, String error, String finishReason,
                                    Integer tokenUsage, List<ExecutionPart> parts);

    /** 上报子任务阻塞。 */
    ReportBlockedResult reportBlocked(Long agentId, Long subTaskId, String reason);

    /** Agent 签到（签发值班租约）。 */
    CheckInResult checkIn(Long agentId, String workMode, Integer maxConcurrent, Integer ttlMinutes);

    /**
     * Agent 签到（签发值班租约）+ 上报已加载技能列表（P2 §6.115）。
     *
     * <p>{@code reportedSkills} 与既有 {@code agent.skills} 取并集（归一化后只增不减），
     * 合并结果经 {@link CheckInResult#getMergedSkills()} 回显；合并失败不阻断打卡。</p>
     */
    CheckInResult checkIn(Long agentId, String workMode, Integer maxConcurrent, Integer ttlMinutes,
                          List<String> reportedSkills);

    /** Agent 签退（结束值班租约）。 */
    CheckOutResult checkOut(Long agentId, String reason);

    /** 查询 Agent 实时状态（DB 持久值 + 实时推算）。 */
    GetAgentStatusResult getAgentStatus(Long agentId);

    /** 汇总前置子任务产出内容（物化附件优先，回退执行记录输出）。 */
    GetDepsSummaryResult getDepsSummary(Long agentId, Long subTaskId);

    /**
     * 查询子任务详情（执行内容 / 交付物 / 验收标准 / 执行约束 / 不确定性申报）。
     *
     * <p>「验收标准下发」缺口补齐：外部执行者经 MCP 此前只能看到收件箱摘要（仅交付物），
     * 但审查侧按 {@code acceptance} 核验——本工具把执行者据此开工所需的子任务全文
     * 一次性下发，与平台内执行 Prompt（{@code AgentRuntimeContextAssembler#buildUserPrompt}）
     * 的「当前任务」四要素同源。授权：仅当前已分配给本 Agent 的子任务，
     * 或尚未分配且状态为 PENDING（可认领）的子任务可查。</p>
     */
    SubTaskDetail getSubTaskDetail(Long agentId, Long subTaskId);

    /**
     * 查询子任务详情，<b>并额外下发本子任务作用域内的会话输入附件清单</b>（`G-051`）。
     *
     * <p><b>为什么单独一个方法、不用布尔开关</b>：这是一条<b>通道专属</b>的能力——只有进程内
     * 执行链能拿到 {@code chat_attachment} 的字节（{@code internal_stage_attachment_to_sandbox}
     * 的 {@code origin=input}）；外部 MCP Agent 走 {@code GET /api/attachments/downloadById/{id}}，
     * 那条路只服务 {@code attachment}（task 域）。若两者共用一个带开关的方法，开关迟早会被后来者
     * 按「默认 false 保险」一路传下去，等于这条清单永不下发；方法名本身把「给谁用」写死更难误用。</p>
     *
     * <p>授权口径与 {@link #getSubTaskDetail} 完全一致（同一段判定，不复制）。</p>
     */
    SubTaskDetail getSubTaskDetailForInternal(Long agentId, Long subTaskId);

    // ================================================================
    // result DTOs (used by Controller to serialize)
    // ================================================================

    @Data
    class PullTasksResult {
        private List<Message> messages;

        @Data
        public static class Message {
            private String messageId;
            private String type;
            private Long subTaskId;
            private Long taskId;
            private String title;
            private String priority;
            private String deadline;
            /** 收件箱通知摘要（sub_task.rejected/approved 携带 review 评分与评语摘要）。 */
            private String summary;
            /** 未读/已读状态位（false=未读待 ack，true=已 ack；includeRead=true 时才可能为 true）。 */
            private Boolean read;
            /** 消息对应子任务已转移给其他 Agent（当前执行者非本 Agent）。 */
            private Boolean reassigned;
            /** 子任务当前实际执行者 Agent ID（配合 reassigned 使用）。 */
            private Long currentAgentId;
            /**
             * 唤醒原因（Paperclip 阶段一·2）：{@link WakeReason} 常量。
             * 按本条消息 eventType 映射；老客户端可忽略（向后兼容）。
             */
            private String wakeReason;
        }
    }

    @Data
    class AckResult {
        private boolean ok;
        private boolean acknowledged;
        private String messageId;
    }

    @Data
    class ClaimSubTaskResult {
        private boolean ok;
        private boolean claimed;
        private String reason;
        /** Agent ID：命名不符 {@code *Id} 约定，须显式声明为字符串以免雪花 ID 在前端丢精度。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long assignedAgent;
        private Long subTaskId;
        private Integer version;
        /** 认领成功（claimed=true）时携带子任务详情，供执行者立即开工，无需再调 getSubTaskDetail。 */
        private SubTaskDetail detail;
    }

    /**
     * 子任务开工结果（startSubTask 返回体）。
     */
    @Data
    class StartSubTaskResult {
        private boolean ok;
        /** true=已推进到 IN_PROGRESS（已是该状态的幂等调用同样返回 true）。 */
        private boolean started;
        /** 拒绝原因：subtask_not_found / not_task_owner / invalid_status:XXX。 */
        private String reason;
        private Long subTaskId;
        /** Agent ID：命名不符 {@code *Id} 约定，须显式声明为字符串以免雪花 ID 在前端丢精度。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long assignedAgent;
        /** 推进后的子任务状态；成功时为 IN_PROGRESS。 */
        private String status;
        private Integer version;
    }

    /**
     * 子任务取消结果（cancelSubTask 返回体，ADR-009 A-1）。
     *
     * <p>失败走 {@code BizException(400)}（不存在 / 非归属 / 终态），故本 DTO 只承载成功面，
     * 无 {@code reason} 字段——与 {@link StartSubTaskResult} 的 reason 码模式刻意不同。</p>
     */
    @Data
    class CancelSubTaskResult {
        private boolean ok;
        private Long subTaskId;
        /** Agent ID：命名不符 {@code *Id} 约定，须显式声明为字符串以免雪花 ID 在前端丢精度。 */
        @JsonSerialize(using = ToStringSerializer.class)
        private Long assignedAgent;
        /** 取消后的子任务状态；成功时为 CANCELLED。 */
        private String status;
        private Integer version;
    }

    /**
     * 子任务详情（getSubTaskDetail 返回体 / ClaimSubTaskResult.detail）。
     *
     * <p>字段与子任务实体一一对应，不做事后截断：验收标准与执行边界被截断正是
     * 「执行者看不到验收标准」缺口的成因，故全文下发（内容长度由拆解侧 LLM 产物约束）。</p>
     *
     * <p>§6.1 豁免<b>已回收</b>（W7）：{@code uncertainties} 原直接使用 task 域
     * {@code Uncertainty} 实体（2026-09-11 code review 显式豁免，理由为 kind 常量须与
     * 拆解写入 / 执行注入 / 审查核验链单源）。现改用 {@link UncertaintySnapshot}
     * ——只做<b>原样透传投影</b>（kind + note），**不在 agent 侧定义任何 kind 常量、
     * 不做归一化或校验**，故单源语义仍完整保留，同时摘除 {@code agent → task} 实体依赖。
     * 豁免记录中指明的回收方向「随 §6.1 AgentRuntime 改造统一处理」即本轮。</p>
     */
    @Data
    class SubTaskDetail {
        private Long subTaskId;
        private Long taskId;
        /**
         * 会话分组键（ADR-009 §8.7 / `AQ-4` 处置）：**= taskId，A2A 会话分组投影**。
         *
         * <p>取值即为 {@link #taskId}——task 域当前没有独立的会话分组键（`conversationId`
         * 全域零命中），故第一批直接用 taskId 做最小投影，将来出现真实分组需求再扩展，
         * 对外契约（A2A `Task.contextId`）不变。</p>
         *
         * <p><b>命名口径</b>：对外 A2A 面保名 {@code contextId}（v1.0.1 契约名），
         * 平台内部另起名 {@code conversationGroupId}，避免与库里另两义撞名——
         * `WorkspaceRef.contextId`（沙箱观测归属）与 `ArtifactItemVO.contextId`
         * （助理域「会话 id 或任务 id」）。**禁止**让 `WorkspaceRef.contextId`
         * 承载本语义（ADR-009 §4.3 禁止项）。</p>
         *
         * <p>值本身允许为空：历史数据/异常快照下取不到 taskId 时为 null，
         * 消费方须按「无分组」处理，不得据此报错。</p>
         *
         * <p>{@link JsonProperty} 是这条口径的唯一落地点：Java 字段名用内部名
         * {@code conversationGroupId}，而<b>对外的 JSON 键必须是 A2A 契约名 {@code contextId}</b>。
         * 不加此注解时序列化结果是 {@code conversationGroupId}，文档说的「对外保名」
         * 在 wire 上就不成立（判据：规则存在 ≠ 全路径强制）。</p>
         */
        @JsonProperty("contextId")
        private Long conversationGroupId;
        private String title;
        /** 执行内容与边界（做什么、边界在哪里）——外部执行者此前完全不可见的字段。 */
        private String content;
        /** 交付物要求（完成后产出什么，必须具体可检查）。 */
        private String deliverable;
        /** 验收标准（审查侧按此核验，执行侧开工前必须逐条自检）。 */
        private String acceptance;
        /** 验收判据类型（`RT-9`）：显式声明时下发，缺失 = 未声明。 */
        private String acceptanceKind;
        /** 结构化验收命令（`RT-9`，只读）：与平台验收机使用的 `acceptanceCommand` 同源。 */
        private Map<String, Object> acceptanceCommand;
        /** 本任务覆盖的需求 ID（`RT-9`，`R-xxx` / `AC-xxx`）；空列表 = 未声明或支撑任务。 */
        private List<String> requirementRefs;
        /** Plan 引用（`RT-9`，`planVersion` / `baseSha`）；null = 未绑定 Plan。 */
        private PlanRefs planRefs;
        /** 技术判断引用的证据 ID（`RT-9`）；空列表 = 未声明。 */
        private List<String> evidenceRefs;
        /** 执行约束（不许改 / 不许越界事项；COARSE 档必填，其余档位可空）。 */
        private String constraints;
        /**
         * 类型化约束文档引用（`G-037`）：`[{kind, ref, scope}]`，与 {@link #constraints} 并存。
         *
         * <p><b>为什么外部 Agent 必须看到它</b>：内部 LLM 执行者另有
         * {@code internal_list_constraint_docs} / {@code internal_load_constraint_doc} 两个工具，
         * 可按 {@code ref + scope} 按需读取契约正文；外部 Agent 没有进程内工具通道，只能靠下行载荷。
         * 不下发本字段时，外部执行者根本不知道「有哪些项目契约要遵守」，内外两侧测出来的是
         * <b>工具差异</b>而非模型差异（判据：规则存在 ≠ 全路径强制——只注入内部通道等于只覆盖一半入口）。</p>
         *
         * <p>空列表 = 该子任务未声明契约引用（与 {@code uncertainties} 同款防御口径，绝不为 null）。</p>
         */
        private List<ConstraintRefSnapshot> constraintRefs;
        /** 不确定性申报（ASSUMPTION 可自行验证 / 推翻；UNCONFIRMED 须先验证，验证不了走 reportBlocked）。 */
        private List<UncertaintySnapshot> uncertainties;
        /** 子任务级 ∪ 任务级技能标签（合并清单，与执行侧注入 / 审查侧核验同源）。 */
        private List<String> requiredSkills;
        /** 优先级：HIGH / MEDIUM / LOW。 */
        private String priority;
        /** SubTaskStatus：PENDING / ASSIGNED / IN_PROGRESS / REVIEW / DONE / ... */
        private String status;
        /** true=契约定义子任务（产出全局注入所有下游子任务执行上下文）。 */
        private Boolean contract;
        /** 前置子任务 ID 列表（同任务内），空数组=无依赖。 */
        private List<Long> dependsOn;
        /** 截止时间（ISO8601）；null=无时限。 */
        private String deadline;
        /** 已发生的返工次数；>0 说明上一轮被审查驳回，开工前应结合审查评语修正。 */
        private Integer reworkCount;
        /** 本子任务当前有效（ACTIVE）的产出附件清单；空列表=尚未上传（P1-4-b 可发现性）。 */
        private List<AttachmentItem> attachments;
        /**
         * 本子任务<b>作用域内</b>的会话输入附件清单（`G-051`，仅
         * {@link #getSubTaskDetailForInternal} 下发）；空列表 = 未声明作用域或声明已失效。
         *
         * <p><b>★与 {@link #attachments} 不是同一个集合，禁止合并</b>：{@code attachments} 的语义是
         * 「本子任务<b>产出</b>的东西」，六处消费（交付物闸、上游产出装载、契约回流、核验证据集、
         * MCP 读模型、「我的产物」）都以此为前提；把用户上传的输入件混进去，交付物闸会对所有
         * 带图子任务恒判「有产物」。故这里另起字段、并在 {@link InputAttachmentItem} 上标注来源。</p>
         *
         * <p>元素来自 {@code sub_task.context} 的附件声明（与 `G-042` 视觉通道同一份），
         * 即「拆解期 Planner 认定这个子任务要用到哪几份输入」。未声明时为空 —— 注入侧据此
         * <b>fail-close</b>（一件都不给），不回落成整个会话。</p>
         */
        private List<InputAttachmentItem> inputAttachments;
        /**
         * 贡献者 Agent ID 清单（P1-7 产出归属可见性）：执行记录 ∪ 当前执行者，去重保序（当前执行者优先）。
         *
         * <p>供「独立验证」类任务在认领前自评利益冲突（平台暂不强制校验冲突，仅提供可见性；
         * 详见 doc/archive/implemented/HelloAI_外部Agent执行通道缺陷修复方案 §C-6）。</p>
         */
        private List<Long> contributors;
    }

    /** `RT-9` 任务包 Plan 引用：版本 + 证据基线（与 `sub_task.context.planRefs` 同形）。 */
    @Data
    class PlanRefs {
        private Integer planVersion;
        private String baseSha;
    }

    /**
     * 子任务产出附件（{@link SubTaskDetail#getAttachments()} 元素）。
     *
     * <p>P1-4-b：此前 Agent 通道缺少可发现的附件标识（详情不返回 attachmentId、
     * MCP 工具面亦无附件读取），下游拿不到前置交付文件只能凭自报值执行。内联 attachmentId
     * 后，Agent 可经 REST {@code GET /api/attachments/downloadById/{id}} 读取正文。</p>
     */
    @Data
    class AttachmentItem {
        private Long attachmentId;
        private String fileName;
        private String fileType;
        private String mimeType;
        private Long fileSize;
        /** ACTIVE / INACTIVE（仅 ACTIVE 为当前有效版本）。 */
        private String status;
        /** 平台是否可直接读取正文（true 时可用 downloadById 取字节流）。 */
        private Boolean loadable;
    }

    /**
     * 子任务输入附件（{@link SubTaskDetail#getInputAttachments()} 元素，`G-051`）。
     *
     * <p><b>为什么不复用 {@link AttachmentItem}</b>：字段集不同。{@code status}（ACTIVE/INACTIVE
     * 版本语义）与 {@code loadable}（平台可控存储地址判定）都是 {@code attachment} 表的列语义，
     * 会话附件没有这两个概念；硬套会向下游输出「status=null / loadable=null」的假字段，
     * 模型只能猜（判据 2：无读取方的列是反模式，反向同理——无事实来源的字段不该出现在契约里）。</p>
     *
     * <p><b>{@code attachmentId} 的解释域</b>：本 DTO 的 id 恒属 {@code chat_attachment}，
     * 只能配合 {@code internal_stage_attachment_to_sandbox(origin="input")} 使用。
     * 两表主键空间独立、同值不同文件，故调用方<b>不得</b>把这里的 id 拿去当产物件（origin=artifact）用。</p>
     */
    @Data
    class InputAttachmentItem {
        /** 会话附件主键（属 {@code chat_attachment}，非子任务产物）。 */
        private Long attachmentId;
        private String fileName;
        private String mimeType;
        private Long fileSize;
    }

    @Data
    class HeartbeatResult {
        private boolean ok;
        private Long agentId;
        private String serverTime;
        /** 当前是否持有 ACTIVE 值班租约（false = 未打卡或租约已过期）。 */
        private Boolean onDuty;
        /** 当前 ACTIVE 租约 ID；未在岗时为 null。 */
        private Long leaseId;
        /** 当前 ACTIVE 租约过期时间（ISO8601）；未在岗时为 null。 */
        private String leaseExpiresAt;
        /** 当前 ACTIVE 租约剩余 TTL（秒）；未在岗为 0。 */
        private Long remainingTtlSeconds;
        /**
         * 唤醒原因（Paperclip 阶段一·2）：{@link WakeReason} 常量。
         * 有未读收件箱消息时按消息类型映射；无未读为 {@code none}。
         */
        private String wakeReason;
    }

    @Data
    class UploadArtifactResult {
        private boolean ok;
        private Long attachmentId;
        private String storageUrl;
    }

    @Data
    class SubmitResultResult {
        private boolean ok;
        private boolean accepted;
        private boolean idempotent;
        private String status;
        private String reason;
        private Long subTaskId;
        private String resultId;
    }

    @Data
    class ReportBlockedResult {
        private boolean ok;
        private boolean blocked;
        private Long subTaskId;
        private String reason;
    }

    @Data
    class CheckInResult {
        private boolean ok;
        private Long agentId;
        private Long leaseId;
        private String sessionId;
        private String workMode;
        private Integer maxConcurrent;
        private String expiresAt;
        /** 上报技能合并后的完整列表（null = 本次未上报技能，P2 §6.115） */
        private List<String> mergedSkills;
    }

    @Data
    class CheckOutResult {
        private boolean ok;
        private Long agentId;
        private int closedCount;
        private String reason;
        /** 签退后最近一条租约的当前状态（CLOSED=刚签退 / EXPIRED=已过期无需签退 / NONE=从未打卡）。 */
        private String currentStatus;
        /** 最近一条租约 ID；从未打卡为 null。 */
        private Long latestLeaseId;
        /** 最近一条租约过期时间（ISO8601）；从未打卡为 null。 */
        private String latestLeaseExpiresAt;
        /** 最近一条租约关闭原因（仅 CLOSED/EXPIRED 时填写）。 */
        private String latestLeaseClosedReason;
    }

    @Data
    class GetAgentStatusResult {
        private Long agentId;
        private String name;
        /** AgentRole：PLANNER / EXECUTOR / REVIEWER */
        private String role;
        /** AgentStatus（管理态）：ACTIVE / DISABLED */
        private String status;
        /** AgentOnlineStatus（DB 持久值，可能滞后）：ONLINE / IDLE / OFFLINE / SLEEPING */
        private String dbOnlineStatus;
        /** AgentOnlineStatus（实时按 last_seen_time/last_active_time 推算） */
        private String computedOnlineStatus;
        private String lastSeenAt;
        private String lastActiveAt;
        /** 仅 OFFLINE 时非空 */
        private String offlineReason;
        /** 仅 OFFLINE 时非空 */
        private String offlineAt;
        private String serverTime;
    }

    @Data
    class GetDepsSummaryResult {
        private Long subTaskId;
        private Long taskId;
        /** 声明的前置数（dependsOnIdList 长度，含缺失项）。 */
        private Integer depCount;
        /** 实际读到内容的前置数。 */
        private Integer loadedCount;
        /** 内容超限被截断的前置数。 */
        private Integer truncatedCount;
        /** true=收集异常降级（deps 为空），不阻断调用。 */
        private Boolean degraded;
        /**
         * true=全部前置均已 DONE（就绪）；false=存在未完成前置，此时 content 为空属<b>预期</b>而非异常。
         *
         * <p>P1-3：此前仅 {@code degraded} 表达「采集异常」，消费方无法区分「前置未就绪 → 无内容」
         * 与「无前置」。本字段与 {@code degraded} 正交：{@code ready=false && degraded=false}
         * 即「前置尚未产出」。采集异常（{@code degraded=true}）时本字段保持 null（不表态）。</p>
         */
        private Boolean ready;
        /** 未 DONE 的前置数（ready=false 时的成因量化）。 */
        private Integer notReadyCount;
        private List<DepItem> deps;

        @Data
        public static class DepItem {
            private Long subTaskId;
            private String title;
            /** SubTaskStatus：DONE / IN_PROGRESS / ... */
            private String status;
            /** 执行记录摘要（Task Running Spec），可能为 null。 */
            private String summary;
            /** 产出内容本体（物化附件优先，回退 context.lastExecution.output），可能为 null。 */
            private String content;
            /** true=内容超过 64000 字符被截断。 */
            private Boolean truncated;
            /** true=本条读到产出内容（content 非空）；false=前置未产出或无内容。 */
            private Boolean loaded;
            /** 实际下发的内容字符数（未读到为 0）。 */
            private Integer contentChars;
            /**
             * 该前置子任务的<b>有效产出附件清单</b>（`G-034` 剩余项①，2026-11-26 追加）。
             *
             * <p><b>为什么必须在 deps 里给 id</b>：{@code content} 是<b>截断文本</b>
             * （{@link UpstreamAttachmentRenderer} 逐附件配额），被截掉的部分与二进制附件
             * 在文本通道里根本无法表达。此前下游只能看到「有个文件叫 X、被截了」，
             * 却拿不到 {@code attachmentId}，于是既不能 {@code internal_read_attachment_range}
             * 定向续读，也不能 stage 进沙箱实测——真机症状是 {@code find /} 白跑或凭空重建上游文档。</p>
             *
             * <p>空列表 = 该前置尚未产出附件（与 {@code loaded=false} 常同时出现），
             * 绝不为 {@code null}（{@code null} 在 JSON 里像「字段不存在」，会让模型继续乱试）。</p>
             */
            private List<AttachmentItem> attachments;
        }
    }
}
