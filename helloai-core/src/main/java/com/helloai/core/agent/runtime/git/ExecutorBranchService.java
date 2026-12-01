package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.RefAlreadyExistsException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 执行者分支的<b>建</b>与<b>打回标记</b>（`GT-11`）——只做本地侧，远端建分支与凭证归 `GT-7`。
 *
 * <h2>为什么「每个子任务的每次执行一律建一条」</h2>
 * <p>原设想留了一条退化路径：串行单次执行时让执行方直接提交到 {@code helloai/t{taskId}}。它与另外
 * 两条既有规则不能同时成立：①「执行方永不写任务分支」（`GT-8`/`GT-12` 写者切分）直接冲突；
 * ②「未过审不发布」被绕过——代码已落在任务分支上，下一个 agent clone 即得未过审代码，
 * 审核退化成事后追认。<b>且都不报错</b>。故一律建，没有例外。</p>
 *
 * <h2>序号 {@code n} 从哪来</h2>
 * <p>扫<b>本地 {@code refs/heads} ∪ 远端分支名</b>里匹配
 * {@code helloai/t{tid}-s{sid}-a(\d+)} 的 ref，取 max+1。</p>
 * <ul>
 *   <li>只取本地不够：外部 agent 的分支直接建在远端，平台从未见过；</li>
 *   <li>只取远端不够：内部 LLM 的分支在发布前只存在于本地；</li>
 *   <li><b>不加列</b>：序号是分支名的函数，落库就是双写（`ADR-008` §14），且双写必然分叉。</li>
 * </ul>
 *
 * <h2>为什么建分支必须原子、失败就重算</h2>
 * <p>{@code ls-remote} 到建分支之间永远有竞态窗口，堵不住（除非远端支持事务）。故只能靠
 * <b>原子创建</b>兜底：{@code setForce(false)} 下同名 ref 已存在即失败，此时<b>重取 max 重算</b>，
 * <b>绝不重试同名</b>——重试同名等于强行覆盖，而那正是要防的事。</p>
 *
 * <h2>旧分支只加标记、永不删除</h2>
 * <p>{@code a{n}} 是审计证据：reviewer 对比 {@code a1} vs {@code a2} 就能判「新 agent 是修复还是重写」。
 * 删掉就永远答不了这个问题，所以返工只打 {@code rejected} tag（且<b>幂等</b>：已标记过就不再覆盖，
 * 覆盖会改写「第一次被打回」这条证据）。</p>
 */
@Component
public class ExecutorBranchService {

    private static final Logger log = LoggerFactory.getLogger(ExecutorBranchService.class);

    /** 原子创建被抢先时的最大重算次数（正常情况 1 次即可，3 次只为兜住并发抖动）。 */
    static final int MAX_CREATE_ROUNDS = 3;

    private static final String REFS_HEADS = "refs/heads/";

    private final RemoteBranchLister remoteBranchLister;

    public ExecutorBranchService(RemoteBranchLister remoteBranchLister) {
        this.remoteBranchLister = remoteBranchLister;
    }

    /**
     * 算出该子任务下一次执行应使用的序号（不建分支，只回答 {@code n}）。
     *
     * @throws BranchSequenceUnavailableException 仓库打不开，或远端列表拉不到（<b>不降级为只看本地</b>）
     */
    public int nextAttempt(Path repoDir, long taskId, long subTaskId)
            throws BranchSequenceUnavailableException {
        return nextAttempt(repoDir, taskId, subTaskId, null);
    }

    /** 带凭据覆盖的序号推导（`G-060`：远端 ls-remote 用会话凭据）。 */
    public int nextAttempt(Path repoDir, long taskId, long subTaskId,
                           org.eclipse.jgit.transport.CredentialsProvider override)
            throws BranchSequenceUnavailableException {
        try (Git git = open(repoDir)) {
            return nextAttempt(git.getRepository(), taskId, subTaskId, override);
        } catch (IOException e) {
            throw new BranchSequenceUnavailableException(
                    "读取 ref 列表失败: repo=" + repoDir + ", cause=" + e.getMessage(), e);
        }
    }

    /**
     * 建一条执行者分支（原子），并回读它的 tip 作为派发基线。
     *
     * @param startPoint 起点（分支名或 commit sha）；{@code null} 表示用当前 HEAD
     * @return 建成的分支名、序号、以及回读到的基线 sha
     * @throws BranchSequenceUnavailableException 序号算不出来
     * @throws BranchCreateException              起点不可解析 / 连续被抢先 / git 操作失败
     */
    public Created create(Path repoDir, long taskId, long subTaskId, String startPoint)
            throws BranchSequenceUnavailableException, BranchCreateException {
        return create(repoDir, taskId, subTaskId, startPoint, null);
    }

