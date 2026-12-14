package com.helloai.core.task.service.impl;

import com.helloai.common.base.AgentUnavailableException;
import com.helloai.common.base.BizException;
import com.helloai.common.config.AgentDispatchProperties;
import com.helloai.common.config.WatchdogProperties;
import com.helloai.common.constant.AgentEventType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.ExecutionStatus;
import com.helloai.common.constant.ManualInterventionReasons;
import com.helloai.common.constant.RetryPolicy;
import com.helloai.common.util.SubTaskRound;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.common.constant.TaskMemberJoinSource;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.common.util.HostNameUtils;
import com.helloai.core.agent.event.AgentEventContextResolver;
import com.helloai.core.agent.event.AgentEventRecorder;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.service.AgentOutboxService;
import com.helloai.core.agent.service.AgentExecutionRecordService;
import com.helloai.core.agent.service.AgentService;
import com.helloai.core.agent.service.ConcurrencyQuotaService;
import com.helloai.core.agent.service.HeartbeatService;
import com.helloai.core.agent.service.RewardService;
import com.helloai.core.shared.event.SubTaskCompletedEvent;
import com.helloai.core.task.entity.SubTask;
import com.helloai.core.task.mapper.SubTaskMapper;
import com.helloai.core.task.port.ReviewFact;
import com.helloai.core.task.port.ReviewPort;
import com.helloai.core.task.projection.SubTaskSnapshotProjection;
import com.helloai.core.task.score.ImplicitScoreCalculator;
import com.helloai.core.task.score.ImplicitScoreCalculator.ScoreResult;
import com.helloai.core.task.service.AttachmentService;
import com.helloai.core.task.service.DeliveryStateService;
import com.helloai.core.task.service.TaskAgentMemberService;
import com.helloai.core.task.service.TaskTimelineService;
import com.helloai.core.task.statemachine.SubTaskStateMachine;
import com.helloai.core.task.service.SubTaskLeaseService;
import com.helloai.core.task.service.SubTaskNotificationService;
import com.helloai.core.task.service.SubTaskQueryService;
import com.helloai.core.task.service.SubTaskStateMachineService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import com.helloai.core.agent.runtime.git.StartFrom;
import com.helloai.core.agent.runtime.git.StartFromRecorder;
import com.helloai.core.agent.runtime.git.StartTrigger;
import java.util.Map;
import java.util.Set;

