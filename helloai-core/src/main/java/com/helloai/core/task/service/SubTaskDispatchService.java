package com.helloai.core.task.service;

import com.helloai.common.constant.AgentRole;
import com.helloai.core.agent.port.TaskDispatchPort;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.port.SubTaskView;

import java.time.OffsetDateTime;
import java.util.regex.Pattern;

/**
 * 子任务调度分配服务。
 *
 * <p>负责把"需要重新进入分配链"的场景统一收口到
 * {@link TaskDispatchPort}，避免 Controller、补偿任务直接改库后绕开
 * ASSIGNED 事件、收件箱通知与自动执行链。</p>
 */
public interface SubTaskDispatchService {

    /**
     * 重派/改派结果 —— 把「闸门拦截导致的静默跳过」显式化（804）。
     *
     * <p>退避/熔断拦截回传明确语义（{@code applied=false} + {@code reason} + {@code nextAllowed}），
     * 并落 {@code sub_task_redispatch_skipped} 时间线，调用方据此辨识闸门拦截。</p>
     *
     * @param applied          是否真正进入调度链（false=被闸门拦截，未改动子任务状态）
     * @param reason           拦截原因：{@code backoff}（退避窗口未过）/ {@code circuit_open}
     *                         （重派预算耗尽转死信）；{@code applied=true} 时为 null
     * @param nextAllowed      退避窗口结束时刻（仅 {@code reason=backoff} 时非 null，供前端提示重试时间）
     * @param preferredAgentId 首选执行者（人工改派选中的那个）
     * @param actualAgentId    本次派发后子任务实际落到的执行者；与首选不同 ⇒ 首选被选人约束等拒绝、
     *                         调度器回退给了替代执行者（前端据此提示真实结果，不再一律报「已改派」）
     * @param denialReason     首选被拒原因码（{@code skill_not_matched} / {@code not_in_executor_whitelist} 等，
     *                         与派发约束同一判定；无法判定时为 null）
     */
    record RedispatchResult(boolean applied, String reason, OffsetDateTime nextAllowed,
                            Long preferredAgentId, Long actualAgentId, String denialReason) {

        /** 已进入调度链。 */
        public static RedispatchResult ofApplied() {
            return new RedispatchResult(true, null, null, null, null, null);
        }

        /** 已进入调度链，并带出首选 → 实际落点（回退可见）。 */
        public static RedispatchResult ofApplied(Long preferredAgentId, Long actualAgentId, String denialReason) {
            return new RedispatchResult(true, null, null, preferredAgentId, actualAgentId, denialReason);
        }

        /** 被闸门拦截（退避 / 熔断），未改动子任务状态。 */
        public static RedispatchResult ofSkipped(String reason, OffsetDateTime nextAllowed) {
            return new RedispatchResult(false, reason, nextAllowed, null, null, null);
        }
    }

    /**
     * 对 BLOCKED 子任务执行重新调度。
     *
     * @return 重派结果；被退避/熔断闸门拦截时 {@code applied=false}（子任务保持 BLOCKED），
     *         并落 {@code sub_task_redispatch_skipped} 时间线
     */
    RedispatchResult dispatchBlockedSubTask(Long subTaskId, Long preferredAgentId);

