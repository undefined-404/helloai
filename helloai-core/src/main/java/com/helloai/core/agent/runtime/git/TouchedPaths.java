package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 某个执行者分支「碰了哪些文件」（`GT-8`）——<b>确定性可重算</b>的文件集。
 *
 * <h2>★为什么不由 agent 自报</h2>
 * <p>agent 自报的清单无法验证，而它要被用来判「两个 agent 是否撞了同一个文件」——一个漏报或
 * 虚报就会让这条告警失真，且<b>失真时没有任何现象</b>（不报错、不告警，只是判断错了）。
 * 故一律从 git 对象算：<b>同一个 base 到同一个 tip 之间，任何人算出的文件集必须完全一致</b>。</p>
 *
 * <h2>★它不能用来「预判并行」</h2>
 * <p>「要改哪些文件」是执行<b>后</b>才知道的事实。派发时它不存在，所以本类<b>不参与派发决策</b>。
 * 它能做的是两件事，都发生在<b>事后</b>：</p>
 * <ol>
 *   <li><b>合并前同文件告警</b>：两个 {@code a{n}} 碰了同一文件时提示「可能互相覆盖」。
 *       只告警、不阻止——同文件改动不必然冲突（改的是不同行时 git 能自动合并），
 *       阻止会把大量合法情形挡掉；</li>
 *   <li><b>越界判据</b>：reviewer 判「是否碰了执行约束里声明的范围之外的文件」。</li>
 * </ol>
 *
 * <h2>为什么删除要算进去</h2>
 * <p>只看新增 / 修改会漏掉最危险的一类碰撞：A 删了某文件、B 又在同一文件上加内容。
 * 那是真冲突，而它不出现在「新增 + 修改」的并集里。</p>
 *
 * <h2>为什么不碰索引</h2>
 * <p>{@code DiffCommand} 只读两个 commit 的树，全程不读写 {@code .git/index}——与
 * {@link GitAuditReader} 同一条纪律（执行器在沙箱里持续写文件，平台侧刷新索引会让失败
 * 出现在<b>执行器那一侧</b>，那时没人会想到是平台干的）。</p>
 */
final class TouchedPaths {

    private static final Logger log = LoggerFactory.getLogger(TouchedPaths.class);

    /** 单条分支列的路径上限（防一次列几万个文件把告警文本撑爆；截断必显式标注，不静默丢）。 */
    static final int MAX_PATHS = 200;

    private TouchedPaths() {
    }

    /**
     * 一条分支的触碰结果。
     *
     * @param tip     被比较的 tip sha（{@code null} ⇒ 分支不可解析）
     * @param paths   触碰的相对路径（已排序去重，统一 {@code /}；可能被 {@link #MAX_PATHS} 截断）
     * @param total   截断前的真实条数
     * @param segment 「从哪算起」的说明（{@code base..tip}；{@code null} 表示无法比较）
     */
    record Touched(String tip, List<String> paths, int total, String segment) {

        boolean truncated() {
            return total > paths.size();
        }

        /** 是否真的比较过（{@code false} ⇒ 无法判定，调用方不得当成「零改动」）。 */
        boolean known() {
            return segment != null;
        }
    }

    /**
     * 算某个 ref 相对 base 触碰了哪些文件（{@code base..tip} 的提交差异）。
     *
     * <p><b>为什么不传 {@code null} 让 base 默认成 HEAD</b>：本类服务于「这条执行者分支改了
     * 哪些文件」，而平台工作区的 HEAD 恒停在任务基线（{@link ExecutorCommitService} 刻意
     * 永不 checkout）——默认成 HEAD 会把<b>所有分支的全部提交</b>都算进来，看起来像每条
     * 分支都动了整个仓库。故 base 必须由调用方显式给出。</p>
     *
     * <p><b>为什么不抛异常</b>：这是告警链路上的辅助信息，取不到时返回
     * {@code segment == null} 让调用方说「无法判定」——比让整条合并流程失败合理得多。
     * 但<b>不静默</b>：无法判定的原因进 debug 日志。</p>
     *
     * @param repoDir    仓库目录
     * @param branchRef  分支短名或任意可解析 ref
     * @param baseCommit 比较基准（{@code null} ⇒ 无法比较）
     * @return 触碰结果（不返回 {@code null}）
     */
    static Touched of(Path repoDir, String branchRef, String baseCommit) {
        if (repoDir == null || branchRef == null || branchRef.isBlank()
                || baseCommit == null || baseCommit.isBlank()) {
            return new Touched(null, List.of(), 0, null);
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repo = git.getRepository();
            ObjectId tip = repo.resolve(branchRef);
            ObjectId base = repo.resolve(baseCommit);
            if (tip == null || base == null || ObjectId.zeroId().equals(tip)
                    || ObjectId.zeroId().equals(base)) {
                return new Touched(tip == null ? null : tip.getName(), List.of(), 0, null);
            }
            String segment = base.getName() + ".." + tip.getName();
            // 同一提交 ⇒ 空集，且这是「确定的空」而不是「算不出来」
            if (tip.equals(base)) {
                return new Touched(tip.getName(), List.of(), 0, segment);
            }
            Set<String> paths = new LinkedHashSet<>();
            int total = 0;
            for (DiffEntry entry : git.diff()
                    .setOldTree(treeOf(repo, base))
                    .setNewTree(treeOf(repo, tip))
                    .setShowNameAndStatusOnly(true)
                    .call()) {
                total++;
                if (paths.size() < MAX_PATHS) {
                    paths.add(pathOf(entry));
                }
            }
            List<String> sorted = new ArrayList<>(paths);
            sorted.sort(String::compareTo);
            return new Touched(tip.getName(), sorted, total, segment);
        } catch (Exception e) {
            log.debug("算 touchedPaths 失败（不影响主链路）: repo={}, ref={}, base={}, err={}",
                    repoDir, branchRef, baseCommit, e.toString());
            return new Touched(null, List.of(), 0, null);
        }
    }

