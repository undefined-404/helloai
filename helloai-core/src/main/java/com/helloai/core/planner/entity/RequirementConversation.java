package com.helloai.core.planner.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.helloai.common.base.BaseEntity;
import com.helloai.core.shared.handler.PgJsonbTypeHandler;
import com.helloai.core.shared.handler.SmallIntBooleanTypeHandler;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;
import java.util.Map;

/**
 * 需求澄清会话（对话式新建任务入口）。
 *
 * <p>与 conversation_message 体系无关：那套挂在 sub_task 上（NOT NULL 外键），
 * 无法承载"任务创建前"的澄清对话，故独立建表。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "requirement_conversation", autoResultMap = true)
public class RequirementConversation extends BaseEntity {

    /** 会话标题（首条用户消息截断） */
    private String title;

    /** 会话状态: ACTIVE 进行中 / FINALIZED 已终稿建任务 / ABANDONED 已放弃 */
    private String status;

    /** 终稿确认后创建的任务 ID（软引用无 FK，删任务后允许悬挂） */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long taskId;

    /**
     * 选定的项目工作区（`G-066` / `GT-14`，V167）：软引用，NULL = 未绑定（走旧路径）。
     *
     * <p>工作台「选项目」即选定 workspace；物理表名是 {@code requirement_conversation}
     * （设计稿写作 {@code conversation.workspace_id}）。</p>
     */
    @JsonSerialize(using = ToStringSerializer.class)
    @TableField("workspace_id")
    private Long workspaceId;

    /**
     * 执行期重构派生的来源子任务（`ADR-008` §19.6 / `AD-4`，`V148`）。
     *
     * <p>非空表示「这条会话是为了把某个 `RESTRUCTURING` 子任务拆成独立任务而开的」：
     * 定稿建任务时据此把新任务挂成 {@code parent_sub_task_id = sourceSubTaskId}，
     * 并把该子任务置 {@code AWAITING_DERIVED}。普通需求 / 助理会话为空。</p>
     */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long sourceSubTaskId;

    /** LLM 最近一次终稿的任务标题（等用户确认） */
    private String finalTitle;

    /** LLM 最近一次终稿的需求描述（等用户确认） */
    private String finalDescription;

    /**
     * 澄清终稿结构化需求包（G-011，V75 显式 JSONB 列）。
     *
     * <p>五字段形态：goal / scope / outOfScope / assumptions / openQuestions（解析统一走
     * {@code RequirementPackageParser} 防御式读取）。每次终稿轮覆盖写（与
     * finalTitle / finalDescription 同模式）；终稿确认建任务时双写
     * {@code task.context.requirementPackage} 供拆解链读取。NULL = 老数据兼容
     * （无需求包，拆解渲染占位文案，行为等于现状）。</p>
     *
     * <p><b>必须用 {@link PgJsonbTypeHandler}</b>（非内置 {@code JacksonTypeHandler}）：
     * 后者 write 侧走 {@code setString}，PostgreSQL 拒绝 varchar → jsonb 隐式转换；
     * 全字段 {@code updateById}（如 abandon 放弃会话）曾因此 500：
     * {@code column "final_package" is of type jsonb but expression is of type character varying}。</p>
     */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private Map<String, Object> finalPackage;

    /** 用户消息轮数（服务端硬上限防失控） */
    private Integer roundCount;

    /** 手动指定的 Planner Agent ID（软引用无 FK；NULL 表示系统自动选择） */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long plannerAgentId;

    /**
     * 会话钉住的 LLM 模型（V142 新增，形如 {@code provider:model}）。
     *
     * <p><b>与 {@link #plannerAgentId} 的分工</b>：plannerAgentId 决定「谁来扮演助理」
     * （PLANNER 角色，决定提示词与技能面），本字段只决定「用哪个模型答」。
     * 个人工作台走「选模型」入口（无角色），需求对话页走「选 Planner」入口（角色绑定模型），
     * 两条链路的候选集刻意不共用（设计稿裁定）。</p>
     *
     * <p><b>NULL 语义</b>：老数据 / 未指定 ⇒ 执行链回落到 Planner Agent 自身绑定的
     * {@code agent.model_type}，行为与本次改造前一致。指定时由
     * {@code agent.domain.AgentModelPin} 在执行前钉住，只影响本次调用，不回写 Agent。</p>
     */
    private String modelType;

    /**
     * 会话级联网搜索开关（Flyway 新增）。
     * <p>每轮 LLM 调用前若本字段为 NULL/true（CHAT/CLARIFY 任意模式都生效），
     * 服务端会预检索行业资料/竞品/技术方案后注入 {@code {{WEB_SEARCH_CONTEXT}}} 占位符。
     * 失败一律降级跳过，不阻断对话流程；老数据 NULL 视为默认开启。</p>
     */
    private Boolean webSearchEnabled;

    /**
     * 对话模式（Flyway 新增）：CHAT 自由对话 / CLARIFY 方案澄清。
     * <p>NULL = 老数据兼容，读取侧按 CLARIFY 语义处理；新会话默认落库 CHAT，
     * 创建接口可传 initialMode=CLARIFY 快捷直达。切换由用户主导
     * （to-clarify/to-chat），CHAT 模式意图词命中时服务端自动切 CLARIFY。</p>
     */
    private String mode;

    /**
     * 意图词二次确认标记（Flyway 新增，SMALLINT 0/1）。
     * <p>true = CHAT 模式命中意图词后等待用户确认；用户回复确认词
     * （或再次表达意图）后转入 CLARIFY 并清零，回复其他内容则清零继续自由对话。
     * 确认询问由服务端固定文案回复，不消耗对话轮数。</p>
     */
    @TableField(typeHandler = SmallIntBooleanTypeHandler.class)
    private Boolean pendingClarifyConfirm;

    /**
     * 确认卡拒绝记忆（V127，SMALLINT 0/1）。
     * <p>1 = 用户最近一次拒绝了转入方案澄清（点「取消」或回复非确认内容）。
     * 决策阶段若为 1，即使 LLM 判 clarify 也<b>不再弹确认卡</b>（保持 CHAT 对话），
     * 防「取消 → 下一条又被判 clarify → 再弹卡」死循环（暴露）。
     * 用户显式输入 /planner /task 或再次明确表达转方案时重置为 0。</p>
     */
    @TableField(typeHandler = SmallIntBooleanTypeHandler.class)
    private Boolean clarifyDeclined;

    /**
     * 归属用户 id（PA-1，V132）。
     *
     * <p>同步创建线程写真实登录用户；流式异步线程取不到时为 NULL。查询按
     * 「owner == 当前用户 OR owner IS NULL」过滤（宽松并入）。</p>
     */
    private Long ownerId;

    /**
     * 会话类型（PA-11，V135）：{@code REQUIREMENT} 需求澄清 / {@code ASSISTANT} 助理对话。
     * <p>两类会话共用本表与 {@code requirement_message}（同一真相源），按本列分流行为；
     * 老数据默认 {@code REQUIREMENT}，行为不变。</p>
     */
    private String kind;

    /** 建任务血缘（PA-11，V135）：从哪个助理会话创建（软引用无 FK）。 */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long parentConversationId;

    /** 建任务血缘（PA-11，V135）：从哪条消息创建（软引用无 FK）。 */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long forkedFromMessageId;

    /**
     * 工作台转任务时勾选的来源消息 id 集合（`G-059`，V161）。
     *
     * <p>指向**父助理会话**的消息；空数组 = 未做消息级选择（等同全选，兼容老前端）。
     * 终稿建任务时会被搬运到 {@code task.context.sourceMessageIds}，避免二次勾选。</p>
     */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private List<Long> forkedMessageIds;

    /** `G-059` 用户对「是否修改仓库代码」的确认：YES / NO；NULL=未确认（非 git 任务）。 */
    private String gitIntentDecision;

    /** `G-059` 确认时绑定的仓库（换仓库需重新确认 + 重新预检）。 */
    private String gitRepoUrl;

    /** `G-059` 最近一次仓库预检结果（不含 token）；decision=YES 时 finalize 要求 success=true。 */
    @TableField(typeHandler = PgJsonbTypeHandler.class)
    private Map<String, Object> gitPreflight;

    /**
     * 草案期重构派生的来源草案编号（`ADR-008` §5，`V150`）。
     *
     * <p>与 {@link #sourceSubTaskId} 互斥：子任务已物化时用 SubTask 锚，尚未物化
     * （草案审阅页「拆出去」）时用 {@code (task_id, source_draft_code)} 这个复合锚。
     * 非空即表示「会话终稿要建派生任务 Y 而不是普通任务」。</p>
     */
    private String sourceDraftCode;

    /**
     * 派生会话产出的独立任务 `Y`（`V150`，软引用无 FK）。
     *
     * <p><b>为什么不复用 {@link #taskId}</b>：派生会话的 {@code task_id} 按 `ADR-008`
     * §13.1 预挂父任务 `X`（草案期定稿还要拿它当父锚），若读侧拿它当「产出任务」，
     * 「查看任务」会跳到 X 的方案审阅——2026-11-12 真机就是由此在 X 上点了「拒绝重拆」，
     * 把整条链重置掉。故产出指针单独一列：非空 = 本会话已建出 Y。</p>
     *
     * <p>读取侧统一规则：{@code derivedTaskId != null ? derivedTaskId : taskId}。
     * Y 被删除后本列保留悬挂值，由存在性判断决定能否「重新生成」。</p>
     */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long derivedTaskId;
}