    /** 带凭据覆盖的建分支（`G-060`）。 */
    public Created create(Path repoDir, long taskId, long subTaskId, String startPoint,
                          org.eclipse.jgit.transport.CredentialsProvider override)
            throws BranchSequenceUnavailableException, BranchCreateException {
        try (Git git = open(repoDir)) {
            Repository repo = git.getRepository();
            for (int round = 0; round < MAX_CREATE_ROUNDS; round++) {
                int attempt = nextAttempt(repo, taskId, subTaskId, override);
                String name = BranchNaming.executor(taskId, subTaskId, attempt);
                try {
                    git.branchCreate()
                            .setName(name)
                            .setStartPoint(startPoint)
                            .setForce(false)   // 显式拒绝覆盖：已存在即失败，由外层重算
                            .call();
                    ObjectId sha = repo.resolve(name);
                    log.info("执行者分支已创建: name={}, startPoint={}, sha={}", name, startPoint, sha);
                    return new Created(name, attempt, startPoint, sha == null ? null : sha.getName());
                } catch (RefAlreadyExistsException e) {
                    // 并发者先建成：重取 max 重算下一个号，绝不重试同名
                    log.debug("执行者分支已被抢先，重算序号: name={}, round={}", name, round);
                }
            }
            throw new BranchCreateException("连续 " + MAX_CREATE_ROUNDS + " 轮都被抢先，放弃建分支"
                    + "（taskId=" + taskId + ", subTaskId=" + subTaskId + "）——不重试同名，避免覆盖他人提交");
        } catch (GitAPIException e) {
            throw new BranchCreateException("建执行者分支失败（taskId=" + taskId
                    + ", subTaskId=" + subTaskId + ", startPoint=" + startPoint + "）: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new BranchSequenceUnavailableException(
                    "读取 ref 列表失败: repo=" + repoDir + ", cause=" + e.getMessage(), e);
        }
    }

    /**
     * 某个 ref 当前指向的 sha；不存在 ⇒ {@link java.util.Optional#empty()}。
     *
     * <p>两个消费方，<b>问的都不是「改了什么」</b>（那是 {@link GitAuditReader} 的事）：</p>
     * <ul>
     *   <li>{@code fresh} 起点判定——任务分支 {@code helloai/t{taskId}} 建了没有；</li>
     *   <li>派发重试的<b>复用判定</b>——上一轮算好的执行者分支是否<b>还没被写过</b>
     *       （tip 与载荷里的 {@code baseSha} 相同 ⇒ 一个 commit 都没进去 ⇒ 直接复用，
     *       不新开 {@code a{n+1}}）。没有这条，每次派发重试都会烧掉一个序号，
     *       最后在「连续被抢先」处失败，而真实原因只是「派发重试了几次」。</li>
     * </ul>
     *
     * <p><b>打不开仓库为什么抛异常而不是返回 empty</b>：返回 empty 会让调用方以为
     * 「这条分支还没建」，于是从别处拉一条新的——而真实原因是磁盘 / 权限。
     * 两种情况的下一步动作完全不同，不能合并成同一个返回值。</p>
     *
     * @throws BranchCreateException 仓库打不开（<b>不降级为「不存在」</b>）
     */
    public Optional<String> refSha(Path repoDir, String ref) throws BranchCreateException {
        try (Git git = open(repoDir)) {
            ObjectId sha = git.getRepository().resolve(ref);
            // 全零 ObjectId 是「能解析但不存在」（JGit 会把 40 个 0 当合法 sha 返回）
            if (sha == null || ObjectId.zeroId().equals(sha)) {
                return Optional.empty();
            }
            return Optional.of(sha.getName());
        } catch (IOException e) {
            throw new BranchCreateException("读取 ref 失败: repo=" + repoDir + ", ref=" + ref
                    + ", cause=" + e.getMessage(), e);
        }
    }

