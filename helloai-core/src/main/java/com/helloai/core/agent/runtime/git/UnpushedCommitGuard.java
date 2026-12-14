package com.helloai.core.agent.runtime.git;

import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefDatabase;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 共享工作区删除前的「未推提交」守卫（`GT-14` 第⑤条）。
 *
 * <p><b>为什么共享目录不能按年龄删</b>：{@code workspace-{W}} 是任务间的<b>唯一一份</b>仓库，
 * 执行方 commit 后若发布链还没把它推到远端，删目录就是删掉唯一副本——不可逆。因此回收
 * {@code workspace-*} 前必须回答「这份克隆里有没有只存在于本机的提交」。</p>
 *
 * <p><b>两条判据（任一命中即拒删）</b>，与执行指令逐字对应：</p>
 * <ol>
 *   <li><b>本地领先远端</b>：任一本地分支 / HEAD 的 tip 不是任何 {@code refs/remotes/*}
 *       tip 的祖先 ⇒ 有提交没推上去；</li>
 *   <li><b>{@code --no-merged base}</b>：任一本地分支未合入基线分支 ⇒ 该分支承载的工作
 *       还没落到基线（即使是推上去了的功能分支）。</li>
 * </ol>
 *
 * <p><b>方向偏保守（诚实边界）</b>：JGit 推送后远端跟踪引用不一定同步更新，可能出现
 * 「其实推了、这里仍判未推」——后果只是<b>晚删</b>（配额压力下先删别的），而反向误判
 * （判成已推、真删掉唯一副本）不可接受。检查本身失败（仓库打不开 / 读 ref 异常）同样
 * 按「有未推提交」处理，理由字符串里标明是「无法证明」而非「确实未推」。</p>
 *
 * <p><b>扫描范围</b>：{@code {workspaceDir}/repo} 与 {@code {workspaceDir}/exec/{sid}/repo}——
 * 执行方 clone 是独立仓库，提交先落在那里再发布，漏扫它等于没守卫。</p>
 */
@Slf4j
public final class UnpushedCommitGuard {

    private UnpushedCommitGuard() {
    }

    /**
     * 列出阻止删除的理由。
     *
     * @param workspaceDir 共享工作区目录（{@code workspace-{W}}）
     * @return 空列表 = 未发现未推提交（可删）；非空 = 拒删理由（含「无法检查」）
     */
    public static List<String> blockers(Path workspaceDir) {
        if (workspaceDir == null || !Files.isDirectory(workspaceDir)) {
            return List.of();
        }
        List<Path> repos = collectRepos(workspaceDir);
        if (repos.isEmpty()) {
            // 还没有任何克隆：没有可丢的提交
            return List.of();
        }
        List<String> blockers = new ArrayList<>();
        for (Path repoDir : repos) {
            inspectRepo(repoDir, blockers);
        }
        return blockers;
    }

    private static List<Path> collectRepos(Path workspaceDir) {
        List<Path> repos = new ArrayList<>();
        Path platformRepo = workspaceDir.resolve("repo");
        if (Files.isDirectory(platformRepo.resolve(".git"))) {
            repos.add(platformRepo);
        }
        Path execRoot = workspaceDir.resolve("exec");
        if (Files.isDirectory(execRoot)) {
            try (Stream<Path> stream = Files.list(execRoot)) {
                stream.filter(Files::isDirectory)
                        .map(p -> p.resolve("repo"))
                        .filter(p -> Files.isDirectory(p.resolve(".git")))
                        .sorted()
                        .forEach(repos::add);
            } catch (IOException e) {
                // 列不出执行方 clone ⇒ 无法证明没有未推提交：按拒删处理（保守）
                repos.add(null);
                log.warn("枚举执行方 clone 失败，按「无法证明已推送」处理: dir={}, err={}",
                        execRoot, e.getMessage());
            }
        }
        return repos;
    }

    private static void inspectRepo(Path repoDir, List<String> blockers) {
        if (repoDir == null) {
            blockers.add("(无法枚举执行方 clone，不能证明提交已推送)");
            return;
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repo = git.getRepository();
            RefDatabase refDb = repo.getRefDatabase();
            List<ObjectId> remoteTips = new ArrayList<>();
            for (Ref ref : refDb.getRefsByPrefix(Constants.R_REMOTES)) {
                ObjectId id = ref.getObjectId();
                if (id != null) {
                    remoteTips.add(id);
                }
            }
            Set<ObjectId> localTips = new LinkedHashSet<>();
            List<Ref> locals = refDb.getRefsByPrefix(Constants.R_HEADS);
            for (Ref ref : locals) {
                if (ref.getObjectId() != null) {
                    localTips.add(ref.getObjectId());
                }
            }
            ObjectId head = repo.resolve(Constants.HEAD);
            if (head != null) {
                localTips.add(head);
            }
            if (localTips.isEmpty()) {
                return;
            }
            if (remoteTips.isEmpty()) {
                blockers.add(repoDir.getFileName() + ": 远端没有任何引用，无法证明本地提交已推送");
                return;
            }
            try (RevWalk walk = new RevWalk(repo)) {
                List<RevCommit> remoteCommits = new ArrayList<>(remoteTips.size());
                for (ObjectId id : remoteTips) {
                    try {
                        remoteCommits.add(walk.parseCommit(id));
                    } catch (IOException ignored) {
                        // 远端引用指向本地不存在的对象（浅克隆 / 悬空）：忽略，只会让判定更保守
                    }
                }
                for (ObjectId tip : localTips) {
                    RevCommit commit = walk.parseCommit(tip);
                    boolean pushed = false;
                    for (RevCommit remote : remoteCommits) {
                        if (walk.isMergedInto(commit, remote)) {
                            pushed = true;
                            break;
                        }
                    }
                    if (!pushed) {
                        blockers.add(repoDir.getFileName() + ": 本地 " + commit.abbreviate(8).name()
                                + " 领先远端（存在未推送提交）");
                    }
                }
                String base = currentBranch(repo);
                ObjectId baseId = base == null ? null : repo.resolve(base);
                RevCommit baseCommit = baseId == null ? null : walk.parseCommit(baseId);
                if (baseCommit != null) {
                    for (Ref local : locals) {
                        if (base.equals(local.getName()) || local.getObjectId() == null) {
                            continue;
                        }
                        RevCommit branchTip = walk.parseCommit(local.getObjectId());
                        if (!walk.isMergedInto(branchTip, baseCommit)) {
                            blockers.add(repoDir.getFileName() + ": 分支 " + local.getName()
                                    + " 未合入基线 " + base);
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // 打不开仓库不等于没有未推提交：按「无法证明」拒删，理由里区分清楚
            log.warn("未推提交检查失败，按「无法证明已推送」处理: dir={}, err={}",
                    repoDir, e.getMessage());
            blockers.add(repoDir.getFileName() + ": (git 检查失败，不能证明提交已推送)");
        }
    }

    /** 当前分支（符号引用）；detached 时回落 main / master。 */
    private static String currentBranch(Repository repo) {
        try {
            String branch = repo.getBranch();
            if (branch != null && repo.exactRef(Constants.R_HEADS + branch) != null) {
                return Constants.R_HEADS + branch;
            }
            for (String candidate : List.of(Constants.R_HEADS + Constants.MASTER,
                    Constants.R_HEADS + "main")) {
                if (repo.exactRef(candidate) != null) {
                    return candidate;
                }
            }
        } catch (IOException ignored) {
            // 读不到分支信息 ⇒ 不做 no-merged 判定（本地领先远端那条判据仍然生效）
        }
        return null;
    }
}
