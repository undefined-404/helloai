package com.helloai.core.task.service;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.DeliveryState;
import com.helloai.common.constant.TaskContextKeys;
import com.helloai.common.constant.TimelineEventCode;
import com.helloai.core.agent.runtime.git.RepoDeclaration;
import com.helloai.core.shared.event.TaskDeliveryReadyForHumanEvent;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.mapper.TaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 任务交付状态唯一写入服务（`GT-15` / `B4-1`）。
 *
 * <p><b>正式顺序（`B-1` 选 A，2026-12-15 裁定）</b>：{@code PREPARING → EXECUTING →
 * INTEGRATING → VERIFYING → REVIEWING → READY_FOR_HUMAN → HUMAN_ACCEPTED}。候选集成在
 * 审核开始前完成合并与验收，审核通过后只做四值闸门 → 快进任务分支 → 发布。</p>
 *
 * <p><b>与排队正交</b>：排队仍由 {@code task.status = QUEUED} 表达，本状态轴不重复表达排队；
 * {@code DeliveryState.NOT_REQUIRED} 只表示「建档时 context 无 repoUrl（文档 / 无仓库类）」，
 * 存量迁移后该值也可能是占位，不代表历史任务一定无需交付。</p>
 *
 * <p><b>合法迁移</b>：新序单向推进 + 任意非吸收态 → {@code DELIVERY_BLOCKED} +
 * {@code READY_FOR_HUMAN → HUMAN_ACCEPTED}；{@code HUMAN_ACCEPTED} 与 B4-1 中的
 * {@code DELIVERY_BLOCKED} 为吸收态（{@code DELIVERY_BLOCKED → EXECUTING} 非法）。
 * 已删除 {@code EXECUTING → REVIEWING}（新流程 REVIEWING 在候选验收收口、审核开始前写）。
 * 多子任务场景下保留 {@code READY_FOR_HUMAN} 的三条回环边（{@code → REVIEWING / INTEGRATING /
 * VERIFYING}）；另保留两条旧序兼容边（{@code REVIEWING → INTEGRATING} 与
 * {@code VERIFYING → READY_FOR_HUMAN}），仅用于上线前已进入旧序的在途任务走完。</p>
 *
 * <p><b>写入纪律</b>：所有状态迁移走 {@link #moveTo(Long, DeliveryState, String)}：从库读取现状
 * 校验矩阵、幂等（已是目标态不改 {@code update_time}）、定点 SQL 只改
 * {@code delivery_state}/{@code update_time}，不使用整实体 {@code updateById}；写后不回写
 * 调用方内存实体（同请求需要新值时重查）。时间线事件固定
 * {@code TASK_DELIVERY_STATE_CHANGED}，payload 固定 {@code {from,to,reason}}。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeliveryStateService {

    /** 交付证据包在 {@code task.context} 下的键（`GT-15` / `B4-1`）。 */
    public static final String KEY_DELIVERY_EVIDENCE = TaskContextKeys.GIT_DELIVERY;

    private static final Map<DeliveryState, Set<DeliveryState>> ALLOWED = buildAllowed();

    private final TaskMapper taskMapper;
    private final TaskTimelineService taskTimelineService;
    private final ApplicationEventPublisher eventPublisher;

    private static Map<DeliveryState, Set<DeliveryState>> buildAllowed() {
        Map<DeliveryState, Set<DeliveryState>> map = new EnumMap<>(DeliveryState.class);
        map.put(DeliveryState.NOT_REQUIRED, EnumSet.of(DeliveryState.PREPARING));
        map.put(DeliveryState.PREPARING, EnumSet.of(DeliveryState.EXECUTING));
        map.put(DeliveryState.EXECUTING, EnumSet.of(DeliveryState.INTEGRATING));
        map.put(DeliveryState.INTEGRATING, EnumSet.of(DeliveryState.VERIFYING));
        map.put(DeliveryState.VERIFYING, EnumSet.of(DeliveryState.REVIEWING,
                // 兼容边：旧序（先审后合）在途任务验收后直达 READY_FOR_HUMAN；不得扩大为常规路径
                DeliveryState.READY_FOR_HUMAN));
        map.put(DeliveryState.REVIEWING, EnumSet.of(
                DeliveryState.READY_FOR_HUMAN,
                // 兼容边：旧序（先审后合）在途任务 REVIEWING 后进入 INTEGRATING；不得扩大为常规路径
                DeliveryState.INTEGRATING));
        map.put(DeliveryState.READY_FOR_HUMAN, EnumSet.of(
                DeliveryState.HUMAN_ACCEPTED,
                // 多子任务：下一个子任务开始新的一轮集成/验收/审核
                DeliveryState.REVIEWING,
                DeliveryState.INTEGRATING,
                DeliveryState.VERIFYING));
        map.put(DeliveryState.HUMAN_ACCEPTED, EnumSet.noneOf(DeliveryState.class));
        map.put(DeliveryState.DELIVERY_BLOCKED, EnumSet.noneOf(DeliveryState.class));
        // 任意非吸收态 → DELIVERY_BLOCKED
        for (DeliveryState state : DeliveryState.values()) {
            if (state != DeliveryState.HUMAN_ACCEPTED && state != DeliveryState.DELIVERY_BLOCKED) {
                map.get(state).add(DeliveryState.DELIVERY_BLOCKED);
            }
        }
        return map;
    }

    /**
     * 是否是需要跟踪交付状态的任务：以任务上下文是否声明 {@code repoUrl} 为准，
     * 兼容存量迁移后仍为占位 {@code NOT_REQUIRED} 但有仓库的任务。
     */
    public static boolean isDeliveryRequired(Task task) {
        if (task == null) {
            return false;
        }
        Map<String, Object> context = task.getContext();
        if (context != null) {
            Object repoUrl = context.get(RepoDeclaration.KEY_REPO_URL);
            if (repoUrl instanceof String text && !text.isBlank()) {
                return true;
            }
        }
        return task.getDeliveryState() != null && task.getDeliveryState() != DeliveryState.NOT_REQUIRED;
    }

    /**
     * 仅在任务需要交付时推进状态；文档 / 无仓库任务静默跳过。
     *
     * @return true = 实际写入了一次迁移；false = 无需交付或已是目标态
     */
    public boolean moveIfRequired(Long taskId, DeliveryState target, String reason) {
        if (taskId == null || target == null) {
            return false;
        }
        Task task = taskMapper.selectById(taskId);
        if (!isDeliveryRequired(task)) {
            return false;
        }
        return moveLoaded(task, target, reason);
    }

    /**
     * 交付状态唯一迁移入口：合法性校验 → 幂等判定 → 定点写库 → 写时间线。
     *
     * @param taskId 任务 ID
     * @param target 目标状态
     * @param reason 迁移原因（写入时间线 payload；可为空）
     * @return true = 实际写入；false = 已是目标态（幂等，不改 {@code update_time}）
     * @throws BizException 任务不存在 / 当前状态为空 / 非法迁移 / 写库未命中
     */
    public boolean moveTo(Long taskId, DeliveryState target, String reason) {
        if (taskId == null || target == null) {
            throw new BizException(400, "交付状态迁移参数不完整: taskId=" + taskId + ", target=" + target);
        }
        Task task = taskMapper.selectById(taskId);
        if (task == null) {
            throw new BizException(400, "任务不存在: " + taskId);
        }
        return moveLoaded(task, target, reason);
    }

    /**
     * 受控恢复：只有任务已经验证「最新一次发布成功晚于阻断事件」时才允许把历史
     * {@code DELIVERY_BLOCKED} 送回 {@code READY_FOR_HUMAN}。这是吸收态唯一受控出口，
     * 不加入通用 ALLOWED 矩阵；调用方必须先完成归属、子任务终态与最新发布校验。
     */
    public boolean recoverBlockedToReadyForHuman(Long taskId, String reason) {
        if (taskId == null) {
            throw new BizException(400, "交付恢复参数不完整: taskId=" + taskId);
        }
        Task task = taskMapper.selectById(taskId);
        if (task == null) {
            throw new BizException(400, "任务不存在: " + taskId);
        }
        if (task.getDeliveryState() != DeliveryState.DELIVERY_BLOCKED) {
            throw new BizException(400, "仅 DELIVERY_BLOCKED 可执行受控恢复，当前=" + task.getDeliveryState());
        }
        if (!isDeliveryRequired(task)) {
            throw new BizException(400, "任务无需 Git 交付，不能执行交付恢复: " + taskId);
        }
        int rows = taskMapper.updateDeliveryState(taskId, DeliveryState.READY_FOR_HUMAN);
        if (rows <= 0) {
            throw new BizException(400, "交付恢复写入未命中: taskId=" + taskId);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("from", DeliveryState.DELIVERY_BLOCKED.name());
        payload.put("to", DeliveryState.READY_FOR_HUMAN.name());
        payload.put("reason", isBlank(reason) ? "RERUN_LATEST_PUBLISHED" : reason);
        taskTimelineService.recordEvent(taskId, null, TimelineEventCode.TASK_DELIVERY_STATE_CHANGED.code(),
                AgentRole.SYSTEM, null, payload);
        eventPublisher.publishEvent(new TaskDeliveryReadyForHumanEvent(taskId));
        log.info("受控恢复交付状态: taskId={}, DELIVERY_BLOCKED -> READY_FOR_HUMAN, reason={}",
                taskId, payload.get("reason"));
        return true;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private boolean moveLoaded(Task task, DeliveryState target, String reason) {
        DeliveryState from = task.getDeliveryState();
        if (from == null) {
            throw new BizException(400, "任务交付状态为空，无法迁移: taskId=" + task.getId());
        }
        if (from == target) {
            return false;
        }
        if (!ALLOWED.getOrDefault(from, Set.of()).contains(target)) {
            throw new BizException(400, "非法交付状态迁移: " + from + " -> " + target
                    + " (taskId=" + task.getId() + ")");
        }
        int rows = taskMapper.updateDeliveryState(task.getId(), target);
        if (rows <= 0) {
            throw new BizException(400, "交付状态写入未命中（任务可能已删除）: taskId=" + task.getId());
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("from", from.name());
        payload.put("to", target.name());
        payload.put("reason", reason);
        taskTimelineService.recordEvent(task.getId(), null,
                TimelineEventCode.TASK_DELIVERY_STATE_CHANGED.code(), AgentRole.SYSTEM, null, payload);
        log.info("任务交付状态迁移: taskId={}, {} -> {}, reason={}", task.getId(), from, target, reason);
        if (target == DeliveryState.READY_FOR_HUMAN && eventPublisher != null) {
            // 交付待签收：通知收尾判据重算（全部子任务已终态 ⇒ 交出执行资源；未终态 ⇒ 忽略）
            eventPublisher.publishEvent(new TaskDeliveryReadyForHumanEvent(task.getId()));
        }
        return true;
    }
}
