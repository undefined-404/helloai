package com.helloai.core.agent.runtime.sandbox;

import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.common.config.WorkspaceRetentionProperties;
import com.helloai.core.agent.port.AttachmentPort;
import com.helloai.core.agent.port.AttachmentRef;
import com.helloai.core.agent.port.TaskStatePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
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
 *   <li><b>只删 {@code task-{id}} 这一层</b>，绝不对 root 通配。解析不出 ID 的条目
 *       （{@code scope-*} / 用户自建目录）一律跳过。</li>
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
 */
@Slf4j
@Component
public class WorkspaceRetentionService {

    /** 目录名前缀：只有 {@code task-*} 参与本类回收（见类注释「诚实边界」）。 */
    private static final String TASK_PREFIX = WorkspaceRef.Kind.TASK.code() + "-";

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

    public WorkspaceRetentionService(OpenSandboxProperties sandboxProperties,
                                     WorkspaceRetentionProperties retentionProperties,
                                     TaskStatePort taskStatePort,
                                     AttachmentPort attachmentPort,
                                     SandboxExecutionService sandboxExecutionService) {
        this.sandboxProperties = sandboxProperties;
        this.retentionProperties = retentionProperties;
        this.taskStatePort = taskStatePort;
        this.attachmentPort = attachmentPort;
        this.sandboxExecutionService = sandboxExecutionService;
    }

