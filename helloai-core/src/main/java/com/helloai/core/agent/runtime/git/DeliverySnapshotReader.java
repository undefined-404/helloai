package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * 交付面板的 Git 快照读取器（`GT-15` / `B4-3`，只读）。
 *
 * <p><b>为什么放在 {@code agent.runtime.git} 包</b>：架构守卫限制 JGit 只允许在
 * {@code com.helloai.core.agent.runtime.git} 包内使用；task 域只消费本类暴露的纯值对象，
 * 不直接依赖 JGit。</p>
 *
 * <p><b>为什么 diff / commits 都现算不落库</b>：baseSha 与 mergedSha 已在库，diff 只是
 * 两个提交之间的确定性投影；落库会产生「存的 diff 与分支现状不符」的第二事实源。</p>
 */
public final class DeliverySnapshotReader {

    private DeliverySnapshotReader() {
    }

    /** 任务分支当前 HEAD 信息。 */
    public record HeadInfo(String sha, String subject, String at) {
    }

    /** 单个文件的净改动（A/M/D/R）+ unified diff 文本。 */
    public record FileDiff(String path, String changeType, int additions, int deletions,
                           boolean binary, String diff) {
    }

    /** 两个提交区间内的提交来源信息。 */
    public record CommitInfo(String sha, Long subTaskId, String author, String subject, String at) {
    }

    /**
     * 解析分支当前 HEAD；分支不存在或引用无法解析时返回 {@code null}。
     */
    public static HeadInfo head(Path repoDir, String branch) throws GitAuditReader.NotARepositoryException {
        if (branch == null || branch.isBlank()) {
            return null;
        }
        String name = branch.trim();
        try (Git git = GitAuditReader.open(repoDir)) {
            Repository repo = git.getRepository();
            ObjectId id = repo.resolve("refs/heads/" + name);
            if (id == null) {
                id = repo.resolve(name);
            }
            if (id == null) {
                return null;
            }
            try (RevWalk walk = new RevWalk(repo)) {
                RevCommit commit = walk.parseCommit(id);
                return new HeadInfo(commit.getName(), nullToEmpty(commit.getShortMessage()),
                        formatAt(firstIdent(commit)));
            }
        } catch (GitAuditReader.NotARepositoryException e) {
            throw e;
        } catch (Exception e) {
            throw new GitAuditReader.NotARepositoryException("读取分支 HEAD 失败: " + describe(e));
        }
    }

    /** 解析引用（分支名 / sha）为提交 sha；无法解析返回 {@code null}。 */
    public static String resolve(Path repoDir, String ref) throws GitAuditReader.NotARepositoryException {
        if (ref == null || ref.isBlank()) {
            return null;
        }
        String trimmed = ref.trim();
        try (Git git = GitAuditReader.open(repoDir)) {
            Repository repo = git.getRepository();
            ObjectId id = repo.resolve(trimmed);
            if (id == null) {
                id = repo.resolve("refs/heads/" + trimmed);
            }
            if (id == null) {
                id = repo.resolve("refs/remotes/origin/" + trimmed);
            }
            return id == null ? null : id.name();
        } catch (GitAuditReader.NotARepositoryException e) {
            throw e;
        } catch (Exception e) {
            throw new GitAuditReader.NotARepositoryException("解析引用失败: " + describe(e));
        }
    }

    /** {@code ancestorSha} 是否为 {@code descendantSha} 的祖先（相等也算祖先）。 */
    public static boolean isAncestor(Path repoDir, String ancestorSha, String descendantSha)
            throws GitAuditReader.NotARepositoryException {
        if (ancestorSha == null || ancestorSha.isBlank()
                || descendantSha == null || descendantSha.isBlank()) {
            return false;
        }
        try (Git git = GitAuditReader.open(repoDir)) {
            Repository repo = git.getRepository();
            ObjectId ancestor = repo.resolve(ancestorSha.trim());
            ObjectId descendant = repo.resolve(descendantSha.trim());
            if (ancestor == null || descendant == null) {
                throw new GitAuditReader.NotARepositoryException(
                        "无法解析提交: ancestor=" + ancestorSha + ", descendant=" + descendantSha);
            }
            if (ancestor.equals(descendant)) {
                return true;
            }
            try (RevWalk walk = new RevWalk(repo)) {
                return walk.isMergedInto(walk.parseCommit(ancestor), walk.parseCommit(descendant));
            }
        } catch (GitAuditReader.NotARepositoryException e) {
            throw e;
        } catch (Exception e) {
            throw new GitAuditReader.NotARepositoryException("判定祖先关系失败: " + describe(e));
        }
    }

