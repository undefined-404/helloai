package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.PushCommand;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 平台侧远端读写通道（`GT-12A` 前进 / `GT-12B` 发布）——<b>写前 fetch 的唯一实现</b>。
 *
 * <h2>为什么 A 与 B 必须在同一个类里</h2>
 * <p>计划里把这条写成硬要求：{@code A}（远端 → 平台）与 {@code B}（平台 → 远端）的
 * 「写前必 fetch」若是两段各自实现的代码，最可能的分叉形态是
 * <b>A 判了 {@code getStatus()}、B 只 catch 异常</b>——于是 A 的测试全绿、B 静默失败。
 * 故两者共用 {@link #fetchInto} 与 {@link #evaluate}，规则只表达一次。</p>
 *
 * <h2>★本类最核心的一条：成功判定不能靠「没抛异常」</h2>
 * <p>`GT-0` ⑥ 实测：非快进的 push 在 {@code setForceUpdate(false)} 下
 * <b>{@code call()} 正常返回、不抛任何异常</b>，只有逐条检查
 * {@link RemoteRefUpdate#getStatus()} 才能看到 {@code REJECTED_NONFASTFORWARD}
 * （此时 {@code msg} 为空、{@code expectedOld}/{@code new} 都有值，远端 ref 未被改动）。
 * 原生 {@code git push} 同样打印 {@code ! [rejected]} 而 {@code RC=0}。</p>
 * <p>⇒ 「{@code try} 包住 {@code push()}、{@code catch} 里记一条日志」这种写法会把失败当成功，
 * 且<b>远端一点没动</b>——{@code GT-8} 的合并队列会基于过时的
 * 远端状态继续决策。故 {@link #publish} 的返回值<b>不是</b>「有没有异常」，
 * 而是逐条 {@code status} 的判定结果。</p>
 *
 * <h2>术语纪律</h2>
 * <p>平台↔远端一律称<b>「发布」（publish，单向）</b>，<b>禁用「同步」（sync）</b>——
 * 「同步」暗示双向，而双向写同名 ref 正是 {@code research §7.9.1} 分叉的成因。</p>
 */
@Component
public class GitRemoteGateway {

    private static final Logger log = LoggerFactory.getLogger(GitRemoteGateway.class);

    /** 远端名：与 JGit clone 默认一致，不另起名字（另起会让本地 ref 与既有仓库对不上）。 */
    private static final String REMOTE = Constants.DEFAULT_REMOTE_NAME;

    /** fetch 超时（秒）：与 clone 同档，弱网兜底。 */
    private static final int NETWORK_TIMEOUT_SECONDS = 120;

    private final GitProperties gitProperties;
    private final GitCredentialsProvider credentialsProvider;

    public GitRemoteGateway(GitProperties gitProperties, GitCredentialsProvider credentialsProvider) {
        this.gitProperties = gitProperties;
        this.credentialsProvider = credentialsProvider;
    }

    // ------------------------------------------------------------------ 结果类型

    /**
     * 前置取远端的结果。
     *
     * @param ok       是否可用（fetch 成功）
     * @param message  人可读原因（失败时是排障唯一线索）
     * @param remoteRefs fetch 后远端所有 {@code refs/heads/*} 的 sha（<b>已是刷新的真实值</b>）
     */
    public record FetchResult(boolean ok, String message, Map<String, String> remoteRefs,
                              GitTransportErrors.Kind kind) {

        static FetchResult ok(Map<String, String> refs) {
            return new FetchResult(true, "fetch 完成", refs, null);
        }

        static FetchResult fail(String message) {
            return new FetchResult(false, message, Map.of(), null);
        }

        static FetchResult fail(String message, GitTransportErrors.Kind kind) {
            return new FetchResult(false, message, Map.of(), kind);
        }
    }

    /** 单条 ref 的发布结论。 */
    public enum PublishStatus {
        /** 远端已经指向该提交（幂等重投的正常形态，<b>算成功</b>）。 */
        UP_TO_DATE,
        /** 本次推进成功。 */
        PUBLISHED,
        /** 远端已前进 / 非快进 ⇒ 被拒。 */
        REJECTED_NON_FAST_FORWARD,
        /** 远端不存在该 ref 且不允许新建（本实现不允许——见 {@link #publish}）。 */
        REJECTED_REMOTE_REF_MISSING,
        /** ref 不在 {@code helloai/} 命名空间内（越权推送，静态+运行双重拦截）。 */
        REJECTED_NOT_ALLOWED_NAMESPACE,
        /** 其他失败（权限 / 网络 / 钩子拒绝），带原始 status 原文。 */
        REJECTED_OTHER
    }

    /**
     * 发布结论。
     *
     * @param ok     是否全部成功（<b>只有全部 {@code OK}/{@code UP_TO_DATE} 才为 true</b>）
     * @param status 总体状态（取最严重的一条；全成功时 {@code PUBLISHED} 或 {@code UP_TO_DATE}）
     * @param detail 逐条结果（ref 名 → 状态），便于定位是哪一条被拒
     * @param message 人可读原因（失败时含 JGit 的 status 原文，<b>不是空字符串</b>）
     */
    public record PublishResult(boolean ok, PublishStatus status,
                                Map<String, PublishStatus> detail, String message,
                                GitTransportErrors.Kind kind) {

        static PublishResult fail(PublishStatus status, String message) {
            return new PublishResult(false, status, Map.of(), message, null);
        }

        static PublishResult fail(PublishStatus status, String message, GitTransportErrors.Kind kind) {
            return new PublishResult(false, status, Map.of(), message, kind);
        }
    }

    // ------------------------------------------------------------------ A 前进（远端 → 平台）

    /**
     * 取远端（`GT-12A` 的前半）：把 {@code refs/remotes/origin/*} 刷新到最新。
     *
     * <p><b>为什么不直接读 {@code refs/remotes/origin/*} 就完了</b>：那是<b>上一次 fetch 的缓存</b>，
     * 外部 agent 刚推到远端的分支在平台 fetch 之前根本不在本地。用缓存做「远端现在有什么」的
     * 判断，等于拿旧数据做决策——而决策结果是「要不要发布」，错了就是覆盖别人的提交或漏发。</p>
     *
     * <p><b>{@code setRemoveDeletedRefs(true)}</b>：远端删掉的分支本地也要消失，否则
     * 「远端已不存在」与「远端有但没取到」在本地看起来一样，序号推导会把已删分支算进去。</p>
     *
     * @param repoDir 本地仓库目录（必须是已 clone 的工作区）
     * @return 结果（不抛异常：失败也是结果）
     */
    public FetchResult fetchInto(Path repoDir) {
        return fetchInto(repoDir, null);
    }

    /** 带凭据覆盖的 fetch（`G-060`：会话级 token 只作用于本次命令）。 */
    public FetchResult fetchInto(Path repoDir,
                                 org.eclipse.jgit.transport.CredentialsProvider override) {
        if (repoDir == null) {
            return FetchResult.fail("仓库目录为空（调用前须先确保仓库就位）");
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            String remoteUrl = remoteUrlOf(repository);
            if (remoteUrl == null) {
                return FetchResult.fail("本地仓库没有配置远端 origin，无法 fetch（task 声明的 repoUrl 未落到 git config）");
            }
            credentialsProvider.applyTo(
                            git.fetch()
                                    .setRemote(REMOTE)
                                    // 显式 refspec：**防御性**，不是当前缺陷的修复。
                                    // ★实测订正（2026-11-28）：JGit 的 `setCloneAllBranches(false)`
                                    //   **不会**把 refspec 收窄成单条（git CLI 的 `--single-branch`
                                    //   才会），它仍写 `+refs/heads/*:refs/remotes/origin/*`。
                                    //   故删掉这三行后本类 19 例仍然全绿——它现在**没有**在补任何东西。
                                    //   保留它的理由只有一条：取回结果不该依赖「clone 时恰好写了通配
                                    //   refspec」这个巧合。若将来换 CLI 形态克隆、或有人为了省流量
                                    //   把 refspec 收窄，这里不会跟着静默漏掉 helloai/* 的分支
                                    //   （症状会是 fastForwardTo 恒报「远端不存在该分支」）。
                                    .setRefSpecs(new RefSpec(
                                            "+" + Constants.R_HEADS + "*:" + Constants.R_REMOTES + REMOTE + "/*"))
                                    .setRemoveDeletedRefs(true)
                                    .setTimeout(NETWORK_TIMEOUT_SECONDS),
                            remoteUrl, override)
                    .call();
            Map<String, String> refs = listRemoteTracking(repository);
            log.debug("fetch 完成: dir={}, remoteBranches={}", repoDir, refs.size());
            return FetchResult.ok(refs);
        } catch (IOException | GitAPIException | RuntimeException e) {
            // 认证失败要点名凭证：与 clone / ls-remote 同一条口径
            String hint = GitCredentialsProvider.isAuthenticationFailure(e)
                    ? "（凭证问题，重试不会自愈：核对 helloai.git.credentials 与环境变量）" : "";
            log.warn("fetch 失败: dir={}, cause={}", repoDir, e.toString());
            return FetchResult.fail("fetch 失败" + hint + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(),
                    GitTransportErrors.classify(e));
        }
    }

    /**
     * 把远端某个<b>分支</b>落到本地 {@code refs/heads/{branch}}（`GT-9` 的前置：取回执行者分支）。
     *
     * <h3>★为什么需要单独一个方法（这是外部 agent 路径的必要一环）</h3>
     * <p>提交可能只在远端：外部 agent 在自己机器上把 {@code helloai/t{T}-s{S}-a{n}} 推上来，
     * 平台侧从来没有过这条本地分支。而 {@code GitMergeCoordinator#doMerge} 只读
     * <b>本地</b> {@code refs/heads/{branch}} ⇒ 取不回来时它返回 {@code SOURCE_MISSING}，
     * 那个 status 的语义是「执行方没提交」，与事实<b>完全相反</b>。</p>
     *
     * <p>{@link #fetchInto} 只写 {@code refs/remotes/origin/*}（跟踪 ref），不建本地分支
     * ——合并读的是 {@code refs/heads}，故还必须在此落下本地 ref。</p>
     *
     * <h3>两条口径</h3>
     * <ol>
     *   <li><b>本地已存在就不动它</b>：本地那份可能是平台自己写的（内部 LLM 经
     *       {@code ExecutorCommitService} 直接提交到本仓），用远端覆盖会把平台刚写的提交丢掉。
     *       返回 {@code ALREADY_LOCAL}，由调用方决定是否需要比对。</li>
     *   <li><b>只认远端跟踪 ref，不按名字猜</b>：先 {@code fetch} 出 {@code origin/{branch}}，
     *       再 {@code update-ref} 指过去；取不到跟踪 ref 说明远端确实没有，返回失败并带出
     *       分支名——<b>绝不</b>回落到「用某个别的分支凑一个」。</li>
     * </ol>
     *
     * @param repoDir    平台任务仓库
     * @param branchName 分支短名（执行者分支或任务分支）
     * @return 结论；{@code ok()=false} 时调用方<b>不得</b>继续合并（否则又变成「未提交」的错误归因）
     */
    public BranchFetchResult fetchBranch(Path repoDir, String branchName) {
        return fetchBranch(repoDir, branchName, false);
    }

    /**
     * review 前取回外部执行者分支：<b>允许覆盖本地同名 ref</b> 并更新工作区。
     *
     * <p><b>为什么不能复用 {@link #fetchBranch}</b>：外部 agent 的 exec clone 在派发时
     * 已有一条落在 base 的本地执行者分支；默认 fetch 看到本地已有就直接返回
     * {@code ALREADY_LOCAL}，永远取不到远端提交。这不是「平台自己写过的提交」，
     * 而是平台为执行者准备的占位 ref，review 副本覆盖它是安全的。</p>
     *
     * <p>仍只用于 <b>exec clone 的 review 副本</b>；任务分支 / 平台仓不得走本方法。</p>
     */
    public BranchFetchResult fetchBranchForReview(Path repoDir, String branchName) {
        return fetchBranch(repoDir, branchName, true, null);
    }

    /**
     * review 前从<b>显式远端 URL</b> 取回外部执行者分支。
     *
     * <p><b>为什么不能用 exec clone 的 origin</b>：外部任务的 exec clone 是从平台本地镜像
     * clone 的，origin 指向平台任务级目录（{@code {root}/workspace-{W}/repo}，存量任务为
     * {@code {root}/task-{T}/repo}），那里永远只有 base；外部 agent 的提交
     * 只在 `gitDispatch.repoUrl` 指向的真实远端。必须按载荷里的 repoUrl fetch。</p>
     */
    public BranchFetchResult fetchBranchForReviewFromRemote(Path repoDir, String remoteUrl, String branchName) {
        if (remoteUrl == null || remoteUrl.isBlank()) {
            return BranchFetchResult.fail(BranchFetchStatus.FAILED, "远端地址为空，无法取回执行者分支");
        }
        return fetchBranch(repoDir, branchName, true, remoteUrl);
    }

    private BranchFetchResult fetchBranch(Path repoDir, String branchName, boolean overwriteLocal) {
        return fetchBranch(repoDir, branchName, overwriteLocal, null);
    }

    private BranchFetchResult fetchBranch(Path repoDir, String branchName, boolean overwriteLocal,
                                          String remoteUrlOverride) {
        if (repoDir == null) {
            return BranchFetchResult.fail(BranchFetchStatus.FAILED, "仓库目录为空");
        }
        if (branchName == null || branchName.isBlank()) {
            return BranchFetchResult.fail(BranchFetchStatus.FAILED, "分支名为空");
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            String remoteUrl = remoteUrlOverride != null && !remoteUrlOverride.isBlank()
                    ? remoteUrlOverride
                    : remoteUrlOf(repository);
            if (remoteUrl == null) {
                return BranchFetchResult.fail(BranchFetchStatus.FAILED,
                        "本地仓库没有配置远端 origin，无法取回分支");
            }
            // 本地已有 ⇒ 平台自己写过，不许覆盖（review 副本显式允许覆盖）
            Ref local = repository.exactRef(Constants.R_HEADS + branchName);
            if (!overwriteLocal && local != null && local.getObjectId() != null) {
                return BranchFetchResult.alreadyLocal(local.getObjectId().getName());
            }
            String trackingRef = Constants.R_REMOTES + REMOTE + "/" + branchName;
            credentialsProvider.applyTo(
                            git.fetch()
                                    .setRemote(remoteUrlOverride != null && !remoteUrlOverride.isBlank()
                                            ? remoteUrlOverride : REMOTE)
                                    .setRefSpecs(new RefSpec("+" + Constants.R_HEADS + branchName
                                            + ":" + trackingRef))
                                    .setTimeout(NETWORK_TIMEOUT_SECONDS),
                            remoteUrl)
                    .call();
            Ref tracking = repository.exactRef(trackingRef);
            if (tracking == null || tracking.getObjectId() == null) {
                // 「远端没有这条分支」与「fetch 失败」在本地看起来一样，但此处 fetch 已成功返回
                return BranchFetchResult.fail(BranchFetchStatus.REMOTE_ABSENT,
                        "远端不存在分支 " + REMOTE + "/" + branchName + "（fetch 已完成，结论可信）");
            }
            RefUpdate update = repository.updateRef(Constants.R_HEADS + branchName);
            update.setNewObjectId(tracking.getObjectId());
            update.setForceUpdate(overwriteLocal);
            update.setRefLogMessage("fetch " + branchName + " from " + REMOTE, false);
            RefUpdate.Result result = update.update();
            if (result != RefUpdate.Result.NEW && result != RefUpdate.Result.FORCED
                    && result != RefUpdate.Result.FAST_FORWARD
                    && result != RefUpdate.Result.NO_CHANGE) {
                // 不判 result 就把「没建成」当成功，会让后续 merge 报 SOURCE_MISSING
                // （判据 40 同类：状态码类结果必须逐条判，不能只 catch 异常）
                return BranchFetchResult.fail(BranchFetchStatus.FAILED,
                        "建立本地分支失败: " + branchName + "，refUpdateResult=" + result);
            }
            String sha = tracking.getObjectId().getName();
            log.info("已从远端取回分支并落到本地: branch={}, sha={}", branchName, sha);
            return BranchFetchResult.fetched(sha);
        } catch (IOException | GitAPIException | RuntimeException e) {
            // ★JGit 在「远端没有该 ref」时抛的是 TransportException（文案含
            //   "Remote does not have ... available for fetch"），走的是这条 catch。
            //   若不在这里单独识别，调用方就只能靠匹配文案——那正是上一版的缺陷。
            if (isRemoteRefAbsent(e)) {
                return BranchFetchResult.fail(BranchFetchStatus.REMOTE_ABSENT,
                        "远端不存在分支 " + branchName + "（TransportException 明确报告该 ref 不可取）");
            }
            String hint = GitCredentialsProvider.isAuthenticationFailure(e)
                    ? "（凭证问题，重试不会自愈）" : "";
            log.warn("取回分支失败: dir={}, branch={}, err={}", repoDir, branchName, e.toString());
            return BranchFetchResult.fail(BranchFetchStatus.FAILED,
                    "取回分支 " + branchName + " 失败" + hint + ": "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 异常是否表示「远端没有这条 ref」（区别于网络 / 凭证）。
     *
     * <p>判定依据是 JGit 的固定文案 {@code Remote does not have <ref> available for fetch}
     * （{@code TransportException} 抛出）。这里匹配文案是被迫的——JGit 没有给出独立异常类型
     * 或错误码。故只用于<b>分类</b>，不用它做业务判据：分类错了最坏是记录档位不对，
     * 而调用方的分支处置（是否挂人工介入）由 {@link BranchFetchStatus} 决定，两者同源。</p>
     */
    private static boolean isRemoteRefAbsent(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String msg = t.getMessage();
            if (msg != null && msg.contains("does not have") && msg.contains("available for fetch")) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@link #fetchBranch} 的结论。
     *
     * <p>{@code ALREADY_LOCAL} 与 {@code FETCHED} 都是「本地现在有这条分支」，但含义不同：
     * 前者说明<b>平台自己写过</b>（提交不来自远端），后者说明<b>刚从未知变已知</b>。
     * 合成一个布尔会让排障时分不清「本来就是本地提交」与「刚取回来的」。</p>
     *
     * @param ok      本地现在是否已有该分支
     * @param status  结论档位
     * @param sha     该分支 tip（{@code ok()=false} 时为 {@code null}）
     * @param message 人可读原因
     */
    public record BranchFetchResult(boolean ok, BranchFetchStatus status, String sha, String message) {

        static BranchFetchResult fetched(String sha) {
            return new BranchFetchResult(true, BranchFetchStatus.FETCHED, sha, "已从远端取回并建立本地分支");
        }

        static BranchFetchResult alreadyLocal(String sha) {
            return new BranchFetchResult(true, BranchFetchStatus.ALREADY_LOCAL, sha, "本地已存在该分支，未覆盖");
        }

        static BranchFetchResult fail(BranchFetchStatus status, String message) {
            return new BranchFetchResult(false, status, null, message);
        }

        /**
         * 远端确实没有这条分支（区别于网络 / 凭证失败）。
         *
         * <p><b>为什么必须有这个判定而不是让调用方匹配文案</b>：这两种情形在调用方的处置
         * <b>完全相反</b>——「远端没有」= 执行方真的没提交，属正常空转（{@code NOTHING_TO_SYNC}，
         * 不挂人工介入）；「取回失败」= 平台侧出问题（{@code MERGE_FAILED} + 人工介入）。
         * 早先用 {@code message.contains("远端不存在分支")} 判，而远端缺 ref 时 JGit 抛的是
         * {@code TransportException("Remote does not have ... available for fetch")}，
         * 走的是 catch 分支、文案完全不同 ⇒ 判定永不命中，于是「没交代码」被记成「合并出错」。
         * 用状态位判定，文案怎么改都不会错。</p>
         */
        public boolean remoteAbsent() {
            return status == BranchFetchStatus.REMOTE_ABSENT;
        }
    }

    /** {@link #fetchBranch} 的结论档位。 */
    public enum BranchFetchStatus {
        /** 刚从远端取回并建立了本地分支。 */
        FETCHED,
        /** 本地本来就有（平台自己写的），未改动。 */
        ALREADY_LOCAL,
        /** 远端确实没有这条分支（执行方未提交）。 */
        REMOTE_ABSENT,
        /** 取不到（网络 / 凭证 / 建 ref 失败）。 */
        FAILED
    }

    /**
     * 工作区是否有未提交改动（`GT-12A` 的前置判据）。
     *
     * <p><b>为什么要单独查</b>：{@code 前进} 的实现是「{@code merge} 快进」。若工作区脏，
     * JGit 可能报 {@code CheckoutConflictException}（可辨认），也可能<b>直接覆盖</b>改动
     * （取决于文件是否被本次前进触及）。后者是静默丢产物——故必须在动任何 ref 之前先问。</p>
     *
     * <p><b>为什么不自动 stash</b>：stash 会让「上次执行的产物去哪了」不可归因
     * （计划原文）。有未提交改动就 {@code BLOCKED} 带原因，让人决定。</p>
     *
     * @return 是否有未提交改动；打不开仓库 ⇒ true（<b>保守</b>：宁可阻塞也不要误前进）
     */
    public boolean hasUncommittedChanges(Path repoDir) {
        if (repoDir == null) {
            return true;
        }
        try (Git git = Git.open(repoDir.toFile())) {
            return !git.status().call().isClean();
        } catch (IOException | GitAPIException | RuntimeException e) {
            log.warn("判定工作区是否干净时失败，保守按「有改动」处理: dir={}, err={}",
                    repoDir, e.toString());
            return true;
        }
    }

    /**
     * 把工作区<b>仅快进</b>到远端某个 ref（`GT-12A` 的后半）。
     *
     * <p><b>只接受 {@code FAST_FORWARD}</b>：{@code MERGED}（产生了合并提交）也会被拒——
     * 平台工作区<b>不是</b>一个应该长合并提交的地方，那属于 {@code GT-8} 的合并队列。
     * 在这里允许 merge 会让「平台工作区」变成事实上的合并点，与写者切分冲突。</p>
     *
     * <p><b>调用顺序不可颠倒</b>：{@code fetchInto} → {@code hasUncommittedChanges} → 本方法。
     * 先查脏再 fetch 会漏掉「fetch 期间别人又推了」；先前进再查脏已经晚了。</p>
     *
     * <h3>★必须先把工作区切到目标分支（2026-11-27 修一处静默缺陷）</h3>
     * <p>{@code MergeCommand} <b>永远作用在「当前 HEAD」</b>，不看 {@code include()} 的入参。
     * 原先本方法直接在 {@code HEAD} 上做 FF，而平台工作区的 {@code HEAD} 停在 clone 时那条
     * 分支（通常是 {@code master}，{@code ExecutorCommitService} <b>刻意永不 checkout</b>）⇒
     * 两个后果，都不报错：</p>
     * <ol>
     *   <li><b>{@code master} 被平台推进了</b>——直接违反 {@code GT-8} 写者切分的「{@code master}
     *       归人，平台永不写」；</li>
     *   <li><b>本地任务分支 {@code refs/heads/helloai/t{taskId}} 一点没动</b>——于是调用方回读
     *       分支 tip 拿到的还是旧值，reviewer 看到的仍是旧代码，判「这条没做」，而这正是
     *       {@code GT-12A} 存在的唯一理由。</li>
     * </ol>
     * <p>故顺序改为：<b>先 checkout 到目标分支 → 再 FF 合并</b>。这与
     * {@code GitMergeCoordinator#doMerge} 是同一条结论（那里也留了同样的注释）——
     * 两处都踩过的坑，不要再踩第三次。</p>
     *
     * <p><b>副作用须知</b>：成功后工作区停在目标分支上（而不是调用前那条）。这是<b>有意的</b>——
     * {@code GT-12A} 的目的就是「让 reviewer / 挂进沙箱的目录里看到的是任务分支的代码」，
     * 切回原分支等于把刚取回的代码又藏起来。调用方若依赖「HEAD 不动」，应在调用前自行记录。</p>
     *
     * @param repoDir  本地仓库
     * @param branchName 要前进到的分支短名（如 {@code helloai/t123}）
     * @return 结果（不抛异常）
     */
    public PublishResult fastForwardTo(Path repoDir, String branchName) {
        if (repoDir == null) {
            return PublishResult.fail(PublishStatus.REJECTED_OTHER, "仓库目录为空");
        }
        if (branchName == null || branchName.isBlank()) {
            return PublishResult.fail(PublishStatus.REJECTED_OTHER, "分支名为空");
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            Ref tracking = repository.exactRef(Constants.R_REMOTES + REMOTE + "/" + branchName);
            if (tracking == null || tracking.getObjectId() == null) {
                // 「远端没有这条分支」与「还没 fetch」在本地看起来一样，但此处 fetch 已做过
                return PublishResult.fail(PublishStatus.REJECTED_REMOTE_REF_MISSING,
                        "远端不存在分支 " + REMOTE + "/" + branchName + "（fetch 已完成，结论可信）");
            }
            ObjectId target = tracking.getObjectId();

            // ★第一步：把工作区切到目标分支（见方法头「必须先切分支」）
            Ref local = repository.exactRef(Constants.R_HEADS + branchName);
            ObjectId localTip = local == null ? null : local.getObjectId();
            // 「本地原本没有这条分支、按远端 tip 新建」本身就是一次<b>生效的前进</b>：
            // 此时 HEAD 直接等于 target，若继续走下面的 equals(target) 分支会报 UP_TO_DATE
            // （"工作区已在该提交上"）——那句话在这个场景是假的，工作区原先根本不在这条分支上。
            // 调用方按 ok() 判照样能通过，但时间线与日志会记成「什么都没做」，排障时对不上。
            boolean createdFromRemote = false;
            if (!branchName.equals(repository.getBranch())) {
                if (localTip == null) {
                    // 本地还没有这条分支（例如任务分支只在远端）：从跟踪分支建，纯本地动作。
                    // setStartPoint 只接受 String，传 ObjectId 会编译不过（这里曾写错一次）
                    git.checkout().setCreateBranch(true).setName(branchName)
                            .setStartPoint(target.getName()).call();
                    createdFromRemote = true;
                } else {
                    // 本地已有：切过去，让下面的 FF 作用在它身上
                    git.checkout().setName(branchName).call();
                }
            }
            ObjectId current = repository.resolve(Constants.HEAD);
            if (createdFromRemote || target.equals(current)) {
                return new PublishResult(true, PublishStatus.PUBLISHED,
                        Map.of(branchName, PublishStatus.PUBLISHED),
                        createdFromRemote
                                ? "本地任务分支自远端建立并检出到 " + target.getName()
                                : "工作区已在 " + target.getName() + " 上（无需前进）", null);
            }
            var merge = git.merge()
                    .include(target)
                    // JGit 7.8 的枚举值是 FF_ONLY（不是 git CLI 的 --ff-only 字面）
                    .setFastForward(MergeCommand.FastForwardMode.FF_ONLY)
                    .setCommit(false)
                    .call();
            var status = merge.getMergeStatus();
            if (status == org.eclipse.jgit.api.MergeResult.MergeStatus.FAST_FORWARD) {
                log.info("工作区已快进: branch={}, from={}, to={}",
                        branchName, current == null ? "null" : current.getName(), target.getName());
                return new PublishResult(true, PublishStatus.PUBLISHED,
                        Map.of(branchName, PublishStatus.PUBLISHED),
                        "工作区已前进到 " + target.getName(), null);
            }
            // ALREADY_UP_TO_DATE / 其他：都不接受（只认 FAST_FORWARD）。
            // ALREADY_UP_TO_DATE 在这里的含义是「远端是本地祖先」⇒ 本地<b>领先</b>远端
            // （有尚未发布的任务分支提交），把它「前进」成远端 tip 是<b>后退</b>，绝不能做。
            return PublishResult.fail(PublishStatus.REJECTED_NON_FAST_FORWARD,
                    "工作区无法快进到 " + branchName + "（merge status=" + status
                            + "，本地 tip=" + (current == null ? "null" : current.getName())
                            + "，远端 tip=" + target.getName()
                            + "）。平台工作区不允许产生合并提交（那属 GT-8 合并队列），"
                            + "也不允许后退到比本地更旧的提交（本地可能还有未发布的任务分支提交）；"
                            + "请先解决本地与远端的差异");
        } catch (IOException | GitAPIException | RuntimeException e) {
            log.warn("工作区前进失败: dir={}, branch={}, err={}", repoDir, branchName, e.toString());
            return PublishResult.fail(PublishStatus.REJECTED_OTHER,
                    "工作区前进失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ B 发布（平台 → 远端）

    /**
     * 单向发布一个 ref 到远端（`GT-12B`）。
     *
     * <h3>五条硬约束</h3>
     * <ol>
     *   <li><b>写前必 fetch</b>——先 {@link #fetchInto}，不拿到最新远端状态不做任何判断；</li>
     *   <li><b>只接受快进</b>——{@code setForceUpdate(false)} 且<b>逐条判 status</b>；</li>
     *   <li><b>ref 白名单</b>——目标必在 {@code helloai/} 命名空间内（防越权推 {@code master}）；</li>
     *   <li><b>成功判定遍历 {@code getRemoteUpdates()}</b>——不靠「没抛异常」；</li>
     *   <li><b>{@code UP_TO_DATE} 算成功</b>——幂等重投的正常形态，当成失败会让重试永远失败。</li>
     * </ol>
     *
     * <p><b>为什么不 {@code setForceUpdate(true)} 之后再判</b>：强推会<b>先破坏再检查</b>，
     * 被覆盖的提交当场变为不可达（`GT-0` ⑥ 反证：远端 {@code cat-file -e} RC=128）。
     * 正确顺序是「先判能不能推，再推」。</p>
     *
     * @param repoDir    本地仓库
     * @param branchName 要发布的本地分支短名（须为 {@code helloai/...} 形态）
     * @return 结果（不抛异常：失败也是结果，调用方据此阻塞而非重试）
     */
    public PublishResult publish(Path repoDir, String branchName) {
        return publish(repoDir, branchName, null);
    }

    /** 带凭据覆盖的单向发布（`G-060`：fetch / push 都用会话凭据）。 */
    public PublishResult publish(Path repoDir, String branchName,
                                 org.eclipse.jgit.transport.CredentialsProvider override) {
        if (repoDir == null) {
            return PublishResult.fail(PublishStatus.REJECTED_OTHER, "仓库目录为空");
        }
        if (branchName == null || branchName.isBlank()) {
            return PublishResult.fail(PublishStatus.REJECTED_OTHER, "分支名为空");
        }
        // 越权拦截在 IO 之前：不合法就一个字都不发出去
        if (!GitPublishPolicy.isPublishableRef(branchName)) {
            return PublishResult.fail(PublishStatus.REJECTED_NOT_ALLOWED_NAMESPACE,
                    "拒绝发布非平台命名空间的 ref: " + branchName
                            + "（只允许 helloai/t{taskId} 形态，防止越权推 master）");
        }
        // ★写前必 fetch，且与 GT-12A / 预建分支共用同一段代码
        FetchResult fetched = fetchInto(repoDir, override);
        if (!fetched.ok()) {
            return PublishResult.fail(PublishStatus.REJECTED_OTHER,
                    "发布前 fetch 失败，拒绝在过期状态上决策: " + fetched.message());
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            Ref local = repository.exactRef(Constants.R_HEADS + branchName);
            if (local == null || local.getObjectId() == null) {
                return PublishResult.fail(PublishStatus.REJECTED_OTHER,
                        "本地不存在分支 " + branchName + "，无可发布内容");
            }
            // 已有远端 sha 时说明这些 ref 在 fetch 后确实存在；JGit 的 CAS 由
            // setForceUpdate(false) + 服务端非快进检查保证，不需要在这里再算 expectedOld
            // （算错 expectedOld 反而会让一次正常快进被误拒）
            return pushRef(git, repository, branchName, fetched.remoteRefs().get(branchName), override);
        } catch (IOException | RuntimeException e) {
            String hint = GitCredentialsProvider.isAuthenticationFailure(e)
                    ? "（凭证问题，重试不会自愈）" : "";
            log.warn("发布异常: dir={}, branch={}, err={}", repoDir, branchName, e.toString());
            return PublishResult.fail(PublishStatus.REJECTED_OTHER,
                    "发布抛异常" + hint + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 真正的推送动作（{@code publish} 与 {@link #createRemoteBranch} 共用的唯一实现）。
     *
     * <p><b>本方法只做「推」并判定结果，<ins>不</ins>负责 fetch</b>——调用方必须先自己
     * {@code fetchInto} 并把最新远端 tip 传进来。抽出来是为了让「写前必 fetch + 逐条判 status」
     * 这条纪律只有一个落点：若两处各写一份，最常见的分叉形态是「一处判了 {@code getStatus()}、
     * 一处只 catch 异常」，而后者会静默失败（`GT-0` ⑥）。</p>
     *
     * @param repository 已打开的仓库（<b>不</b>在此关闭）
     * @param git        调用方的 {@link Git} 句柄（<b>不</b>在此关闭，与 repository 同源）
     * @param branchName 分支短名
     * @param remoteTip  <b>fetch 之后</b>该 ref 在远端的 sha；{@code null} ⇒ 远端尚无此 ref
     */
    private PublishResult pushRef(Git git, Repository repository, String branchName, String remoteTip) {
        return pushRef(git, repository, branchName, remoteTip, null);
    }

    private PublishResult pushRef(Git git, Repository repository, String branchName, String remoteTip,
                                  org.eclipse.jgit.transport.CredentialsProvider override) {
        String remoteUrl = remoteUrlOf(repository);
        if (remoteUrl == null) {
            return PublishResult.fail(PublishStatus.REJECTED_OTHER, "本地仓库没有配置远端 origin");
        }
        try {
            RefSpec spec = new RefSpec()
                    .setSource(Constants.R_HEADS + branchName)
                    .setDestination(Constants.R_HEADS + branchName)
                    // ★永不强推：全仓 setForceUpdate(true) 应零命中（架构守卫）
                    .setForceUpdate(false);
            PushCommand command = git.push()
                    .setRemote(REMOTE)
                    .setRefSpecs(spec)
                    .setTimeout(NETWORK_TIMEOUT_SECONDS);
            if (remoteTip == null) {
                log.debug("远端尚无该 ref，本次为首次发布: branch={}", branchName);
            }
            Iterable<PushResult> results = credentialsProvider.applyTo(command, remoteUrl, override).call();
            return evaluate(branchName, results);
        } catch (GitAPIException | RuntimeException e) {
            String hint = GitCredentialsProvider.isAuthenticationFailure(e)
                    ? "（凭证问题，重试不会自愈）" : "";
            log.warn("推送异常: branch={}, err={}", branchName, e.toString());
            return PublishResult.fail(PublishStatus.REJECTED_OTHER,
                    "推送抛异常" + hint + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(),
                    GitTransportErrors.classify(e));
        }
    }

    // ------------------------------------------------------------------ 执行者分支清理 / 归档

    /** 删除远端执行者分支的结论。 */
    public enum DeleteBranchStatus {
        /** 远端分支已删除，并读回确认不存在。 */
        DELETED,
        /** 远端本来就没有该分支（幂等成功）。 */
        REMOTE_ABSENT,
        /** 形态校验拒绝：只允许删执行者分支，任务分支与主干绝不允许。 */
        REJECTED_NOT_ALLOWED,
        /** 网络/凭证/读回失败，不能当成功。 */
        FAILED
    }

    /**
     * 删除远端执行者分支的结果。
     *
     * @param ok       是否达到“远端已不存在”的目标（DELETED / REMOTE_ABSENT）
     * @param status   细分状态
     * @param sha      删除前读到的远端执行者分支 tip（缺失时为 null）
     * @param message  可读原因
     */
    public record DeleteBranchResult(boolean ok, DeleteBranchStatus status, String sha, String message) {
        static DeleteBranchResult fail(DeleteBranchStatus status, String message) {
            return new DeleteBranchResult(false, status, null, message);
        }
    }

    /** 删除远端执行者分支（默认凭据）。 */
    public DeleteBranchResult deleteRemoteBranch(Path repoDir, String branchName) {
        return deleteRemoteBranch(repoDir, branchName, null);
    }

    /**
     * 仅删除执行者分支；先 fetch 确认远端 tip，逐条判 push status，再 fetch 读回确认分支消失。
     *
     * <p>拒绝删除任务分支/主干是硬前置，早于任何网络 IO；远端分支已经不存在按幂等成功处理
     * （调用方可在清理重试/任务终态扫中自然重入）。绝不使用强制推送。</p>
     */
    public DeleteBranchResult deleteRemoteBranch(Path repoDir, String branchName,
                                                 org.eclipse.jgit.transport.CredentialsProvider override) {
        if (repoDir == null) {
            return DeleteBranchResult.fail(DeleteBranchStatus.FAILED, "仓库目录为空，无法删除远端分支");
        }
        if (branchName == null || branchName.isBlank()) {
            return DeleteBranchResult.fail(DeleteBranchStatus.FAILED, "待删除分支名为空");
        }
        if (!GitPublishPolicy.isExecutorBranch(branchName)) {
            return DeleteBranchResult.fail(DeleteBranchStatus.REJECTED_NOT_ALLOWED,
                    "只允许删除执行者分支 helloai/t{id}-s{id}-a{n}，拒绝: " + branchName);
        }
        FetchResult fetched = fetchInto(repoDir, override);
        if (!fetched.ok()) {
            return DeleteBranchResult.fail(DeleteBranchStatus.FAILED,
                    "删除前 fetch 失败，无法确认远端分支: " + fetched.message());
        }
        String sha = fetched.remoteRefs().get(branchName);
        if (sha == null) {
            return new DeleteBranchResult(true, DeleteBranchStatus.REMOTE_ABSENT, null,
                    "远端不存在执行者分支 " + branchName + "（幂等视为已清理）");
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            String remoteUrl = remoteUrlOf(repository);
            if (remoteUrl == null) {
                return DeleteBranchResult.fail(DeleteBranchStatus.FAILED,
                        "本地仓库没有配置远端 origin，无法删除 " + branchName);
            }
            RefSpec deleteSpec = new RefSpec()
                    .setSource(null)
                    .setDestination(Constants.R_HEADS + branchName)
                    .setForceUpdate(false);
            Iterable<PushResult> results = credentialsProvider.applyTo(
                            git.push()
                                    .setRemote(REMOTE)
                                    .setRefSpecs(deleteSpec)
                                    .setTimeout(NETWORK_TIMEOUT_SECONDS),
                            remoteUrl, override)
                    .call();
            String failure = deleteFailure(branchName, results);
            if (failure != null) {
                return DeleteBranchResult.fail(DeleteBranchStatus.FAILED, failure);
            }
        } catch (GitAPIException | IOException | RuntimeException e) {
            String hint = GitCredentialsProvider.isAuthenticationFailure(e)
                    ? "（凭证问题，重试不会自愈）" : "";
            log.warn("删除远端执行者分支异常: branch={}, err={}", branchName, e.toString());
            return DeleteBranchResult.fail(DeleteBranchStatus.FAILED,
                    "删除远端执行者分支抛异常" + hint + ": "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        FetchResult readback = fetchInto(repoDir, override);
        if (!readback.ok()) {
            return DeleteBranchResult.fail(DeleteBranchStatus.FAILED,
                    "删除 push 已发出，但删除后读回失败: " + readback.message());
        }
        if (readback.remoteRefs().containsKey(branchName)) {
            return DeleteBranchResult.fail(DeleteBranchStatus.FAILED,
                    "删除 push 返回后远端仍存在 " + branchName + "，不能当清理成功");
        }
        return new DeleteBranchResult(true, DeleteBranchStatus.DELETED, sha,
                "已删除远端执行者分支 " + branchName);
    }

    private String deleteFailure(String branchName, Iterable<PushResult> results) {
        List<String> failures = new ArrayList<>();
        boolean any = false;
        for (PushResult result : results) {
            for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                any = true;
                String ref = update.getRemoteName();
                if (ref != null && !ref.equals(Constants.R_HEADS + branchName)) {
                    failures.add("意外更新了非目标 ref: " + ref);
                    continue;
                }
                RemoteRefUpdate.Status status = update.getStatus();
                if (status != RemoteRefUpdate.Status.OK && status != RemoteRefUpdate.Status.UP_TO_DATE) {
                    failures.add(branchName + " -> " + status
                            + (update.getMessage() == null || update.getMessage().isBlank()
                                    ? "" : " (" + update.getMessage() + ")"));
                }
            }
        }
        if (!any) {
            return "删除远端分支未返回任何 ref 更新记录，无法判定成功";
        }
        return failures.isEmpty() ? null : "删除远端执行者分支被拒: " + String.join("; ", failures);
    }

    /** 归档 tag 推送结果。 */
    public record ArchiveTagResult(boolean ok, boolean created, String message) {
        static ArchiveTagResult fail(String message) {
            return new ArchiveTagResult(false, false, message);
        }
    }

    /**
     * 为未合入尝试创建归档 tag 并推到远端。只有 tag 推送成功，调用方才能删除执行者分支。
     *
     * <p>tag 采用轻量 tag，值为原执行者分支 tip；同名 tag 已指向同一 commit 时按幂等成功；
     * 指向其他 commit 时拒绝覆盖（不能篡改历史归档证据）。</p>
     */
    public ArchiveTagResult pushArchiveTag(Path repoDir, String tagName, String commitSha,
                                           org.eclipse.jgit.transport.CredentialsProvider override) {
        if (repoDir == null) {
            return ArchiveTagResult.fail("仓库目录为空，无法归档尝试分支");
        }
        if (tagName == null || !tagName.startsWith(BranchNaming.ARCHIVE_TAG_PREFIX)
                || !Repository.isValidRefName(Constants.R_TAGS + tagName)) {
            return ArchiveTagResult.fail("归档 tag 名非法（必须以 " + BranchNaming.ARCHIVE_TAG_PREFIX
                    + " 开头）: " + tagName);
        }
        if (commitSha == null || commitSha.isBlank()) {
            return ArchiveTagResult.fail("归档提交 sha 为空: " + tagName);
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            ObjectId target = ObjectId.fromString(commitSha);
            if (!objectExists(repository, target)) {
                return ArchiveTagResult.fail("归档提交对象不在本地仓库，无法创建 tag: " + commitSha);
            }
            Ref existing = repository.exactRef(Constants.R_TAGS + tagName);
            if (existing != null && existing.getObjectId() != null) {
                if (!target.equals(existing.getObjectId())) {
                    return ArchiveTagResult.fail("本地同名归档 tag 已指向其他提交，拒绝覆盖: " + tagName);
                }
            } else {
                try (RevWalk walk = new RevWalk(repository)) {
                    RevObject object = walk.parseAny(target);
                    git.tag().setName(tagName).setObjectId(object)
                            .setAnnotated(false).setForceUpdate(false).call();
                }
            }
            String remoteUrl = remoteUrlOf(repository);
            if (remoteUrl == null) {
                return ArchiveTagResult.fail("本地仓库没有配置远端 origin，无法推送归档 tag " + tagName);
            }
            RefSpec spec = new RefSpec()
                    .setSource(Constants.R_TAGS + tagName)
                    .setDestination(Constants.R_TAGS + tagName)
                    .setForceUpdate(false);
            Iterable<PushResult> results = credentialsProvider.applyTo(
                            git.push().setRemote(REMOTE).setRefSpecs(spec).setTimeout(NETWORK_TIMEOUT_SECONDS),
                            remoteUrl, override)
                    .call();
            boolean created = false;
            List<String> failures = new ArrayList<>();
            boolean any = false;
            for (PushResult result : results) {
                for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                    any = true;
                    String ref = update.getRemoteName();
                    if (ref != null && !ref.equals(Constants.R_TAGS + tagName)) {
                        failures.add("意外更新了非目标 tag: " + ref);
                        continue;
                    }
                    RemoteRefUpdate.Status status = update.getStatus();
                    if (status == RemoteRefUpdate.Status.OK) {
                        created = true;
                    } else if (status != RemoteRefUpdate.Status.UP_TO_DATE) {
                        failures.add(tagName + " -> " + status
                                + (update.getMessage() == null || update.getMessage().isBlank()
                                        ? "" : " (" + update.getMessage() + ")"));
                    }
                }
            }
            if (!any) {
                return ArchiveTagResult.fail("归档 tag 推送未返回任何 ref 更新记录，不能删除执行者分支");
            }
            if (!failures.isEmpty()) {
                return ArchiveTagResult.fail("归档 tag 推送被拒，执行者分支保持不动: "
                        + String.join("; ", failures));
            }
            return new ArchiveTagResult(true, created,
                    created ? "已归档 " + tagName : "远端已有相同归档 tag " + tagName);
        } catch (GitAPIException | IOException | RuntimeException e) {
            String hint = GitCredentialsProvider.isAuthenticationFailure(e)
                    ? "（凭证问题，重试不会自愈）" : "";
            log.warn("归档 tag 推送异常: tag={}, err={}", tagName, e.toString());
            return ArchiveTagResult.fail("归档 tag 推送异常" + hint + ": "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ GT-7 远端预建分支

    /** 远端预建分支的结论（四种，处置动作各不相同）。 */
    public enum CreateBranchStatus {
        /** 本次在远端建成了该分支。 */
        CREATED,
        /** 远端已有该分支且<b>指向同一个 sha</b> ⇒ 幂等命中，不是失败。 */
        ALREADY_EXISTS,
        /** 远端已有该分支但<b>指向别的 sha</b> ⇒ 分叉，<b>拒绝</b>（不覆盖）。 */
        REJECTED_DIVERGED,
        /** 其他失败（fetch / 白名单 / 网络 / 凭证 / 基线不可解析）。 */
        FAILED
    }

    /**
     * 预建结论。
     *
     * @param status  结论
     * @param sha     该分支最终指向的 sha（{@code CREATED}/{@code ALREADY_EXISTS} 时非 null）
     * @param message 人可读原因（失败时是排障唯一线索）
     */
    public record CreateBranchResult(CreateBranchStatus status, String sha, String message,
                                     GitTransportErrors.Kind kind) {

        public boolean ok() {
            return status == CreateBranchStatus.CREATED || status == CreateBranchStatus.ALREADY_EXISTS;
        }

        static CreateBranchResult of(CreateBranchStatus status, String message) {
            return new CreateBranchResult(status, null, message, null);
        }

        static CreateBranchResult of(CreateBranchStatus status, String message,
                                     GitTransportErrors.Kind kind) {
            return new CreateBranchResult(status, null, message, kind);
        }
    }

    /**
     * 在远端预建任务分支 {@code helloai/t{taskId}}（`GT-7`）。
     *
     * <h3>为什么必须由平台预建，而不是「等 agent 要的时候 lazy ensure」</h3>
     * <p>纯外部 agent 的代码只经远端交换，它按派发载荷里的 {@code repoUrl} / {@code branchName}
     * 自行 clone —— 远端没有这条分支时它<b>只能自建</b>，而自建的分支可能落在别的起点上
     * （`GT-7` 原文：症状是分叉，且派发与执行都成功）。故平台必须在派发前把它建好。</p>
     *
     * <h3>为什么本地也建一份 ref</h3>
     * <p>两个原因，都不是洁癖：</p>
     * <ol>
     *   <li><b>推送需要一个本地 source</b>：{@code RefSpec} 的 source 必须是本地可解析的 ref；</li>
     *   <li><b>{@code fresh} 起点要靠它</b>：{@code GitDispatchPreparer#resolveStartPoint} 对
     *       {@code fresh} 取任务分支、不存在才退回仓库 HEAD。建了之后 {@code fresh} 表达的是
     *       「从任务汇总层重来（含其它子任务已合入的产出）」，这比退回 HEAD 更正确；
     *       没建时两者在首次执行上恰好等价，于是这个差别不会暴露——直到有第二个子任务返工。</li>
     * </ol>
     *
     * <h3>三条「不覆盖」</h3>
     * <ul>
     *   <li>本地 ref 已存在 ⇒ 不动（{@code setForceUpdate(false)}）；</li>
     *   <li>远端已有且同 sha ⇒ {@link CreateBranchStatus#ALREADY_EXISTS}（幂等重投的正常形态）；</li>
     *   <li>远端已有但 sha 不同 ⇒ {@link CreateBranchStatus#REJECTED_DIVERGED}，<b>既不覆盖也不强推</b>。
     *       这里把「远端已前进」与「配置写错了分支名」区分开来，人才能判断该看哪边。</li>
     * </ul>
     *
     * @param repoDir    任务仓库（本地）
     * @param branchName 任务分支短名（只接受 {@code helloai/t{taskId}}，执行者分支不在此建）
     * @param baseSha    起点 sha（任务基线）；解析不到即失败。
     *                   <b>不降级到 HEAD</b>——降级会得到「看着成功、基线却是别的 commit」的分支
     * @return 结论（不抛异常）
     */
    public CreateBranchResult createRemoteBranch(Path repoDir, String branchName, String baseSha) {
        return createRemoteBranch(repoDir, branchName, baseSha, null);
    }

    /** 带凭据覆盖的建分支（`G-060`：会话级 token 用于 fetch / push）。 */
    public CreateBranchResult createRemoteBranch(Path repoDir, String branchName, String baseSha,
                                                 org.eclipse.jgit.transport.CredentialsProvider override) {
        if (repoDir == null) {
            return CreateBranchResult.of(CreateBranchStatus.FAILED,
                    "仓库目录为空（预建分支前须先确保仓库就位）");
        }
        if (!GitPublishPolicy.isTaskBranch(branchName)) {
            // 执行者分支的远端副本由执行方自己推（GT-7 原表述「为每个执行者预建」已按
            // GT-11 收窄：本地命名与序号归 GT-11，远端同名分支随其首次发布出现）
            return CreateBranchResult.of(CreateBranchStatus.FAILED,
                    "只允许预建任务分支 helloai/t{taskId}，收到: " + branchName);
        }
        if (baseSha == null || baseSha.isBlank()) {
            return CreateBranchResult.of(CreateBranchStatus.FAILED,
                    "缺少基线 sha，拒绝预建一个起点不明的任务分支（不允许降级到 HEAD）");
        }
        ObjectId target;
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repository = git.getRepository();
            target = repository.resolve(baseSha);
            // ★resolve 得到 id ≠ 对象存在（实测：40 位全 0 的十六进制串会被解析成一个合法 ObjectId）。
            //   只判 null / zeroId 会漏掉这一类，随后 updateRef 才报 REJECTED_MISSING_OBJECT
            //   ——那时的报错说「更新失败」，排障的人会去看 ref 权限，而真实原因是基线不存在。
            //   故必须再问一次「库里有没有这个对象」。
            if (target == null || ObjectId.zeroId().equals(target) || !objectExists(repository, target)) {
                return CreateBranchResult.of(CreateBranchStatus.FAILED,
                        "基线 sha 在本地仓库中解析不到: " + baseSha
                                + "（浅克隆 depth=" + gitProperties.getCloneDepth()
                                + " 通常看不到早期提交；请加深克隆或改用可达基线）");
            }
            String refName = Constants.R_HEADS + branchName;
            Ref existing = repository.exactRef(refName);
            if (existing == null || existing.getObjectId() == null) {
                RefUpdate update = repository.updateRef(refName);
                update.setNewObjectId(target);
                update.setForceUpdate(false);
                update.setRefLogMessage("helloai: 预建任务分支 " + branchName, false);
                RefUpdate.Result result = update.update();
                if (result != RefUpdate.Result.NEW && result != RefUpdate.Result.FAST_FORWARD) {
                    return CreateBranchResult.of(CreateBranchStatus.FAILED,
                            "本地建任务分支失败（result=" + result + "）: " + branchName);
                }
                log.info("本地任务分支已建立: branch={}, sha={}", branchName, target.getName());
            } else {
                target = existing.getObjectId();
            }
        } catch (IOException | RuntimeException e) {
            log.warn("预建分支时打开仓库失败: dir={}, err={}", repoDir, e.toString());
            return CreateBranchResult.of(CreateBranchStatus.FAILED,
                    "打开仓库失败: " + e.getClass().getSimpleName() + ": " + e.getMessage(),
                    GitTransportErrors.classify(e));
        }

        // ★写前必 fetch（与 publish / 前进共用同一段），不拿到最新远端状态不判断
        FetchResult fetched = fetchInto(repoDir, override);
        if (!fetched.ok()) {
            return CreateBranchResult.of(CreateBranchStatus.FAILED,
                    "预建分支前 fetch 失败: " + fetched.message(), fetched.kind());
        }
        String remoteTip = fetched.remoteRefs().get(branchName);
        String localSha = target.getName();
        if (remoteTip != null) {
            if (remoteTip.equals(localSha)) {
                return new CreateBranchResult(CreateBranchStatus.ALREADY_EXISTS, remoteTip,
                        "远端已存在任务分支 " + branchName + " 且指向同一提交", null);
            }
            return new CreateBranchResult(CreateBranchStatus.REJECTED_DIVERGED, remoteTip,
                    "远端已有任务分支 " + branchName + " 但指向 " + remoteTip
                            + "（本地/基线为 " + localSha + "）⇒ 拒绝覆盖。注意非快进推送"
                            + "不会抛异常，本结论是逐条判 status 得出的", null);
        }
        try (Git git = Git.open(repoDir.toFile())) {
            PublishResult pushed = pushRef(git, git.getRepository(), branchName, null, override);
            if (!pushed.ok()) {
                return CreateBranchResult.of(CreateBranchStatus.FAILED,
                        "预建分支推送失败: " + pushed.message(), pushed.kind());
            }
            return new CreateBranchResult(CreateBranchStatus.CREATED, localSha,
                    "远端任务分支已建立: " + branchName + " @ " + localSha, null);
        } catch (IOException | RuntimeException e) {
            return CreateBranchResult.of(CreateBranchStatus.FAILED,
                    "预建分支推送时打开仓库失败: " + e.getClass().getSimpleName() + ": " + e.getMessage(),
                    GitTransportErrors.classify(e));
        }
    }

    /**
     * 逐条判定发布结果（<b>本类唯一成功判据</b>）。
     *
     * <p>这是 `GT-0` ⑥ 那条教训的落点：{@code call()} 正常返回不代表推送成功，
     * 必须遍历 {@link PushResult#getRemoteUpdates()} 看 {@link RemoteRefUpdate#getStatus()}。</p>
     */
    private PublishResult evaluate(String branchName, Iterable<PushResult> results) {
        Map<String, PublishStatus> detail = new LinkedHashMap<>();
        List<String> failures = new ArrayList<>();
        boolean anyUpdate = false;
        for (PushResult result : results) {
            for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                String ref = update.getRemoteName() == null ? branchName : update.getRemoteName();
                PublishStatus mapped = mapStatus(update.getStatus());
                detail.put(ref, mapped);
                if (mapped == PublishStatus.PUBLISHED) {
                    anyUpdate = true;
                }
                if (mapped != PublishStatus.PUBLISHED && mapped != PublishStatus.UP_TO_DATE) {
                    // msg 在非快进时是空串 —— 这正是「靠 msg 判失败」行不通的原因
                    failures.add(ref + " -> " + update.getStatus()
                            + (update.getMessage() == null || update.getMessage().isBlank()
                                    ? "" : " (" + update.getMessage() + ")"));
                }
            }
        }
        if (detail.isEmpty()) {
            // 一条 update 都没有：JGit 在某些 no-op 场景下会这样返回。不能当成功
            return PublishResult.fail(PublishStatus.REJECTED_OTHER,
                    "发布未返回任何 ref 更新记录，无法判定是否成功（不按成功处理）");
        }
        if (!failures.isEmpty()) {
            PublishStatus worst = detail.containsValue(PublishStatus.REJECTED_NON_FAST_FORWARD)
                    ? PublishStatus.REJECTED_NON_FAST_FORWARD : PublishStatus.REJECTED_OTHER;
            log.warn("发布被拒: {}", failures);
            return new PublishResult(false, worst, detail,
                    "发布被拒（远端未改动）: " + String.join("; ", failures)
                            + "。非快进不抛异常，故此处是逐条判 status 得出的结论", null);
        }
        PublishStatus status = anyUpdate ? PublishStatus.PUBLISHED : PublishStatus.UP_TO_DATE;
        log.info("发布成功: branch={}, status={}, detail={}", branchName, status, detail);
        return new PublishResult(true, status, detail,
                anyUpdate ? "已发布 " + branchName : "远端已是最新（幂等重投）", null);
    }

    /**
     * JGit status → 本项目状态（<b>未知状态一律算失败</b>）。
     *
     * <p>{@code OK} → 已发布；{@code UP_TO_DATE} → 幂等成功；
     * {@code REJECTED_NONFASTFORWARD} → 明确可归因；其余（含 {@code NON_EXISTING}、
     * {@code REJECTED_REMOTE_CHANGED}、{@code REJECTED_OTHER_REASON}）→ 一律失败。
     * <b>不做「未知状态当成功」的兜底</b>——那正是静默失败的入口。</p>
     */
    private static PublishStatus mapStatus(RemoteRefUpdate.Status status) {
        if (status == null) {
            return PublishStatus.REJECTED_OTHER;
        }
        return switch (status) {
            case OK -> PublishStatus.PUBLISHED;
            case UP_TO_DATE -> PublishStatus.UP_TO_DATE;
            case REJECTED_NONFASTFORWARD -> PublishStatus.REJECTED_NON_FAST_FORWARD;
            // NON_EXISTING 是「远端没有该 ref」（本实现不允许新建远端 ref，应视为失败）
            case NON_EXISTING -> PublishStatus.REJECTED_REMOTE_REF_MISSING;
            default -> PublishStatus.REJECTED_OTHER;
        };
    }

    // ------------------------------------------------------------------ 内部工具

    /**
     * 仓库里是否真有这个对象（不只看 {@code resolve} 是否给出 id）。
     *
     * <p><b>为什么需要单独一次查询</b>：JGit 的 {@code resolve(String)} 对<b>形似 sha 的字符串</b>
     * 直接返回那个 {@link ObjectId}，完全不管对象在不在库里（实测：全 0 的 40 位十六进制串
     * 返回非 null）。少了这一步，「基线不存在」会一路走到 {@code updateRef} 才失败，报
     * {@code REJECTED_MISSING_OBJECT}——那句话会把人引向 ref 权限，与真实原因无关。</p>
     */
    private static boolean objectExists(Repository repository, ObjectId id) {
        try (org.eclipse.jgit.lib.ObjectReader reader = repository.newObjectReader()) {
            reader.open(id, org.eclipse.jgit.lib.Constants.OBJ_COMMIT);
            return true;
        } catch (org.eclipse.jgit.errors.IncorrectObjectTypeException e) {
            // 对象在，但不是提交（比如指向 blob）：预建分支只能从提交起
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /** 远端地址（读 {@code remote.origin.url}）；没配 ⇒ null。 */
    private static String remoteUrlOf(Repository repository) {
        StoredConfig config = repository.getConfig();
        String url = config.getString("remote", REMOTE, "url");
        return url == null || url.isBlank() ? null : url;
    }

    /**
     * 远端跟踪分支（{@code refs/remotes/origin/*}）的短名 → sha。
     *
     * <p>排除 {@code HEAD}：它会作为符号引用出现在列表里，混进序号推导会多出一个假分支。</p>
     */
    private static Map<String, String> listRemoteTracking(Repository repository) throws IOException {
        Map<String, String> refs = new TreeMap<>();
        String prefix = Constants.R_REMOTES + REMOTE + "/";
        for (Ref ref : repository.getRefDatabase().getRefsByPrefix(prefix)) {
            String name = ref.getName();
            if (name.endsWith("/" + Constants.HEAD) || name.equals(prefix + Constants.HEAD)) {
                continue;
            }
            if (ref.getObjectId() != null) {
                refs.put(name.substring(prefix.length()), ref.getObjectId().getName());
            }
        }
        return refs;
    }
}
