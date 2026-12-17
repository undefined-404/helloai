package com.helloai.core.agent.port;

import java.util.List;
import java.util.Map;

/**
 * 任务级 git 记账端口 —— agent 侧（消费方）定义的窄契约（`GT-6` / `GT-7`）。
 *
 * <h2>为什么需要它</h2>
 * <p>git 链路有两处在 agent 域里读写 {@code task.context}：审计工具读
 * {@code gitAuditBase}（`GT-6`），异步建分支 job 读写 {@code gitRemoteBranchIntent} /
 * {@code gitRemoteBranchSha}（`GT-7`）。直接依赖 {@code TaskService} 构成
 * CODE_STYLE §6 <b>反向依赖</b>（{@code planner > review > task > agent}，agent 低于 task），
 * 架构守卫组 1 会红。</p>
 *
 * <h2>归属判据（CODE_STYLE §7.2）</h2>
 * <p>消费方 {@code agent} <b>低于</b>提供方 {@code task} ⇒ 端口落<b>消费方</b>
 * {@code agent.port}，实现落提供方 task 侧（{@code GitTaskContextPortAdapter}），
 * 实现侧 {@code task → agent} 属<b>顺向合法</b>。与 {@link TaskTimelinePort} /
 * {@link SubTaskQueryPort} 同一口径。</p>
 *
 * <h2>为什么 git 的两个键值合并成一个端口，而不是各来一个</h2>
 * <p>它们读写的是<b>同一个对象的同一段结构</b>（{@code task.context}），且生命周期相连
 * （审计基线由工作区前进写、由审计工具读；分支意图由 confirmPlan 写、由 job 读写）。
 * 拆成两个端口会让 task 侧出现两个几乎相同的适配器，而它们只是转调同一对
 * {@code getView} / {@code updateContext}。<b>合并的判据是「同一个事实源」，不是「同一个功能名」</b>。</p>
 *
 * <h2>为什么不给写方法收整个 {@code context} map</h2>
 * <p>调用方只会写自己那几个键。收整个 map 等于让 agent 域能改 {@code task.context} 的
 * 任意键（含需求摘要、附件清单、门禁 findings），那不是端口该给的权限。</p>
 */
public interface GitTaskContextPort {

    /**
     * 读 {@code task.context} 里指定键的字符串值。
     *
     * @param taskId 任务 ID
     * @param key    上下文键
     * @return 去空白后非空的字符串值；任务不存在 / 键不存在 / 值不是非空字符串 ⇒ {@code null}
     */
    String findContextText(Long taskId, String key);

    /**
     * 读整段 {@code task.context}（<b>仅供需要多键联合判断的调用方</b>）。
     *
     * <p><b>为什么还留着这个宽接口</b>：`GT-7` 的 job 一次要判三件事
     * （意图 / 就绪值 / 失败计数）并且要在同一个快照上做判断——分三次读会在两次读之间
     * 被另一个 job 改成中间态。<b>宽接口在这里是正确性要求，不是便利</b>。审计工具那条
     * 路径仍应当用 {@link #findContextText}（只读一个键）。</p>
     *
     * @param taskId 任务 ID
     * @return 上下文副本；任务不存在 ⇒ {@code null}
     */
    Map<String, Object> findContext(Long taskId);

    /**
     * 按键合并写 {@code task.context}（只覆盖传入的键）。
     *
     * <p>「合并」而不是「整段覆盖」是提供方的契约：先取最新行再逐键写入，避免调用方拿旧快照
     * 覆盖掉两次写入之间第三方改动的键。</p>
     *
     * @param taskId 任务 ID
     * @param patch  要写入的键值（{@code null} 值语义由提供方决定）
     */
    void patchContext(Long taskId, Map<String, Object> patch);

    /**
     * 同 {@link #patchContext}，但以 {@code REQUIRES_NEW} 独立事务提交——<b>审计写点专用</b>。
     *
     * <p>审计数据不与业务共命运：核验抛 {@code BizException} 时，同事务的写入会一并回滚，
     * 而基线是排障线索（同 {@code TaskService#updateContextInNewTx} 的注释）。</p>
     *
     * @param taskId 任务 ID
     * @param patch  要写入的键值
     */
    void patchContextInNewTx(Long taskId, Map<String, Object> patch);

    /**
     * 列出「有远端分支待办意图、但尚未建成」的任务（`GT-7` 异步 job 的候选源）。
     *
     * <p><b>为什么查询要过端口而不是让 job 自己查库</b>：SQL 里那两处判空（{@code ->>} 而非
     * {@code ->}）是判据本身，属 task 域的数据形态知识；让 agent 侧拼一遍必然分叉。</p>
     *
     * @param limit 返回上限
     * @return 任务 ID 列表（按更新时间升序，绝不返回 null）
     */
    List<Long> listTasksPendingRemoteBranch(int limit);

    /**
     * 列出「已收尾、但执行者分支清理仍待办/可重试」的任务 ID（任务终态兜底清扫的候选源）。
     *
     * @param limit 返回上限
     * @return 任务 ID 列表（按更新时间升序，绝不返回 null）
     */
    List<Long> listTasksPendingExecutorBranchCleanup(int limit);
}