    /**
     * 给被打回的分支加 {@code rejected} tag（幂等；分支本身<b>不删</b>）。
     *
     * @return tag 名
     * @throws BranchCreateException 分支名非法 / 分支不存在 / git 操作失败
     */
    public String markRejected(Path repoDir, String branchName) throws BranchCreateException {
        String tag = BranchNaming.rejectedTag(branchName);
        try (Git git = open(repoDir)) {
            Repository repo = git.getRepository();
            ObjectId tip = repo.resolve(branchName);
            if (tip == null) {
                throw new BranchCreateException("分支不存在，无法打回: " + branchName);
            }
            try {
                // JGit 7.x 的 setObjectId 要的是已解析对象（RevObject），不是裸 ObjectId
                try (RevWalk walk = new RevWalk(repo)) {
                    git.tag().setName(tag).setObjectId(walk.parseAny(tip))
                            .setAnnotated(false).setForceUpdate(false).call();
                }
                log.info("执行者分支已标记打回: branch={}, tag={}, sha={}", branchName, tag, tip.getName());
            } catch (RefAlreadyExistsException e) {
                // 幂等：先到先立。覆盖会把「第一次被打回时指向哪个 commit」这条证据改写掉
                log.debug("打回标记已存在，保留首次证据: tag={}", tag);
            }
            return tag;
        } catch (GitAPIException e) {
            throw new BranchCreateException("打回标记失败: branch=" + branchName + ", cause=" + e.getMessage(), e);
        } catch (IOException e) {
            throw new BranchCreateException("打回标记时仓库打不开: repo=" + repoDir
                    + ", cause=" + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ 内部

    private Git open(Path repoDir) throws IOException {
        return Git.open(repoDir.toFile());
    }

    private int nextAttempt(Repository repo, long taskId, long subTaskId)
            throws BranchSequenceUnavailableException, IOException {
        return nextAttempt(repo, taskId, subTaskId, null);
    }

    private int nextAttempt(Repository repo, long taskId, long subTaskId,
                            org.eclipse.jgit.transport.CredentialsProvider override)
            throws BranchSequenceUnavailableException, IOException {
        int local = maxAttempt(localBranchNames(repo), taskId, subTaskId);
        int remote = maxAttempt(remoteBranchNames(repo, override), taskId, subTaskId);
        return Math.max(local, remote) + 1;
    }

    private static Set<String> localBranchNames(Repository repo) throws IOException {
        List<Ref> refs = repo.getRefDatabase().getRefsByPrefix(REFS_HEADS);
        Set<String> names = new TreeSet<>();
        for (Ref ref : refs) {
            names.add(ref.getName().substring(REFS_HEADS.length()));
        }
        return names;
    }

    /**
     * 远端分支名集合。
     *
     * <p><b>「没配远端」与「远端不可达」是两件事</b>：前者是本机仓库（单测、或尚未接远端），
     * 远端集合就该是空的；后者必须 fail-close——把不可达当成空集，等于用一个可能过期的最大值
     * 去建一条会与别人重号的分支。</p>
     */
    private Set<String> remoteBranchNames(Repository repo) throws BranchSequenceUnavailableException {
        return remoteBranchNames(repo, null);
    }

    private Set<String> remoteBranchNames(Repository repo,
                                          org.eclipse.jgit.transport.CredentialsProvider override)
            throws BranchSequenceUnavailableException {
        String url = repo.getConfig().getString("remote", "origin", "url");
        if (url == null || url.isBlank()) {
            return Set.of();
        }
        try {
            return remoteBranchLister.listBranchNames(url, override);
        } catch (RemoteBranchLister.RemoteListException e) {
            throw new BranchSequenceUnavailableException(
                    "远端分支列表拉不到，拒绝在不确定的序号上建分支（url=" + url + "）: " + e.getMessage(), e);
        }
    }

    private static int maxAttempt(Set<String> names, long taskId, long subTaskId) {
        int max = 0;
        for (String name : names) {
            Optional<BranchNaming.Parsed> parsed = BranchNaming.parse(name);
            if (parsed.isEmpty()) {
                continue;
            }
            BranchNaming.Parsed p = parsed.get();
            if (p.executor() && p.taskId() == taskId && p.subTaskId() == subTaskId) {
                max = Math.max(max, p.attempt());
            }
        }
        return max;
    }

    /**
     * 建成的分支。
     *
     * @param name       分支全名 {@code helloai/t{..}-s{..}-a{n}}
     * @param attempt    序号 {@code n}
     * @param startPoint 起点（调用方给的原值，便于审计「从哪儿拉的」）
     * @param startSha   回读到的分支 tip（即派发载荷里的 {@code baseSha}）
     */
    public record Created(String name, int attempt, String startPoint, String startSha) {
    }

    /** 序号算不出来（仓库打不开 / 远端不可达）——调用方应置 {@code BLOCKED} 并带上原因。 */
    public static final class BranchSequenceUnavailableException extends Exception {

        private static final long serialVersionUID = 1L;

        public BranchSequenceUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }

        public BranchSequenceUnavailableException(String message) {
            super(message);
        }
    }

    /** 建分支 / 打标记失败。 */
    public static final class BranchCreateException extends Exception {

        private static final long serialVersionUID = 1L;

        public BranchCreateException(String message) {
            super(message);
        }

        public BranchCreateException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