    /**
     * 计算 {@code baseSha..mergedSha} 之间两棵提交树的文件净改动（现算，不读写 index）。
     */
    public static List<FileDiff> diff(Path repoDir, String baseSha, String mergedSha)
            throws GitAuditReader.NotARepositoryException {
        if (baseSha == null || baseSha.isBlank() || mergedSha == null || mergedSha.isBlank()) {
            throw new GitAuditReader.NotARepositoryException("计算 diff 需要 baseSha 与 mergedSha");
        }
        try (Git git = GitAuditReader.open(repoDir)) {
            Repository repo = git.getRepository();
            ObjectId base = repo.resolve(baseSha.trim());
            ObjectId merged = repo.resolve(mergedSha.trim());
            if (base == null || merged == null) {
                throw new GitAuditReader.NotARepositoryException(
                        "无法解析提交: base=" + baseSha + ", merged=" + mergedSha);
            }
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            try (ObjectReader reader = repo.newObjectReader();
                 RevWalk walk = new RevWalk(repo);
                 DiffFormatter formatter = new DiffFormatter(sink)) {
                formatter.setRepository(repo);
                formatter.setDiffComparator(RawTextComparator.DEFAULT);
                formatter.setDetectRenames(false);
                RevCommit oldCommit = walk.parseCommit(base);
                RevCommit newCommit = walk.parseCommit(merged);
                CanonicalTreeParser oldTree = new CanonicalTreeParser();
                oldTree.reset(reader, oldCommit.getTree());
                CanonicalTreeParser newTree = new CanonicalTreeParser();
                newTree.reset(reader, newCommit.getTree());
                List<DiffEntry> entries = formatter.scan(oldTree, newTree);
                List<FileDiff> result = new ArrayList<>();
                for (DiffEntry entry : entries) {
                    if (result.size() >= GitAuditReader.MAX_ENTRIES) {
                        break;
                    }
                    result.add(toFileDiff(formatter, entry, sink));
                }
                return result;
            }
        } catch (GitAuditReader.NotARepositoryException e) {
            throw e;
        } catch (Exception e) {
            throw new GitAuditReader.NotARepositoryException("计算文件改动失败: " + describe(e));
        }
    }

    /**
     * 列出 {@code baseSha..targetSha} 区间内的提交（新→旧，最多 {@link GitAuditReader#MAX_COMMITS} 条）。
     */
    public static List<CommitInfo> commits(Path repoDir, String baseSha, String targetSha)
            throws GitAuditReader.NotARepositoryException {
        if (baseSha == null || baseSha.isBlank() || targetSha == null || targetSha.isBlank()) {
            throw new GitAuditReader.NotARepositoryException("列出提交需要 baseSha 与 targetSha");
        }
        try (Git git = GitAuditReader.open(repoDir)) {
            Repository repo = git.getRepository();
            ObjectId base = repo.resolve(baseSha.trim());
            ObjectId target = repo.resolve(targetSha.trim());
            if (base == null || target == null) {
                throw new GitAuditReader.NotARepositoryException(
                        "无法解析提交: base=" + baseSha + ", target=" + targetSha);
            }
            if (base.equals(target)) {
                return List.of();
            }
            List<CommitInfo> result = new ArrayList<>();
            try (RevWalk walk = new RevWalk(repo)) {
                RevCommit targetCommit = walk.parseCommit(target);
                RevCommit baseCommit = walk.parseCommit(base);
                walk.markStart(targetCommit);
                walk.markUninteresting(baseCommit);
                for (RevCommit commit : walk) {
                    if (result.size() >= GitAuditReader.MAX_COMMITS) {
                        break;
                    }
                    String full = commit.getFullMessage();
                    result.add(new CommitInfo(
                            commit.getName(),
                            parseLongOrNull(GitAuditReader.trailerValue(full, GitTrailers.SUB_TASK)),
                            authorOf(firstIdent(commit)),
                            nullToEmpty(commit.getShortMessage()),
                            formatAt(firstIdent(commit))));
                }
            }
            return result;
        } catch (GitAuditReader.NotARepositoryException e) {
            throw e;
        } catch (Exception e) {
            throw new GitAuditReader.NotARepositoryException("列出区间提交失败: " + describe(e));
        }
    }

    private static FileDiff toFileDiff(DiffFormatter formatter, DiffEntry entry,
                                       ByteArrayOutputStream sink) {
        int additions = 0;
        int deletions = 0;
        try {
            for (Edit edit : formatter.toFileHeader(entry).toEditList()) {
                deletions += edit.getEndA() - edit.getBeginA();
                additions += edit.getEndB() - edit.getBeginB();
            }
        } catch (Exception ignored) {
            // 统计失败不阻断文件清单：diff 文本仍会展示
        }
        String text;
        try {
            sink.reset();
            formatter.format(entry);
            text = sink.toString(StandardCharsets.UTF_8);
            if (text.length() > GitAuditReader.MAX_PATCH_CHARS) {
                text = text.substring(0, GitAuditReader.MAX_PATCH_CHARS)
                        + "\n…(patch 已截断，共 " + text.length() + " 字符)";
            }
        } catch (Exception e) {
            text = "(patch 生成失败: " + describe(e) + ")";
        }
        boolean binary = text.contains("Binary files") || text.contains("GIT binary patch");
        String path = entry.getChangeType() == DiffEntry.ChangeType.DELETE
                ? entry.getOldPath() : entry.getNewPath();
        return new FileDiff(path, shortType(entry.getChangeType()), additions, deletions, binary,
                text.isBlank() ? null : text);
    }

    private static String shortType(DiffEntry.ChangeType type) {
        if (type == null) {
            return "M";
        }
        return switch (type) {
            case ADD -> "A";
            case DELETE -> "D";
            case RENAME, COPY -> "R";
            default -> "M";
        };
    }

    private static PersonIdent firstIdent(RevCommit commit) {
        return commit.getAuthorIdent() != null ? commit.getAuthorIdent() : commit.getCommitterIdent();
    }

    private static String authorOf(PersonIdent ident) {
        if (ident == null) {
            return "";
        }
        if (ident.getName() != null && !ident.getName().isBlank()) {
            return ident.getName();
        }
        return nullToEmpty(ident.getEmailAddress());
    }

    private static String formatAt(PersonIdent ident) {
        if (ident == null) {
            return null;
        }
        try {
            ZoneId zone = ident.getTimeZone() == null
                    ? ZoneOffset.UTC : ident.getTimeZone().toZoneId();
            return OffsetDateTime.ofInstant(ident.getWhenAsInstant(), zone).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static Long parseLongOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }
}
