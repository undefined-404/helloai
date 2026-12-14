package com.helloai.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 宿主工作区目录回收配置（`GT-2`）——对应前缀 {@code helloai.workspace.retention}。
 *
 * <h2>★为什么默认「不启用 + 只观察」两道闸</h2>
 * <p>{@link #enabled} 默认 {@code false}（对齐「新能力默认关闭」），{@link #dryRun} 默认 {@code true}。
 * 两道闸不是冗余：容器<b>可重建</b>（spec 在库里），删错一个容器只是重开一个；而工作区目录
 * <b>不可重建</b>——仓库、未上传的交付物只有这一份，删错即不可逆。故「功能开了」与
 * 「允许真删」必须是两个独立决定，首次上线先 {@code dry-run} 观察一轮清单再关闸。</p>
 *
 * <h2>★保留期按任务状态分开，不共用一档</h2>
 * <p>成功任务的目录是「已完成搬运的副本」，24h 足够人工回看；失败/放弃/死信的现场是
 * <b>唯一要人回看的东西</b>（错在哪、产物长什么样），168h 才够一个工作周。合成一档要么
 * 把失败现场删得太早，要么把成功目录留得太久。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "helloai.workspace.retention")
public class WorkspaceRetentionProperties {

    /**
     * 是否启用宿主目录回收（默认 {@code false}）。
     *
     * <p>关闭时扫描任务整体空转：<b>不枚举目录、不查库、不删任何东西</b>——避免「关着还在扫」
     * 这种既耗资源又让人误以为在生效的状态。</p>
     */
    private boolean enabled = false;

    /**
     * 只观察不删（默认 {@code true}）。
     *
     * <p>为 {@code true} 时走完整判定流程（含三判据与配额计算），只把「本来会删哪些」打进日志，
     * 一个字节都不删。首次上线必须先跑一轮、人工核对清单。</p>
     */
    private boolean dryRun = true;

    /**
     * 成功任务（{@code DONE}）的保留小时数（默认 24）。
     *
     * <p>起点是<b>目录最后访问时间</b>，不是创建时间；退化实现见
     * {@code WorkspaceRetentionService}（当前取 {@code repo/HEAD} 的 mtime）。</p>
     */
    private long successRetentionHours = 24L;

    /**
     * 失败 / 放弃 / 已删除任务的保留小时数（默认 168 = 7 天）。
     *
     * <p>理由见类注释：失败现场是唯一要人回看的东西。<b>无主目录（任务行已不存在）也走这一档</b>
     * ——它已经没人能认领，多留几天比错删更安全。</p>
     */
    private long failureRetentionHours = 168L;

    /**
     * 项目下架后，其共享工作区目录 {@code workspace-{W}} 的保留小时数（默认 168 = 7 天）。
     *
     * <p><b>起点是 {@code project.update_time}</b>（＝下架时刻，见 {@code ProjectMapper#retireById}），
     * 不是目录 mtime：共享目录的最后提交时间与「这个项目还在不在」无关，用 mtime 判会把一个刚提交过
     * 但已下架的项目永远留着。</p>
     *
     * <p><b>为什么与 {@link #failureRetentionHours} 分开</b>：那个是「任务失败现场要人回看」，这个是
     * 「项目下架后给人工留的挽回窗口」（下架可能点错、可能是误判）。两者数值现在相同，但语义不同——
     * 将来调其中一个不该牵连另一个。</p>
     */
    private long projectRetentionHours = 168L;

    /**
     * 工作区根的总占用上限（GB，默认 50）；超出后按 LRU 淘汰。
     *
     * <p><b>为什么时间窗之外还需要配额</b>：时间窗挡不住<b>量</b>——一百个任务同时在 24h 窗口内
     * 就能把盘塞满，而那时每个目录都「未到保留期」，规则无从下手。配额只动<b>可删集合</b>
     * （时间窗已判定的 + 无主的），不会因为盘紧张去删一个还在跑的任务。</p>
     *
     * <p><b>{@code <= 0} ⇒ 不启用配额</b>（只跑时间窗那一层）。这个取值是「关闭」而不是
     * 「上限为零」：把 0 当上限会让生产上误填一个 0 变成<b>每轮全量淘汰</b>，而它的现场
     * 表现是「盘不满了、目录也没了」——比「配额不生效」难查得多。填错时宁可少一手保护。</p>
     */
    private long maxTotalGb = 50L;

    /** 扫描周期（毫秒，默认 3600000 = 1h）；一小时一轮足够，回收不是延迟敏感动作。 */
    private long scanIntervalMs = 3_600_000L;

    /** 单轮最多处理的目录数（默认 500）；防单轮把调度线程占满。 */
    private int batchLimit = 500;
}