    /**
     * 对 BLOCKED 子任务执行**自动**重派（plan §10.7.6 方案 b：巡检接线）。
     *
     * <p><b>存在理由</b>：BLOCKED 是「重启撞上在途任务」与「执行者自报无能力」两条路径的落点，
     * 无人干预时下游依赖恒 PENDING、流水线永久停摆，故需自动触发入口；
     * <b>不改状态机</b>（BLOCKED → PENDING 早已在 {@code SubTaskStateMachine} 中允许）。</p>
     *
     * <p><b>与人工入口的分工</b>：人工入口由用户指定目标 Agent；自动入口先按角色选人
     * （角色取自原执行者 {@code assignedAgentId}，取不到回退 {@code EXECUTOR}），
     * 选出候选后才进入同一条 {@link #dispatchBlockedSubTask} 链 ⇒ 闸门（退避 / 熔断）、
     * 预算累加、时间线全部复用，无旁路。</p>
     *
     * <p><b>「无候选」是可自愈等待态</b>：选不出人时<b>不改动子任务状态、不消耗重派预算</b>，
     * 返回 {@code applied=false, reason=no_candidate}，由下一轮巡检在候选恢复后重试
     * （与 {@code dispatchPendingSubTaskAuto} 的 P1-1 口径一致）。</p>
     *
     * <p><b>人工介入标记的处理</b>：默认<b>跳过</b>带 {@code context.manualIntervention} 的子任务
     * （与 PENDING 孤儿巡检 / N11 回退同口径——标记 = 等人工）；唯一的例外是
     * {@code reason} 为 {@link com.helloai.common.constant.ManualInterventionReasons#EXECUTOR_REPORTED_BLOCKED}
     * 且 {@code selfReportedBlockedEligible=true} 时——该原因码表示「当前执行者做不到」，
     * 平台对此有确定处置（换执行者），故纳入自动重派；重派成功时同批清除该标记，
     * 避免前端仍显示「等待人工介入」。</p>
     *
     * @param subTaskId                  待重派的 BLOCKED 子任务 ID
     * @param selfReportedBlockedEligible 是否把「执行者自报阻塞」也纳入自动重派
     * @return 重派结果；跳过时 {@code applied=false} 且 {@code reason ∈ {no_candidate, manual_intervention, backoff, circuit_open}}
     * @throws BizException 子任务不存在或状态不是 BLOCKED 时抛出
     */
    RedispatchResult dispatchBlockedSubTaskAuto(Long subTaskId, boolean selfReportedBlockedEligible);

    /**
     * 对离线 Agent 遗留子任务执行重新调度。
     *
     * <p>这里故意把离线 Agent 作为首选目标交给 {@link TaskDispatchPort}，
     * 由其 fast-fail + fallback 选择替代 Agent，保持角色与熔断逻辑一致。</p>
     *
     * <p>依赖守卫：与 {@link #dispatchPendingSubTaskAuto} 对齐——依赖未 DONE 时保持 PENDING，
     * 等依赖 DONE 后由正常自动分发链接管，不直接重派执行。</p>
     */
    void redispatchOfflineSubTask(Long subTaskId, Long offlineAgentId);

    /**
     * 初始分配：对 PENDING 子任务执行自动选人并进入弹性调度链。
     *
     * <p>先按角色/策略挑选首选 Agent，再交给 {@link TaskDispatchPort#assignNext(Long, Long)}
     * 执行 fast-fail + 熔断 + fallback 的最终分配。</p>
     *
     * @param subTaskId 子任务 ID
     * @param role      期望角色（通常为 EXECUTOR）
     * @return 实际采用的首选 Agent ID（注意：若首选 fast-fail，最终可能由 fallback 选择其他 Agent）
     */
    Long dispatchPendingSubTaskAuto(Long subTaskId, AgentRole role);

    /**
     * 人工认领：把 PENDING 子任务指派给指定 Agent，并在指派前补齐 git 派发前置。
     *
     * <p><b>为什么不能直接走 {@code SubTaskService#claim}（GT-4 / GT-9）</b>：
     * {@code claim} 只做 {@code PENDING → ASSIGNED} 的状态迁移；对 git 任务，
     * {@code sub_task.context.gitDispatch}（repoUrl / 执行者分支 / baseSha / 起始点）
     * 只能在派发前置里生成。直接认领后再让外部 Agent 调 {@code claimSubTask}，会被
     * {@code git_dispatch_not_ready} 闸门拒绝，形成“已派发但无法开工”的半状态。</p>
     *
     * @param subTaskId 待认领的 PENDING 子任务
     * @param agentId   人工指定的执行者
     * @throws BizException 子任务不存在 / 非 PENDING / Agent 不存在 / git 派发前置未满足
     */
    void assignPendingSubTask(Long subTaskId, Long agentId);

    /**
     * 二次自动选人（离线重派的**补偿路径**，G-015 B2.1）。
     *
     * <p>与 {@link #dispatchPendingSubTaskAuto} 同流程（依赖守卫 → 重派闸门 → 选人 → assignNext），
     * 唯一区别是**不再累加共享重派预算** {@code sub_task.attempt_total}。</p>
     *
     * <p>存在理由：离线重派首选路径（{@link #redispatchOfflineSubTask}）已消耗本轮预算，二次自动选人是
     * 对<b>同一次</b>重派的补偿（原 Agent 不在白名单 / Selector 无候选时兜底）。若二次也计数，单轮最多累加 2 次，
     * 3 轮内即打满 5 次预算直入死信。</p>
     *
     * <p>注意：补偿路径仍然复用完整的重派闸门（熔断 + 退避 + 终态判定），
     * 因此不会绕过熔断、也不会在退避窗口内强行改派。</p>
     *
     * @param subTaskId 子任务 ID
     * @param role      期望角色（通常取原 Agent 的 role，取不到时回退 EXECUTOR）
     * @return 实际采用的首选 Agent ID；被闸门拦截或依赖未就绪时返回 null
     */
    Long dispatchPendingSubTaskCompensating(Long subTaskId, AgentRole role);

