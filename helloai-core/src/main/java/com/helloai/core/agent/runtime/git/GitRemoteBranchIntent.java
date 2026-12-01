package com.helloai.core.agent.runtime.git;

import java.util.Map;

/**
 * 「远端任务分支待建 / 已就绪」的记账契约（`GT-7`）——<b>键名与读取判据只在本类表达一次</b>。
 *
 * <h2>为什么要两个键，而不是「有分支就是就绪」</h2>
 * <p>判「远端有没有那条分支」最直觉的写法是 {@code ls-remote}，但那是<b>网络动作</b>，而本判据的
 * 消费方之一是派发前置（同步链路）。于是改用两个<b>本进程写下的记账值</b>：</p>
 * <ul>
 *   <li>{@link #KEY_INTENT}——「这条任务需要远端任务分支，请异步去建」的<b>意图</b>，
 *       由 {@code confirmPlan} 落库、由 job 消费。值是 ISO 时间戳字符串。</li>
 *   <li>{@link #KEY_READY}——「已经建好了，指向这个 sha」的<b>事实</b>，由 job 在成功之后落库。
 *       值是 sha 字符串。</li>
 * </ul>
 * <p>两者分开的理由：<b>意图存在不代表已完成</b>。合成一个键（比如「有意图就算就绪」）会让派发
 * 前置在 job 还没跑完时就放行外部 agent——它按载荷里的分支名 clone 会发现远端没有，然后<b>自建</b>
 * 一条落在别的起点的分支。这正是 `GT-7` 要消灭的分叉形态，而且派发与执行都会「成功」。</p>
 *
 * <h2>为什么值用「字符串」而不是嵌套对象</h2>
 * <p><b>清理要靠 {@code ->>} 的语义</b>：扫待办任务的 SQL 用 {@code context->>'key'} 判非空，
 * 而 {@code '{"key": null}'::jsonb->>'key'} 得 SQL {@code NULL}、{@code '{"key": {}}'::jsonb->>'key'}
 * 得字符串 {@code "{}"}（非空！）。也就是说，<b>嵌套对象形式无法「置空即清除」</b>——
 * 得再写一个 {@code jsonb_typeof} 判据才能表达「已消费」。标量字符串让「写入 = 有意图、
 * 置 null/空串 = 已消费」这条语义不依赖额外判据。</p>
 *
 * <h2>为什么放在 {@code runtime.git} 而不是 {@code task} 域</h2>
 * <p>它描述的是 git 动作的状态，与 {@link RepoDeclaration} / {@link GitDispatchPayload} 同族；
 * 但<b>本类不写库</b>——{@code task.context} 属 {@code task} 域，写入由 task 域调用方负责
 * （与 {@code GitDispatchPreparer} 的「算在 agent 域、写回在 task 域」同一条切分）。</p>
 */
public final class GitRemoteBranchIntent {

    /** 待建意图（ISO 时间戳字符串）。job 扫这个键找待办；置 null ⇒ 已消费。 */
    public static final String KEY_INTENT = "gitRemoteBranchIntent";

    /** 已就绪事实（分支当前指向的 sha）。派发前置靠它判断能否放行外部 agent。 */
    public static final String KEY_READY = "gitRemoteBranchSha";

    /**
     * 建分支连续失败次数（整数）。
     *
     * <p><b>为什么要有这个计数</b>：`GT-7` 要求「建分支失败不得空等」，而要区分
     * 「job 还没轮到（瞬态）」与「远端不可达 / 凭证无效 / 基线不存在（配置类，重试无意义）」，
     * 唯一可用的信号就是「试了几次都同一个结果」。只看最后一次失败会把瞬态也判成永久失败，
     * 于是外部 agent 任务被永久阻塞，而真正该做的是等下一轮。</p>
     */
    public static final String KEY_FAILURES = "gitRemoteBranchFailures";

    /**
     * 最近一次建分支失败的结构化归因（{@code {kind, message, at}}）。
     *
     * <p>给排障人直接看「该改 token / 改地址 / 查网络」，不必翻日志；由
     * {@code GitRemoteBranchPreparer} 写入，成功建分支时**不清除**（保留最近一次失败，
     * 便于事后复盘「当时为什么卡过」）。</p>
     */
    public static final String KEY_LAST_ERROR = "gitRemoteBranchLastError";

    /**
     * 连续失败多少次算「配置类不可自愈」。
     *
     * <p>取值理由：job 周期 30s，3 次 ≈ 90s。这个窗口足够覆盖「远端短暂抖动」与
     * 「job 刚起还没跑完第一轮」，又不会让一条声明错基线的任务卡住几分钟才被发现。</p>
     */
    public static final int CONFIG_FAILURE_THRESHOLD = 3;

    private GitRemoteBranchIntent() {
    }

    /** 该任务是否还有未消费的待建意图。 */
    public static boolean isPending(Map<String, Object> taskContext) {
        return text(taskContext, KEY_INTENT) != null;
    }

    /** 该任务的远端分支是否已就绪，返回其 sha（未就绪 ⇒ {@code null}）。 */
    public static String readySha(Map<String, Object> taskContext) {
        return text(taskContext, KEY_READY);
    }

    /** 连续失败次数（缺键 / 非数字 ⇒ 0，<b>不按「已失败」处理</b>）。 */
    public static int failures(Map<String, Object> taskContext) {
        Object raw = taskContext == null ? null : taskContext.get(KEY_FAILURES);
        if (raw instanceof Number number) {
            return Math.max(0, number.intValue());
        }
        if (raw instanceof CharSequence chars) {
            try {
                return Math.max(0, Integer.parseInt(chars.toString().trim()));
            } catch (NumberFormatException e) {
                // 脏值按 0 处理：把它当「已失败」会让一条本来好的任务被永久判失败
                return 0;
            }
        }
        return 0;
    }

    /** 是否已达「配置类不可自愈」阈值（派发前置据此决定阻塞而不是缓一轮）。 */
    public static boolean exhausted(Map<String, Object> taskContext) {
        return failures(taskContext) >= CONFIG_FAILURE_THRESHOLD;
    }

    /**
     * 标量转字符串：<b>只接受字符串标量与数字</b>，其余（对象 / 数组 / 布尔）视为未声明。
     *
     * <p>不做 {@code String.valueOf} 兜底：{@code Map.of(...).toString()} 会得到 {@code "{a=1}"}
     * 这种「看起来像 sha 的串」，而错误会推迟到 git 层才暴露。</p>
     */
    private static String text(Map<String, Object> context, String key) {
        if (context == null) {
            return null;
        }
        Object value = context.get(key);
        if (value == null) {
            return null;
        }
        String s;
        if (value instanceof CharSequence chars) {
            s = chars.toString().trim();
        } else if (value instanceof Number number) {
            s = number.toString();
        } else {
            return null;
        }
        return s.isEmpty() ? null : s;
    }
}