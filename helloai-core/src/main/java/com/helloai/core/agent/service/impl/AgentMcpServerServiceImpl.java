package com.helloai.core.agent.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.helloai.common.constant.AgentAccessType;
import com.helloai.core.agent.entity.AgentMcpServer;
import com.helloai.core.agent.mapper.AgentMcpServerMapper;
import com.helloai.core.agent.service.AgentMcpServerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * MCP 工具开关/策略服务实现。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentMcpServerServiceImpl extends ServiceImpl<AgentMcpServerMapper, AgentMcpServer>
        implements AgentMcpServerService {

    /**
     * EXECUTOR 默认启用的 14 个 MCP 工具清单（外部 Agent 一键接入即拿全套能力）。
     * <p>
     * 设计原则：一键注册应交付外部 Agent
     * 使用 HelloAI 调度平台的<b>完整工具集</b>——用哪些、何时用是外部 Agent 的决策，
     * 平台的责任是「给全」。故值班打卡 checkIn/checkOut 亦纳入默认授权，
     * 否则外部 Agent 无法上岗（isOnDuty=false）。
     * （注：门铃通道已搁置 ——外部 Agent 无法处理平台推送的门铃信号，
     * 任务感知一律走 pullTasks 轮询，详见 {@code DoorbellService} 状态注记。）
     * </p>
     * <p>
     * 注：EchoMcpTool.echo 是平台内置连通性诊断工具，不挂在 Agent 维度，
     * 走 spring-ai ToolCallbackProvider 自动注册，不在此列。
     * </p>
     * <ul>
     *   <li>{@code pullTasks}      —— 拉取 Agent 待处理收件箱</li>
     *   <li>{@code ack}            —— 确认收件箱消息已处理</li>
     *   <li>{@code claimSubTask}   —— 原子认领子任务（成功返回体内联子任务全文）</li>
     *   <li>{@code cancelSubTask}  —— 取消归属自己的非终态子任务（ADR-009 A-1）</li>
     *   <li>{@code getSubTaskDetail} —— 查询子任务详情（content/deliverable/acceptance/constraints）</li>
     *   <li>{@code heartbeat}      —— 心跳上报</li>
     *   <li>{@code uploadArtifact} —— 上传产物附件元数据</li>
     *   <li>{@code submitResult}   —— 上交子任务执行结果</li>
     *   <li>{@code reportBlocked}  —— 上报任务阻塞</li>
     *   <li>{@code getAgentStatus} —— 查询 Agent 自身状态（协议列要求）</li>
     *   <li>{@code checkIn}        —— 值班打卡上班，建 ACTIVE 租约（AgentHub P0-A；在岗状态与租约入口）</li>
     *   <li>{@code checkOut}       —— 值班打卡下班，关闭 ACTIVE 租约（AgentHub P0-A）</li>
     * </ul>
     */
    private static final List<String> DEFAULT_EXECUTOR_TOOLS = List.of(
            "pullTasks",
            "ack",
            "claimSubTask",
            "startSubTask",
            "cancelSubTask",
            "getSubTaskDetail",
            "heartbeat",
            "uploadArtifact",
            "submitResult",
            "reportBlocked",
            "getAgentStatus",
            "getDepsSummary",
            "checkIn",
            "checkOut"
    );

    /**
     * 需经 <b>MCP 会话</b>（{@code McpAuthFilter} 鉴权 + {@code McpAuthContext} sessionId）才能
     * 正常工作的工具清单 —— 与 {@link #DEFAULT_EXECUTOR_TOOLS} 同集合，语义不同：
     * 本常量回答「哪些工具是<b>跨进程 MCP 生命周期</b>工具」，用于按接入类型过滤注入。
     *
     * <p><b>为什么单列为常量而不是复用 DEFAULT_EXECUTOR_TOOLS</b>：两者当前恰好同集合，
     * 但语义正交 —— 前者是「EXECUTOR 注册即授权哪些工具」（授权面），后者是
     * 「哪些工具依赖 MCP 会话上下文」（可注入面）。外部 Agent（CLI_CLIENT）走这两者；
     * 内部 LLM 执行者（API_KEY_LLM）有授权但<b>不可注入</b>（进程内调用无 sessionId）。
     * 若未来授权面与可注入面分叉，本常量独立演进，不会误伤授权语义。</p>
     *
     * <p><b>缺陷背景（L3 P1-1）</b>：内部 LLM 执行者（{@code API_KEY_LLM}、
     * {@code supportsMCP=false}）此前被等价注入这 13 个工具，进程内调用 100% 命中
     * {@code McpAuthContext.requireAuthId} 的空 {@code _sessionId} 分支 → 401，
     * 模型反复重试至 {@code MAX_ITERATIONS} 失败（L3 实测占内循环约 14.8%）。</p>
     */
    private static final List<String> MCP_SESSION_TOOLS = List.of(
            "pullTasks",
            "ack",
            "claimSubTask",
            "startSubTask",
            "cancelSubTask",
            "getSubTaskDetail",
            "heartbeat",
            "uploadArtifact",
            "submitResult",
            "reportBlocked",
            "getAgentStatus",
            "getDepsSummary",
            "checkIn",
            "checkOut"
    );

    /**
     * <b>不可关闭清单（CRITICAL_TOOLS，REF-1.3b）</b>——「写进禁用列表也被剔除」的下界：
     * 管理层把这些工具置为 {@code is_enabled=0}（或压根没有行）时，仍判为启用、仍出现在启用列表内。
     *
     * <p>与 {@link #DEFAULT_EXECUTOR_TOOLS} / {@link #MCP_SESSION_TOOLS} 三者<b>语义正交（不可合并）</b>：</p>
     * <ul>
     *   <li>{@code DEFAULT_EXECUTOR_TOOLS} = <b>授权面</b>：EXECUTOR 注册即授权哪些工具（可被管理面改动）；</li>
     *   <li>{@code MCP_SESSION_TOOLS} = <b>可注入面</b>：哪些工具依赖跨进程 MCP 会话上下文；</li>
     *   <li>{@code CRITICAL_TOOLS} = <b>不可关闭面</b>：授权面之上的下界，任何 Agent 不得关闭。</li>
     * </ul>
     *
     * <p>最小集 = Agent 工作循环三要素：拉取（{@code pullTasks}）/ 交付（{@code submitResult}）/
     * 保活（{@code heartbeat}）。缺任一 ⇒ 外部 Agent 事实上无法上岗。
     * <b>刻意保持最小</b>：清单越长，「不可关闭」越会退化成「不可裁剪」，
     * 与 REF-1.3 的「摘除式治理」自相矛盾。</p>
     *
     * <p><b>本清单不落库</b>（{@link #getEnabledTools(Long)} / {@link #isToolEnabled} 的生效均为内存并集 /
     * 短路），读路径保持纯读，不在热路径引入写放大与事务语义。</p>
     */
    private static final List<String> CRITICAL_TOOLS = List.of("pullTasks", "submitResult", "heartbeat");

    /**
     * <b>内部 LLM 执行者（{@code API_KEY_LLM}）的进程内授权工具集（REF-8.1）。</b>
     *
     * <p>与 {@link #MCP_SESSION_TOOLS}（外部 MCP 会话工具）<b>语义正交</b>：本集合是给内部执行者
     * 走进程内 {@code AgentLoop} 用的<b>独立工具通道</b>（{@link InternalLlmExecutorTools}，
     * {@code internal_} 前缀，无 session 鉴权依赖）+ 两条 contributor 通道（{@code web_search} /
     * {@code search_knowledge}，天然进程内安全）。</p>
     *
     * <p><b>为什么独立单列而非复用 DEFAULT/MCP_SESSION_TOOLS</b>：内部执行者没有 MCP 会话上下文，
     * 注入外部 MCP 工具 100% 401（L3 P1-1）。本集合正是"解封"的落点——给内部 LLM
     * 一条<b>非 MCP 会话</b>的工具通道，而非松开 {@link #MCP_SESSION_TOOLS} 过滤（那会复活
     * 401 回归）。</p>
     *
     * <p><b>受控交付边界</b>：含 {@code internal_register_output_attachment}（受控交付登记，走
     * {@code AttachmentPort}，不动状态机），<b>不含</b>外部 {@code uploadArtifact} / {@code submitResult}
     * ——内部执行链结果由消费侧 {@code ExecutionResultHandler}（source=INTERNAL）统一回写，暴露
     * 外部提交工具会造成双写冲突。</p>
     */
    private static final List<String> INTERNAL_LLM_TOOLS = List.of(
            "internal_get_sub_task_detail",
            "internal_get_deps_summary",
            "internal_get_agent_status",
            "internal_register_output_attachment",
            "internal_read_attachment",
            // RV-12：附件有界读取——大文件先取摘要，再按字符偏移续读。
            "internal_attachment_digest",
            "internal_read_attachment_range",
            // RV-14：附件惰性注入沙箱——实测前先 stage，sha256 与 digest 对账。
            "internal_stage_attachment_to_sandbox",
            "internal_list_skills",
            "internal_load_skill",
            // MA-5：目录 + 按需取——模型对准备使用的工具加载完整描述（目录 160 字符摘要后的全文）。
            "internal_load_tool",
            "internal_report_blocked",
            "internal_run_in_sandbox",
            // GT-4②：执行中途阶段提交——保存进度并登记 codeCommits；最终提交仍由平台完成。
            "internal_commit_stage",
            // GT-3：git 审计工具。@Tool 已由 McpToolConfig 装配，但不在本清单 ⇒ 模型不可见；
            // 可见性由 GitAuditToolContributor 按 git.enabled + workspace-root 再收窄。
            "internal_git_status",
            "internal_git_diff",
            // SKX-8：技能执行面。可用性由 SkillExecutionToolContributor 声明
            // （沙箱未启用 / 无入库技能包 ⇒ 从模型可见列表摘除），此处只做「授权面」登记。
            "internal_run_skill",
            "internal_read_artifact",
            // SKX-11：沙箱产物落地为附件。可用性同 read_artifact（只看沙箱启用）。
            "internal_export_artifact",
            // SL-5：台账查询——让模型能查 callId 再在 EVIDENCE 里引用（只读）。
            "internal_list_sandbox_calls",
            "web_search",
            "search_knowledge"
    );

    /**
     * 内部 LLM 执行者（API_KEY_LLM）注册时额外补登的 contributor 工具。
     *
     * <p><b>为什么单独列</b>：{@link #DEFAULT_EXECUTOR_TOOLS} 是「外部 Agent 业务循环」最优集，
     * 不含 contributor 工具（web_search / search_knowledge）。内部 LLM 执行者走进程内 {@code AgentLoop}，
     * 无 MCP 会话上下文，注入外部 MCP 工具 100% 401（L3 P1-1）；但它需要 contributor 工具作为
     * 联网检索通道——2026-10-25 MiniMax 事故证明，缺这两条授权会把模型逼进「唯一通道 = 沙箱 curl」
     * 的死路径（20 轮 MAX_ITERATIONS）。</p>
     *
     * <p><b>授权面与可注入面正交</b>：本清单只影响「注册时给哪些工具行」，不影响
     * {@link #getEnabledToolsForAccess} 的「内部 LLM 可见哪些工具」——后者仍由
     * {@link #INTERNAL_LLM_TOOLS} + available 判定。</p>
     */
    private static final List<String> INTERNAL_LLM_CONTRIBUTOR_TOOLS = List.of(
            "web_search",
            "search_knowledge"
    );

    /** 默认启用 is_enabled 值。 */
    private static final int DEFAULT_IS_ENABLED = 1;
    /** 默认 rate_limit（次/分钟，0=不限）。 */
    private static final int DEFAULT_RATE_LIMIT = 0;
    /** create_by / update_by 系统默认标记。 */
    private static final String SYSTEM_OPERATOR = "system_agent_register";

    /**
     * 为新建 Agent 启用 EXECUTOR 默认 14 工具（已存在跳过，安全幂等）。
     * <p>
     * 由 {@link AgentService#register(String, com.helloai.common.constant.AgentRole, String)}
     * 在 {@code save(agent)} 之后调用，纳入同一事务。
     * </p>
     * <p>
     * 注意：AgentService.register() 对 role 不做限制（PLANNER / EXECUTOR / REVIEWER
     * 均可注册），但默认 14 工具按 EXECUTOR 业务循环 + 值班打卡最优集设计。
     * 若未来 PLANNER/REVIEWER 注册需要差异化工具集，
     * 应在 AgentService.register() 之前/之后按 role 分流。
     * 当前实现统一给非 EXECUTOR 也启用 14 工具 —— 因为 ON CONFLICT + 已存在跳过不会出错，
     * 且后续若需为 PLANNER 启用 planner_tools（如 decomposePlan），
     * 独立走 {@code enableSpecificTools(agentId, names)} 方法叠加即可。
     * </p>
     *
     * @param agentId 新建 Agent ID
     * @return 实际新增的工具行数（已存在的不计）
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int enableDefaultsForAgent(Long agentId) {
        if (agentId == null) {
            log.warn("enableDefaultsForAgent: agentId 为空，跳过");
            return 0;
        }
        int inserted = 0;
        // 外部 MCP 会话工具（14 个）
        for (String toolName : DEFAULT_EXECUTOR_TOOLS) {
            inserted += insertToolRow(agentId, toolName);
        }
        // 内部 LLM contributor 工具（web_search / search_knowledge）
        // 2026-10-25 MiniMax 事故：缺这两条授权会把模型逼进「唯一通道 = 沙箱 curl」
        for (String toolName : INTERNAL_LLM_CONTRIBUTOR_TOOLS) {
            inserted += insertToolRow(agentId, toolName);
        }
        log.info("enableDefaultsForAgent: agentId={}, 新增 {} 行（外部 {} + contributor {}）",
                agentId, inserted, DEFAULT_EXECUTOR_TOOLS.size(), INTERNAL_LLM_CONTRIBUTOR_TOOLS.size());
        return inserted;
    }

    /**
     * 插入单条工具授权行（幂等：已存在跳过）。
     *
     * @return 实际新增行数（0 或 1）
     */
    private int insertToolRow(Long agentId, String toolName) {
        AgentMcpServer row = new AgentMcpServer();
        row.setAgentId(agentId);
        row.setToolName(toolName);
        row.setIsEnabled(DEFAULT_IS_ENABLED);
        row.setRateLimit(DEFAULT_RATE_LIMIT);
        row.setCreateBy(SYSTEM_OPERATOR);
        row.setUpdateBy(SYSTEM_OPERATOR);
        try {
            save(row);
            log.debug("enableDefaultsForAgent: 新增 tool={}, agentId={}", toolName, agentId);
            return 1;
        } catch (DuplicateKeyException e) {
            // (agent_id, tool_name) 部分唯一索引冲突 → 已存在，跳过
            log.debug("enableDefaultsForAgent: tool={} 已存在，跳过, agentId={}", toolName, agentId);
            return 0;
        }
    }

    /**
     * 物理删除某 Agent 的全部 MCP 工具绑定（仅供 Agent 级联删除使用）。
     *
     * @return 实际删除行数
     */
    @Override
    public int physicalDeleteByAgentId(Long agentId) {
        return baseMapper.physicalDeleteByAgentId(agentId);
    }

    /**
     * 查询指定 Agent 的某个工具是否启用。
     *
     * <p><b>REF-1.3b</b>：{@link #CRITICAL_TOOLS} <b>短路在查询之前</b>——即使存在 {@code is_enabled=0}
     * 的行（或被管理面删除了行），也判为启用；顺带消除关键工具的「自动补行」写副作用，
     * 使 {@code McpToolServiceImpl} 的 13 处 {@code assertToolEnabled} 守卫零改动即可获得下界保护。</p>
     */
    @Override
    public boolean isToolEnabled(Long agentId, String toolName) {
        if (CRITICAL_TOOLS.contains(toolName)) {
            return true;
        }
        AgentMcpServer config = lambdaQuery()
                .eq(AgentMcpServer::getAgentId, agentId)
                .eq(AgentMcpServer::getToolName, toolName)
                .one();
        if (config == null && DEFAULT_EXECUTOR_TOOLS.contains(toolName)) {
            AgentMcpServer row = new AgentMcpServer();
            row.setAgentId(agentId);
            row.setToolName(toolName);
            row.setIsEnabled(DEFAULT_IS_ENABLED);
            row.setRateLimit(DEFAULT_RATE_LIMIT);
            row.setCreateBy(SYSTEM_OPERATOR);
            row.setUpdateBy(SYSTEM_OPERATOR);
            try {
                save(row);
            } catch (DuplicateKeyException e) {
                // 并发首查同工具行时唯一键冲突：幂等忽略，下方统一走重查
            }
            config = lambdaQuery()
                    .eq(AgentMcpServer::getAgentId, agentId)
                    .eq(AgentMcpServer::getToolName, toolName)
                    .one();
        }
        return config != null && config.getIsEnabled() != null && config.getIsEnabled() == 1;
    }

    /**
     * 获取 Agent 所有启用的工具名列表。
     *
     * <p><b>REF-1.3b</b>：返回值 = 查询结果 <b>∪</b> {@link #CRITICAL_TOOLS}（{@code LinkedHashSet}
     * 去重保序，库内授权项在前、集合兜底项按常量序追加）。<b>刻意用并集而非过滤</b>——
     * 「写进禁用列表」（{@code is_enabled=0} 的行，或干脆没有行）也必须在内。</p>
     */
    @Override
    public List<String> getEnabledTools(Long agentId) {
        List<String> enabled = lambdaQuery()
                .eq(AgentMcpServer::getAgentId, agentId)
                .eq(AgentMcpServer::getIsEnabled, 1)
                .list()
                .stream()
                .map(AgentMcpServer::getToolName)
                .collect(Collectors.toList());
        LinkedHashSet<String> merged = new LinkedHashSet<>(enabled);
        merged.addAll(CRITICAL_TOOLS);
        return List.copyOf(merged);
    }

    /**
     * {@inheritDoc}
     *
     * <p><b>内部 LLM 执行者（{@link AgentAccessType#API_KEY_LLM}）走进程内进程内工具通道
     * {@link #INTERNAL_LLM_TOOLS}（REF-8.1）</b>：该类执行者走进程内 {@code AgentLoop}，
     * 无 MCP 会话上下文（{@code McpAuthContext} 无 sessionId），调用外部 MCP 会话工具
     * （{@link #MCP_SESSION_TOOLS}）100% 401（L3 P1-1 已修）。故为其返回
     * <b>内部授权集</b>——与平台实际可用工具求交（保留已授权 / 已注册的内部与 contributor 工具），
     * 而非返回被剥空后的空集。其余接入类型（{@code CLI_CLIENT} / {@code null}）
     * <b>原样返回</b>，与 {@link #getEnabledTools(Long)} <b>逐字一致</b>（外部链路零回归）。</p>
     *
     * <p><b>REF-1.3b 边界：{@link #CRITICAL_TOOLS} 刻意<b>不</b>并入内部集。</b>
     * 内部执行者走进程内交付登记与平台 INTERNAL 回写，不依赖外部轮询工具（{@code pullTasks} /
     * {@code submitResult} / {@code heartbeat}）上岗——它们仍「未关闭」（管理面显示启用），
     * 只是内部执行者不具备调用条件。这是 REF-1.3「禁用了 ≠ 不具备」的同一件事。</p>
     *
     * <p><b>对外零回归</b>：{@code CLI_CLIENT} 等返回 {@code enabled = getEnabledTools(agentId)}
     * 原样集合，不因本分支改变（外部 Agent 含全部 14 个 MCP 工具，与 {@link #getEnabledTools(Long)}
     * 逐字一致；工具数随工具表演进，零回归锚点是该方法的原样集合而非历史数量）。</p>
     */
    @Override
    public List<String> getEnabledToolsForAccess(Long agentId, AgentAccessType accessType) {
        List<String> enabled = getEnabledTools(agentId);
        if (accessType != AgentAccessType.API_KEY_LLM) {
            return enabled;
        }
        // 内部 LLM：返回内部进程内工具通道（REF-8.1）。
        //  internal_* 工具由 InternalLlmExecutorTools 经 provider 注册，是固有通道，
        //    不依赖 agent_mcp_server 授权行 ⇒ 无条件可见；
        //  contributor 工具（web_search / search_knowledge）受 available 限定，
        //    仅当平台可用且该 Agent 授权时并入。
        // 顺序固定（LinkedHashSet 保序）：先 internal_*，后已授权的 contributor。
        LinkedHashSet<String> available = new LinkedHashSet<>(enabled);
        List<String> result = new ArrayList<>();
        for (String tool : INTERNAL_LLM_TOOLS) {
            if (tool.startsWith("internal_") || available.contains(tool)) {
                result.add(tool);
            }
        }
        return result;
    }

    /**
     * 获取工具的参数约束（如 pullTasks 的 max 上限）。
     */
    @Override
    public Map<String, Object> getParamConstraints(Long agentId, String toolName) {
        AgentMcpServer config = lambdaQuery()
                .eq(AgentMcpServer::getAgentId, agentId)
                .eq(AgentMcpServer::getToolName, toolName)
                .one();
        return config != null ? config.getParamConstraints() : null;
    }

    /**
     * 获取工具的频率限制（次/分钟），0=不限。
     */
    @Override
    public int getRateLimit(Long agentId, String toolName) {
        AgentMcpServer config = lambdaQuery()
                .eq(AgentMcpServer::getAgentId, agentId)
                .eq(AgentMcpServer::getToolName, toolName)
                .one();
        return config != null && config.getRateLimit() != null ? config.getRateLimit() : 0;
    }

    /**
     * 获取工具扩展配置。
     */
    @Override
    public Map<String, Object> getConfig(Long agentId, String toolName) {
        AgentMcpServer config = lambdaQuery()
                .eq(AgentMcpServer::getAgentId, agentId)
                .eq(AgentMcpServer::getToolName, toolName)
                .one();
        return config != null ? config.getConfig() : null;
    }
}