    /**
     * 死信人工兜底：将 DEAD_LETTER 子任务直接指派给指定 Agent。
     *
     * <p>重分配熔断触发后子任务进入 DEAD_LETTER 死信池，自动调度链不再接触。
     * 本方法是唯一的死信恢复入口，由人工确认目标 Agent 后调用：
     * <ol>
     *   <li>校验子任务当前状态必须为 DEAD_LETTER；</li>
     *   <li>清零 reassign_attempt_count（重新投入调度链后计数从头开始）；</li>
     *   <li>直接 changeStatus → ASSIGNED（与现有手动指派语义一致，
     *       changeStatus 内部自带 outbox 事件 + 收件箱通知 + 自动执行链）；</li>
     *   <li>写 task_timeline 审计事件 sub_task_dead_letter_manual_assign。</li>
     * </ol>
     * </p>
     *
     * <p>人工兜底路径不做在线/心跳拦截：人工判断优先，与现有
     * POST /sub-tasks 带 assignedAgent 的手动指派口径保持一致。</p>
     *
     * @param subTaskId 死信子任务 ID
     * @param agentId   人工指定的目标 Agent ID
     * @throws BizException 子任务不存在或状态不是 DEAD_LETTER 时抛出
     */
    void redispatchDeadLetter(Long subTaskId, Long agentId);

    /**
     * N11 外部 Agent 阈值回退入口。
     *
     * <p>由 {@code ExternalAgentFallbackTask} 在 CLI_CLIENT Agent
     * 连续失败达到阈值后调用：
     * <ol>
     *   <li>把子任务重置为 PENDING（清空原 assignedAgent）</li>
     *   <li>在同角色 EXECUTOR 中按 score 降序选一个 API_KEY_LLM 类型的活跃 Agent；</li>
     *   <li>把"原失败 Agent"和"新选中的 LLM Agent"都写入 task_timeline 审计；</li>
     *   <li>交给 {@link TaskDispatchPort#assignNext} 做 fast-fail + 熔断 + fallback
     *       收口，避免 Controller / 补偿任务绕开主调度链。</li>
     * </ol>
     * </p>
     *
     * <p>为什么不直接复用 {@link #dispatchPendingSubTaskAuto}？因为
     * auto 走 {@code AgentSelector.pickPreferred}，仍然可能被
     * {@code preferExternal=true} 选回 CLI_CLIENT，违反"N11 强制回退到 LLM"的语义。
     * 本方法绕过 Selector，直接查询同角色 API_KEY_LLM Agent。</p>
     *
     * @param subTaskId       待重新分发的子任务 ID
     * @param failedAgentId   触发回退的 CLI_CLIENT Agent ID（仅用于审计，不参与实际选人）
     * @param reason          触发回退的原因（用于 task_timeline.payload）
     * @return 实际采用的新 Agent ID（回退后用哪个 API_KEY_LLM Agent 接替）
     * @throws BizException 找不到 API_KEY_LLM 候选时抛出
     */
    Long redispatchForFallback(Long subTaskId, Long failedAgentId, String reason);

    /**
     * ASSIGNED 超时回收：长时间无人 claim 的 ASSIGNED 子任务自动回收到 PENDING 并重新调度。
     *
     * <p>P0 可靠性缺口：任务 ASSIGNED 给 Agent 后，如果该 Agent 长时间不 claim
     *（断连、静默丢弃、Bug），任务就永远卡在 ASSIGNED。该方法将超时任务回收
     * 到 PENDING 并重新进入完整调度链（选人 → 分配 → 通知 → 自动执行）。</p>
     *
     * <p>与其它重分配入口的区别：
     * <ul>
     *   <li>{@link #dispatchBlockedSubTask} —— 对 BLOCKED 子任务按 preferredAgentId 重试</li>
     *   <li>{@link #redispatchOfflineSubTask} —— Agent 被判离线后回收其 ASSIGNED/IN_PROGRESS 子任务</li>
     *   <li>本方法 —— ASSIGNED 后长时间无人 claim，原 Agent 可能仍在线但静默丢弃</li>
     * </ul>
     * </p>
     *
     * @param subTaskId       超时的子任务 ID
     * @param originalAgentId 原分配的 Agent ID（用于审计）
     * @param role            期望角色（用于重新选人，null 时回退 EXECUTOR）
     */
    void redispatchAssignedTimeout(Long subTaskId, Long originalAgentId, AgentRole role);

