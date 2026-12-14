package com.helloai.core.agent.port;

import com.helloai.common.constant.TaskStatus;

/**
 * 任务生命周期只读查询端口 —— 消费方 {@code agent} 定义、提供方 {@code task} 实现（§7.2 情形①）。
 *
 * <h2>为什么需要它（`GT-2` 宿主目录回收）</h2>
 * <p>回收一个工作区目录前必须回答「这个任务还在跑吗」。答案在 {@code task} 域，而目录归
 * 沙箱平台（{@code agent} 域）所有。直接依赖 {@code TaskService} 构不成反向依赖
 * （{@code task(2) > agent(4)}，{@code task→agent} 是顺向），但会让 {@code agent} 域
 * import task 实体 —— 那是 {@code A3} 「前向跨域实体泄漏」，组 3c 会把它记成待清偿项。</p>
 *
 * <p><b>归属判据</b>：消费方 {@code agent} <b>低于</b>提供方 {@code task} ⇒ 端口落消费方
 * {@code agent.port}，实现落 task 侧（{@code TaskStatePortAdapter}），实现侧
 * {@code task → agent} 顺向合法。与 {@link SubTaskQueryPort} / {@link TaskRunningSpecPort} 同一条。</p>
 *
 * <h2>★为什么只暴露「状态」，不暴露 update_time 之外的任何东西</h2>
 * <p>回收的保留期起点取<b>目录的最后访问时间</b>（`GT-2` 已定：`repo/HEAD` 的 mtime），
 * 不取任务行的 {@code update_time}——两者不同步：任务行可能因为「加了个备注」而刷新，
 * 而目录里其实已经两周没人碰。取任务时间会把「刚被人回看过一次的任务」当成新鲜的，
 * 于是目录一直留着。故本端口<b>不</b>提供时间字段，让调用方无从误用。</p>
 *
 * <h2>为什么返回 record 而不是 {@code boolean}</h2>
 * <p>「任务不存在」与「任务存在但非终态」是两件不同的事：前者说明这是个无主目录（任务行已被
 * 物理删除），仍要按失败保留期回收；后者说明它还在跑，一个字节都不能动。合成
 * {@code isTerminal(id)} 会把无主目录判成「非终态 ⇒ 永不动」，于是这些目录永久占盘，
 * 而这正是回收要治的问题。</p>
 */
public interface TaskStatePort {

    /**
     * 读取任务的生命周期状态快照。
     *
     * @param taskId 任务 ID（{@code null} ⇒ {@link TaskStateSnapshot#absent()}）
     * @return 快照；任务行不存在时 {@link TaskStateSnapshot#exists()} 为 {@code false}
     */
    TaskStateSnapshot findState(Long taskId);

    /**
     * 该共享工作区是否仍被<b>非终态</b>任务引用（`GT-14` 回收前置）。
     *
     * <p>目录是任务间共享的：只要还有一个任务没跑完，它随时可能再写这份仓库，删目录会让
     * 那个任务的下一次沙箱命令面对空 {@code /workspace}。终态任务（含软删）不算引用。</p>
     *
     * @param workspaceId workspace ID（{@code null} ⇒ {@code false}）
     * @return 存在非终态任务引用为 true
     */
    boolean hasActiveTaskInWorkspace(Long workspaceId);

    /**
     * 任务状态快照（只读投影，零 task 实体泄漏）。
     *
     * @param exists          任务行是否存在（物理删除后为 {@code false}）
     * @param status          当前状态；{@code exists == false} 时为 {@code null}
     * @param publishedRemote 最近一次 git 发布是否成功（{@code task.context.gitPublished.ok}）；
     *                        <b>只在 {@code DONE} 上参与第 ① 层回收</b>——{@code CANCELLED} 的现场
     *                        仍按失败档长留。非 git 任务恒 {@code false}
     */
    record TaskStateSnapshot(boolean exists, TaskStatus status, boolean publishedRemote) {

        /** 兼容构造：未携带发布事实（多数消费方只关心状态）。 */
        public TaskStateSnapshot(boolean exists, TaskStatus status) {
            this(exists, status, false);
        }

        /** 任务行不存在（无主）。 */
        public static TaskStateSnapshot absent() {
            return new TaskStateSnapshot(false, null, false);
        }

        /**
         * 是否已进入终态（{@code DONE} / {@code CANCELLED}）。
         *
         * <p><b>为什么不复用状态机</b>：这里问的是「还能不能产出新东西」，不是「状态迁移是否合法」。
         * 终态集合在本项目就是这两个值（{@code TaskStatus} 里 {@code DONE}/{@code CANCELLED} 无出边），
         * 但让它跟着枚举走更稳——新增终态时这里会立刻漏判，而那会表现为「任务结束了、目录却不回收」。</p>
         */
        public boolean terminal() {
            return status == TaskStatus.DONE || status == TaskStatus.CANCELLED;
        }

        /**
         * 是否「按成功归档」（保留期取短的那一档）。
         *
         * <p>{@code DONE} 才算成功；{@code CANCELLED} 与无主都按失败档长留——放弃的任务现场同样是
         * 要人回看的东西（可能正是「为什么放弃」的证据）。</p>
         */
        public boolean success() {
            return status == TaskStatus.DONE;
        }
    }
}