    /**
     * 单轮扫描结论（逐档分开计数：合成一个「跳过数」就无法判断「为什么一个都没删」）。
     *
     * @param scanned          本轮枚举到的 {@code task-*} 目录数
     * @param skippedActive    任务仍在跑 / 仍在拆解而跳过
     * @param skippedInUse     容器仍在池中而跳过（目录正被挂载使用）
     * @param skippedUnarchived 交付物未登记进附件表而跳过
     * @param skippedNotDue    未到保留期而跳过
     * @param deletedByAge     因超保留期而删除
     * @param deletedByQuota   因配额上限而额外删除
     * @param failed           删除失败（残留需人工清理）
     * @param dryRun           本轮是否只观察
     */
    public record Report(int scanned, int skippedActive, int skippedInUse, int skippedUnarchived,
                         int skippedNotDue, int deletedByAge, int deletedByQuota, int failed,
                         boolean dryRun) {

        /** 空转的一轮（功能关闭 / 未配工作区根）。 */
        public static Report empty(boolean dryRun) {
            return new Report(0, 0, 0, 0, 0, 0, 0, 0, dryRun);
        }

        /** 本轮是否什么都没做（用于抑制无意义日志）。 */
        public boolean nothingHappened() {
            return scanned == 0;
        }

        /** 本轮实际（或 dry-run 下「本会」）删除的目录数。 */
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
        List<Path> dirs = listTaskDirs(rootDir);
        if (dirs.isEmpty()) {
            return Report.empty(dryRun);
        }
        long now = System.currentTimeMillis();
        int scanned = 0;
        int skippedActive = 0;
        int skippedInUse = 0;
        int skippedUnarchived = 0;
        int skippedNotDue = 0;
        // 可删集合（三判据全过，与时间无关）：既供第 ② 层按保留期删，也供第 ③ 层按 LRU 淘汰
        List<Candidate> deletable = new ArrayList<>();

        for (Path dir : dirs) {
            Long taskId = parseTaskId(dir.getFileName().toString());
            if (taskId == null) {
                // 名字不合规（scope-* / 用户自建目录）：一个字节都不动。debug 级即可——
                // 它不是异常，只是「不归本类管」；真需要排查时按目录名一眼能看出来
                log.debug("跳过非任务工作区目录（不参与回收）: {}", dir.getFileName());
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
            Candidate candidate = new Candidate(dir, taskId, activity, now - activity.toMillis());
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
        int failed = 0;
        for (Candidate candidate : deletable) {
            if (!candidate.due()) {
                continue;
            }
            if (deleteOne(candidate, dryRun, "age")) {
                deletedByAge++;
            } else {
                failed++;
            }
        }
        int deletedByQuota = reclaimByQuota(rootDir, dryRun, deletable);

        return new Report(scanned, skippedActive, skippedInUse, skippedUnarchived, skippedNotDue,
                deletedByAge, deletedByQuota, failed, dryRun);
    }

    /** 枚举根下的 {@code task-*} 目录（按目录名排序，保证同一状态下多轮结论可比）。 */
    private List<Path> listTaskDirs(Path rootDir) {
        try (Stream<Path> stream = Files.list(rootDir)) {
            return stream.filter(Files::isDirectory)
                    .filter(p -> parseTaskId(p.getFileName().toString()) != null)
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
     * @return 因配额额外删除的目录数
     */
    private int reclaimByQuota(Path rootDir, boolean dryRun, List<Candidate> deletable) {
        long limitBytes = retentionProperties.getMaxTotalGb() * BYTES_PER_GB;
        if (limitBytes <= 0) {
            // `<=0` = 显式关闭配额（不是「上限为零」）：当作上限 0 会在误填时每轮全量淘汰，
            // 现场表现为「盘不满了、目录也没了」，比「配额不生效」难查得多
            return 0;
        }
        long used = directorySize(rootDir);
        if (used <= limitBytes) {
            return 0;
        }
        // 只留「还在盘上」的（第 ② 层可能已删掉一部分；dry-run 下都没删，按原样算）
        List<Candidate> remaining = new ArrayList<>(deletable);
        remaining.removeIf(c -> !dryRun && !Files.exists(c.dir()));
        if (remaining.isEmpty()) {
            // 盘满了但可删集合为空：不是「没事」，而是「配额的解在别处」（保留期太长 / 容量不足）
            log.warn("工作区根占用已超上限，但可删集合为空：清理无法缓解，需调整保留期或扩容"
                            + ": root={}, usedMB={}, limitMB={}",
                    rootDir, used / 1024 / 1024, limitBytes / 1024 / 1024);
            return 0;
        }
        // LRU：最久未活跃的先淘汰（activity 升序；相同时按 taskId 定序，保证多轮结论可复现）
        remaining.sort(Comparator.comparing(Candidate::activity).thenComparing(Candidate::taskId));
        int reclaimed = 0;
        for (Candidate candidate : remaining) {
            if (used <= limitBytes) {
                break;
            }
            // 体积必须在删之前量：删完就量不到了，而 used 的递减要靠它
            long size = directorySize(candidate.dir());
            if (deleteOne(candidate, dryRun, "quota")) {
                reclaimed++;
                used -= size;
            }
        }
        return reclaimed;
    }

    // ------------------------------------------------------------------ 删除

    /** 删除一个候选目录（dry-run 时只打清单，一个字节都不删）。 */
    private boolean deleteOne(Candidate candidate, boolean dryRun, String tag) {
        if (dryRun) {
            log.info("[dry-run] 本会回收工作区目录（未执行）: tag={}, taskId={}, dir={}, lastActivity={}",
                    tag, candidate.taskId(), candidate.dir(), candidate.activity());
            return true;
        }
        List<Path> blocked = WorkspaceDirectoryCleaner.deleteRecursively(
                candidate.dir(), "retention-" + tag);
        if (blocked.isEmpty()) {
            log.info("工作区目录已回收: tag={}, taskId={}, dir={}", tag, candidate.taskId(), candidate.dir());
            return true;
        }
        // 删不掉必须 error（不是 warn）：目录不可重建，静默残留即永久泄漏
        log.error("工作区目录回收失败，残留需人工清理（不可重建，静默即永久泄漏）"
                + ": tag={}, taskId={}, dir={}, blocked={}", tag, candidate.taskId(), candidate.dir(), blocked);
        return false;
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
        if (name == null || !name.startsWith(TASK_PREFIX)) {
            return null;
        }
        String idText = name.substring(TASK_PREFIX.length());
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

    /**
     * 一个候选目录（三判据已过）。
     *
     * @param dir      目录
     * @param taskId   任务 ID
     * @param activity 最后活跃时间（保留期与 LRU 的共同基准）
     * @param idleMs   距今闲置毫秒
     * @param due      是否已过保留期（第 ② 层只删 {@code due=true}；第 ③ 层两种都可用）
     */
    private record Candidate(Path dir, Long taskId, FileTime activity, long idleMs, boolean due) {

        Candidate(Path dir, Long taskId, FileTime activity, long idleMs) {
            this(dir, taskId, activity, idleMs, true);
        }

        Candidate withDue(boolean value) {
            return new Candidate(dir, taskId, activity, idleMs, value);
        }
    }
}