    /**
     * 两条分支的交集（碰撞候选路径）。
     *
     * <p><b>只回答「值得看一眼的那些文件」</b>，不判「是否真冲突」——那要看具体行的内容
     * （{@code MergeCommand} 会判）。两者混为一谈会让「同文件但不同行」的合法情形被误挡。</p>
     *
     * @return 交集（已排序；任一侧无法判定 ⇒ 空集）
     */
    static List<String> intersect(Touched left, Touched right) {
        if (left == null || right == null || !left.known() || !right.known()) {
            return List.of();
        }
        Set<String> other = new LinkedHashSet<>(right.paths());
        List<String> both = new ArrayList<>();
        for (String path : left.paths()) {
            if (other.contains(path)) {
                both.add(path);
            }
        }
        both.sort(String::compareTo);
        return both;
    }

    /**
     * 两条 ref 的 merge-base（分叉点）。
     *
     * <p><b>为什么必须用分叉点当基准，而不是任务分支 tip</b>：若拿 tip 当基准，先合进来的
     * S1 的改动会被算成 S2 的改动 ⇒ 每次合并都报一批假碰撞，久了这条告警就没人看。
     * 用分叉点则「各自从那以后改了什么」两边对称。</p>
     *
     * <p><b>浅克隆的边界（不掩盖）</b>：{@code cloneDepth=1} 时历史只有一次提交，
     * merge-base 算不出来 ⇒ 返回 {@code null}（调用方据此说「无法判定」，<b>不是「零碰撞」</b>）。
     * `GT-0` ③ 已实测浅克隆下 {@code merge-base} 返回 RC=1，故这是已预期形态。</p>
     *
     * @return merge-base sha；任一侧不可解析 / 无共同祖先 ⇒ {@code null}
     */
    static String mergeBase(Path repoDir, String left, String right) {
        if (repoDir == null || left == null || left.isBlank() || right == null || right.isBlank()) {
            return null;
        }
        try (Git git = Git.open(repoDir.toFile())) {
            Repository repo = git.getRepository();
            ObjectId a = repo.resolve(left);
            ObjectId b = repo.resolve(right);
            if (a == null || b == null) {
                return null;
            }
            if (a.equals(b)) {
                return a.getName();
            }
            try (RevWalk walk = new RevWalk(repo)) {
                walk.setRevFilter(RevFilter.MERGE_BASE);
                walk.markStart(walk.parseCommit(a));
                walk.markStart(walk.parseCommit(b));
                RevCommit base = walk.next();
                return base == null ? null : base.getName();
            }
        } catch (Exception e) {
            log.debug("算 merge-base 失败（浅克隆下是已预期形态）: repo={}, {} vs {}, err={}",
                    repoDir, left, right, e.toString());
            return null;
        }
    }

    /**
     * 对外路径：<b>删除用旧路径</b>。
     *
     * <p>{@link DiffEntry#getNewPath()} 对删除返回 {@code /dev/null}。原样输出时清单里会出现
     * 一堆与仓库无关的 {@code /dev/null}，而<b>真正被删的文件名无处可查</b>——判「有没有误删」
     * 时看到的全是同一个名字。与 {@code GitAuditReader#pathOf} 同一口径（同一事实两处实现
     * 必分叉，故照抄其判据并注明来源）。</p>
     */
    private static String pathOf(DiffEntry entry) {
        return entry.getChangeType() == DiffEntry.ChangeType.DELETE
                ? entry.getOldPath() : entry.getNewPath();
    }

    /** commit sha → 树迭代器（{@code DiffCommand} 只吃树，不吃 commit）。 */
    private static AbstractTreeIterator treeOf(Repository repo, ObjectId commitId) throws Exception {
        try (RevWalk walk = new RevWalk(repo)) {
            CanonicalTreeParser parser = new CanonicalTreeParser();
            try (ObjectReader reader = repo.newObjectReader()) {
                parser.reset(reader, walk.parseCommit(commitId).getTree());
            }
            return parser;
        }
    }
}