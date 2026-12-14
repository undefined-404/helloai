package com.helloai.core.agent.runtime.sandbox;

import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.config.WorkspaceRetentionProperties;
import com.helloai.core.agent.port.AttachmentPort;
import com.helloai.core.agent.port.AttachmentRef;
import com.helloai.core.agent.port.TaskStatePort;
import com.helloai.core.agent.port.WorkspaceRetentionPort;
import com.helloai.core.agent.runtime.git.UnpushedCommitGuard;
import com.helloai.core.system.port.TaskWorkspacePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 宿主工作区目录回收（`GT-2`）——把「{@code release()} 只销毁容器、不删宿主目录」这条泄漏收口。
 *
 * <h2>★为什么容器与目录必须是两套回收语义</h2>
 * <p>原提法把两类资源混成一类，而它们的<b>可重建性相反</b>：</p>
 * <ul>
 *   <li>容器 <b>可重建</b>——镜像与规格都在库里，杀掉重开一个即可，故「任务终态即杀」是安全的；</li>
 *   <li>目录 <b>不可重建</b>——仓库、未上传的交付物只有这一份，删错<b>不可逆</b>。</li>
 * </ul>
 * <p>所以本类<b>不</b>挂在 {@code SandboxTaskTerminalListener}（那里是「终态即销毁容器」的事件驱动
 * 路径）上，而是独立扫描。两个判据一旦混进同一个方法，迟早就有人把容器那套宽松标准顺手套到目录上。</p>
 *
 * <h2>三层策略（不是二选一）</h2>
 * <ol>
 *   <li><b>主通道（事件驱动：终态 + 全部执行者分支已发布）</b>——本类<b>未实现</b>：它需要
 *       「某任务已发布到远端」这个事实，而该事实目前只存在于 {@code GitBoundarySyncService}
 *       的返回值里、没有落库。缺它时若按「终态即删」，恰好会在 {@code GT-12B} 发布失败时
 *       删掉唯一副本。当前由第 ② 层（更保守的保留期）覆盖。</li>
 *   <li><b>兜底（本类）</b>——扫描「已终态 / 无主 且超保留期」的目录。保留期按
 *       <b>目录最后活跃时间</b>而非创建时间：创建时间只回答「什么时候建的」，而一个上周建、
 *       今天还在被回看的目录显然不该删。</li>
 *   <li><b>配额上限（本类，与时间无关）</b>——根目录总占用超阈值时按 LRU 淘汰，
 *       只动<b>可删集合</b>。时间窗挡不住<b>量</b>：一百个任务同时在 24h 窗口内就能把盘塞满，
 *       而那时每个目录都「未到保留期」，规则无从下手。</li>
 * </ol>
 *
 * <h2>★四条硬口径</h2>
 * <ol>
 *   <li><b>删除前三判据全过</b>：容器不在池 + 任务行已终态（或无主）且超窗 + 目录内交付物已进
 *       {@code attachment}。缺一条就不删——三条各自都能独立地造成「删掉唯一副本」。</li>
 *   <li><b>只删本类管辖的两层</b>：{@code task-{id}} 与 {@code workspace-{id}}，绝不对 root 通配。
 *       解析不出 ID 的条目（{@code scope-*} / 用户自建目录）一律跳过。</li>
 *   <li><b>不与容器释放同一处执行</b>：容器 kill 失败只 warn（可重建），目录删失败必须
 *       {@code error} 留痕（不可重建，静默即永久泄漏）。</li>
 *   <li><b>默认关闭 + 默认只观察</b>：{@code enabled=false} 空转、{@code dryRun=true} 只打清单。
 *       删错不可逆 ⇒「开了功能」与「允许真删」是两个独立决定。</li>
 * </ol>
 *
 * <h2>★诚实边界（读这段比读上面更重要）</h2>
 * <ul>
 *   <li><b>第三判据只核对交付物登记，不证明「代码没丢」</b>：代码的去处归 {@code GT-12B} 发布链。
 *       故 git 能力未启用时，删目录等于删掉代码的唯一副本——这一档风险靠 {@code dryRun} 与保留期
 *       兜，<b>不靠本类判定</b>。</li>
 *   <li><b>「最后活跃时间」是退化的</b>：平台没有目录访问时间的记账，故取 {@code repo/HEAD} 的
 *       mtime。它只在提交 / 切分支时变，<b>读文件不会刷新</b> ⇒ 它其实是「最后一次提交时间」。
 *       风险受第一判据约束：只动已终态且超窗的，活跃任务不在可删集合内。</li>
 *   <li><b>交付物扫描排除 {@code repo/} 与 {@code exec/}</b>（与 {@code DeliverableReader} 同口径）：
 *       那两个子树里全是仓库自带的 {@code README.md}，把它们当交付物会让所有目录永远「未归档」。
 *       排除之后，纯代码任务（只动仓库）可以直接回收，写文档的任务要等附件登记——这个分野是
 *       有意的：顶层 {@code .md} 才是「没有第二份副本」的那类文件。</li>
 * </ul>
 *
 * <h2>共享工作区（{@code workspace-*}，`GT-14` / `GT-14-F1`）的<b>唯一</b>删除条件</h2>
 * <p><b>项目已下架 ∧ 下架时刻距今 ≥ {@code projectRetentionHours}</b>。除这一条外，没有任何
 * 「按年龄」「按体积」的路径能删共享目录——它是同一项目下所有任务共用的唯一一份仓库。</p>
 * <ol>
 *   <li><b>租约活跃不回收</b>（{@link WorkspaceRetentionPort#hasActiveLease}）——<b>权威判据，排第一</b>。
 *       不能用「有没有非终态任务」替代：任务已终态、而释放监听器还在异步队列里时，租约仍
 *       {@code deleted = 0}，那一瞬间删目录等于拆了别人正在退房的房间；</li>
 *   <li><b>非终态任务引用中不回收</b>（{@code TaskStatePort#hasActiveTaskInWorkspace}）——
 *       任一任务没跑完，下一次沙箱命令就可能要写这份目录。与第 1 条不重复：租约是「当前持有执行权」，
 *       这一条是「还有任务以它为家」；</li>
 *   <li><b>容器在册不回收</b>：对共享目录按其 {@code workspace-{W}} 句柄询问
 *       （{@code hasActiveWorkspace}），不能按任务问——同一 workspace 的其他任务仍可能挂着这个挂载根；</li>
 *   <li><b>未推提交守卫</b>（{@link UnpushedCommitGuard}）：平台仓或任一执行方 clone 里
 *       存在「本地领先远端」或「{@code --no-merged} 基线」的提交即拒删——那可能是唯一副本。</li>
 * </ol>
 * <p><b>「该不该删」（项目下架 ∧ 过保留期）先于判据 ④ 判定</b>，不是因为 ④ 不重要，而是两条原因：
 * ① 命中「活项目 / 未到期」时结论已定，不必为此去 spawn git（④ 是秒级，其余是毫秒级）；
 * ② 归因会错——活项目的目录常有未推分支，若先判 ④ 就会记进 {@code skippedUnpushed}，
 * 运维读成「推上去就能回收」，而它<b>永远</b>不回收（真机 2026-12-14 首轮即撞上：唯一一份
 * {@code workspace-*} 属活项目且有未推分支，被记成「未推提交」）。判据序列本身仍是 ①→②→③→④ 不变。</p>
 *
 * <h2>★三层与共享目录的关系（`GT-14-F1` 重新划界）</h2>
 * <ul>
 *   <li>第 ② 层（保留期）：<b>可以</b>删到期的 {@code WORKSPACE}（此前只删 {@code TASK}，
 *       导致「唯一删除条件」写得出、跑不了）；</li>
 *   <li>第 ③ 层（配额）：仍<b>只在可删集合内</b>淘汰，而共享目录「未到期不入集合」⇒
 *       <b>活项目的目录不会因盘满被删</b>。这条是有意牺牲自愈能力的：盘满时宁可留现场，
 *       也不删唯一副本；代价由「配额未达成」的 {@code error} 日志兜（不许静默）。</li>
 * </ul>
 *
 * <h2>★删成功后才落库（顺序不能反）</h2>
 * <p>目录删除成功 ⇒ 先 {@code workspace} 行软删，再 {@code evictWorkspace}。反序会留下一个窗口：
 * 缓存刚失效、行还没删，并发读者重新查库拿到「未删」的行并再次缓存 ⇒ 又把读写引向已消失的目录。</p>
 */
@Slf4j
@Component
public class WorkspaceRetentionService {

    /** 目录名前缀：{@code task-*} 走原三判据（`GT-2`），{@code workspace-*} 走共享四判据（`GT-14-F1`）。 */
    private static final String TASK_PREFIX = WorkspaceRef.Kind.TASK.code() + "-";
    private static final String WORKSPACE_PREFIX = WorkspaceRef.Kind.WORKSPACE.code() + "-";

    /** 交付物扫描要跳过的子树（`GT-2`）：仓库与执行方 clone 里有大量同名 {@code README.md}。 */
    private static final Set<String> NON_DELIVERABLE_ROOTS =
            Set.of(WorkspaceLayout.REPO_LEAF, WorkspaceLayout.EXEC_LEAF);

    /** 交付物扩展名（与 {@code DeliverableReader} 同口径：它只认 {@code .md}）。 */
    private static final String DELIVERABLE_SUFFIX = ".md";

    /** 交付物扫描深度（与 {@code DeliverableReader} 的 maxdepth 2 同口径）。 */
    private static final int DELIVERABLE_SCAN_DEPTH = 2;

    /** 体积统计的文件条数上限；超过后停止累加并留痕（防单轮把调度线程拖成分钟级）。 */
    private static final int MAX_MEASURED_FILES = 50_000;

    private static final long BYTES_PER_GB = 1024L * 1024L * 1024L;

    private static final long MILLIS_PER_HOUR = 3_600_000L;

    private final OpenSandboxProperties sandboxProperties;
    private final WorkspaceRetentionProperties retentionProperties;
    private final TaskStatePort taskStatePort;
    private final AttachmentPort attachmentPort;
    private final SandboxExecutionService sandboxExecutionService;
    private final TaskWorkspacePort taskWorkspacePort;
    private final WorkspaceRetentionPort workspaceRetentionPort;

    /**
     * Spring 装配入口（本类另有测试专用构造器，必须显式指明用哪个）。
     *
     * <p>不加 {@code @Autowired} 时 Spring 找不到唯一的候选构造器，会退回去找无参构造器，
     * 结果是 {@code No default constructor found}、整个应用上下文起不来。</p>
     */
    @Autowired
    public WorkspaceRetentionService(OpenSandboxProperties sandboxProperties,
                                     WorkspaceRetentionProperties retentionProperties,
                                     TaskStatePort taskStatePort,
                                     AttachmentPort attachmentPort,
                                     SandboxExecutionService sandboxExecutionService,
                                     TaskWorkspacePort taskWorkspacePort,
                                     WorkspaceRetentionPort workspaceRetentionPort) {
        this.sandboxProperties = sandboxProperties;
        this.retentionProperties = retentionProperties;
        this.taskStatePort = taskStatePort;
        this.attachmentPort = attachmentPort;
        this.sandboxExecutionService = sandboxExecutionService;
        this.taskWorkspacePort = taskWorkspacePort;
        this.workspaceRetentionPort = workspaceRetentionPort;
    }

    /** 测试专用：无 workspace 缓存通道（删除共享目录时不 evict；判据仍需 lifecycle 事实）。 */
    WorkspaceRetentionService(OpenSandboxProperties sandboxProperties,
                              WorkspaceRetentionProperties retentionProperties,
                              TaskStatePort taskStatePort,
                              AttachmentPort attachmentPort,
                              SandboxExecutionService sandboxExecutionService,
                              WorkspaceRetentionPort workspaceRetentionPort) {
        this(sandboxProperties, retentionProperties, taskStatePort, attachmentPort,
                sandboxExecutionService, null, workspaceRetentionPort);
    }

    /**
     * 单轮扫描结论（逐档分开计数：合成一个「跳过数」就无法判断「为什么一个都没删」）。
     *
     * @param scanned          本轮枚举到的 {@code task-*} 目录数
     * @param skippedActive    任务仍在跑 / 仍在拆解而跳过
     * @param skippedInUse     容器仍在池中而跳过（目录正被挂载使用）
     * @param skippedUnarchived 交付物未登记进附件表而跳过
     * @param skippedNotDue    未到保留期而跳过
     * @param deletedByAge     按保留期删除（含到期的 {@code TASK} 与到期的 {@code WORKSPACE}）
     * @param deletedByQuota   因配额上限而额外删除
     * @param failed           删除失败（残留需人工清理）
     * @param dryRun           本轮是否只观察
     * @param skippedWorkspaceActive 共享工作区仍被非终态任务 / 活跃租约占用而跳过（`GT-14` / `GT-14-F1`）
     * @param skippedUnpushed  共享工作区存在未推提交而跳过（`GT-14`）
     * @param deletedWorkspace 删除的共享工作区数（来自第 ② 层到期删除与第 ③ 层配额淘汰两路，`GT-14-F1`）
     * @param skippedLiveProject 共享工作区所属项目仍在下线（未下架）而跳过（`GT-14-F1`）——
     *                        与 {@code skippedNotDue} 分开计数：前者「永远不会到期」，后者「等到期就会删」，
     *                        混成一个数就无法回答「为什么一个 workspace 都没删」
     */
    public record Report(int scanned, int skippedActive, int skippedInUse, int skippedUnarchived,
                         int skippedNotDue, int deletedByAge, int deletedByQuota, int failed,
                         boolean dryRun, int skippedWorkspaceActive, int skippedUnpushed,
                         int deletedWorkspace, int skippedLiveProject) {

        /** 空转的一轮（功能关闭 / 未配工作区根）。 */
        public static Report empty(boolean dryRun) {
            return new Report(0, 0, 0, 0, 0, 0, 0, 0, dryRun, 0, 0, 0, 0);
        }

        /** 本轮是否什么都没做（用于抑制无意义日志）。 */
        public boolean nothingHappened() {
            return scanned == 0;
        }

        /**
         * 本轮实际（或 dry-run 下「本会」）删除的目录数。
         *
         * <p><b>不再加 {@code deletedWorkspace}</b>：它是后两者的细分（其中来自配额的那部分已含在
         * {@code deletedByQuota} 里），相加会把共享目录计两次——改动前就是这个错，只是没人在看汇总值。</p>
         */
        public int deleted() {
            return deletedByAge + deletedByQuota;
        }
    }

    /**
     * 执行一轮回收（`GT-2` 兜底层 + 配额层）。
     *
     * <p><b>不抛异常</b>：单轮失败只记 error，调度线程必须继续跑下一轮（与
     * {@code SandboxIdleReaperTask} 同一条容错哲学）。</p>
     *
     * @return 本轮结论；功能关闭 / 未配根 ⇒ {@link Report#empty(boolean)}
     */
    public Report reapOnce() {
        boolean dryRun = retentionProperties.isDryRun();
        if (!retentionProperties.isEnabled()) {
            return Report.empty(dryRun);
        }
        String root = workspaceRoot();
        if (root == null) {
            // 「开了功能但没配根」是配置错，必须留痕：否则表现为「回收一直不动」，而没有任何依据
            log.warn("工作区回收已启用但未配 volume.workspace-root，本轮空转"
                    + "（与沙箱挂载同一来源：SANDBOX_VOLUME_WORKSPACE_ROOT）");
            return Report.empty(dryRun);
        }
        Path rootDir = Path.of(root);
        if (!Files.isDirectory(rootDir)) {
            log.warn("工作区根不存在，本轮空转: root={}（路径配错时回收会一直空转）", root);
            return Report.empty(dryRun);
        }
        return scan(rootDir, dryRun);
    }

    // ------------------------------------------------------------------ 扫描

    private Report scan(Path rootDir, boolean dryRun) {
        List<Path> dirs = listManagedDirs(rootDir);
        if (dirs.isEmpty()) {
            return Report.empty(dryRun);
        }
        long now = System.currentTimeMillis();
        int scanned = 0;
        int skippedActive = 0;
        int skippedInUse = 0;
        int skippedUnarchived = 0;
        int skippedNotDue = 0;
        int skippedWorkspaceActive = 0;
        int skippedUnpushed = 0;
        int skippedLiveProject = 0;
        // 可删集合（判据全过）：既供第 ② 层按保留期删，也供第 ③ 层按 LRU 淘汰。
        // ★共享目录只有「已到唯一删除条件」才进来 ⇒ 活项目的 workspace 不进集合，配额永远碰不到它
        List<Candidate> deletable = new ArrayList<>();

        for (Path dir : dirs) {
            String name = dir.getFileName().toString();
            Long taskId = parseTaskId(name);
            if (taskId == null) {
                Long workspaceId = parseWorkspaceId(name);
                if (workspaceId == null) {
                    // 名字不合规（scope-* / 用户自建目录）：一个字节都不动
                    log.debug("跳过非管辖工作区目录（不参与回收）: {}", name);
                    continue;
                }
                scanned++;
                // ① 租约：权威「谁在用」。必须排在任务状态之前——任务已终态而释放监听器仍在
                //    异步队列里时，只有租约知道「这一份还没退房」
                if (workspaceRetentionPort.hasActiveLease(workspaceId)) {
                    skippedWorkspaceActive++;
                    log.debug("共享工作区保留：租约仍活跃: workspaceId={}, dir={}", workspaceId, dir);
                    continue;
                }
                // ② 还有任务以它为家（与 ① 不重复：① 是执行权，② 是归属关系）
                if (taskStatePort.hasActiveTaskInWorkspace(workspaceId)) {
                    skippedWorkspaceActive++;
                    continue;
                }
                // ③ 容器仍挂着这个挂载根：删目录会让容器内 /workspace 突然变空
                if (sandboxExecutionService.hasActiveWorkspace(workspaceId)) {
                    skippedInUse++;
                    continue;
                }
                // ★先判「该不该删」：活项目 / 未到期时结论已定，④ 的 git 扫描纯属浪费，
                //   而且会把它误记成「未推提交」（真机 2026-12-14 首轮就是这么错的）
                WorkspaceDue due = workspaceDue(workspaceId);
                if (due == WorkspaceDue.LIVE_PROJECT) {
                    // 项目还活着 ⇒ 这份是它唯一的仓库，永不因时间或体积被删
                    skippedLiveProject++;
                    continue;
                }
                if (due == WorkspaceDue.RETIRED_NOT_DUE) {
                    skippedNotDue++;
                    continue;
                }
                // ④ 唯一副本守卫
                List<String> unpushed = UnpushedCommitGuard.blockers(dir);
                if (!unpushed.isEmpty()) {
                    skippedUnpushed++;
                    log.info("共享工作区保留：存在未推 / 未合入基线的提交，删除可能失去唯一副本"
                            + ": workspaceId={}, dir={}, reasons={}", workspaceId, dir, unpushed);
                    continue;
                }
                FileTime workspaceActivity = lastActivity(dir);
                // 共享目录只由「项目下架 ∧ 过保留期」放行；配额层因此拿不到未到期的共享候选（见类注释）
                deletable.add(new Candidate(Scope.WORKSPACE, dir, workspaceId, workspaceActivity,
                        now - workspaceActivity.toMillis(), true));
                continue;
            }
            scanned++;
            TaskStatePort.TaskStateSnapshot state = taskStatePort.findState(taskId);
            if (state.exists() && !state.terminal()) {
                skippedActive++;
                continue;
            }
            // 无主（任务行已物理删除）与「存在但非 DONE」都按失败档长留：放弃的现场同样要人回看
            long windowMs = (state.success()
                    ? retentionProperties.getSuccessRetentionHours()
                    : retentionProperties.getFailureRetentionHours()) * MILLIS_PER_HOUR;
            FileTime activity = lastActivity(dir);
            // `GT-2` 第①层：任务 DONE 且最近一次发布成功 ⇒ 立即到期，不等保留期。
            // 容器 / 交付物两道判据仍在下面照跑，不会删正在使用或唯一副本；
            // CANCELLED 的现场仍按失败档长留（success() 只认 DONE）。
            boolean publishedReclaimable = state.success() && state.publishedRemote();
            Candidate candidate = new Candidate(Scope.TASK, dir, taskId, activity, now - activity.toMillis());
            // ★未到保留期的目录**照样**要过「容器 / 交付物」两道判定，不能提前 continue：
            //   配额层（第 ③ 层）的候选就是这份集合——时间窗挡不住量，盘满时正是靠
            //   「未到期但确实可删」的目录腾地方。若在这里按时间窗提前跳过，配额层会永远
            //   拿不到候选，而表现是「盘满了、回收说可删集合为空」——一个查不出原因的死局。
            candidate = candidate.withDue(publishedReclaimable || candidate.idleMs() >= windowMs);
            if (sandboxExecutionService.hasActiveTaskWorkspace(taskId)) {
                // 容器还在池里 ⇒ 目录正被挂载使用。此时删除会让容器里的 /workspace 突然变空
                // （挂载点还在、底层没了），而任务看起来还活着——比不删难查得多
                skippedInUse++;
                continue;
            }
            List<String> unarchived = deliverableNotArchived(taskId, dir);
            if (!unarchived.isEmpty()) {
                skippedUnarchived++;
                log.info("工作区目录保留：交付物尚未登记进 attachment，删除即失去唯一副本"
                        + ": taskId={}, dir={}, files={}", taskId, dir, unarchived);
                continue;
            }
            if (!candidate.due()) {
                skippedNotDue++;
            }
            deletable.add(candidate);
        }

        int deletedByAge = 0;
        int workspaceDeletedByAge = 0;
        int failed = 0;
        for (Candidate candidate : deletable) {
            // 第 ② 层：只删到期（TASK 的 due 由保留期算，WORKSPACE 的 due 只由「项目下架 ∧ 过保留期」给）
            if (!candidate.due()) {
                continue;
            }
            if (candidate.scope() == Scope.WORKSPACE && !workspaceStillReclaimable(candidate.refId())) {
                // 扫描到真正删除之间的窗口足以插入一个新任务（确认 → 抢租约 → 派发）
                skippedWorkspaceActive++;
                log.warn("共享工作区删除前复核未通过（扫描后又有任务 / 容器进入），本轮跳过"
                        + ": workspaceId={}, dir={}", candidate.refId(), candidate.dir());
                continue;
            }
            switch (deleteOne(candidate, dryRun, "age")) {
                case DELETED -> {
                    deletedByAge++;
                    if (candidate.scope() == Scope.WORKSPACE) {
                        workspaceDeletedByAge++;
                    }
                }
                case FAILED -> failed++;
                case SKIPPED -> skippedWorkspaceActive++;
            }
        }
        QuotaResult quota = reclaimByQuota(rootDir, dryRun, deletable);
        skippedWorkspaceActive += quota.skipped();

        return new Report(scanned, skippedActive, skippedInUse, skippedUnarchived, skippedNotDue,
                deletedByAge, quota.total(), failed, dryRun, skippedWorkspaceActive, skippedUnpushed,
                workspaceDeletedByAge + quota.workspace(), skippedLiveProject);
    }

    /** 枚举根下本类管辖的两类目录（{@code task-*} / {@code workspace-*}，按名字排序保证可复现）。 */
    private List<Path> listManagedDirs(Path rootDir) {
        try (Stream<Path> stream = Files.list(rootDir)) {
            return stream.filter(Files::isDirectory)
                    .filter(p -> parseTaskId(p.getFileName().toString()) != null
                            || parseWorkspaceId(p.getFileName().toString()) != null)
                    .sorted(Comparator.comparing(Path::toString))
                    .limit(retentionProperties.getBatchLimit())
                    .toList();
        } catch (IOException e) {
            log.error("枚举工作区根失败，本轮空转: root={}, err={}", rootDir, e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------------ 第 ③ 层：配额上限

    /**
     * 配额上限：根目录总占用超阈值时，按 LRU 淘汰<b>可删集合</b>里的目录（与保留期无关）。
     *
     * <p><b>为什么不在这里重新判一遍三判据</b>：那会让配额支路变成<b>第二条删除入口</b>，
     * 两处判据迟早分叉（一处漏了「容器在池」就会删掉正在用的目录），且候选每多收集一次就
     * 多一遍目录遍历 + 每任务两次查询。故候选<b>只</b>来自扫描阶段已全部判过的集合。</p>
     *
     * <p><b>为什么「未到保留期但已判可删」的也参与</b>：这正是 ③ 存在的理由——时间窗挡不住量。
     * 若只淘汰「已超期」，此时它们已被第 ② 层删完，配额层会永远无事可做，而盘照旧满。</p>
     *
     * @param deletable 扫描阶段已通过三判据的目录（含未到期的）
     * @return 因配额额外删除的目录数（总数 + 其中共享工作区数，`GT-14`）
     */
    private QuotaResult reclaimByQuota(Path rootDir, boolean dryRun, List<Candidate> deletable) {
        long limitBytes = retentionProperties.getMaxTotalGb() * BYTES_PER_GB;
        if (limitBytes <= 0) {
            // `<=0` = 显式关闭配额（不是「上限为零」）：当作上限 0 会在误填时每轮全量淘汰，
            // 现场表现为「盘不满了、目录也没了」，比「配额不生效」难查得多
            return QuotaResult.NONE;
        }
        long used = directorySize(rootDir);
        if (used <= limitBytes) {
            return QuotaResult.NONE;
        }
        // 只留「还在盘上」的（第 ② 层可能已删掉一部分；dry-run 下都没删，按原样算）
        List<Candidate> remaining = new ArrayList<>(deletable);
        remaining.removeIf(c -> !dryRun && !Files.exists(c.dir()));
        if (remaining.isEmpty()) {
            // 盘满了但可删集合为空：不是「没事」，而是「配额的解在别处」（保留期太长 / 容量不足）
            log.warn("工作区根占用已超上限，但可删集合为空：清理无法缓解，需调整保留期或扩容"
                            + ": root={}, usedMB={}, limitMB={}",
                    rootDir, used / 1024 / 1024, limitBytes / 1024 / 1024);
            return QuotaResult.NONE;
        }
        // LRU：最久未活跃的先淘汰（activity 升序；相同时按 refId 定序，保证多轮结论可复现）
        remaining.sort(Comparator.comparing(Candidate::activity).thenComparing(Candidate::refId));
        int reclaimed = 0;
        int workspaceReclaimed = 0;
        int skipped = 0;
        for (Candidate candidate : remaining) {
            if (used <= limitBytes) {
                break;
            }
            if (candidate.scope() == Scope.WORKSPACE && !workspaceStillReclaimable(candidate.refId())) {
                skipped++;
                log.warn("共享工作区配额淘汰前复核未通过，跳过: workspaceId={}, dir={}",
                        candidate.refId(), candidate.dir());
                continue;
            }
            // 体积必须在删之前量：删完就量不到了，而 used 的递减要靠它
            long size = directorySize(candidate.dir());
            switch (deleteOne(candidate, dryRun, "quota")) {
                case DELETED -> {
                    reclaimed++;
                    if (candidate.scope() == Scope.WORKSPACE) {
                        workspaceReclaimed++;
                    }
                    used -= size;
                }
                case SKIPPED -> skipped++;
                case FAILED -> {
                    // 删除失败不计入 used 递减，循环继续试下一个（这里不中断：多腾一个是一个）
                }
            }
        }
        if (used > limitBytes) {
            // ★不许静默：可删集合耗尽而盘仍满，是「调参/扩容」的问题，不是「回收没跑」。
            // 不报的话现场表现是「盘一直在涨、日志说回收正常」，而唯一的解法在运维侧。
            log.error("工作区根占用仍超上限：可删集合已耗尽（多数应为活项目 / 未到期 / 未推提交），"
                            + "需扩容或缩短保留期: root={}, usedMB={}, limitMB={}, reclaimed={}",
                    rootDir, used / 1024 / 1024, limitBytes / 1024 / 1024, reclaimed);
        }
        return new QuotaResult(reclaimed, workspaceReclaimed, skipped);
    }

    /** 配额淘汰结果：总数 + 其中共享工作区数 + 因复核未通过而跳过数。 */
    private record QuotaResult(int total, int workspace, int skipped) {

        static final QuotaResult NONE = new QuotaResult(0, 0, 0);
    }

    // ------------------------------------------------------------------ 删除

    /**
     * 删除一个候选目录（dry-run 时只打清单，一个字节都不删）。
     *
     * @return {@link Outcome#DELETED}（含 dry-run 下的「本会删」，与改动前的 {@code true} 同义）；
     *         {@link Outcome#FAILED} 删除失败；{@link Outcome#SKIPPED} 复核拦下（只可能发生在共享目录）
     */
    private Outcome deleteOne(Candidate candidate, boolean dryRun, String tag) {
        if (dryRun) {
            log.info("[dry-run] 本会回收工作区目录（未执行）: tag={}, scope={}, refId={}, dir={}, lastActivity={}",
                    tag, candidate.scope(), candidate.refId(), candidate.dir(), candidate.activity());
            return Outcome.DELETED;
        }
        List<Path> blocked = WorkspaceDirectoryCleaner.deleteRecursively(
                candidate.dir(), "retention-" + tag);
        if (blocked.isEmpty()) {
            if (candidate.scope() == Scope.WORKSPACE) {
                // 顺序固定：先落库再失效缓存。反序时并发读者会重查库、拿到「未删」的行并再次缓存，
                // 又把读写引向刚消失的目录（缓存无 TTL，一错到底）。
                workspaceRetentionPort.softDeleteWorkspace(candidate.refId());
                if (taskWorkspacePort != null) {
                    // 失效锚之一（`GT-14`）：目录已不在盘上，缓存里的「task → workspace」应立即失效，
                    // 否则同进程内后续任务仍会解析到刚被删的共享目录
                    taskWorkspacePort.evictWorkspace(candidate.refId());
                }
            }
            log.info("工作区目录已回收: tag={}, scope={}, refId={}, dir={}",
                    tag, candidate.scope(), candidate.refId(), candidate.dir());
            return Outcome.DELETED;
        }
        // 删不掉必须 error（不是 warn）：目录不可重建，静默残留即永久泄漏
        log.error("工作区目录回收失败，残留需人工清理（不可重建，静默即永久泄漏）"
                        + ": tag={}, scope={}, refId={}, dir={}, blocked={}",
                tag, candidate.scope(), candidate.refId(), candidate.dir(), blocked);
        return Outcome.FAILED;
    }

    /** 一次删除尝试的结论。{@code SKIPPED} 必须与 {@code FAILED} 分开：前者不该进 {@code failed} 计数。 */
    private enum Outcome {
        DELETED, FAILED, SKIPPED
    }

    /**
     * 共享目录的「唯一删除条件」判定（`GT-14-F1` 第 3 条）。
     *
     * <p>三种非同等状态必须分开：<b>项目活着</b>（永不回收到期）／<b>已下架但未到期</b>
     * （等下一轮）／<b>可回收</b>（已下架且过期，或目录属残留）。混成一个 {@code boolean} 就无法
     * 回答「为什么这一轮一个 workspace 都没删」——而这是排障时第一个要问的问题。</p>
     */
    private WorkspaceDue workspaceDue(Long workspaceId) {
        WorkspaceRetentionPort.WorkspaceRow row = workspaceRetentionPort.findWorkspace(workspaceId);
        if (row == null || !row.live()) {
            // 行不存在 / 已软删 ⇒ 目录是「上次删除没删干净」或「无主」的残留，可直接回收
            return WorkspaceDue.RECLAIMABLE;
        }
        OffsetDateTime retiredAt = workspaceRetentionPort.projectRetiredAt(row.projectId());
        if (retiredAt == null) {
            return WorkspaceDue.LIVE_PROJECT;
        }
        long windowMs = retentionProperties.getProjectRetentionHours() * MILLIS_PER_HOUR;
        long idleMs = Duration.between(retiredAt, OffsetDateTime.now()).toMillis();
        return idleMs >= windowMs ? WorkspaceDue.RECLAIMABLE : WorkspaceDue.RETIRED_NOT_DUE;
    }

    /**
     * 删除 / 淘汰前的复核：从扫描到现在，是否又有人进来了。
     *
     * <p><b>为什么只复核这三项、不再跑一次 git</b>：租约 / 任务 / 容器都是内存或一次主键查询，
     * 毫秒级；而 {@link UnpushedCommitGuard} 要执行 git（秒级），且它的方向是「可能漏删」
     * 而不是「误删」——删目录前多花几秒去防一个不会丢数据的场景，不划算。</p>
     */
    private boolean workspaceStillReclaimable(Long workspaceId) {
        if (workspaceRetentionPort.hasActiveLease(workspaceId)) {
            return false;
        }
        if (taskStatePort.hasActiveTaskInWorkspace(workspaceId)) {
            return false;
        }
        return !sandboxExecutionService.hasActiveWorkspace(workspaceId);
    }

    /** 共享目录的到期状态。 */
    private enum WorkspaceDue {
        /** 所属项目仍在线：永不因时间 / 体积回收。 */
        LIVE_PROJECT,
        /** 已下架但未过保留期。 */
        RETIRED_NOT_DUE,
        /** 已下架且过保留期，或目录属残留。 */
        RECLAIMABLE
    }

    // ------------------------------------------------------------------ 判据实现

    /**
     * 目录内是否有<b>未登记进 {@code attachment}</b> 的交付物（有 ⇒ 不可删）。
     *
     * <p>扫描范围与 {@code DeliverableReader} 同口径（深度 2、只认 {@code .md}），并跳过
     * {@code repo/} 与 {@code exec/}——那里是仓库自带的 {@code README.md}，不是本任务的产出。</p>
     *
     * <p><b>为什么按文件名匹配而不是内容哈希</b>：附件表只有文件名 + 大小，没有内容哈希列。
     * 按名匹配会漏掉「同名但内容被改过」的情形；此处选择「同名即视为已登记」，方向偏松，
     * 但那一档的实际后果是「删掉一份被覆盖过的草稿」，而它<b>不是</b>被登记的那份
     * （登记的那份在对象存储里），故不构成「删掉唯一副本」。真正的保护来自
     * {@code dryRun} 与保留期。</p>
     *
     * @return 未登记的交付物文件名（空列表 = 都已进附件表，可删）
     */
    private List<String> deliverableNotArchived(Long taskId, Path dir) {
        Set<String> archived = new HashSet<>();
        try {
            List<AttachmentRef> attachments = attachmentPort.listActiveByTask(taskId);
            for (AttachmentRef ref : attachments) {
                if (ref != null && ref.fileName() != null && !ref.fileName().isBlank()) {
                    archived.add(ref.fileName());
                }
            }
        } catch (Exception e) {
            // 查不到附件表 ⇒ 无法证明「已搬运」⇒ 保守不删。绝不能当成空集继续：
            // 那会把一次 DB 抖动变成一批不可逆删除
            log.warn("读取任务附件清单失败，按「未归档」保守处理（本轮不删该目录）: taskId={}, err={}",
                    taskId, e.getMessage());
            return List.of("(attachment 查询失败，无法证明已归档)");
        }
        List<String> missing = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(dir, DELIVERABLE_SCAN_DEPTH)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> !isUnderExcludedRoot(dir, p))
                    .filter(p -> p.getFileName().toString().endsWith(DELIVERABLE_SUFFIX))
                    .forEach(p -> {
                        String name = p.getFileName().toString();
                        if (!archived.contains(name)) {
                            missing.add(name);
                        }
                    });
        } catch (IOException e) {
            log.warn("枚举工作区目录失败，按「有未登记交付物」保守处理: dir={}, err={}",
                    dir, e.getMessage());
            return List.of("(目录枚举失败)");
        }
        return missing;
    }

    /** 该文件是否落在仓库 / 执行方 clone 子树内（那里的 {@code README.md} 不是本任务产出）。 */
    private static boolean isUnderExcludedRoot(Path dir, Path file) {
        Path relative = dir.relativize(file);
        if (relative.getNameCount() == 0) {
            return false;
        }
        return NON_DELIVERABLE_ROOTS.contains(relative.getName(0).toString());
    }

    /**
     * 目录的「最后活跃时间」（保留期与 LRU 的共同口径）。
     *
     * <p><b>退化实现</b>：优先取 {@code repo/HEAD} 的 mtime（提交 / 切分支时才变），取不到再退回
     * 目录自身的 mtime。代价见类注释「诚实边界」——它是「最后一次提交时间」而不是「最后访问时间」。
     * 真正的访问时间需要额外记账表 + 写路径，属「先量出真实分布再优化」。</p>
     */
    private FileTime lastActivity(Path dir) {
        Path head = dir.resolve(WorkspaceLayout.REPO_LEAF).resolve("HEAD");
        try {
            if (Files.isRegularFile(head)) {
                return Files.getLastModifiedTime(head);
            }
            return Files.getLastModifiedTime(dir);
        } catch (IOException e) {
            // 取不到时间 ⇒ 按「刚刚活跃」处理（本轮不删）：删错不可逆，而「晚删一轮」下轮还会扫到
            return FileTime.fromMillis(System.currentTimeMillis());
        }
    }

    /** 目录总占用（字节）。超 {@link #MAX_MEASURED_FILES} 条后停止累加并留痕。 */
    private static long directorySize(Path dir) {
        long total = 0L;
        int count = 0;
        try (Stream<Path> stream = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) stream.filter(Files::isRegularFile)::iterator) {
                if (count >= MAX_MEASURED_FILES) {
                    log.warn("目录体积统计提前结束（文件数超 {}），配额判断会低估占用: dir={}",
                            MAX_MEASURED_FILES, dir);
                    break;
                }
                count++;
                try {
                    total += Files.size(p);
                } catch (IOException ignored) {
                    // 单个文件取不到大小 ⇒ 少算一点。体积只用于配额判断，少算只会让淘汰晚一轮
                }
            }
        } catch (IOException e) {
            return total;
        }
        return total;
    }

    /**
     * 从目录名解析任务 ID（{@code task-123} ⇒ {@code 123}）。
     *
     * <p><b>为什么不在 {@link WorkspaceLayout}</b>：那个类是「拼路径」的纯函数，解析方向只有回收
     * 这一处消费方；放进去会让一个类同时承担拼与拆，将来两边规则一改就分叉。解析失败一律
     * {@code null}（调用方跳过）——<b>绝不猜</b>：猜错一个 ID 就可能删掉别人任务的目录。</p>
     */
    static Long parseTaskId(String name) {
        return parseId(name, TASK_PREFIX);
    }

    /**
     * 从目录名解析 workspace ID（{@code workspace-123} ⇒ {@code 123}）。
     *
     * <p>与 {@link #parseTaskId} 同一条「绝不猜」纪律：只认 {@code workspace-{正整数}}，
     * 其余（含 {@code workspace-7-copy}）一律 {@code null}。两个前缀互斥，解析顺序无歧义。</p>
     */
    static Long parseWorkspaceId(String name) {
        return parseId(name, WORKSPACE_PREFIX);
    }

    private static Long parseId(String name, String prefix) {
        if (name == null || !name.startsWith(prefix)) {
            return null;
        }
        String idText = name.substring(prefix.length());
        if (idText.isEmpty()) {
            return null;
        }
        try {
            long id = Long.parseLong(idText);
            return id > 0 ? id : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 工作区根（与应用侧挂载同一来源）；未配置 / 未启用卷 ⇒ {@code null}。 */
    private String workspaceRoot() {
        if (!sandboxProperties.isVolumeEnabled()) {
            return null;
        }
        OpenSandboxProperties.Volume volume = sandboxProperties.getVolume();
        if (volume == null) {
            return null;
        }
        String root = volume.getWorkspaceRoot();
        return root == null || root.isBlank() ? null : root.trim();
    }

    /** 目录归属：{@code task-*} 走 GT-2 三判据；{@code workspace-*} 走 GT-14 共享判据（永不按年龄删）。 */
    private enum Scope {
        TASK, WORKSPACE
    }

    /**
     * 一个候选目录（判据已过）。
     *
     * @param scope    目录归属（决定日志字段与删除后的失效动作）
     * @param dir      目录
     * @param refId    任务 ID（{@code TASK}）或 workspace ID（{@code WORKSPACE}）
     * @param activity 最后活跃时间（保留期与 LRU 的共同基准）
     * @param idleMs   距今闲置毫秒
     * @param due      是否到达该归属的删除条件（{@code TASK} = 过保留期；{@code WORKSPACE} = 项目已下架
     *                 且过保留期，或目录属残留）。第 ② 层只删 {@code due=true}；第 ③ 层只在可删集合内
     *                 淘汰，而共享目录未到期<b>不进</b>该集合 ⇒ 活项目不受配额影响
     */
    private record Candidate(Scope scope, Path dir, Long refId, FileTime activity, long idleMs,
                             boolean due) {

        Candidate(Scope scope, Path dir, Long refId, FileTime activity, long idleMs) {
            this(scope, dir, refId, activity, idleMs, true);
        }

        Candidate withDue(boolean value) {
            return new Candidate(scope, dir, refId, activity, idleMs, value);
        }
    }
}