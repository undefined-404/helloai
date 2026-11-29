package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.AddCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEditor;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作区快照树（`GT-4`）：「<b>工作区现在是什么样子</b>」的<b>唯一</b>实现。
 *
 * <h2>为什么必须唯一</h2>
 * <p>「工作区快照」有两个消费方，一个写、一个读：{@link ExecutorCommitService} 拿它<b>造提交</b>，
 * {@link GitAuditReader} 拿它<b>算 diff 给 reviewer 看</b>。两处各写一份会立刻分叉，而分叉的症状
 * 是<b>静默的</b>：审计报告列出 40 个文件、提交里只有 12 个，reviewer 据此评审一份并不存在的改动——
 * 两边都「成功」，只是看的不是同一棵树。</p>
 *
 * <p>历史上这两处确实分叉过：提交走「临时索引 + {@code add .}」（尊重 {@code .gitignore}），
 * 审计走 {@link org.eclipse.jgit.treewalk.FileTreeIterator}（<b>不</b>尊重）。有
 * {@code node_modules/} 时审计会列出成千个被忽略文件，而 {@code MAX_ENTRIES} 截断会把真实改动
 * 挤出清单——<b>漏报一个真实改动，比多报一堆产物严重得多</b>。</p>
 *
 * <h2>★为什么不自己实现 {@code .gitignore}</h2>
 * <p>临时索引 + {@code add .} 让 JGit 按它<b>本来就实现</b>的语义过滤。自己写一遍规则，第一版
 * 一定漏掉取反 {@code !}、目录尾斜杠、嵌套 {@code .gitignore}、全局 excludes 这些形态，症状是
 * 「{@code node_modules} 进了仓库」——不报错，只是仓库变得不可用。</p>
 *
 * <h2>★{@code add .} 之后为什么还要打补丁（`G-058`）</h2>
 * <p>光靠 {@code add .} 在 Windows 宿主上会产出<b>三类伪变更</b>，实测 {@code 2383 files changed}：
 * <ol>
 *   <li><b>行尾</b>：clone 落盘即 CRLF、基准是 LF ⇒ 每行「删了又加」。这类由
 *       {@link GitDeterministicConfig#normalizeWorktree} 在工作区侧收口（它<b>改文件</b>，
 *       不在本类做——本类不写工作区）。</li>
 *   <li><b>执行位</b>：基准里 {@code 100755} 的脚本，在工作区是 {@code 644}（Windows 无执行位、
 *       {@code core.fileMode=false} 也不参与判定）⇒ {@code add .} 按 {@code 644} 建条目，
 *       与基准的 {@code 755} 一比就是一次 mode 变更。<b>本类收口</b>：一律以基准 commit 的
 *       mode 为准。</li>
 *   <li><b>已跟踪但被忽略</b>：{@code add .} 会<b>跳过</b>被 {@code .gitignore} 命中的路径，
 *       即使它<b>已经在基准里被跟踪</b>。于是「文件还在、内容没变」被算成<b>删除</b>
 *       （本仓实测 {@code .impeccable/live/config.json}、{@code scripts/powershell/tools/PgExec.java}）。
 *       <b>本类收口</b>：基准里有、工作区文件还在、临时索引里没有 ⇒ 按基准内容补回。</li>
 * </ol>
 * <p>第 3 条比它看起来严重：它会让代提交<b>删掉两个真实文件</b>，而且提交信息、返回状态全是
 * {@code COMMITTED}——「归因错误比失败更贵」。</p>
 *
 * <h2>★为什么不碰仓库自己的 {@code .git/index}</h2>
 * <p>执行器在沙箱里持续写文件，索引若被刷新并回写，两侧会抢 {@code index.lock}，而失败出现在
 * <b>执行器那一侧</b>——那时没人会想到是平台这边干的。故本类只认调用方给的<b>临时索引文件</b>
 * （等价 {@code GIT_INDEX_FILE}），仓库真索引全程不动。{@code GitAuditReaderTest} 用「索引字节与
 * mtime 前后一致」做了反证。</p>
 *
 * <h2>已知副作用（有意为之，不掩盖）</h2>
 * <p>算树会向 {@code .git/objects} 写入 loose tree 对象。审计因此从「纯读」变成「读工作区 + 写对象库」，
 * 但<b>不</b>动任何 ref、不动索引、不动工作区文件——对一个并发执行的工作区而言，这三样才是会打架的东西。
 * 残留的 tree 对象无引用，由常规 gc 回收。</p>
 */
final class WorktreeSnapshot {

    private static final Logger log = LoggerFactory.getLogger(WorktreeSnapshot.class);

    /** add 的通配（等价 {@code git add .}；不写 {@code *} —— 那会漏掉子目录与点文件）。 */
    private static final String ALL_PATHS = ".";

    private WorktreeSnapshot() {
    }

    /**
     * 快照结果。
     *
     * @param treeId       工作区快照的树
     * @param entryCount   索引条目数（用于识别「暂存其实没成功」这种灾难性但静默的情形）
     * @param restoredPaths 被 {@code .gitignore} 跳过、按基准内容补回的已跟踪路径（排障用，正常应为空）
     * @param remodePaths  执行位被对齐回基准 mode 的路径（排障用）
     */
    record Staged(ObjectId treeId, int entryCount, List<String> restoredPaths, List<String> remodePaths) {

        /** 为了不让「补丁」变成隐形的：有任何对齐动作都值得记一笔（不报错，但要看得到）。 */
        boolean patched() {
            return !restoredPaths.isEmpty() || !remodePaths.isEmpty();
        }
    }

    /**
     * 把工作区全量暂存成树。
     *
     * <p>前提：{@code repo} 的索引必须已指向<b>临时文件</b>（由 {@link #open(Path, File)} 保证）。
     * 用真索引调用会把执行器正在写的文件状态写进仓库索引。</p>
     *
     * @param repo       已把索引指向临时文件的仓库
     * @param baseCommit 比对的基准提交（{@code HEAD} / 分支 tip）；{@code null} ⇒ 只做 {@code add .}，
     *                   不做基准对齐（空仓库没有基准可比）。<b>基准取错等于把对齐做错</b>，
     *                   故由调用方显式给出，不在这里默认成 {@code HEAD}
     */
    static Staged stage(Repository repo, ObjectId baseCommit) throws IOException, GitAPIException {
        DirCache cache = new AddCommand(repo).addFilepattern(ALL_PATHS).call();
        int entryCount = cache.getEntryCount();
        List<String> restored = new ArrayList<>();
        List<String> remoded = new ArrayList<>();
        if (baseCommit != null) {
            alignWithBase(repo, cache, baseCommit, restored, remoded);
        }
        try (ObjectInserter inserter = repo.newObjectInserter()) {
            ObjectId treeId = cache.writeTree(inserter);
            inserter.flush();
            return new Staged(treeId, entryCount, restored, remoded);
        }
    }

    /**
     * 把临时索引对齐到基准 commit 的形态（`G-058` ③ 两类噪声）。
     *
     * <p>只做两件事，都在<b>临时索引</b>上，不碰工作区、不碰真索引：</p>
     * <ol>
     *   <li><b>补回被忽略的已跟踪文件</b>：基准里有、工作区文件还在、{@code add .} 没加进来
     *       ⇒ 用<b>工作区当前内容</b>入对象库并按基准 mode 建条目。用工作区内容而不是基准内容，
     *       是为了让「agent 改了一个被 ignore 的已跟踪文件」这件事<b>仍然被记进提交</b>——
     *       它确实改了，就该出现在 diff 里。</li>
     *   <li><b>执行位对齐</b>：{@code FileMode} 只有 {@code MISSING} / {@code TREE} /
     *       {@code SYMLINK} / {@code GITLINK} / {@code REGULAR_FILE} / {@code EXECUTABLE_FILE}
     *       这几种，而「同一路径在基准是 755、快照是 644」在 diff 里<b>仍然是一次变更</b>
     *       （{@code core.fileMode=false} 只影响 {@code git status} 的判定，不影响
     *       {@link org.eclipse.jgit.diff.DiffFormatter} 比 tree 条目）。故必须显式对齐。</li>
     * </ol>
     */
    private static void alignWithBase(Repository repo, DirCache cache, ObjectId baseCommit,
                                      List<String> restored, List<String> remoded) throws IOException {
        Map<String, FileMode> baseModes = new LinkedHashMap<>();
        try (RevWalk walk = new RevWalk(repo); TreeWalk tw = new TreeWalk(repo)) {
            RevCommit commit = walk.parseCommit(baseCommit);
            tw.addTree(commit.getTree());
            tw.setRecursive(true);
            while (tw.next()) {
                baseModes.put(tw.getPathString(), tw.getFileMode(0));
            }
        }
        Path workTree = repo.getWorkTree().toPath();

        // ---- ① 补回被 .gitignore 跳过、但基准里已跟踪的文件
        Map<String, DirCacheEntry> present = new LinkedHashMap<>();
        for (int i = 0; i < cache.getEntryCount(); i++) {
            DirCacheEntry entry = cache.getEntry(i);
            present.put(entry.getPathString(), entry);
        }
        List<DirCacheEntry> toRestore = new ArrayList<>();
        try (ObjectInserter inserter = repo.newObjectInserter()) {
            for (Map.Entry<String, FileMode> e : baseModes.entrySet()) {
                String path = e.getKey();
                FileMode baseMode = e.getValue();
                if (present.containsKey(path) || baseMode == FileMode.GITLINK
                        || baseMode == FileMode.SYMLINK || baseMode == FileMode.TREE) {
                    continue;
                }
                Path file = workTree.resolve(path);
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    // 工作区真的没了 ⇒ 保留「删除」判定（那是真实改动，不能当噪声抹掉）
                    continue;
                }
                byte[] content = Files.readAllBytes(file);
                DirCacheEntry entry = new DirCacheEntry(path);
                entry.setFileMode(baseMode);
                entry.setObjectId(inserter.insert(Constants.OBJ_BLOB, content));
                entry.setLength(content.length);
                toRestore.add(entry);
                restored.add(path);
            }
            inserter.flush();
        }
        if (!toRestore.isEmpty()) {
            DirCacheEditor editor = cache.editor();
            for (DirCacheEntry entry : toRestore) {
                editor.add(new DirCacheEditor.PathEdit(entry.getPathString()) {
                    @Override
                    public void apply(DirCacheEntry ent) {
                        ent.setFileMode(entry.getFileMode());
                        ent.setObjectId(entry.getObjectId());
                        ent.setLength(entry.getLength());
                    }
                });
            }
            editor.finish();
            log.info("快照补回被 ignore 跳过的已跟踪文件（否则会被误报成删除）: count={}, paths={}",
                    toRestore.size(), restored);
        }

        // ---- ② 执行位对齐到基准（新增文件没有基准 ⇒ 保持 add 得到的 mode）
        List<String> modeChanged = new ArrayList<>();
        DirCacheEditor modeEditor = cache.editor();
        for (int i = 0; i < cache.getEntryCount(); i++) {
            DirCacheEntry entry = cache.getEntry(i);
            FileMode want = baseModes.get(entry.getPathString());
            if (want == null || want == FileMode.GITLINK || want == FileMode.SYMLINK
                    || want == FileMode.TREE) {
                continue;
            }
            if (!want.equals(entry.getFileMode())) {
                modeChanged.add(entry.getPathString());
                modeEditor.add(new DirCacheEditor.PathEdit(entry.getPathString()) {
                    @Override
                    public void apply(DirCacheEntry ent) {
                        ent.setFileMode(want);
                    }
                });
            }
        }
        if (!modeChanged.isEmpty()) {
            modeEditor.finish();
            remoded.addAll(modeChanged);
            log.debug("快照执行位已对齐基准（Windows 宿主无执行位，否则每个 755 脚本都是一次伪变更）: "
                    + "count={}", modeChanged.size());
        }
    }

    /**
     * 建一个空的临时索引文件。
     *
     * <p>{@code createTempFile} 会先落一个 0 字节文件，而 0 字节<b>不是</b>合法索引
     * （JGit 读它会失败或退化为空）。故先删掉，让 JGit 按「索引不存在 = 空索引」处理。</p>
     */
    static File createIndexFile() throws IOException {
        File temp = File.createTempFile("helloai-worktree-index-", ".tmp");
        if (!temp.delete()) {
            log.warn("临时索引文件未能预删（JGit 将按现有内容读取）: file={}", temp);
        }
        return temp;
    }

    /**
     * 打开仓库实例并让其索引指向临时文件。
     *
     * <p>{@code setMustExist(true)} 让「仓库没就位」在这里就变成明确失败，而不是后面 resolve 出
     * 一堆 {@code null}。目录级的三态校验（不存在 / 无 {@code .git} / 打开失败）由调用方做——
     * 那是给人看的排障文案，不属于「快照怎么算」。</p>
     */
    static Repository open(Path repoDir, File indexFile) throws IOException {
        return new FileRepositoryBuilder()
                .setGitDir(repoDir.resolve(".git").toFile())
                .setWorkTree(repoDir.toFile())
                .setIndexFile(indexFile)
                .setMustExist(true)
                .build();
    }

    /** 删临时索引（连带 {@code .lock}）；失败只 warn——残留文件不伤人，没人知道它存在才是问题。 */
    static void deleteIndexFile(File indexFile) {
        deleteOne(indexFile);
        if (indexFile != null) {
            deleteOne(new File(indexFile.getPath() + ".lock"));
        }
    }

    private static void deleteOne(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        file.setWritable(true);
        if (!file.delete()) {
            log.warn("临时索引文件未能删除（忽略）: file={}", file);
        }
    }
}