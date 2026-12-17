package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * 平台代 commit（`GT-4`）：把执行者改过的<b>工作区</b>提交到<b>该子任务的执行者分支</b>。
 *
 * <h2>为什么由平台代写（一条被明确记下来的豁免）</h2>
 * <p>写者切分是「{@code -s*-a*} 归执行 agent，{@code t{taskId}} 恒由平台写」。内部 LLM 在沙箱里
 * <b>只改文件、不跑 git</b>（平台 no-git 契约 + 工具层拦截；默认规格禁网，Java 规格仅放行
 * Maven Central），它的 {@code a{n}} 只能由平台代 commit。
 * <b>这条豁免只对「执行者不执行 git」成立</b>——外部 agent 的 {@code a{n}} 仍由它自己写。</p>
 *
 * <h2>★为什么绝不 checkout（本类最容易被改错的一处）</h2>
 * <p>建一个提交<b>本来就不需要</b> {@code checkout}：造 commit 对象 + 移动分支指针，用不到 HEAD、
 * 索引、工作区。而 {@code checkout} 会同时改这三样（HEAD 指向、索引重写、工作区文件按分支内容覆盖），
 * 后果三条，每条都不报错：</p>
 * <ol>
 *   <li><b>抢 {@code index.lock}</b>：执行器在沙箱里持续写文件，平台这边重写索引会让失败出现在
 *       <b>执行器那一侧</b>——那时没人会想到是平台的提交动作干的。同一条纪律已由
 *       {@link GitAuditReader} 立过（只读比对、不碰索引）。</li>
 *   <li><b>覆盖执行器的改动</b>：{@code checkout} 会把工作区文件按分支内容重写一遍，而此刻
 *       执行器可能正在写同一个文件，谁先谁后完全看时序。</li>
 *   <li><b>毁掉 {@code fresh} 起点的唯一依据</b>：{@code GitDispatchPreparer#resolveStartPoint} 在任务
 *       分支尚未建时退回「仓库 HEAD = 任务基线」。HEAD 一旦被挪到某条执行者分支，下一个子任务的
 *       {@code fresh} 就会在<b>别人那条分支的 tip</b> 上开工。</li>
 * </ol>
 * <p><b>判据不是「哪种写法更常见」，而是「谁在工作区里写」</b>：裸仓库场景（Gerrit / Gitaly）
 * 没有工作区，只能走 plumbing；CI 场景（Jenkins / GitHub Actions）工作区<b>独占</b>，所以
 * {@code checkout} 无副作用。本项目工作区有<b>第二个写者</b>（沙箱内的执行器），只能走前者。</p>
 *
 * <h2>树从哪来</h2>
 * <p>不从 {@code HEAD} 的树也不从索引，而是<b>当前工作区的完整快照</b>。实现上把 JGit 的索引文件
 * 指向一个<b>临时文件</b>（等价于 Gitaly 用的 {@code GIT_INDEX_FILE} 手法），让 {@code git add .}
 * 的正常语义生效——<b>尤其是不自己实现 {@code .gitignore}</b>：自己写一遍规则，第一版一定漏掉
 * 取反 {@code !}、目录尾斜杠、嵌套 {@code .gitignore} 这些形态，症状是「{@code node_modules}
 * 进了仓库」——不报错，只是仓库变得不可用。</p>
 * <p><b>算法本体在 {@link WorktreeSnapshot}</b>，本类只负责「拿到树之后怎么造提交、怎么推进 ref」。
 * 这不是为整洁而拆：审计侧 {@link GitAuditReader} 也要算同一棵树，两处各写一份会分叉，而分叉的
 * 症状是<b>审计列出的改动与提交内容不是同一批</b>——两边都「成功」，只是看的不是同一棵树。</p>
 *
 * <h2>空的改动不产生提交</h2>
 * <p>树的 id 与父提交的树相同时<b>不建提交</b>，返回 {@code created=false}。理由不是省事：
 * {@code GitDispatchPreparer#reuseIfUntouched} 的复用判据是「tip == 载荷里的 {@code baseSha}」，
 * 若为一次毫无改动的执行造一个空提交，这条判据就会认为「分支已被用过」，下一次派发平白烧掉一个序号。</p>
 */
@Component
public class ExecutorCommitService {

    private static final Logger log = LoggerFactory.getLogger(ExecutorCommitService.class);

    private final GitProperties gitProperties;

    public ExecutorCommitService(GitProperties gitProperties) {
        this.gitProperties = gitProperties;
    }

    /**
     * 提交结果。
     *
     * @param sha       提交后的分支 tip；{@code created=false} 时等于提交前的 tip
     * @param parentSha 新提交的父提交；{@code created=false} 时为 {@code null}
     * @param created   本次是否真的产生了提交（工作区与父提交的树相同 ⇒ {@code false}）
     */
    public record CommitResult(String sha, String parentSha, boolean created) {

        static CommitResult unchanged(String baseSha) {
            return new CommitResult(baseSha, null, false);
        }
    }

    /**
     * 把工作区快照提交到执行者分支。
     *
     * @param repoDir    任务仓库目录（平台侧克隆出来的 {@code {root}/workspace-{W}/repo}，
     *                   存量任务为 {@code {root}/task-N/repo}）
     * @param branchName <b>执行者分支全名</b>（{@code helloai/t{tid}-s{sid}-a{n}}）；
     *                   传任务分支 {@code helloai/t{tid}} 会被拒绝
     * @param subTaskId  子任务 ID，写进 {@code SubTask-Id} trailer
     * @param agentId    执行者 ID，写进 {@code Agent-Id} trailer
     * @param subject    提交标题（一般是「改了什么」，即计划里的「改动说明」）
     * @param body       提交正文，可为 {@code null}
     * @throws CommitException 任一前置不成立（见实现里的六条校验）
     */
    public CommitResult commit(Path repoDir, String branchName, long subTaskId, long agentId,
                               String subject, String body) throws CommitException {
        // 1) 功能开关：关掉之后仍然写 git，是这个开关唯一不该有的行为（fail-close）
        if (!gitProperties.isEnabled()) {
            throw new CommitException("git 能力未启用（helloai.git.enabled=false），拒绝代提交");
        }
        if (repoDir == null) {
            throw new CommitException("仓库目录为空，拒绝代提交");
        }
        String branch = branchName == null ? "" : branchName.trim();
        // 2) ★执行者直推任务分支的拦截点：t{taskId} 恒由平台在合并时写（GT-8/GT-12 写者切分）。
        //    放过去不会报错，只会让「审核通过才合入」失效——代码已经躺在任务分支上，
        //    下游 agent clone 即得未过审代码。
        Optional<BranchNaming.Parsed> parsed = BranchNaming.parse(branch);
        if (parsed.isEmpty()) {
            throw new CommitException("分支名不合法，拒绝代提交: " + branch);
        }
        if (!parsed.get().executor()) {
            throw new CommitException("拒绝向任务分支提交（只能写 helloai/t{tid}-s{sid}-a{n}）: " + branch);
        }
        // 3) 子任务必须与分支名一致：写错就是把 A 的产出记到 B 名下，而两边都不会报错
        Long branchSubTaskId = parsed.get().subTaskId();
        if (branchSubTaskId == null || branchSubTaskId != subTaskId) {
            throw new CommitException("子任务与分支名不一致（分支=" + branch + "，入参=" + subTaskId
                    + "），拒绝代提交");
        }
        // 4) 两个 trailer 必须齐全：缺一个就是「跨分支聚合漏掉这条」，而空聚合看着像「还没提交过」
        if (agentId <= 0) {
            throw new CommitException("执行者 ID 缺失，无法写 Agent-Id trailer");
        }
        String title = subject == null ? "" : subject.strip();
        if (title.isEmpty()) {
            throw new CommitException("提交说明为空：没有说明的提交在时间线上等于没留下信息");
        }
        if (!repoDir.toFile().isDirectory()) {
            throw new CommitException("仓库目录不存在: " + repoDir);
        }

        // 5) 分支必须已由 GT-11 建好。这里绝不「顺手建一条」——那会把「派发环节漏建分支」
        //    这个缺陷掩盖成一次正常提交，且提交会落在没人批准过的基线上。
        String refName = Constants.R_HEADS + branch;
        File tempIndex;
        try {
            tempIndex = WorktreeSnapshot.createIndexFile();
        } catch (IOException e) {
            throw new CommitException("创建临时索引文件失败: " + e.getMessage(), e);
        }
        // 只持 Repository：树的算法与去重都在 WorktreeSnapshot 里（审计侧用同一个实现），
        // 本类只负责「拿到树之后怎么造提交、怎么推进 ref」。
        try (Repository repo = openRepo(repoDir, tempIndex)) {
            ObjectId tip = repo.resolve(refName);
            if (tip == null) {
                throw new CommitException("执行者分支不存在，拒绝提交（分支应由派发前置创建）: " + branch);
            }
            WorktreeSnapshot.Staged staged = WorktreeSnapshot.stage(repo, tip);
            return createCommit(repo, refName, branch, tip, staged, subTaskId, agentId, title, body);
        } catch (IOException e) {
            throw new CommitException("仓库读写失败: repo=" + repoDir + ", cause=" + e.getMessage(), e);
        } catch (GitAPIException e) {
            throw new CommitException("暂存工作区失败: repo=" + repoDir + ", cause=" + e.getMessage(), e);
        } finally {
            WorktreeSnapshot.deleteIndexFile(tempIndex);
        }
    }

    private CommitResult createCommit(Repository repo, String refName, String branch,
                                      ObjectId tip, WorktreeSnapshot.Staged staged, long subTaskId,
                                      long agentId, String title, String body) throws CommitException {
        ObjectId treeId = staged.treeId();
        try (RevWalk walk = new RevWalk(repo)) {
            RevCommit parent = walk.parseCommit(tip);
            if (parent.getTree().equals(treeId)) {
                log.debug("工作区与父提交树相同，不产生提交: branch={}, tip={}", branch, tip.getName());
                return CommitResult.unchanged(tip.getName());
            }
            // ★暂存为空 + 父提交非空 = 几乎只能是「临时索引没被写入」。此时若照常提交，
            //   得到的是一个把仓库所有文件删光的提交，而且它看起来完全正常。
            if (staged.entryCount() == 0) {
                throw new CommitException("暂存结果为空（父提交非空），疑似临时索引未写入；"
                        + "拒绝提交一个会删光全部文件的树: branch=" + branch);
            }

            PersonIdent ident = new PersonIdent(
                    gitProperties.getCommitUserName(), gitProperties.getCommitUserEmail());
            CommitBuilder builder = new CommitBuilder();
            builder.setTreeId(treeId);
            builder.setParentId(tip);
            builder.setAuthor(ident);
            builder.setCommitter(ident);
            builder.setMessage(composeMessage(title, body, subTaskId, agentId));

            ObjectId commitId;
            try (ObjectInserter inserter = repo.newObjectInserter()) {
                commitId = inserter.insert(builder);
                inserter.flush();
            }

            applyRefUpdate(repo, refName, branch, tip, commitId, subTaskId);
            log.info("平台代提交完成: branch={}, parent={}, sha={}, subTask={}, agent={}",
                    branch, tip.getName(), commitId.getName(), subTaskId, agentId);
            return new CommitResult(commitId.getName(), tip.getName(), true);
        } catch (IOException e) {
            throw new CommitException("建提交失败: " + e.getMessage(), e);
        }
    }

    /**
     * 打开仓库实例并让其索引指向临时文件。
     *
     * <p><b>失败的形态必须是明确的</b>：仓库没就位时 {@code WorktreeSnapshot.open} 会抛
     * {@code IOException}，这里把它翻成「仓库未就位 + 目录」，而不是让后面的
     * {@code repo.resolve} 返回 {@code null} 再被读成「分支不存在」（两种原因、两种处置）。</p>
     */
    private static Repository openRepo(Path repoDir, File indexFile) throws CommitException {
        try {
            return WorktreeSnapshot.open(repoDir, indexFile);
        } catch (IOException e) {
            throw new CommitException("仓库未就位（" + repoDir + " 下没有可用的 .git）: "
                    + e.getMessage(), e);
        }
    }

    /**
     * 分支指针推进：<b>比较交换，不用 force</b>。
     *
     * <p>{@code setExpectedOldObjectId(tip)} 让「别人在我算树的时候推进了这条分支」变成一次
     * <b>失败</b>而不是一次覆盖。不用 {@code force} 是刻意的：覆盖别人的提交不可逆，失败只是
     * 让这一轮重来。</p>
     */
    private static void applyRefUpdate(Repository repo, String refName, String branch,
                                       ObjectId expectedOld, ObjectId newId, long subTaskId)
            throws CommitException, IOException {
        RefUpdate update = repo.updateRef(refName);
        update.setExpectedOldObjectId(expectedOld);
        update.setNewObjectId(newId);
        update.setForceUpdate(false);
        update.setRefLogMessage("helloai: sub-task " + subTaskId + " 代提交", false);
        RefUpdate.Result result = update.update();
        switch (result) {
            case NEW, FAST_FORWARD -> {
                // 正常路径：父提交就是旧 tip，故恒为快进
            }
            case NO_CHANGE -> throw new CommitException("分支 tip 未变化，提交未生效: " + branch);
            case REJECTED, LOCK_FAILURE -> throw new CommitException(
                    "分支已被推进或加锁，拒绝覆盖（请重算后重试）: branch=" + branch
                            + ", expected=" + expectedOld.getName());
            case REJECTED_CURRENT_BRANCH -> throw new CommitException(
                    "HEAD 正指向执行者分支（说明有人 checkout 过）：本设计不允许移动 HEAD，"
                            + "请先查明 HEAD 为何偏离任务基线: branch=" + branch);
            default -> throw new CommitException("更新分支失败: branch=" + branch
                    + ", result=" + result);
        }
    }

    /** 正文 + trailer 块（键名只从 {@link GitTrailers} 取，写读两侧同源）。 */
    private static String composeMessage(String title, String body, long subTaskId, long agentId) {
        String text = body == null || body.isBlank() ? title : title + "\n\n" + body.strip();
        return GitTrailers.append(text, subTaskId, agentId);
    }

    /** 代提交失败（checked：调用方必须显式处置，不能让它悄悄变成「这次没提交」）。 */
    public static final class CommitException extends Exception {

        public CommitException(String message) {
            super(message);
        }

        public CommitException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