/**
 * 子任务<b>状态迁移唯一入口</b>职责类（RM9-b 切分线 ③「最后抽状态机簇」，风险最高）。
 *
 * <p><b>本类承载的唯一不变量</b>：{@code sub_task.status} 的<b>全部迁移</b>都经本类写入，
 * 且都先过 {@link SubTaskStateMachine#validate}。拆分后仍只有这一条写状态路径 —— 含跨类调用
 * （{@code SubTaskLeaseService} 的过期回收经 {@link #reclaimToPending(SubTask)}）与 SQL 级原子写
 * （{@link #claimAtomic(Long, Long)}）在内（RM9-b 微调④，§4.3.2 验收口径 ii）。</p>
 *
 * <p><b>事件序与事务边界不漂移（§7.8）</b>：整条状态流转链原样整体在本类——{@code changeStatus} 的
 * 「读现状 → 校验 → 写上下文/租约 → 落库 → outbox → 收件箱 → 交接通知 → 领域事件 → 心跳」
 * 顺序与事务边界一字未改，故事件序与事务边界仍在同一个类里。</p>
 *
 * <p><b>依赖方向（无环）</b>：本类 → {@link SubTaskNotificationService} → {@link SubTaskQueryService}；
 * 本类<b>不</b>依赖 {@link SubTaskQueryService}（行读取一律经同域 {@code SubTaskMapper} 直读），
 * 满足 §4.3.2 验收口径 (i)「状态机类不得反向依赖查询类」。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SubTaskStateMachineServiceImpl implements SubTaskStateMachineService {

    /**
     * 同域 Mapper 直捅（CODE_STYLE §7.1：同域合规）。
     * 状态机「读现状 + 紧接写入」必须落在同一行锁/同一 {@code @Version} CAS 语义内，
     * 经查询类间接读会把「读」与「写」的事务语义切到两个类，故本类直读。
     */
    private final SubTaskMapper subTaskMapper;
    private final SubTaskNotificationService notificationService;
    private final AgentOutboxService agentOutboxService;
    private final HeartbeatService heartbeatService;
    private final ConcurrencyQuotaService concurrencyQuotaService;
    private final AgentDispatchProperties agentDispatchProperties;
    /** 执行租约看门狗配置（TTL / 开关）；进入 IN_PROGRESS 时写租约。 */
    private final WatchdogProperties watchdogProperties;
    private final TaskTimelineService taskTimelineService;
    /** 懒解析打破循环：AgentServiceImpl 依赖 SubTaskService（阶段五级联清理收口）。 */
    private final ObjectProvider<AgentService> agentServiceProvider;
    /** 懒解析打破循环：AttachmentServiceImpl 依赖 SubTaskService（register 归属校验）。 */
    private final ObjectProvider<AttachmentService> attachmentServiceProvider;
    /** 事件记录器（REWORK_STARTED 埋点；事件 write-only，失败仅告警不阻断返工链）。 */
    private final AgentEventRecorder agentEventRecorder;
    private final ImplicitScoreCalculator implicitScoreCalculator;
    private final RewardService rewardService;
    private final ReviewPort reviewPort;
    private final ApplicationEventPublisher applicationEventPublisher;
    /** G-006：外部执行 attempt 收口（懒解析，审计旁路，不得参与状态机构造依赖图）。 */
    private final ObjectProvider<AgentExecutionRecordService> agentExecutionRecordServiceProvider;
    /** Task-Team 成员表实时派生（G-031）：归属落库与入队同事务，失败即整体回滚。 */
    private final TaskAgentMemberService taskAgentMemberService;
    /** 交付状态轴：子任务进入 REVIEW 时推进任务交付状态（best-effort）。 */
    private final DeliveryStateService deliveryStateService;

    // ══════════════════════════════════════════════════════════════
    //  状态迁移唯一入口
    // ══════════════════════════════════════════════════════════════

    @Transactional(rollbackFor = Exception.class)
    public void changeStatus(Long subTaskId, SubTaskStatus newStatus, Long agentId) {
        changeStatus(subTaskId, newStatus, agentId, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public void changeStatus(Long subTaskId, SubTaskStatus newStatus, Long agentId, Map<String, Object> contextPatch) {
        // 默认来源 = 平台派发/分配；改派与外部认领在本类内部显式传更精确的来源
        changeStatus(subTaskId, newStatus, agentId, contextPatch, TaskMemberJoinSource.ASSIGNED);
    }

    /**
     * 状态迁移 + 成员表实时派生（G-031）。
     *
     * <p><b>为什么成员登记挂在状态机而不是各派发入口</b>：{@code assigned_agent_id} 的全部写入
     * 已经收敛到本类（RM9-b 切分线），在这里登记只需一处，且天然覆盖 claim / assignNext /
     * reassign / 死信重派等所有平台自动派发路径，不会随新增入口再漏。登记与归属同事务：
     * 成员行写不进去就整体回滚，不会出现「已派发但不算成员」的半态。</p>
     */
    private void changeStatus(Long subTaskId, SubTaskStatus newStatus, Long agentId,
                              Map<String, Object> contextPatch, TaskMemberJoinSource joinSource) {
        // 回源读：状态流转会整行回写 context，若拿到本会话缓存的旧快照，
        // 会静默清掉其它事务刚写入的 gitDispatch / lastExecution / reviewHistory。
        subTaskMapper.flushSessionCache();
        SubTask subTask = subTaskMapper.selectById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }

        SubTaskStatus oldStatus = subTask.getStatus();
        // 变更前执行者快照——换人/回收时需告知旧执行者任务已转移
        Long oldAgentId = subTask.getAssignedAgentId();
        SubTaskStateMachine.validate(oldStatus, newStatus);

        if (contextPatch != null && !contextPatch.isEmpty()) {
            Map<String, Object> ctx = new HashMap<>(subTask.getContext() != null ? subTask.getContext() : Map.of());
            ctx.putAll(contextPatch);
            subTask.setContext(ctx);
        }

        subTask.setStatus(newStatus);
        if (newStatus == SubTaskStatus.PENDING && agentId == null) {
            subTask.setAssignedAgentId(null);
        } else if (agentId != null) {
            subTask.setAssignedAgentId(agentId);
        }

        // 进入 IN_PROGRESS 时写执行租约（owner + lease_until = now + TTL），
        // 由 WatchdogLeaseRenewTask 周期续期、LeaseReconcilerTask 过期回收；
        // 开关关闭时不再写入，完全回归存量行为。
        if (newStatus == SubTaskStatus.IN_PROGRESS && watchdogProperties.isEnabled()) {
            subTask.setOwner(HostNameUtils.getHostName());
            subTask.setLeaseUntil(OffsetDateTime.now().plusSeconds(watchdogProperties.getTtlSeconds()));
        }

        // ⚠️ 事件序契约（不得调整）：落库 → outbox → 收件箱 → 交接通知 → 领域事件 → 心跳
        boolean updated = subTaskMapper.updateById(subTask) > 0;
        if (!updated) {
            throw new BizException("并发修改，请重试");
        }

        if (newStatus == SubTaskStatus.REVIEW && subTask.getTaskId() != null) {
            try {
                deliveryStateService.moveIfRequired(subTask.getTaskId(), DeliveryState.REVIEWING,
                        "sub_task_review");
            } catch (Exception e) {
                log.warn("推进交付状态失败（不阻断子任务状态流转）: taskId={}, subTaskId={}, err={}",
                        subTask.getTaskId(), subTaskId, e.getMessage());
            }
        }

        // 成员表实时派生：归属一落库就入队（upsert 按 task+agent 去重，重复派发零副作用）
        registerMember(subTask.getTaskId(), agentId, joinSource);

        // G-006：子任务离开「执行中」时收口外部执行 attempt（审计面，AFTER_COMMIT 执行、失败仅告警）。
        // 位置在落库成功后、事件序之前——收口属旁路审计，不参与 outbox/inbox/交接通知的事件序契约。
        closeExternalAttemptOnExit(subTaskId, newStatus);

        agentOutboxService.createEvent(toSnapshot(subTask), newStatus);

        // 投递收件箱通知
        notificationService.sendInboxNotification(subTask, newStatus, oldStatus);
        // 执行者变更（换人/回收）时告知旧执行者，防止误以为任务仍在名下继续干活
        notificationService.notifyAgentHandover(subTask, oldAgentId);
        notificationService.publishAssignmentEvent(subTask, newStatus);
        if (subTask.getAssignedAgentId() != null
                && (newStatus == SubTaskStatus.IN_PROGRESS || newStatus == SubTaskStatus.REVIEW)) {
            heartbeatService.active(subTask.getAssignedAgentId());
        }

        // DONE 是「交付完成」的唯一状态事实：派生完成态传播、死信人工验收都会经本方法直接落
        // DONE，而它们不会经过 complete()。统一在这里发布完成事件，下游解锁与 Task 收尾才有
        // 单一触发点（AFTER_COMMIT 监听，与 complete 同口径）。
        if (newStatus == SubTaskStatus.DONE) {
            applicationEventPublisher.publishEvent(new SubTaskCompletedEvent(subTaskId, subTask.getTaskId()));
        }

        log.info("子任务状态变更: subTaskId={}, from={}, to={}, agentId={}",
                subTaskId, oldStatus, newStatus, agentId);
    }

    /**
     * Task-Team 成员表实时入队（G-031）。
     *
     * <p>{@code agentId == null} 表示本次迁移没有换人（如 start/submit/block），无需登记；
     * 归一到权威源（{@code sub_task.assigned_agent_id}）的动作本身已在上方落库。
     * 显式异常上抛见 {@link #changeStatus(Long, SubTaskStatus, Long, Map, TaskMemberJoinSource)}。</p>
     */
    private void registerMember(Long taskId, Long agentId, TaskMemberJoinSource joinSource) {
        if (taskId == null || agentId == null || joinSource == null) {
            return;
        }
        taskAgentMemberService.register(taskId, agentId, joinSource);
    }

    /**
     * G-006：状态退出 → 外部执行 attempt 终态映射（纯函数，单测直接覆盖）。
     *
     * <p><b>为什么由状态机兜底而不是只在提交入口收口</b>：外部 attempt 的「非正常结束」
     * 有至少四条互不相通的路径——2 小时无更新转 BLOCKED、租约过期收回 PENDING、
     * 人工取消、死信。逐条埋点会漏；统一挂在「状态已离开执行中」这个唯一写入口，
     * 才能保证不漏行。</p>
     *
     * <p><b>为什么 PAUSED 不收口</b>：暂停是「可原地续跑」的中间态，attempt 语义上仍然开着；
     * 续跑（resume → IN_PROGRESS）不应被当成一次新的执行尝试。</p>
     *
     * @return 终态；{@code null} = 该状态不需要收口
     */
    static ExecutionStatus externalExitStatus(SubTaskStatus newStatus) {
        if (newStatus == null) {
            return null;
        }
        return switch (newStatus) {
            // 提交核验 / 直接完成：执行侧确实交付了
            case REVIEW, DONE -> ExecutionStatus.SUCCESS;
            // 超时转阻塞 / 租约收回：执行者没交付也没上报 ⇒ attempt 超时
            case BLOCKED, PENDING -> ExecutionStatus.TIMEOUT;
            // 人工取消 / 死信：执行被终止，不是时间问题
            case CANCELLED, DEAD_LETTER -> ExecutionStatus.FAILED;
            // IN_PROGRESS（开工/续跑）、PAUSED（可续）以及其余中间态不收口
            default -> null;
        };
    }

    /** 收口原因码（写进 {@code agent_execution_record.error_msg}，便于按原因聚合排查）。 */
    private static String externalExitReason(SubTaskStatus newStatus) {
        return switch (newStatus) {
            case BLOCKED -> "blocked_before_submit";
            case PENDING -> "reclaimed_lease_expired";
            case CANCELLED -> "cancelled";
            case DEAD_LETTER -> "dead_letter";
            default -> "external_exit";
        };
    }

    /**
     * G-006：外部执行 attempt 收口（AFTER_COMMIT + best-effort）。
     *
     * <p><b>为什么 AFTER_COMMIT</b>：收口写在状态迁移事务内，若这条审计 UPDATE 失败，
     * PostgreSQL 会 aborted 整个事务——状态迁移本身被一条观测写拖回滚，代价远大于收益。
     * 提交后再写，状态才是唯一事实源，审计失败只丢一行。</p>
     */
    private void closeExternalAttemptOnExit(Long subTaskId, SubTaskStatus newStatus) {
        ExecutionStatus terminal = externalExitStatus(newStatus);
        if (terminal == null) {
            return;
        }
        final String reason = externalExitReason(newStatus);
        Runnable close = () -> {
            try {
                AgentExecutionRecordService service = agentExecutionRecordServiceProvider.getIfAvailable();
                if (service == null) {
                    return;
                }
                int closed = service.closeExternalAttempt(subTaskId, terminal, reason, null);
                if (closed > 0) {
                    log.debug("外部执行 attempt 随状态退出收口: subTaskId={}, to={}, terminal={}",
                            subTaskId, newStatus, terminal);
                }
            } catch (Exception e) {
                log.warn("外部执行 attempt 收口失败（审计 write-only，不影响状态流转）: subTaskId={}, to={}, err={}",
                        subTaskId, newStatus, e.getMessage());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    close.run();
                }
            });
        } else {
            close.run();
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void claim(Long subTaskId, Long agentId) {
        changeStatus(subTaskId, SubTaskStatus.ASSIGNED, agentId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void start(Long subTaskId) {
        changeStatus(subTaskId, SubTaskStatus.IN_PROGRESS, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public void submit(Long subTaskId) {
        changeStatus(subTaskId, SubTaskStatus.REVIEW, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public void pause(Long subTaskId) {
        changeStatus(subTaskId, SubTaskStatus.PAUSED, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public void resume(Long subTaskId) {
        changeStatus(subTaskId, SubTaskStatus.IN_PROGRESS, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public void cancel(Long subTaskId) {
        SubTask subTask = subTaskMapper.selectById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        if (subTask.getStatus() == SubTaskStatus.DONE || subTask.getStatus() == SubTaskStatus.CANCELLED) {
            throw new BizException("已完成或已取消的子任务不能再次取消");
        }
        changeStatus(subTaskId, SubTaskStatus.CANCELLED, null);
    }

    /**
     * 原子认领（PENDING → ASSIGNED 的单语句 SQL 级状态迁移）。
     *
     * <p><b>为何在本类（RM9-b 微调④）</b>：它是<b>状态写入</b>（{@code SET status='ASSIGNED'}
     * 且带 {@code status='PENDING'} 前置条件），按 §4.3.2 验收口径 (ii)「所有状态写入仍须经状态机类」归位本类。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean claimAtomic(Long subTaskId, Long agentId) {
        if (subTaskMapper.claimAtomic(subTaskId, agentId) <= 0) {
            return false;
        }
        // 外部 Agent 认领成功即入队（MCP claimSubTask 的唯一写入路径）
        SubTask claimed = subTaskMapper.selectById(subTaskId);
        registerMember(claimed != null ? claimed.getTaskId() : null, agentId,
                TaskMemberJoinSource.CLAIMED);
        return true;
    }

    /**
     * 租约过期回收的<b>状态写入</b>半段（IN_PROGRESS → PENDING + 清执行者/租约）。
     *
     * <p><b>为何在本类（RM9-b 微调④）</b>：回收含一次状态写入，若留在 {@code SubTaskLeaseService}
     * 会稀释「状态迁移唯一入口」（§4.3.2 验收口径 ii）。故「校验 + 置状态 + 清 owner/lease + 落库」在本类，
     * 租约类只保留「挑候选 + 回收副作用编排（timeline / session 中断点）」。</p>
     *
     * @param subTask 已加载的过期租约实体（复用调用方实例，保持「先捕获 oldOwner/taskId 再改写」时序）
     * @return true = 回收写入成功；false = 与 Watchdog 续期并发竞争失败（version 已变更），调用方跳过即可
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean reclaimToPending(SubTask subTask) {
        // 租约回收显式走状态机校验：IN_PROGRESS → PENDING（A2.5 补充的回收转换）
        SubTaskStateMachine.validate(subTask.getStatus(), SubTaskStatus.PENDING);
        subTask.setStatus(SubTaskStatus.PENDING);
        subTask.setAssignedAgentId(null);
        subTask.setOwner(null);
        subTask.setLeaseUntil(null);
        boolean updated = subTaskMapper.updateById(subTask) > 0;
        if (updated) {
            // G-006：租约过期回收 = 外部执行被平台收回，attempt 不得停在 RUNNING
            closeExternalAttemptOnExit(subTask.getId(), SubTaskStatus.PENDING);
        }
        return updated;
    }

    @Transactional(rollbackFor = Exception.class)
    public void assignNext(Long agentId, Long subTaskId) {
        SubTask subTask = subTaskMapper.selectById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        if (subTask.getStatus() != SubTaskStatus.PENDING) {
            throw new BizException("只有 PENDING 状态的子任务才能分配，当前状态: " + subTask.getStatus());
        }
        // E2：并发额度原子防线——FOR UPDATE 锁 agent 行，串行化同一 Agent 的并发派发；
        // 锁内重新统计在飞数判定额度（选人通过 ≠ 落库安全，杜绝并发超发窗口）。
        // 满额抛 AgentUnavailableException：不计入熔断统计，由 ResilientDispatcher
        // 走 fallback 换人；并发窗口下 fallback 内仍满额则异常冒泡，任务保持 PENDING 由定时兜底重试。
        AgentService agentService = agentServiceProvider.getIfAvailable();
        if (agentService == null) {
            throw new BizException("Agent 服务不可用");
        }
        agentService.lockByIdForUpdate(agentId);
        if (agentDispatchProperties.isEnforceMaxConcurrent()
                && !concurrencyQuotaService.canAccept(agentId)) {
            throw new AgentUnavailableException(
                    "Agent 并发额度已满: agentId=" + agentId + ", subTaskId=" + subTaskId, agentId);
        }
        changeStatus(subTaskId, SubTaskStatus.ASSIGNED, agentId);
    }

    @Transactional(rollbackFor = Exception.class)
    public SubTask resetToPendingForDispatch(Long subTaskId, Set<SubTaskStatus> allowedStatuses) {
        SubTask subTask = subTaskMapper.selectById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        if (!allowedStatuses.contains(subTask.getStatus())) {
            throw new BizException("子任务状态不允许重新调度: subTaskId=" + subTaskId + ", status=" + subTask.getStatus());
        }

        subTask.setStatus(SubTaskStatus.PENDING);
        subTask.setAssignedAgentId(null);
        boolean updated = subTaskMapper.updateById(subTask) > 0;
        if (!updated) {
            throw new BizException("并发修改，请重试");
        }
        return subTaskMapper.selectById(subTaskId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void reassign(Long subTaskId, Long newAgentId) {
        resetToPendingForDispatch(subTaskId, Set.of(SubTaskStatus.BLOCKED));
        changeStatus(subTaskId, SubTaskStatus.ASSIGNED, newAgentId, null, TaskMemberJoinSource.REASSIGNED);
    }

    @Transactional(rollbackFor = Exception.class)
    public void block(Long subTaskId) {
        block(subTaskId, null, null);
    }

    /**
     * 标记阻塞（通用入口）。
     *
     * <p><b>不在这里推导 {@code blockedSource}</b>：本方法有多个来源——人工经 API 标记
     * （{@code SubTaskController}）、超时任务（{@code SubTaskTimeoutTask}）、执行者自报
     * （{@code ExecutionResultHandler} / {@code internal_report_blocked}）。它们全都可能
     * 传 {@code reporterAgentId=null}，故「{@code null} ⇒ 派发前置阻塞」是错的推导：
     * 会把人工与超时阻塞误标成 precheck，进而被自动重派巡检永久跳过（真机实证：
     * 1 个夹具被标 precheck 后自动重派恒跳过）。</p>
     *
     * <p>因此本方法只按<b>有执行者</b>这一件事写 {@code executor}；调用方若确实在判派发前置，
     * 必须走 {@link #block(Long, String, Long, String)} 显式声明。</p>
     */
    @Transactional(rollbackFor = Exception.class)
    public void block(Long subTaskId, String reason, Long reporterAgentId) {
        block(subTaskId, reason, reporterAgentId, null);
    }

    /**
     * 标记阻塞（显式声明来源）。
     *
     * @param blockedSource 阻塞来源：{@link ManualInterventionReasons#BLOCKED_SOURCE_PRECHECK}
     *                      表示「平台派发前判定的阻塞」（配置/声明不改就永不会成功）⇒ 自动重派巡检跳过；
     *                      传 {@code null} 表示不声明（历史语义：不写该键，{@code isPrecheckBlocked}
     *                      按非 precheck 处理，与 `GT-5` 之前的行为一致）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void block(Long subTaskId, String reason, Long reporterAgentId, String blockedSource) {
        SubTask subTask = subTaskMapper.selectById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        // PENDING 也允许：`GT-5` 的派发前置校验发生在派发之前，此时子任务还没 ASSIGNED。
        // 不加这一档的话，「配置没配好」只能抛异常留在 PENDING，孤儿巡检会反复重试。
        if (subTask.getStatus() != SubTaskStatus.IN_PROGRESS
                && subTask.getStatus() != SubTaskStatus.ASSIGNED
                && subTask.getStatus() != SubTaskStatus.REWORK
                && subTask.getStatus() != SubTaskStatus.PENDING) {
            throw new BizException("只能对 PENDING/ASSIGNED/IN_PROGRESS/REWORK 状态的子任务标记 BLOCKED");
        }

        Map<String, Object> patch = new HashMap<>();
        if (reason != null && !reason.isBlank()) {
            patch.put("blockedReason", reason);
        }
        if (reporterAgentId != null) {
            patch.put("blockedByAgentId", reporterAgentId);
        }
        // ★阻塞来源（`GT-5`）：`SubTaskBlockedAutoRedispatchTask` 据此决定要不要自动重派。
        // 「执行方报的阻塞」可能靠换人 / 重试缓解，值得自动拉起来；
        // 「平台派发前判的阻塞」（git 开关没开、卷没配）重派一万次也是同一条错，
        // 只会烧预算刷日志，必须等人工改配置。
        // 显式入参优先；否则只有「有执行者」能确定是 executor；两者都不成立则不写
        //（不写 ⇒ 读侧按非 precheck 处理 ⇒ 与 GT-5 之前完全一致，人工/超时阻塞仍可自动重派）。
        String effectiveSource = blockedSource != null
                ? blockedSource
                : (reporterAgentId != null ? ManualInterventionReasons.BLOCKED_SOURCE_EXECUTOR : null);
        if (effectiveSource != null) {
            patch.put(ManualInterventionReasons.KEY_BLOCKED_SOURCE, effectiveSource);
        }
        patch.put("blockedAt", OffsetDateTime.now().toString());

        changeStatus(subTaskId, SubTaskStatus.BLOCKED, null, patch);

        SubTask updated = subTaskMapper.selectById(subTaskId);
        if (updated != null) {
            // ★事件语义必须与实际触发方一致（真机实证缺陷）：平台派发前置阻塞此前被记成
            // 「EXECUTOR + source=agent_report」，而 agent_id 为空——角色说执行者、身份说没有，
            // 前端时间线上就是一条看不出是谁报的阻塞。precheck 属系统判定，记 SYSTEM。
            boolean precheck = ManualInterventionReasons.BLOCKED_SOURCE_PRECHECK.equals(effectiveSource);
            taskTimelineService.recordEvent(
                    updated.getTaskId(),
                    updated.getId(),
                    TimelineEventCode.SUB_TASK_REPORT_BLOCKED.code(),
                    precheck ? AgentRole.SYSTEM : AgentRole.EXECUTOR,
                    reporterAgentId,
                    Map.of(
                            "reason", reason != null ? reason : "",
                            "source", precheck ? "platform_precheck" : "agent_report"));
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void complete(Long subTaskId) {
        SubTask subTask = subTaskMapper.selectById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }

        // 幂等性: 已是 DONE 状态直接返回，避免前端/重试重复调用报 DONE→DONE 错误
        if (subTask.getStatus() == SubTaskStatus.DONE) {
            log.info("complete() 幂等跳过: subTaskId={} 已是 DONE", subTaskId);
            return;
        }

        SubTaskStateMachine.validate(subTask.getStatus(), SubTaskStatus.DONE);
        subTask.setStatus(SubTaskStatus.DONE);
        subTask.setCompleteTime(OffsetDateTime.now());

        // 隐式评分集成
        if (subTask.getAssignedAgentId() != null) {
            try {
                // §6.146：审查评分事实经 ReviewPort 收口，不直捅 review 域
                List<ReviewFact> reviews = reviewPort.listReviewFactsBySubTaskId(subTaskId);
                int blockCount = 0; // 可扩展: 从 activity_log 统计
                int timeoutCount = subTask.getTimeoutCount() != null ? subTask.getTimeoutCount() : 0;

                ScoreResult scoreResult = implicitScoreCalculator.calculate(subTask, reviews, blockCount, timeoutCount);

                // 写回评分结果
                Map<String, Object> factors = new HashMap<>();
                factors.put("timeScore", scoreResult.getFactors().getTimeScore());
                factors.put("qualityScore", scoreResult.getFactors().getQualityScore());
                factors.put("coopScore", scoreResult.getFactors().getCoopScore());
                factors.put("stabilityScore", scoreResult.getFactors().getStabilityScore());
                factors.put("efficiencyScore", scoreResult.getFactors().getEfficiencyScore());
                subTask.setScoreFactors(factors);
                subTask.setCompositeScore(scoreResult.getCompositeScore());
                subTask.setScoreGrade(scoreResult.getGrade());

                // 隐式积分奖惩
                if (scoreResult.getRewardDelta() != null && scoreResult.getRewardDelta() != 0) {
                    rewardService.addReward(
                            subTask.getAssignedAgentId(),
                            "隐式评分(" + scoreResult.getGrade() + "级)",
                            scoreResult.getRewardDelta(),
                            subTaskId);
                }

                log.info("隐式评分完成: subTaskId={}, grade={}, composite={}, delta={}",
                        subTaskId, scoreResult.getGrade(), scoreResult.getCompositeScore(),
                        scoreResult.getRewardDelta());
            } catch (Exception e) {
                log.error("隐式评分计算失败: subTaskId={}", subTaskId, e);
                // 评分失败不阻塞 DONE 状态转换
            }
        }

        subTaskMapper.updateById(subTask);
        agentOutboxService.createEvent(toSnapshot(subTask), SubTaskStatus.DONE);
        // 审查通过补发收件箱通知（携带最新一轮 review 评分/评语），
        // 外部 Agent 轮询 pullTasks 即可感知交付结果反馈
        notificationService.sendApprovedInboxNotification(subTask);

        // 闭环收尾：事务提交后异步解锁下游依赖节点 + 尝试 Task 自动收尾
        // （AFTER_COMMIT 监听在 SubTaskCompletionListener，避免与分发服务形成循环依赖）
        applicationEventPublisher.publishEvent(new SubTaskCompletedEvent(subTaskId, subTask.getTaskId()));
        log.info("子任务审查通过: subTaskId={}", subTaskId);
    }

    // ══════════════════════════════════════════════════════════════
    //  返工（驳回）链
    // ══════════════════════════════════════════════════════════════

    @Transactional(rollbackFor = Exception.class)
    public boolean rework(Long subTaskId, Long reworkAgentId) {
        // 默认触发原因 = 审核驳回（自动核验 deny 走这条）：这版实现整体被否 ⇒ 起点 FRESH。
        // ★人工经 API 直接调用的那条路径**不能**用这个默认值——它不知道人想「接着改」还是
        //   「从基线重来」。故 SubTaskController 走下面的三参重载并显式传起点。
        return rework(subTaskId, reworkAgentId, StartTrigger.REVIEW_REJECTED, null);
    }

    /**
     * 返工（带触发原因与显式起点）。
     *
     * <p><b>为什么必须把「触发原因」作为入参而不是在方法内部推断</b>：起点策略
     * （{@link StartPointPolicy}）的输入是原因，不是「rework 被调了」这个事实。
     * 自动核验驳回（活儿干完但不合格）与租约超时（活儿没干完）都可能走到本方法，
     * 两者应当拉到**不同基线**；在内部推断就只能靠「有没有 review 记录」之类的间接证据，
     * 判错时<b>不报错</b>——只表现为「返工了但毛病还在」。</p>
     *
     * @param trigger  触发原因（决定起点映射）
     * @param explicit 人裁定时的显式起点；机器触发传 {@code null}
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean rework(Long subTaskId, Long reworkAgentId, StartTrigger trigger, StartFrom explicit) {
        SubTask subTask = subTaskMapper.selectById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        SubTaskStateMachine.validate(subTask.getStatus(), SubTaskStatus.REWORK);
        // LOG-20260904-007：自动驳回返工 = 新一轮执行尝试，
        // 计入共享预算 attempt_total（与调度重分配同源，判定语义统一收敛于
        // RetryPolicy.exceedsMax）；预算耗尽不再打回重执行，直接 DEAD_LETTER 待人工，
        // 杜绝「返工 3 次 × 重派 5 次 = 8 次实际执行」的叠加放大（坑点 3 单一权威）。
        if (!consumeReworkBudget(subTask)) {
            return false;
        }
        // 变更前执行者快照（自动驳回一般保持原执行者，防御性兼容换人）
        Long oldAgentId = subTask.getAssignedAgentId();
        subTask.setStatus(SubTaskStatus.REWORK);
        subTask.setReworkCount(subTask.getReworkCount() != null ? subTask.getReworkCount() + 1 : 1);
        if (reworkAgentId != null) {
            subTask.setAssignedAgentId(reworkAgentId);
        }
        // ★GT-11 / GT-4 剩余动作③：把「本次起点」写进 sub_task.context.startFrom。
        // 不写这一行的后果不是「少个字段」，而是**必然死锁**：下一次派发 attempt>=2 时
        // GitDispatchPreparer 读不到该键 ⇒ START_POINT_UNDECIDED ⇒ 被 isPrecheckFailure
        // 判为配置类阻塞（BLOCKED + blockedSource=precheck）⇒ 自动重派巡检永久跳过。
        // record() 返回新 map（不就地改）：空 context 可能是 Map.of() 这类不可变实例。
        Map<String, Object> withStart = StartFromRecorder.record(subTask.getContext(), trigger, explicit);
        if (withStart != null) {
            subTask.setContext(withStart);
        }
        subTaskMapper.updateById(subTask);
        // 返工换人同样实时入队（null = 原执行者继续，无需新增成员行）
        registerMember(subTask.getTaskId(), reworkAgentId, TaskMemberJoinSource.REASSIGNED);
        // 执行者变更（换人/回收）时告知旧执行者
        notificationService.notifyAgentHandover(subTask, oldAgentId);
        // 驳回统一补发收件箱通知（自动核验 rejectAndRework 与人工 reworkById 共用本入口），
        // 摘要携带最近一轮 review 结果（评分/评语/问题），外部 Agent 轮询 pullTasks 即可感知返工原因
        notificationService.sendReworkInboxNotification(subTask);
        agentOutboxService.createEvent(toSnapshot(subTask), SubTaskStatus.REWORK);
        // REWORK_STARTED（Run 级事件 turn=0/step=0；reworkCount 已递增）
        recordReworkStartedSafely(subTask, reworkAgentId, false);
        // §6.104 打回失效：旧提交附件全部置 INACTIVE，返工必须重新上传最新版
        // （与核验/装载/打包的 listActive 可信视角闭环，旧证据不再进入下次核验）
        invalidateAttachmentsOnRework(subTaskId);
        log.info("子任务驳回返工: subTaskId={}, reworkCount={}", subTaskId, subTask.getReworkCount());
        return true;
    }

    @Transactional(rollbackFor = Exception.class)
    public void reworkFresh(Long subTaskId, Long reworkAgentId) {
        // 默认起点 = FRESH：方法名本身就是「从基线重来」的语义（人工驳回改派后重新做一版）。
        // ★需要「接着改」的人工返工应走 rework(..., MANUAL_REWORK, CONTINUE)，
        //   而不是改这里——两档语义互斥，混用会让「返工」变成随机行为。
        reworkFresh(subTaskId, reworkAgentId, StartFrom.FRESH);
    }

    /**
     * 人工驳回重置（带显式起点）。
     *
     * @param startFrom 本次起点（{@code FRESH} = 从任务基线重来；{@code CONTINUE} = 在上一版上接着改）
     */
    @Transactional(rollbackFor = Exception.class)
    public void reworkFresh(Long subTaskId, Long reworkAgentId, StartFrom startFrom) {
        SubTask subTask = subTaskMapper.selectById(subTaskId);
        if (subTask == null) {
            throw new BizException("子任务不存在: " + subTaskId);
        }
        SubTaskStateMachine.validate(subTask.getStatus(), SubTaskStatus.REWORK);
        // 变更前执行者快照——人工驳回改派时需告知旧执行者任务已转移
        Long oldAgentId = subTask.getAssignedAgentId();
        subTask.setStatus(SubTaskStatus.REWORK);
        // `G-054`：清零 rework_count 是**预算语义**（与下方 resetAttemptTotal 对称），必须保留；
        // 但轮次不能随之倒退，所以先把「清零前的当前轮」抬进 round_base——
        // 清零当刻 currentRound() 恰好前进一位，而非退回 1。
        // 两句必须成对出现（判据 13）：只改一个会让 round_base/rework_count 的换算当场脱节。
        subTask.setRoundBase(SubTaskRound.baseAfterReset(subTask.getRoundBase(), subTask.getReworkCount()));
        subTask.setReworkCount(0);
        // 语义闭环（LOG-20260904-007）：人工驳回 = 用户拍板开启新一轮，
        // 与死信重派（redispatchDeadLetter）对称重置共享预算 attempt_total ——
        // 否则改派后的重执行仍消耗旧预算，一次自动驳回即再入死信，违背人工裁定意图
        subTaskMapper.resetAttemptTotal(subTaskId, OffsetDateTime.now());
        if (reworkAgentId != null) {
            // 人工驳回改派语义 = 选执行者；与改派候选接口/死信重派同口径，防御 API 直调绕过
            AgentService agentService = agentServiceProvider.getIfAvailable();
            AgentProfileSnapshot target = agentService != null ? agentService.getProfileById(reworkAgentId) : null;
            if (target == null) {
                throw new BizException("改派目标 Agent 不存在: " + reworkAgentId);
            }
            if (target.role() != AgentRole.EXECUTOR) {
                throw new BizException("驳回改派只支持执行者（EXECUTOR）Agent，实际角色: " + target.role());
            }
            subTask.setAssignedAgentId(reworkAgentId);
        }
        // 人工已拍板：清除人工介入标记，避免前端面板残留、PENDING 兜底巡检继续跳过
        Map<String, Object> ctx = new HashMap<>(subTask.getContext() != null ? subTask.getContext() : Map.of());
        if (ctx.remove("manualIntervention") != null) {
            subTask.setContext(ctx);
        }
        // ★GT-11：人工驳回必须显式声明起点（StartPointPolicy 对 MANUAL_REWORK 无默认值）。
        // 这里的人已经通过「用哪个方法 / 传什么参数」表达了意图，本行只负责把它落到
        // sub_task.context.startFrom——不落则下一次派发 attempt>=2 时判 START_POINT_UNDECIDED
        // ⇒ BLOCKED(precheck) ⇒ 自动重派永久跳过（死锁）。
        // ★依赖 record() 返回副本：上一行的 ctx 可能刚被 setContext 过，也可能仍是原对象；
        //   用返回值统一收口，避免「改的是 A、落库的是 B」。
        Map<String, Object> withStart =
                StartFromRecorder.record(subTask.getContext(), StartTrigger.MANUAL_REWORK, startFrom);
        if (withStart != null) {
            subTask.setContext(withStart);
        }
        subTaskMapper.updateById(subTask);
        // 人工驳回改派同样实时入队（null = 原执行者继续，无需新增成员行）
        registerMember(subTask.getTaskId(), reworkAgentId, TaskMemberJoinSource.REASSIGNED);
        // 执行者变更（换人/回收）时告知旧执行者
        notificationService.notifyAgentHandover(subTask, oldAgentId);
        // 人工驳回同样补发收件箱通知（携带 review 摘要，无历史时回退默认文案）
        notificationService.sendReworkInboxNotification(subTask);
        agentOutboxService.createEvent(toSnapshot(subTask), SubTaskStatus.REWORK);
        // REWORK_STARTED（Run 级事件 turn=0/step=0；reworkFresh 已重置 reworkCount）
        recordReworkStartedSafely(subTask, reworkAgentId, true);
        // 注意：Map.of 不接受 null 值，reworkAgentId 可能为 null（不换派原执行者重做），必须用 HashMap
        Map<String, Object> extra = new HashMap<>();
        extra.put("reworkCountReset", "true");
        extra.put("reworkAgentId", reworkAgentId);
        taskTimelineService.recordEvent(subTask.getTaskId(), subTaskId,
                TimelineEventCode.SUB_TASK_MANUAL_REWORK_RESET.code(), AgentRole.SYSTEM, reworkAgentId, extra);
        // §6.104 打回失效：人工驳回同步让旧 ACTIVE 附件失效，新执行者重新产出后须 uploadArtifact 重建 ACTIVE
        invalidateAttachmentsOnRework(subTaskId);
        log.info("人工驳回重置返工计数: subTaskId={}, reworkCount=0, reworkAgentId={}", subTaskId, reworkAgentId);
    }

    /**
     * 返工共享预算消费（LOG-20260904-007）。
     *
     * <p>预算充足：原子累加 {@code attempt_total}（与调度重分配 {@code incrementAttemptTotal} 同款 SQL），
     * 返回 true；预算耗尽（{@code attempt_total >= max-reassign-attempts}，判定语义
     * {@link RetryPolicy#exceedsMax}）：REVIEW → DEAD_LETTER + timeline + 人工介入标记，返回 false。
     * 与 {@code SubTaskDispatchServiceImpl.checkReassignCircuitBreaker} 共用同一预算与判定语义
     * （坑点 3「单一权威」）。</p>
     *
     * @param subTask 已加载的子任务实体（attemptTotal 取自实体，避免二次查询）
     * @return true = 预算充足已累加；false = 预算耗尽已转 DEAD_LETTER
     */
    private boolean consumeReworkBudget(SubTask subTask) {
        int maxAttempts = agentDispatchProperties.getMaxReassignAttempts();
        if (maxAttempts <= 0) {
            // 熔断禁用（逃生口，与调度维度同口径，不推荐生产使用）
            return true;
        }
        int currentCount = subTask.getAttemptTotal() != null ? subTask.getAttemptTotal() : 0;
        if (RetryPolicy.exceedsMax(currentCount, maxAttempts)) {
            log.warn("返工预算熔断触发: subTaskId={}, attemptTotal={}, maxReassignAttempts={}, 子任务转入 DEAD_LETTER 待人工兜底",
                    subTask.getId(), currentCount, maxAttempts);
            try {
                changeStatus(subTask.getId(), SubTaskStatus.DEAD_LETTER, null,
                        Map.of("dead_letter_reason", "rework_budget_exceeded",
                                "attempt_total", String.valueOf(currentCount),
                                "max_reassign_attempts", String.valueOf(maxAttempts)));
                taskTimelineService.recordEvent(subTask.getTaskId(), subTask.getId(),
                        TimelineEventCode.SUB_TASK_DEAD_LETTER.code(), AgentRole.SYSTEM, null,
                        Map.of("reason", "rework_budget_exceeded",
                                "attempt_total", currentCount,
                                "max_reassign_attempts", maxAttempts));
                // §6.52 人工介入标记：与核验返工熔断（rework_limit）对称，前端据此展示人工兜底面板
                markManualIntervention(subTask.getId(), "rework_budget",
                        Map.of("attemptTotal", currentCount, "maxReassignAttempts", maxAttempts));
            } catch (Exception e) {
                log.error("返工预算熔断-转死信失败: subTaskId={}", subTask.getId(), e);
            }
            return false;
        }
        // 原子累加共享重试预算（与调度重分配同款 SQL：COALESCE(attempt_total,0)+1）
        subTaskMapper.incrementAttemptTotal(subTask.getId(), OffsetDateTime.now());
        return true;
    }

    /**
     * REWORK_STARTED 事件记录（Run 级 turn=0/step=0，事件 write-only，失败仅告警）。
     * {@code rework} / {@code reworkFresh} 共用（{@code reworkCountReset} 区分重置语义）。
     */
    private void recordReworkStartedSafely(SubTask subTask, Long reworkAgentId, boolean reworkCountReset) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("reworkCount", subTask.getReworkCount());
            payload.put("reworkAgentId", reworkAgentId);
            payload.put("reworkCountReset", reworkCountReset);
            agentEventRecorder.record(
                    AgentEventContextResolver.resolveRunId(subTask.getTaskId()),
                    subTask.getTaskId(), subTask.getId(), 0, 0,
                    AgentEventType.REWORK_STARTED, subTask.getAssignedAgentId(), payload);
        } catch (Exception e) {
            log.warn("Agent 事件记录失败（事件 write-only，降级不阻断主链路）: type={}, subTaskId={}, err={}",
                    AgentEventType.REWORK_STARTED, subTask.getId(), e.getMessage());
        }
    }

    /**
     * 打回失效：将该子任务全部 ACTIVE 附件批量置 INACTIVE，
     * 与 {@code AttachmentServiceImpl.register} 的同名去活互补。
     *
     * <p>通过 {@code ObjectProvider<AttachmentService>} 懒解析打破与 AttachmentServiceImpl
     * 的构造器循环（后者依赖 {@code SubTaskService} 的 register 归属校验）；解析失败/异常一律 warn
     * 不阻断返工主链路（与 {@code sendReworkInboxNotification} 的 best-effort 哲学一致），
     * 旧证据残留可在下次核验或人工打捞时识别（状态为 INACTIVE）。</p>
     */
    private void invalidateAttachmentsOnRework(Long subTaskId) {
        try {
            AttachmentService attachmentService = attachmentServiceProvider.getIfAvailable();
            if (attachmentService == null) {
                log.warn("附件服务不可用，跳过打回失效: subTaskId={}", subTaskId);
                return;
            }
            attachmentService.invalidateBySubTask(subTaskId);
        } catch (Exception e) {
            log.warn("附件打回失效失败（不阻断返工主链路）: subTaskId={}, err={}",
                    subTaskId, e.getMessage());
        }
    }

    // ══════════════════════════════════════════════════════════════
    //  人工介入标记（context 域状态标记，与状态机同属 sub_task 行状态面）
    // ══════════════════════════════════════════════════════════════

    /**
     * 人工介入标记：在子任务 context 写入 {@code manualIntervention} 标记并落 timeline。
     *
     * <p>best-effort 降级写（CODE_STYLE §7.1 单语句原子写豁免口径）：{@code selectById + updateById}
     * 对单实体的单次原子更新，无跨实体一致性诉求，故不加 {@code @Transactional}；
     * 整段 try-catch 降级——失败仅告警、不影响主链路。若后续追加第二条写操作，必须补事务注解。</p>
     *
     * <p><b>为何在本类（RM9-b 微调④）</b>：它与 {@code consumeReworkBudget}（本类）成对使用，
     * 且语义是「sub_task 行的人工介入状态标记」；留门面会迫使本类反向依赖门面成环。</p>
     */
    @Override
    public void markManualIntervention(Long subTaskId, String reason, Map<String, Object> extra) {
        try {
            SubTask fresh = subTaskMapper.selectById(subTaskId);
            if (fresh == null) {
                return;
            }
            Map<String, Object> ctx = new HashMap<>(fresh.getContext() != null ? fresh.getContext() : Map.of());
            Map<String, Object> mark = new HashMap<>();
            mark.put("reason", reason);
            mark.put("ts", OffsetDateTime.now().toString());
            if (extra != null) {
                mark.putAll(extra);
            }
            ctx.put("manualIntervention", mark);
            fresh.setContext(ctx);
            subTaskMapper.updateById(fresh);
            // 可观测：人工介入标记落 timeline（OPS 泳道），时序图可见「等待人工处置」节点；
            // 不能复用 Map.of——mark 可能含 null 值（extra 传入时）
            taskTimelineService.recordEvent(fresh.getTaskId(), subTaskId,
                    TimelineEventCode.SUB_TASK_MANUAL_INTERVENTION_REQUIRED.code(), AgentRole.SYSTEM, null,
                    new HashMap<>(mark));
            log.info("人工介入标记已写入: subTaskId={}, reason={}", subTaskId, reason);
        } catch (Exception e) {
            log.warn("人工介入标记写入失败（不影响主链路）: subTaskId={}, err={}", subTaskId, e.getMessage());
        }
    }

    /**
     * 清除人工介入标记（与 {@link #markManualIntervention} 对称）。
     *
     * <p>best-effort 降级写（CODE_STYLE §7.1 单语句原子写豁免口径）：{@code selectById + updateById}
     * 对单实体的单次原子更新，无跨实体一致性诉求，故不加 {@code @Transactional}；
     * 整段 try-catch 降级——失败仅告警、不影响主链路。无标记时静默返回（幂等，避免无谓写）。</p>
     */
    @Override
    public void clearManualIntervention(Long subTaskId) {
        try {
            SubTask fresh = subTaskMapper.selectById(subTaskId);
            if (fresh == null) {
                return;
            }
            Map<String, Object> ctx = fresh.getContext();
            if (ctx == null || !ctx.containsKey("manualIntervention")) {
                return;
            }
            Map<String, Object> copy = new HashMap<>(ctx);
            copy.remove("manualIntervention");
            fresh.setContext(copy);
            subTaskMapper.updateById(fresh);
            log.info("人工介入标记已清除: subTaskId={}", subTaskId);
        } catch (Exception e) {
            log.warn("人工介入标记清除失败（不影响主链路）: subTaskId={}, err={}", subTaskId, e.getMessage());
        }
    }

    /**
     * 子任务实体 → agent 域只读快照（映射逻辑统一收敛到 {@link SubTaskSnapshotProjection}，
     * 与只读查询端口 {@code SubTaskQueryPortAdapter} 共用一份口径，避免漂移）。
     *
     * <p><b>为什么要由提供方映射</b>：{@code AgentOutboxService} 属 agent 域，其
     * {@code createEvent} 若以 {@code task.entity.SubTask} 为形参，会造成
     * agent → task 的 §6 反向依赖。改由提供方（task）把实体映射为消费方（agent）定义的
     * {@link SubTaskSnapshot} 后传入，依赖方向变为 {@code task → agent}，<b>顺向合法</b>。</p>
     */
    private SubTaskSnapshot toSnapshot(SubTask subTask) {
        return SubTaskSnapshotProjection.toSnapshot(subTask);
    }
}
