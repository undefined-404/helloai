package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 工作区 git 审计读取器（`GT-3`）：<b>平台侧</b>读挂载目录，回答「改了什么」。
 *
 * <h2>为什么是平台侧，而不是在沙箱里跑 {@code git}</h2>
 * <p>预设镜像 {@code node:20-bookworm-slim} 不带 git，且 {@code network-policy.default-action: deny}
 * 使沙箱拉不到远端（`GT-0` 实测）。在沙箱里执行 {@code git} 会 100% 死在 {@code command not found}，
 * 并把一次纯读操作写进用户可见的时间线。故这里用 JGit 直接读<b>宿主工作区目录</b>——
 * 该目录正是挂进沙箱 {@code /workspace} 的那一份，效果上等于「读了沙箱里的文件」，但没有一次
 * 进程外命令。</p>
 *
 * <h2>★为什么不读写 index（这条决定了并发下能不能用）</h2>
 * <p>执行器在沙箱里持续写文件，而 {@code git status} 的常规实现会<b>刷新并回写</b> {@code .git/index}
 * ——两侧同时写同一个 index 就会抢 {@code index.lock}，表现为「审计工具一跑，执行器的写就失败」，
 * 且失败在另一侧，极难归因。因此本类的 status 与 diff <b>走同一条路径</b>：
 * 取 base commit 的 tree，对<b>工作区快照树</b>做 {@link DiffFormatter#scan}。
 * 全程不碰 {@code .git/index}——快照用<b>临时索引文件</b>算（{@link WorktreeSnapshot}，
 * 等价 {@code GIT_INDEX_FILE}），仓库真索引一动不动。</p>
 *
 * <h2>★为什么与「代提交」共用同一棵树（2026-11-27 收口）</h2>
 * <p>原先这里用 {@link org.eclipse.jgit.treewalk.FileTreeIterator} 直接扫工作区，而
 * {@code ExecutorCommitService} 用「临时索引 + {@code add .}」建树。两者对 {@code .gitignore}
 * 的态度不同：前者<b>不</b>应用忽略规则，后者<b>应用</b>。后果不是「多列几个文件」这么轻——
 * 有 {@code node_modules/} 时审计清单被产物填满，{@link #MAX_ENTRIES} 截断后真实改动被挤出报告，
 * 而<b>漏报一个真实改动，比多报一堆产物严重得多</b>（当时把它写成了「刻意取舍」，其实只是两处
 * 实现没对齐）。现在两侧都走 {@link WorktreeSnapshot}：<b>审计列出的改动集合 == 提交会包含的
 * 改动集合</b>，这条不变量由「同一份代码」保证，而不是由「两处碰巧一致」保证。</p>
 *
 * <p><b>代价</b>：算树会向 {@code .git/objects} 写入 loose tree 对象，审计因此不是纯读。
 * 但它仍然<b>不</b>动 ref / 索引 / 工作区文件——对并发执行的工作区而言，会打架的是这三样。</p>
 *
 * <h2>★为什么 diff 必须以 commit 为界（不以工作区当前状态为界）</h2>
 * <p>实测：执行方每 8ms 追加写文件，读到的是一份<b>看起来完全合法、只是偏短</b>的快照，
 * 末行永远完整、读不到 EOF。拿它评审「这条没做」是在评审一个中间态，而中间态没有任何标记。
 * 故所有对外结论都带 {@code baseSha} / {@code headSha}，让读的人知道这是<b>哪两个点</b>之间的差别。</p>
 */
public final class GitAuditReader {

    /** 单次返回的文件条目上限（防一次列几万个文件把上下文打爆）。 */
    public static final int MAX_ENTRIES = 200;

    /** 单次返回的 patch 字符上限（`RV-12` 同口径：与工具输出裁剪阈值一致，避免二次裁剪）。 */
    public static final int MAX_PATCH_CHARS = 16_000;

    /** trailer 聚合默认条数上限（trailer 键名见 {@link GitTrailers}——读写两侧单一事实源）。 */
    public static final int MAX_COMMITS = 50;

    private GitAuditReader() {
    }

    /**
     * 一条文件改动。
     *
     * @param path        相对仓库根的路径（统一 {@code /} 分隔，便于模型与前端比对）
     * @param changeType  {@code ADD} / {@code MODIFY} / {@code DELETE} / {@code RENAME} / {@code COPY}
     * @param patch       unified diff 文本；未请求 patch 或超过单条上限时为 {@code null}
     */
    public record FileChange(String path, String changeType, String patch) {
    }

    /**
     * 一次审计的结论。
     *
     * @param baseRef 解析后的基础引用（回显，便于确认「跟谁比」）
     * @param baseSha 基础提交 sha（{@code null} ⇒ 空仓库 / 无法解析）
     * @param headSha 当前 HEAD sha（{@code null} ⇒ 尚未提交过）
     * @param branch  当前分支名（detached 时为 {@code null}）
     * @param changes 文件改动清单（可能被 {@link #MAX_ENTRIES} 截断）
     * @param totalChanges 截断前的真实条数
     */
    public record AuditReport(String baseRef, String baseSha, String headSha, String branch,
                              List<FileChange> changes, int totalChanges) {

        /** 是否发生过截断（调用方据此提示「还有更多」）。 */
        public boolean truncated() {
            return totalChanges > changes.size();
        }
    }

    /**
     * 一次提交（trailer 聚合结果）。
     *
     * @param sha       提交 sha
     * @param shortSha  短 sha（7 位，日志与报告里用）
     * @param subject   首行
     * @param agentId   从 {@link GitTrailers#AGENT} 读到的执行者；缺省 {@code null}
     * @param subTaskId 从 {@link GitTrailers#SUB_TASK} 读到的子任务；缺省 {@code null}
     */
    public record CommitInfo(String sha, String shortSha, String subject, String agentId,
                             String subTaskId) {
    }

    /**
     * 读工作区相对 base 的改动（不读写 index）。
     *
     * @param repoDir 仓库宿主目录（非 null；不存在即抛 {@link NotARepositoryException}）
     * @param baseRef 基础引用（分支名 / sha / {@code HEAD}；空白 ⇒ {@code HEAD}）
     * @param withPatch 是否生成 patch 文本（{@code false} 只列文件名，快得多）
     * @return 审计结论
     * @throws NotARepositoryException 目录不存在 / 不是 git 仓库 / base 无法解析
     */
    public static AuditReport audit(Path repoDir, String baseRef, boolean withPatch)
            throws NotARepositoryException {
        String ref = baseRef == null || baseRef.isBlank() ? "HEAD" : baseRef.trim();
        requireRepository(repoDir);
        File indexFile;
        try {
            indexFile = WorktreeSnapshot.createIndexFile();
        } catch (IOException e) {
            throw new NotARepositoryException("创建工作区快照临时索引失败: " + describe(e));
        }
        try (Repository repo = WorktreeSnapshot.open(repoDir, indexFile)) {
            ObjectId baseId = repo.resolve(ref);
            if (baseId == null) {
                throw new NotARepositoryException("无法解析基础引用: " + ref
                        + "（可能尚未产生任何提交，或该分支不存在）");
            }
            String branch = repo.getBranch();
            String headSha = shaOrNull(repo.resolve("HEAD"));
            // 与代提交同一棵树、同一条 ignore 口径：审计列出的改动 == 提交会包含的改动。
            // 基准必须传 baseId（不是 HEAD）：审计问的是「相对 baseRef 改了什么」，
            // 传 HEAD 会让非 HEAD 基线的审计把中间提交也算成工作区改动
            WorktreeSnapshot.Staged staged = WorktreeSnapshot.stage(repo, baseId);
            List<FileChange> changes = new ArrayList<>();
            int total;
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            try (ObjectReader reader = repo.newObjectReader();
                 DiffFormatter formatter = new DiffFormatter(sink)) {
                formatter.setRepository(repo);
                formatter.setDiffComparator(RawTextComparator.DEFAULT);
                // 不开 rename 检测：需要额外扫描未变更内容，代价高，
                // 且「改名」在评审语义里等价于「删一个 + 加一个」，不会丢信息。
                formatter.setDetectRenames(false);
                AbstractTreeIterator oldTree = treeParser(reader, baseId);
                AbstractTreeIterator newTree = treeParserOfTree(reader, staged.treeId());
                List<DiffEntry> entries = formatter.scan(oldTree, newTree);
                total = entries.size();
                for (DiffEntry entry : entries) {
                    if (changes.size() >= MAX_ENTRIES) {
                        break;
                    }
                    changes.add(new FileChange(pathOf(entry), entry.getChangeType().name(),
                            withPatch ? readPatch(formatter, entry, sink) : null));
                }
            }
            return new AuditReport(ref, baseId.name(), headSha, branch, changes, total);
        } catch (NotARepositoryException e) {
            throw e;
        } catch (Exception e) {
            throw new NotARepositoryException("读取工作区改动失败: " + describe(e));
        } finally {
            WorktreeSnapshot.deleteIndexFile(indexFile);
        }
    }

    /**
     * 按 commit trailer 聚合提交（跨分支把同一子任务的多次尝试并起来看）。
     *
     * <p><b>浅克隆的边界</b>：{@code cloneDepth=1} 时历史只有最近一次提交，按 trailer 聚合
     * 自然只能看见最新的那一条。这不是缺陷、但必须让人知道——否则「只有一条」会被读成
     * 「只做过一次」。返回结果里由调用方回显 {@code depthLimited} 提示。</p>
     *
     * @param repoDir  仓库宿主目录
     * @param trailerKey trailer 键（如 {@link GitTrailers#SUB_TASK}）
     * @param trailerValue trailer 值（按<b>整值</b>匹配，不用子串——否则 {@code 12} 会命中 {@code 123}）
     * @param limit    条数上限（≤0 ⇒ {@link #MAX_COMMITS}）
     * @return 命中的提交（新→旧）
     */
    public static List<CommitInfo> commitsByTrailer(Path repoDir, String trailerKey,
                                                    String trailerValue, int limit)
            throws NotARepositoryException {
        if (trailerKey == null || trailerKey.isBlank() || trailerValue == null || trailerValue.isBlank()) {
            throw new NotARepositoryException("按 trailer 聚合需要同时给出 key 与 value");
        }
        int max = limit <= 0 ? MAX_COMMITS : Math.min(limit, MAX_COMMITS);
        try (Git git = open(repoDir)) {
            Repository repo = git.getRepository();
            List<ObjectId> starts = reachableStarts(repo);
            if (starts.isEmpty()) {
                return List.of();
            }
            List<CommitInfo> out = new ArrayList<>();
            try (RevWalk walk = new RevWalk(repo)) {
                for (ObjectId start : starts) {
                    walk.markStart(walk.parseCommit(start));
                }
                for (RevCommit commit : walk) {
                    if (out.size() >= max) {
                        break;
                    }
                    String full = commit.getFullMessage();
                    String matched = trailerValue(full, trailerKey);
                    if (matched == null || !matched.equals(trailerValue.trim())) {
                        continue;
                    }
                    out.add(new CommitInfo(commit.getName(), commit.getName().substring(0, 7),
                            firstLine(full), trailerValue(full, GitTrailers.AGENT),
                            trailerValue(full, GitTrailers.SUB_TASK)));
                }
            }
            return out;
        } catch (NotARepositoryException e) {
            throw e;
        } catch (Exception e) {
            throw new NotARepositoryException("按 trailer 聚合提交失败: " + describe(e));
        }
    }

    /**
     * 聚合的起点集合：<b>HEAD + 全部本地分支 + 全部远端跟踪分支</b>。
     *
     * <p><b>为什么不能只看 HEAD（这是 `GT-4` 实测暴露的缺陷）</b>：执行者分支的提交<b>只能从它自己的
     * ref 到达</b>——平台代提交时刻意<b>不 checkout</b>（见 {@code ExecutorCommitService}：
     * 工作区有第二个写者，动 HEAD / 索引 / 工作区都会伤到执行器），于是 HEAD 永远停在任务基线，
     * 从 HEAD 走不到任何执行者提交。只看 HEAD 的结果是<b>聚合恒为空</b>，而空结果看起来像
     * 「这个子任务还没提交过」，不像缺陷（判据 9：空集恒真）。</p>
     *
     * <p>也不只看本地分支：外部 agent 的提交先出现在<b>远端跟踪分支</b>上（`GT-12` 前进后），
     * 只扫 {@code refs/heads} 会漏掉它们——而「跨分支聚合到外部 agent 也不漏」正是本方法的目的。</p>
     */
    private static List<ObjectId> reachableStarts(Repository repo) throws java.io.IOException {
        List<ObjectId> starts = new ArrayList<>();
        ObjectId head = repo.resolve(Constants.HEAD);
        if (head != null) {
            // 分离 HEAD 不在 refs/heads 里，单独补一次；RevWalk 会去重，重复 markStart 无害
            starts.add(head);
        }
        for (Ref ref : repo.getRefDatabase().getRefsByPrefix(Constants.R_HEADS)) {
            if (ref.getObjectId() != null) {
                starts.add(ref.getObjectId());
            }
        }
        for (Ref ref : repo.getRefDatabase().getRefsByPrefix(Constants.R_REMOTES)) {
            if (ref.getObjectId() != null) {
                starts.add(ref.getObjectId());
            }
        }
        return starts;
    }

    /**
     * 目录级三态校验（给人看的排障文案；「快照怎么算」不在这里）。
     *
     * <p>两种失败必须分开说：目录不存在 = 「clone 还没跑 / 工作区根配错」；
     * 目录存在但无 {@code .git} = 「目录在，但不是仓库」。合成一句「不是仓库」时，
     * 排障第一件事就是去翻到底哪边没配。</p>
     */
    private static void requireRepository(Path repoDir) throws NotARepositoryException {
        if (repoDir == null) {
            throw new NotARepositoryException("未提供仓库目录");
        }
        if (!Files.isDirectory(repoDir)) {
            throw new NotARepositoryException("仓库目录不存在: " + repoDir
                    + "（clone 尚未执行，或工作区根配置与实际不一致）");
        }
        if (!Files.isDirectory(repoDir.resolve(".git"))) {
            throw new NotARepositoryException("目录存在但不是 git 仓库: " + repoDir);
        }
    }

    /**
     * 打开仓库（<b>只</b>用于 trailer 聚合这类不碰工作区的读）。
     *
     * <p>需要算工作区快照的路径（{@link #audit}）不走这里——它必须用临时索引打开，
     * 见 {@link WorktreeSnapshot#open}。</p>
     */
    static Git open(Path repoDir) throws NotARepositoryException {
        requireRepository(repoDir);
        try {
            return Git.open(repoDir.toFile());
        } catch (Exception e) {
            throw new NotARepositoryException("打开仓库失败: " + describe(e));
        }
    }

    private static AbstractTreeIterator treeParser(ObjectReader reader, ObjectId commitId)
            throws NotARepositoryException {
        try (RevWalk walk = new RevWalk(reader)) {
            RevCommit commit = walk.parseCommit(commitId);
            CanonicalTreeParser parser = new CanonicalTreeParser();
            parser.reset(reader, commit.getTree());
            return parser;
        } catch (Exception e) {
            throw new NotARepositoryException("解析基础提交失败: " + describe(e));
        }
    }

    /** 直接按树 id 建解析器（工作区快照树没有 commit 可解析）。 */
    private static AbstractTreeIterator treeParserOfTree(ObjectReader reader, ObjectId treeId)
            throws NotARepositoryException {
        try {
            CanonicalTreeParser parser = new CanonicalTreeParser();
            parser.reset(reader, treeId);
            return parser;
        } catch (Exception e) {
            throw new NotARepositoryException("解析工作区快照树失败: " + describe(e));
        }
    }

    /**
     * 改动条目的对外路径。
     *
     * <p><b>删除必须用旧路径</b>：{@link DiffEntry#getNewPath()} 对删除返回 {@code /dev/null}
     * （JGit 的 {@link DiffEntry#DEV_NULL}）。原样输出时清单里会出现一堆与仓库无关的
     * {@code /dev/null}，而<b>真正被删的文件名无处可查</b>——评审据此判断「有没有误删」时，
     * 看到的全是同一个名字。</p>
     */
    private static String pathOf(DiffEntry entry) {
        return entry.getChangeType() == DiffEntry.ChangeType.DELETE
                ? entry.getOldPath() : entry.getNewPath();
    }

    /** 生成单条 patch 并钳制长度（超限截断并标注，不静默丢）。 */
    private static String readPatch(DiffFormatter formatter, DiffEntry entry, ByteArrayOutputStream sink) {
        try {
            sink.reset();
            formatter.format(entry);
            String text = sink.toString(StandardCharsets.UTF_8);
            if (text.length() > MAX_PATCH_CHARS) {
                return text.substring(0, MAX_PATCH_CHARS) + "\n…(patch 已截断，共 " + text.length() + " 字符)";
            }
            return text;
        } catch (Exception e) {
            return "(patch 生成失败: " + describe(e) + ")";
        }
    }

    /**
     * 从 commit message 里读一个 trailer 的值（{@code Key: value} 形态，大小写不敏感匹配键）。
     *
     * <p>只认<b>行首</b>的形态：正文里随便一句「SubTask-Id: 7」不该被当成 trailer，
     * 否则一段描述性文字就能伪造归属。</p>
     */
    static String trailerValue(String message, String key) {
        if (message == null || key == null) {
            return null;
        }
        for (String raw : message.split("\n")) {
            String line = raw.trim();
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if (line.substring(0, colon).trim().equalsIgnoreCase(key)) {
                String value = line.substring(colon + 1).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "";
        }
        int nl = message.indexOf('\n');
        return (nl < 0 ? message : message.substring(0, nl)).trim();
    }

    private static String shaOrNull(ObjectId id) {
        return id == null ? null : id.name();
    }

    /**
     * 读取仓库 HEAD 指向的提交 sha（`B4-2`：候选工作区与候选 sha 一致性校验用）。
     *
     * <p>JGit 只允许出现在 {@code runtime.git} 包（`GT-1`），故 review 侧不直接 open 仓库。</p>
     *
     * @param repoDir 仓库目录
     * @return HEAD 提交 sha；目录不可读 / 空仓库 / 无 HEAD 时返回 {@code null}（调用方 fail-close）
     */
    public static String readHeadSha(Path repoDir) {
        if (repoDir == null) {
            return null;
        }
        try (Git git = Git.open(repoDir.toFile())) {
            return shaOrNull(git.getRepository().resolve(Constants.HEAD));
        } catch (Exception e) {
            return null;
        }
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /**
     * 「读不到仓库」的<b>已分类</b>失败。
     *
     * <p>刻意<b>不继承</b> {@code RuntimeException}：这是可预期的业务态（仓库还没 clone、
     * 分支不存在），调用方必须显式处理。做成受检异常能让「忘记处理」在编译期暴露，
     * 而不是在运行期变成一次静默的工具失败。</p>
     */
    public static class NotARepositoryException extends Exception {
        public NotARepositoryException(String message) {
            super(message);
        }
    }
}