    /**
     * 改派执行中（IN_PROGRESS）或暂停后（PAUSED）的子任务给新 Agent。
     *
     * <p><b>两个调用方</b>：① 人工一键改派（前端入口）；② {@code AgentHealthCheckTask} 回收
     * 「离线 Agent 名下 PAUSED 超在飞宽限」的子任务（G-015 B2.3）——离线在飞的 IN_PROGRESS 先置 PAUSED
     * 保留归属，超宽限仍无心跳才经本方法改派，避免长耗时任务在心跳窗口内被判死重派。</p>
     *
     * <p>两个入口共用同一条改派链：
     * <ol>
     *   <li>IN_PROGRESS —— 执行中卡死直接换人；</li>
     *   <li>PAUSED —— 暂停后处置窗口换人：先自动恢复（PAUSED 到 IN_PROGRESS），
     *       再走同一改派链。</li>
     * </ol>
     * 改派链：
     * <ol>
     *   <li>校验子任务状态必须为 IN_PROGRESS 或 PAUSED（防御误用）；</li>
     *   <li>调用 {@code SubTaskService.block} 报告人工阻塞（带原因，走既有
     *       BLOCKED 收件箱通知 + timeline 审计），事务独立先行落库；</li>
     *   <li>复用 {@link #dispatchBlockedSubTask} 走既有重调度链
     *       （熔断计数 + 选人 + fallback + timeline），语义与 BLOCKED 重派一致。</li>
     * </ol>
     * </p>
     *
     * <p>与其它入口的区别：本方法专用于“执行停滞但人工判定需要换人”的场景，
     * 不依赖离线判定（{@link #redispatchOfflineSubTask}）、不依赖失败计数
     * （{@link #redispatchForFallback}）、不依赖超时巡检（{@link #redispatchAssignedTimeout}）。</p>
     *
     * @param subTaskId         待改派的 IN_PROGRESS 或 PAUSED 子任务 ID
     * @param preferredAgentId  首选目标 Agent ID（不满足时由调度链 fallback）
     * @return 改派结果；被退避/熔断闸门拦截时 {@code applied=false} 且**不改动子任务状态**
     *         （闸门判定在 block() 之前），并落 {@code sub_task_redispatch_skipped}
     * @throws BizException 子任务不存在或状态不是 IN_PROGRESS/PAUSED 时抛出
     */
    RedispatchResult redispatchInProgress(Long subTaskId, Long preferredAgentId);

    // ══════════════════════════════════════════════════════════════
    //  §6.52 执行密集判定（public static 单源：供调度/核验各入口复用，
    //  避免各自实现导致判定不一致）。
    // ══════════════════════════════════════════════════════════════

    /**
     * §6.52 执行密集信号词表：内容/验收/交付物含本机操作关键词（脚本、服务启动、容器等）。
     *
     * <p><b>★ 收窄口径</b>：「脚本」可能是形容词而非可执行本体（「执行脚本化终检」= 用脚本方式做终检，
     * 不是要跑脚本），故脚本类信号用「动词 + 脚本」形式 + 负向先行断言排除 {@code 脚本化 / 脚本方式}，
     * 避免误判为执行密集而卡在 REVIEW；文件后缀（{@code .ps1/.sh/.bat/.py/.jar}）无歧义，未收窄。</p>
     */
    Pattern EXECUTION_DENSE_PATTERN = Pattern.compile(
            "(?i)(\\.ps1|\\.sh|\\.bat|\\.py|\\.jar)\\b|docker|kubectl|npm run|mvn |gradle "
                    + "|启动服务|启动应用|(?:执行|运行|编写)脚本(?!化|方式)|部署");

    /** §6.52 执行密集任务判定：内容/验收/交付物含本机操作信号时视为需要本机能力。 */
    static boolean isExecutionDense(SubTask subTask) {
        return subTask != null
                && denseMatch(subTask.getContent(), subTask.getAcceptance(), subTask.getDeliverable());
    }

