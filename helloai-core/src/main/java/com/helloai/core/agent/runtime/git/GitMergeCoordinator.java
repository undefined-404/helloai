package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RepositoryState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 执行者分支 → 任务分支的合并（`GT-8` 的合并动作，`GT-12B` 发布的前置）。
 *
 * <h2>为什么合并必须自己串行化（不靠 JGit 抛锁异常）</h2>
 * <p>`GT-0` ⑤ 实测：两线程同时 {@code MergeCommand} 同一 feature→main，T1 成功
 * {@code status=Merged}，T2 抛 {@code JGitInternalException: FileNotFoundException: .git/MERGE_MSG
 * （拒绝访问）}，事后 {@code .git/index.lock} <b>不存在</b>、仓库状态正常。根因是
 * <b>Windows 文件句柄独占</b>，不是 git 的锁语义 ⇒ 重试救不回来；而且该异常<b>跨平台形态不一致</b>
 * （Linux 上大概率是别的异常）⇒ <b>绝不能用它当「可重试」判据</b>。
 * 正解是按 {@code taskId} 加<b>进程内锁</b>，把「读状态 → merge → 写结果」串成一段。</p>
 *
 * <h2>合并方向唯一</h2>
 * <p>{@code a{n}} → {@code t{taskId}} → 父 {@code t{X}} → … → {@code master}；仅 {@code depth=0}
 * 的根任务分支可直连 {@code master}。本类只做<b>一级</b>合并（执行者分支 → 它所属的任务分支），
 * 往上传由 {@code depth} 决定，不在本类。</p>
 *
 * <h2>禁 squash、冲突即中止</h2>
 * <p>squash 会压掉 merge-base ⇒ 层级不可回溯，回退从「revert 一次 merge」退化成「手工挑文件」。
 * 冲突<b>不做自动策略</b>：自动 reroute 会让「哪次合入引入了错误」不可归因，故直接回
 * {@code CONFLICT} 带原因、由调用方置 {@code BLOCKED}。</p>
 *
 * <h2>触发点是「子任务 DONE <b>且</b>审核通过」</h2>
 * <p>这不是可以省略的细节：若做成「子任务 DONE 就合」，未过审的代码会立刻进
 * {@code t{taskId}}，下游 agent clone 即得，<b>审核等于不存在</b>——而且这一错误不会报错，
 * 只会让审核变成事后追认。本类不自己判断「该不该合」，只提供动作；
 * 判断由调用点（审核通过后）负责，且 {@link #mergeExecutorIntoTask} 的 javadoc 再次写明。</p>
 */
@Component
public class GitMergeCoordinator {

    private static final Logger log = LoggerFactory.getLogger(GitMergeCoordinator.class);

    /** 跨仓库搬运的超时（秒）：本地路径不是网络，30s 已远超一个中等仓库的对象复制耗时。 */
    private static final int FETCH_TIMEOUT_SECONDS = 30;

    private final GitProperties gitProperties;
    /** B4-2 / B-3：DB 租约层；测试兼容构造可为 null（仅本机锁）。 */
    private final GitTaskLockService taskLockService;

    /**
     * 每个任务一把锁（<b>进程内</b>，跨进程无效）。
     *
     * <p><b>为什么按 taskId 而不是全局一把</b>：不同任务的合并互不影响，全局锁会把并行度压成 1。
     * <b>为什么不做成 {@code static}</b>：本 Bean 是单例，实例字段即等价于全局；
     * 写成 static 会让测试之间互相干扰（上一个用例的锁遗留）。
     * 多实例部署时由 {@link GitTaskLockService} 的 DB 租约补上（只在本机最外层持有锁时抢）。</p>
     */
    private final ConcurrentHashMap<Long, ReentrantLock> taskLocks = new ConcurrentHashMap<>();

    public GitMergeCoordinator(GitProperties gitProperties) {
        this(gitProperties, null);
    }

    @Autowired
    public GitMergeCoordinator(GitProperties gitProperties, GitTaskLockService taskLockService) {
        this.gitProperties = gitProperties;
        this.taskLockService = taskLockService;
    }

    /** 合并结论。 */
    public enum Status {
        /** 合入成功（产生了 merge 提交或快进）。 */
        MERGED,
        /** 源分支还没有任何新提交（tip == 任务分支 tip）⇒ 无需合并，<b>不是失败</b>。 */
        ALREADY_MERGED,
        /** 源分支不存在（还没提交过 / 已被清理）。 */
        SOURCE_MISSING,
        /** 冲突 ⇒ 已中止，仓库回到合并前状态。 */
        CONFLICT,
        /** 其他失败（打不开仓库 / IO）。 */
        FAILED
    }

    /**
     * 合并结论。
     *
     * @param status   结论
     * @param mergedSha 合并后的任务分支 tip（{@code MERGED} / {@code ALREADY_MERGED} 时非 null）
     * @param message  人可读原因（失败时是排障唯一线索）
     * @param sourceSha 本次合并的源（执行者分支）tip；{@code GT-13②} 把它当 {@code reviewedSha}
     *                  （审核对象就是这条分支的内容）。无法解析源分支时为 {@code null}
     * @param preMergeSha <b>本次合并前</b>的任务分支 tip（`GT-13④` 回退目标）。任务分支在
     *                  本次合并前不存在时为 {@code null}
     * @param touchedPaths 本次执行者分支触碰的文件（`GT-8`；**空列表不等于「零改动」**——
     *                  要配合 {@link #touchedKnown()} 读）
     * @param collisionPaths 与「任务分支自同一基线以来的改动」的交集（碰撞候选；
     *                  <b>只提示、不阻止</b>——同文件不同行 git 能自动合，拦下来会误伤合法情形）
     * @param touchedKnown {@code touchedPaths} / {@code collisionPaths} 是否真的算出来了
     */
    public record Result(Status status, String mergedSha, String message,
                         String sourceSha, String preMergeSha,
                         java.util.List<String> touchedPaths, java.util.List<String> collisionPaths,
                         boolean touchedKnown) {

        /** 兼容构造：不带 touchedPaths 明细（多数调用点不关心这件事）。 */
        public Result(Status status, String mergedSha, String message) {
            this(status, mergedSha, message, null, null,
                    java.util.List.of(), java.util.List.of(), false);
        }

        /** 不带触碰清单、但带两个 sha（`GT-13②④` 的成功路径）。 */
        public Result(Status status, String mergedSha, String message,
                      String sourceSha, String preMergeSha) {
            this(status, mergedSha, message, sourceSha, preMergeSha,
                    java.util.List.of(), java.util.List.of(), false);
        }

        public boolean ok() {
            return status == Status.MERGED || status == Status.ALREADY_MERGED;
        }

        static Result of(Status status, String message) {
            return new Result(status, null, message);
        }

        /** 带上 touchedPaths 明细（成功路径用；失败路径保留三参构造，避免把「没算」说成「算空了」）。 */
        Result withTouched(java.util.List<String> touched, java.util.List<String> collision) {
            return new Result(status, mergedSha, message, sourceSha, preMergeSha,
                    touched, collision, true);
        }
    }

    /**
     * 把执行者分支合入任务分支（<b>只在子任务 DONE 且审核通过后调用</b>）。
     *
     * <p><b>调用前置条件</b>（本类不校验，因为「审核通过」是调用方的领域知识）：</p>
     * <ol>
     *   <li>子任务已 {@code DONE}；</li>
     *   <li><b>审核已通过</b>——漏了这条不会报错，只会让未过审代码进入任务分支，
     *       下游 clone 即得，审核形同虚设；</li>
     *   <li>{@code sourceBranch} 是执行者分支（{@code helloai/t{..}-s{..}-a{n}}）。</li>
     * </ol>
     *
     * @param repoDir      本地任务仓库
     * @param sourceBranch 执行者分支短名
     * @param taskBranch   任务分支短名（{@code helloai/t{taskId}}；不存在则从当前 HEAD 建）
     * @param taskId       任务 ID（<b>只用于选锁</b>，不参与 git 操作）
     * @return 结论（不抛异常）
     */
    public Result mergeExecutorIntoTask(Path repoDir, String sourceBranch, String taskBranch, long taskId) {
        if (!gitProperties.isEnabled()) {
            return Result.of(Status.FAILED, "git 能力未启用（helloai.git.enabled=false）");
        }
        if (repoDir == null) {
            return Result.of(Status.FAILED, "仓库目录为空");
        }
        if (!GitPublishPolicy.isExecutorBranch(sourceBranch)) {
            return Result.of(Status.FAILED, "源分支不是执行者分支: " + sourceBranch
                    + "（只允许 helloai/t{..}-s{..}-a{n} 形态；任务分支之间不合并）");
        }
        if (!GitPublishPolicy.isTaskBranch(taskBranch)) {
            return Result.of(Status.FAILED, "目标分支不是任务分支: " + taskBranch
                    + "（不允许合进 master——只有 depth=0 的根任务分支才可直连，那不在本类）");
        }
        // ★进程内锁：把「读状态 → merge → 写结果」串成一段（GT-0 ⑤）
        return withTaskLock(taskId, () -> {
            // ★触碰清单必须**合并前**算，不能合并后补：合并一旦成功，源分支就成了任务分支的
            //   祖先，merge-base(source, task) 立刻退化为 source 自己的 tip ⇒ 差集恒为空。
            //   症状是「touchedKnown=true 但清单为空」——看着像「这支没改文件」，其实算晚了。
            TouchedPaths.Touched mine = null;
            java.util.List<String> collisions = java.util.List.of();
            if (GitPublishPolicy.isExecutorBranch(sourceBranch)) {
                String base = TouchedPaths.mergeBase(repoDir, sourceBranch, taskBranch);
                if (base != null) {
                    mine = TouchedPaths.of(repoDir, sourceBranch, base);
                    if (mine.known()) {
                        collisions = TouchedPaths.intersect(
                                mine, TouchedPaths.of(repoDir, taskBranch, base));
                    }
                } else {
                    log.debug("无法算触碰清单（浅克隆下 merge-base 无解，已预期）: {} vs {}",
                            sourceBranch, taskBranch);
                }
            }
            Result result = doMerge(repoDir, sourceBranch, taskBranch);
            // 只挂信息、不改判定；失败路径也挂——冲突时最需要知道撞的是哪些文件
            return mine != null && mine.known()
                    ? result.withTouched(mine.paths(), collisions)
                    : result;
        });
    }

    /**
     * 在任务级锁内执行一段动作（`GT-13④`：合并 → 验收 → 发布全程串行）。
     *
     * <p><b>为什么锁要扩到验收与发布</b>：只锁合并时，T1 合并完去跑验收（默认最长 300s），
     * T2 在此期间合并推进任务分支；T1 验收通过的其实是「T2 合入前的工作区」或反之——
     * 验证与发布交叉，{@code verifiedSha != tip} 的窗口由锁本身产生。扩到全程后，
     * 同任务后续审批最多排队约「验收超时 + merge/publish 耗时」，这是<b>用串行换确定性
     * 接受的代价</b>，不是性能缺陷（改回半程锁即失去「验收与发布不交叉」的保证）。</p>
     *
     * <p><b>可重入</b>：{@link #mergeExecutorIntoTask} 内部也用本锁，外层持锁时再进不出错
     * （{@link ReentrantLock}），故无需拆两把。</p>
     */
    public <T> T withTaskLock(long taskId, java.util.function.Supplier<T> action) {
        ReentrantLock lock = taskLocks.computeIfAbsent(taskId, k -> new ReentrantLock());
        lock.lock();
        boolean dbAcquired = false;
        try {
            // 本地重入：只有最外层（holdCount==1）抢 DB 租约；内层复用同一把本机锁
            if (taskLockService != null && lock.getHoldCount() == 1) {
                taskLockService.acquireOrThrow(taskId);
                dbAcquired = true;
            }
            return action.get();
        } finally {
            try {
                // 仍只在最外层释放 DB 租约（先在本地 unlock 前判断 holdCount==1）
                if (dbAcquired && lock.getHoldCount() == 1) {
                    taskLockService.release(taskId);
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * {@code ancestorSha} 是否为 {@code descendantSha} 的祖先（`GT-13②` 的 reviewedSha 断言）。
     *
     * <p><b>为什么用祖先判断而不是等值</b>：审核对象是执行者分支、发布对象是合并后的任务分支
     * tip——产生 merge 提交时两者<b>永远不等</b>（只有快进才相等）。按等值实现会把正常的多子
     * 任务串行合并全部误拦。真正「验的 sha 就是发的 sha」留给 `GT-15` 的候选集成。</p>
     *
     * <p><b>解析失败 = 非祖先</b>（fail-close）：解析不了就无法证明「发布内容经过审核」，
     * 此时放行等于把断言降级成装饰。</p>
     */
    public boolean isAncestor(Path repoDir, String ancestorSha, String descendantSha) {
        if (repoDir == null || ancestorSha == null || ancestorSha.isBlank()
                || descendantSha == null || descendantSha.isBlank()) {
            return false;
        }
        try (Git git = Git.open(repoDir.toFile());
             org.eclipse.jgit.revwalk.RevWalk walk =
                     new org.eclipse.jgit.revwalk.RevWalk(git.getRepository())) {
            org.eclipse.jgit.revwalk.RevCommit ancestor =
                    walk.parseCommit(ObjectId.fromString(ancestorSha));
            org.eclipse.jgit.revwalk.RevCommit descendant =
                    walk.parseCommit(ObjectId.fromString(descendantSha));
            return walk.isMergedInto(ancestor, descendant);
        } catch (Exception e) {
            log.warn("判断提交祖先关系失败（按非祖先处置，fail-close）: dir={}, ancestor={}, descendant={}, err={}",
                    repoDir, ancestorSha, descendantSha, e.toString());
            return false;
        }
    }

    /**
     * 把任务分支回退到本次合并前的 tip（`GT-13④`，验收 / 发布失败后调用）。
     *
     * <p><b>为什么必须连工作区一起 reset</b>：只回退 ref 会留下合并后的脏工作树，
     * 下一次验收看到的是上一轮残留、下一次合并会因工作区脏被拒绝（或被误判成执行方未提交）。
     * 故 HEAD 在任务分支上时用 {@code reset(HARD)}；不在时只回退 ref（工作区本来就没被
     * 那次合并触及）。<b>执行者分支不动</b>——它是失败证据，删掉就无法归因。</p>
     *
     * @return 回退结论（不抛异常）
     */
    public RollbackResult rollbackTaskBranch(Path repoDir, String taskBranch, String preMergeSha) {
        if (repoDir == null) {
            return new RollbackResult(false, "仓库目录为空");
        }
        if (preMergeSha == null || preMergeSha.isBlank()) {
            return new RollbackResult(false, "本次合并前任务分支不存在，无回退基线");
        }
        if (!GitPublishPolicy.isTaskBranch(taskBranch)) {
            return new RollbackResult(false, "目标不是任务分支，拒绝回退: " + taskBranch);
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            if (taskBranch.equals(repository.getBranch())) {
                git.reset()
                        .setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD)
                        .setRef(preMergeSha)
                        .call();
            } else {
                RefUpdate update = repository.updateRef(Constants.R_HEADS + taskBranch);
                update.setNewObjectId(ObjectId.fromString(preMergeSha));
                update.setForceUpdate(true);
                update.setRefLogMessage("rollback " + taskBranch + " to " + preMergeSha, false);
                RefUpdate.Result result = update.update();
                if (result == RefUpdate.Result.REJECTED
                        || result == RefUpdate.Result.LOCK_FAILURE
                        || result == RefUpdate.Result.IO_FAILURE) {
                    return new RollbackResult(false, "回退 ref 被拒绝（result=" + result + "）");
                }
            }
            log.info("任务分支已回退: branch={}, to={}, dir={}", taskBranch, preMergeSha, repoDir);
            return new RollbackResult(true, "任务分支 " + taskBranch + " 已回退到 " + preMergeSha);
        } catch (IOException | org.eclipse.jgit.api.errors.GitAPIException | RuntimeException e) {
            log.warn("任务分支回退失败: dir={}, branch={}, to={}, err={}",
                    repoDir, taskBranch, preMergeSha, e.toString());
            return new RollbackResult(false,
                    "回退异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 回退结论（{@code ok=false} 时调用方仍须挂人工标记，并带上失败原因）。 */
    public record RollbackResult(boolean ok, String message) {
    }

    // ------------------------------------------------------------------ GT-8 丙形态：跨仓库搬运

    /**
     * 把执行方独立 clone 里的分支取进平台仓（`GT-8` 丙形态的<b>必需胶水</b>）。
     *
     * <h3>★为什么必需：clone 一分开，「提交」和「合并」就不在同一个仓库里了</h3>
     * <p>丙形态下每个子任务在自己的 {@code exec/s{subId}/repo} 里写文件、由平台在<b>那里</b>
     * 代提交到 {@code a{n}}；而合并发生在平台仓（任务级目录 {@code workspace-{W}/repo}，
     * 存量任务为 {@code task-{T}/repo}）。两条分支分属两个仓库、
     * 两套 ref ⇒ 不搬过来的话 {@link #mergeExecutorIntoTask} 会返回
     * {@code SOURCE_MISSING}（「执行方没提交」），而归因<b>完全错</b>——它明明提交了。</p>
     *
     * <h3>为什么用「本地路径 fetch」而不是从远端再拉一次</h3>
     * <p>执行方 clone 是平台自己建的本地目录，{@code setRemote}-到本地路径即可搬运对象；
     * 走远端要多一次 6.5s 网络往返（`GT-0` ③）+ 一次认证，且内部 LLM 的 {@code a{n}}
     * <b>根本不在远端</b>（只发布任务分支）。</p>
     *
     * <h3>为什么搬完必须校验 landed</h3>
     * <p>{@code fetch} 成功但 refspec 写错时，JGit 会静默只更新 {@code FETCH_HEAD} 而不建
     * 本地分支 —— 之后 merge 报 {@code SOURCE_MISSING}，看起来仍像「没提交」。故搬运后
     * <b>显式回读目标 ref</b>，取不到即失败并带出 refspec 原文。</p>
     *
     * @param platformRepo 平台仓目录（合并执行点）
     * @param sourceRepo   执行方 clone 目录（提交所在处）
     * @param branch       要搬运的分支短名（{@code helloai/t{..}-s{..}-a{n}}）
     * @return 结论；{@code ok()} 为 false 表示搬运失败（<b>不得</b>继续 merge）
     */
    public FetchResult fetchFrom(Path platformRepo, Path sourceRepo, String branch) {
        if (!gitProperties.isEnabled()) {
            return FetchResult.fail("git 能力未启用（helloai.git.enabled=false）");
        }
        if (platformRepo == null || sourceRepo == null) {
            return FetchResult.fail("仓库目录为空（platform=" + platformRepo + ", source=" + sourceRepo + "）");
        }
        if (!GitPublishPolicy.isExecutorBranch(branch)) {
            return FetchResult.fail("只搬运执行者分支: " + branch);
        }
        if (!sourceRepo.toFile().isDirectory()) {
            return FetchResult.fail("执行方工作区不存在: " + sourceRepo);
        }
        String refSpec = "+" + Constants.R_HEADS + branch + ":" + Constants.R_HEADS + branch;
        try (Git git = Git.open(platformRepo.toFile())) {
            git.fetch()
                    // 本地路径远端：不设则 JGit 会去找 origin（不存在即抛，且报错指向「远端配置」）
                    .setRemote(sourceRepo.toUri().toString())
                    .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(refSpec))
                    .setTimeout(FETCH_TIMEOUT_SECONDS)
                    .call();
            ObjectId landed = git.getRepository().resolve(Constants.R_HEADS + branch);
            if (landed == null) {
                // fetch 「成功」但 ref 没落地 ⇒ refspec 写错 / 分支在源仓不存在。两种都不报错，
                // 只能靠这次回读把「看起来搬好了」变成一次明确失败
                return FetchResult.fail("fetch 已执行但目标分支未落地（refspec=" + refSpec
                        + "）——请核对源仓是否真有该分支");
            }
            log.info("已从执行方工作区取回分支: from={}, branch={}, sha={}",
                    sourceRepo, branch, landed.getName());
            return new FetchResult(true, "已取回 " + branch + "@" + landed.getName(), landed.getName());
        } catch (IOException | org.eclipse.jgit.api.errors.GitAPIException | RuntimeException e) {
            return FetchResult.fail("从执行方工作区取回失败（" + sourceRepo + " → " + platformRepo
                    + "）: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 跨仓库搬运的结论。
     *
     * @param ok     是否成功
     * @param message 人可读说明（失败时是唯一线索）
     * @param sha    落地后平台仓里该分支的 tip（{@code ok=false} 时为 {@code null}）
     */
    public record FetchResult(boolean ok, String message, String sha) {

        static FetchResult fail(String message) {
            return new FetchResult(false, message, null);
        }
    }

    private Result doMerge(Path repoDir, String sourceBranch, String taskBranch) {
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            Ref source = repository.exactRef(Constants.R_HEADS + sourceBranch);
            if (source == null || source.getObjectId() == null) {
                return Result.of(Status.SOURCE_MISSING, "本地不存在执行者分支 " + sourceBranch);
            }
            String sourceSha = source.getObjectId().getName();
            Ref target = repository.exactRef(Constants.R_HEADS + taskBranch);
            // ★pre-merge tip 就是回退目标（`GT-13④`）：取的是「本次合并前」的任务分支，
            //   不是 baseSha——同任务前面已通过的子任务提交不能被一起丢掉。
            String targetSha = target == null || target.getObjectId() == null
                    ? null : target.getObjectId().getName();
            if (sourceSha.equals(targetSha)) {
                return new Result(Status.ALREADY_MERGED, targetSha,
                        "执行者分支 tip 与任务分支相同，无需合并: " + sourceBranch,
                        sourceSha, targetSha);
            }
            // 任务分支还不存在：直接从执行者分支建（等价快进），不必走 merge。
            // 这里只改 ref、不动工作区——调用方随后若要在此分支上继续，需自行 checkout。
            if (targetSha == null) {
                RefUpdate update = repository.updateRef(Constants.R_HEADS + taskBranch);
                update.setNewObjectId(source.getObjectId());
                // setRefLogMessage 返回 void（不是 builder），不能链式调用
                update.setRefLogMessage("init task branch from " + sourceBranch, false);
                update.update();
                String sha = source.getObjectId().getName();
                log.info("任务分支自执行者分支建立: task={}, from={}, sha={}", taskBranch, sourceBranch, sha);
                // preMergeSha=null：本次合并前任务分支不存在，失败时无回退基线（`GT-13④`）
                return new Result(Status.MERGED, sha, "任务分支新建于 " + sourceBranch + " 的 tip",
                        sourceSha, null);
            }

            // ★必须先 checkout 到任务分支：MergeCommand 永远合并到「当前 HEAD」，
            //   而不是 include() 的入参。不切分支的话，它会把 sourceBranch 合并到
            //   当时的 HEAD（通常是执行者分支自己）⇒ 结论是 ALREADY_UP_TO_DATE，
            //   任务分支一点没动，而返回值说成功。这个错不报任何异常。
            String originalBranch = repository.getBranch();
            boolean switched = !taskBranch.equals(originalBranch);
            if (switched) {
                // 工作区脏时 checkout 会失败或覆盖改动 ⇒ 先问，脏就拒绝（不 stash、不丢弃）
                if (!git.status().call().isClean()) {
                    return Result.of(Status.FAILED,
                            "工作区有未提交改动，拒绝切换分支以执行合并（不自动 stash——"
                                    + "那会让「上次执行的产物去哪了」不可归因）: dir=" + repoDir);
                }
                git.checkout().setName(taskBranch).call();
            }
            try {
                MergeResult result = git.merge()
                        .include(source.getObjectId())
                        // ★禁用 squash：会压掉 merge-base，层级不可回溯（GT-8）
                        .setSquash(false)
                        .setCommit(true)
                        .setMessage("merge " + sourceBranch + " into " + taskBranch)
                        .call();
                MergeResult.MergeStatus status = result.getMergeStatus();
                if (status == MergeResult.MergeStatus.MERGED
                        || status == MergeResult.MergeStatus.FAST_FORWARD
                        || status == MergeResult.MergeStatus.ALREADY_UP_TO_DATE) {
                    ObjectId merged = repository.resolve(Constants.R_HEADS + taskBranch);
                    String mergedSha = merged == null ? null : merged.getName();
                    log.info("合并完成: {} -> {}, status={}, sha={}",
                            sourceBranch, taskBranch, status, mergedSha);
                    if (status == MergeResult.MergeStatus.ALREADY_UP_TO_DATE) {
                        return new Result(Status.ALREADY_MERGED, mergedSha, "已包含该提交",
                                sourceSha, targetSha);
                    }
                    return new Result(Status.MERGED, mergedSha, "合并完成（" + status + "）",
                            sourceSha, targetSha);
                }
                // 冲突：MergeCommand 已把冲突写进工作区 ⇒ 必须中止，把仓库还原到合并前
                // （留着冲突态会让下一次 merge 无条件失败，且执行者会看到一堆冲突标记）
                if (status == MergeResult.MergeStatus.CONFLICTING
                        || status == MergeResult.MergeStatus.FAILED) {
                    abortMergeQuietly(git, repoDir);
                    log.warn("合并冲突已中止: {} -> {}, status={}, conflicts={}",
                            sourceBranch, taskBranch, status, result.getConflicts());
                    return Result.of(Status.CONFLICT,
                            "合并冲突（已中止，仓库回到合并前状态）: " + sourceBranch + " -> " + taskBranch
                                    + "，冲突路径="
                                    + (result.getConflicts() == null ? "未报告" : result.getConflicts().keySet()));
                }
                return Result.of(Status.FAILED, "合并未成功（status=" + status + "）");
            } finally {
                // 恢复到调用前的分支：调用方（代提交 / 审计）假设工作区停在它留下的分支上，
                // 平台单方面把 HEAD 换走会让后续的 diff 基线静默错位
                if (switched) {
                    try {
                        git.checkout().setName(originalBranch).call();
                    } catch (org.eclipse.jgit.api.errors.GitAPIException | RuntimeException e) {
                        log.warn("合并后切回原分支失败（工作区可能停在被合并的分支）: from={}, to={}, err={}",
                                taskBranch, originalBranch, e.toString());
                    }
                }
            }
        } catch (IOException | org.eclipse.jgit.api.errors.GitAPIException | RuntimeException e) {
            abortMergeQuietly(null, repoDir);
            log.warn("合并异常: dir={}, {} -> {}, err={}", repoDir, sourceBranch, taskBranch, e.toString());
            return Result.of(Status.FAILED, "合并异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 中止进行中的 merge（失败静默，但留 debug）。
     *
     * <p>不抛异常：调用它时我们已经在处理一个失败了，再抛一个只会盖掉真正的原因。</p>
     */
    private static void abortMergeQuietly(Git git, Path repoDir) {
        try {
            Git handle = git;
            boolean close = false;
            if (handle == null) {
                handle = Git.open(repoDir.toFile());
                close = true;
            }
            try {
                // RepositoryState 是 org.eclipse.jgit.lib 下的顶层枚举（不是 Repository 的内部类）
                RepositoryState state = handle.getRepository().getRepositoryState();
                if (state == RepositoryState.MERGING
                        || state == RepositoryState.MERGING_RESOLVED) {
                    handle.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).call();
                }
            } finally {
                if (close) {
                    handle.close();
                }
            }
        } catch (IOException | org.eclipse.jgit.api.errors.GitAPIException | RuntimeException e) {
            log.debug("中止 merge 时失败（已尽力）: dir={}, err={}", repoDir, e.toString());
        }
    }
}