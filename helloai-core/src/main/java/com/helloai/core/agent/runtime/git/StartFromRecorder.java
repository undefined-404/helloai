package com.helloai.core.agent.runtime.git;

import com.helloai.common.constant.SubTaskContextKeys;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把「本次为什么又要跑一次」写成 {@code sub_task.context.startFrom}（`GT-11` / `GT-4` 剩余动作③）。
 *
 * <p><b>这个类解决的是什么</b>：{@link StartPointPolicy} 早就定义了触发原因 → 起点的映射表，
 * 但它<b>全仓零调用方</b>（判据 39 第二种形态：能力位写好了、没人调用）。后果不是「功能少一块」，
 * 而是一条<b>必然发生的死锁</b>：{@code GitDispatchPreparer} 在 {@code attempt >= 2} 时读不到
 * {@code sub_task.context.startFrom} ⇒ {@code START_POINT_UNDECIDED} ⇒ 派发侧把它当
 * <b>precheck 类阻塞</b>（{@code isPrecheckFailure}）置 {@code BLOCKED} + {@code blockedSource=precheck}
 * ⇒ 自动重派巡检<b>永久跳过</b>该子任务。于是<b>任何 git 任务只要返工一次，就再也派不出去</b>，
 * 且状态是「等人工」，而人工点「返工」也不会解除——因为返工入口正是那个不写声明的入口。</p>
 *
 * <p><b>为什么收口成一个类而不在各入口各写一行 {@code ctx.put("startFrom", ...)}</b>：
 * 写入方有五处（自动驳回 / 人工驳回 / 死信重派 / 租约超时 / 掉线回收），映射一旦分散，
 * 「哪些路径会从失败的基线上继续」就再也答不出来——而这正是 {@link StartTrigger} 注释里
 * 点名要避免的事。映射表仍只有 {@link StartPointPolicy} 一份，本类只负责
 * <b>「按原因问它要一个起点，再写进 context 的指定键」</b>这两件属于「落地」而非「决策」的事。</p>
 *
 * <p><b>为什么人工触发（{@code MANUAL_REWORK} / {@code MANUAL_REDISPATCH}）没有默认值</b>：
 * 「返工」这个动作本身不能说明上次那版代码还能不能用——人可能是嫌写得烂（该 {@code fresh}），
 * 也可能只是让继续补完（该 {@code continue}）。由平台猜<b>不会报错</b>，只会静默产生一批
 * 「看起来在返工、其实在错误基线上接着改」的任务。故这两档必须由调用方传 {@code explicit}。</p>
 *
 * <p><b>诚实边界（本批未做）</b>：内部 LLM 执行者（非 git 任务，或 git 任务但
 * {@code GitDispatchPreparer} 判 {@code NOT_GIT_TASK}）也会走这些返工入口，对本类而言写一个
 * 用不到的键是无害的（{@code sub_task.context} 是自由 JSONB）；但<b>它不构成对非 git 任务的
 * 任何约束</b>——非 git 任务根本没有 {@code attempt} 概念，也不会读本键。</p>
 */
public final class StartFromRecorder {

    private static final Logger log = LoggerFactory.getLogger(StartFromRecorder.class);

    private StartFromRecorder() {
    }

    /**
     * 按触发原因推导起点，返回**写入了该键的新 context**（原 map 不被修改）。
     *
     * <p><b>为什么返回副本而不是就地改</b>：{@code sub_task.context} 的来源不一定是可变的
     * ——{@code SubTaskStateMachineServiceImpl#reworkFresh} 里就有
     * {@code new HashMap<>(subTask.getContext() != null ? subTask.getContext() : Map.of())} 这类写法，
     * 而 JSONB 反序列化在空值时会给出 {@code Map.of()} / {@code Collections.emptyMap()}
     * 这类**不可变**实例。若这里执行 {@code context.put(...)} 就会抛
     * {@link UnsupportedOperationException}——发生在返工主链路里，症状是「点了返工报 500」，
     * 而根因只是「空 context 恰好是不可变的」。一次防御性拷贝换掉这类环境耦合。</p>
     *
     * @param context  子任务 context（可为 {@code null}，视为空）
     * @param trigger  触发原因，不可为空
     * @param explicit 人裁定时的显式起点；机器触发传 {@code null}
     * @return 新 map（含 {@code startFrom}）；**{@code null} 表示本次未写入**（原因见 {@code log.warn}）
     */
    public static Map<String, Object> record(Map<String, Object> context, StartTrigger trigger, StartFrom explicit) {
        StartFrom resolved;
        try {
            resolved = StartPointPolicy.resolve(trigger, explicit);
        } catch (StartPointPolicy.StartPointUnresolvedException e) {
            // 人裁定却没给显式起点：这是**调用方的用法错误**，但本方法跑在返工主链路上
            // （已经改完状态、发完通知），此处抛异常会把一次成功的返工变成半途失败。
            // 故选择「不写 + 响亮告警」，把错误暴露到下次派发的 BLOCKED 原因里，
            // 那里本来就有一条可读文案告诉人该补哪个键。
            log.warn("起点无法解析，本次不写入声明（下次派发会判 START_POINT_UNDECIDED）: trigger={}, explicit={}, reason={}",
                    trigger, explicit, e.getMessage());
            return null;
        }
        Map<String, Object> copy = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
        // 幂等覆盖写：同一个键只有一个值，「本次起点」按定义只有一次
        copy.put(SubTaskContextKeys.START_FROM, text(resolved));
        return copy;
    }

    /** 枚举 → 落库原文（小写，与 {@code RepoDeclaration} 的两个字面量逐字一致）。 */
    private static String text(StartFrom startFrom) {
        return startFrom == StartFrom.CONTINUE
                ? RepoDeclaration.START_FROM_CONTINUE
                : RepoDeclaration.START_FROM_FRESH;
    }
}