    /** RM5 批 4：review 域持有的只读快照版本（同判定口径，消费方零实体依赖）。 */
    static boolean isExecutionDense(SubTaskView subTask) {
        return subTask != null
                && denseMatch(subTask.content(), subTask.acceptance(), subTask.deliverable());
    }

    private static boolean denseMatch(String content, String acceptance, String deliverable) {
        String text = String.join("\n", nvl(content), nvl(acceptance), nvl(deliverable));
        return EXECUTION_DENSE_PATTERN.matcher(text).find();
    }

    // ══════════════════════════════════════════════════════════════
    //  LOG-20261011-007 **A 能力闸**信号词表：
    //  「需读原始附件」判定。与 §6.52 执行密集判定**并列同风格**——
    //  单源在本接口，消费方（agent 域 `ResilientDispatcher`）不得复现。
    //  ⚠️ 两类信号语义不同、不可互相替代：
    //    §6.52 执行密集 = 「需要在本机跑东西」（脚本 / 容器 / 服务）
    //    A 需读原始附件 = 「需要打开用户给的结构化文件本体」（xlsx / docx / pdf）
    //  二者都指向「无本机能力的 API_KEY_LLM 内部执行者做不到」，
    //  但触发条件不同（后者只解码 UTF-8 ⇒ 二进制结构化文件读不出列）。
    // ══════════════════════════════════════════════════════════════

    /**
     * A 能力闸信号词表【源侧】：指向「用户提供的原始文件本体 / 原始字段」，
     * 而非平台预内联的依赖文本摘要。
     */
    Pattern ATTACHMENT_SOURCE_PATTERN = Pattern.compile(
            "(?i)(原始文件|源文件|原始附件|导出文件|原始数据|原始表|原始列|原始字段|源字段)");

    /**
     * A 能力闸信号词表【动作侧】：要求对文件本体<b>逐项</b>核对 / 标注 ——
     * 只有拿到原始内容才可能完成，靠上游摘要完不成。
     */
    Pattern ATTACHMENT_VERIFY_PATTERN = Pattern.compile(
            "(?i)(逐项核对|逐项标注|逐项比对|逐项校验|逐行核对|逐列核对|按列核对|表头核对)");

    /**
     * LOG-20261011-007 A 能力闸判定：子任务是否「<b>需读原始附件</b>」。
     *
     * <p><b>为什么两侧信号共现而非单侧</b>：单侧太松——「导出文件」可能只是产出物命名，「逐项核对」可能核对的是
     * 上游文本；只有源侧（原始文件/原始字段）<b>且</b>动作侧（逐项核对类）共现，才构成「必须打开文件本体逐项比对」
     * 这一不可绕过的能力要求。</p>
     *
     * <p><b>词表刻意从窄</b>（宁可漏判、不可误拦）：本判定命中后的动作是
     * 「不把该子任务派给无本机能力的 Agent」（走 fallback；无替代则停留 PENDING + 人工介入），
     * 误拦会造成合法任务停摆，代价高于漏判 ⇒ 只收窄到高置信措辞。
     * 扩展词表时按同源单点修改（勿在消费方另写一份）。</p>
     *
     * @param subTask 子任务实体；null 返回 {@code false}
     * @return 需读原始附件返回 {@code true}
     */
    static boolean isAttachmentReadDense(SubTask subTask) {
        return subTask != null
                && attachmentReadMatch(subTask.getContent(), subTask.getAcceptance(), subTask.getDeliverable());
    }

    /** RM5 批 4：review 域持有的只读快照版本（同判定口径，消费方零实体依赖）。 */
    static boolean isAttachmentReadDense(SubTaskView subTask) {
        return subTask != null
                && attachmentReadMatch(subTask.content(), subTask.acceptance(), subTask.deliverable());
    }

    private static boolean attachmentReadMatch(String content, String acceptance, String deliverable) {
        String text = String.join("\n", nvl(content), nvl(acceptance), nvl(deliverable));
        return ATTACHMENT_SOURCE_PATTERN.matcher(text).find()
                && ATTACHMENT_VERIFY_PATTERN.matcher(text).find();
    }

    /** §6.52 是否已有人工介入标记（防定时兜底反复触发回退）。 */
    static boolean isManualInterventionMarked(SubTask subTask) {
        return subTask.getContext() != null && subTask.getContext().containsKey("manualIntervention");
    }

    private static String nvl(String s) {
        return s != null ? s : "";
    }
}
