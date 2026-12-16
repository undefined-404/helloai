package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 只读对象库的仓库树读取（`RT-4`）。
 *
 * <p>本类是 Recon 的唯一 JGit 读入口：按 base commit 的 tree 列出文件、按路径读 blob，
 * <b>不 checkout、不写工作树</b>。JGit 依赖按 `GT-1` 红线全部收在
 * {@code com.helloai.core.agent.runtime.git}，recon 业务侧只拿纯数据。</p>
 *
 * <p><b>边界</b>：文件数上限 {@value #MAX_FILES}、目录骨架最多 {@value #MAX_DIRECTORIES} 条，
 * 超限标记 {@code truncated}；单文件读取上限 256KB。密钥 / 凭据 / .env / 证书路径不读取、
 * 不进入文件列表（因此也不会进入摘要或事实）。</p>
 */
@Component
public class RepoTreeReader {

    private static final int MAX_FILES = 5000;
    private static final int MAX_DIRECTORIES = 200;
    private static final int MAX_DIR_DEPTH = 3;
    private static final int MAX_TEXT_BYTES = 256 * 1024;

    public record TreeFile(String path, boolean binary) {
    }

    public record TreeSnapshot(List<TreeFile> files, List<String> directories, boolean truncated) {
    }

    public TreeSnapshot scan(Path repoDir, String baseSha) {
        requireRepo(repoDir, baseSha);
        try (Git git = Git.open(repoDir.toFile()); RevWalk rev = new RevWalk(git.getRepository())) {
            Repository repository = git.getRepository();
            RevCommit commit = commitOf(repository, rev, baseSha);
            List<TreeFile> files = new ArrayList<>();
            Set<String> directories = new LinkedHashSet<>();
            boolean truncated = false;
            try (TreeWalk walk = new TreeWalk(repository)) {
                walk.addTree(commit.getTree());
                walk.setRecursive(true);
                while (walk.next()) {
                    FileMode mode = walk.getFileMode(0);
                    if (!mode.equals(FileMode.REGULAR_FILE) && !mode.equals(FileMode.EXECUTABLE_FILE)) {
                        continue;
                    }
                    String path = walk.getPathString();
                    if (isExcluded(path)) {
                        continue;
                    }
                    if (files.size() >= MAX_FILES) {
                        truncated = true;
                        break;
                    }
                    files.add(new TreeFile(path, isBinary(path)));
                    collectDirectories(directories, path);
                }
            }
            List<String> boundedDirs = directories.stream().sorted().limit(MAX_DIRECTORIES).toList();
            return new TreeSnapshot(List.copyOf(files), boundedDirs, truncated);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("读取仓库树失败: " + e.getMessage(), e);
        }
    }

    /**
     * 读取 base commit 中某路径的文本；路径不存在 / 非 blob / 超限 / 命中密钥规则 → null。
     */
    public String readText(Path repoDir, String baseSha, String path) {
        requireRepo(repoDir, baseSha);
        if (path == null || path.isBlank() || isExcluded(path)) {
            return null;
        }
        try (Git git = Git.open(repoDir.toFile()); RevWalk rev = new RevWalk(git.getRepository())) {
            Repository repository = git.getRepository();
            RevCommit commit = commitOf(repository, rev, baseSha);
            try (TreeWalk walk = TreeWalk.forPath(repository, path, commit.getTree())) {
                if (walk == null) {
                    return null;
                }
                ObjectId blob = walk.getObjectId(0);
                ObjectLoader loader = repository.open(blob);
                if (loader.getType() != Constants.OBJ_BLOB || loader.getSize() > MAX_TEXT_BYTES) {
                    return null;
                }
                return new String(loader.getBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("读取仓库文件失败: " + path + " (" + e.getMessage() + ")", e);
        }
    }

    private static RevCommit commitOf(Repository repository, RevWalk rev, String baseSha) throws IOException {
        ObjectId commitId = repository.resolve(baseSha);
        if (commitId == null) {
            throw new IllegalStateException("base commit 不存在: " + baseSha);
        }
        return rev.parseCommit(commitId);
    }

    private static void requireRepo(Path repoDir, String baseSha) {
        if (repoDir == null || !repoDir.toFile().isDirectory()) {
            throw new IllegalStateException("仓库目录不存在: " + repoDir);
        }
        if (baseSha == null || baseSha.isBlank()) {
            throw new IllegalStateException("baseSha 为空");
        }
    }

    private static void collectDirectories(Set<String> directories, String path) {
        String[] parts = path.split("/");
        String prefix = "";
        int depth = Math.min(parts.length - 1, MAX_DIR_DEPTH);
        for (int i = 0; i < depth; i++) {
            prefix = i == 0 ? parts[i] : prefix + "/" + parts[i];
            directories.add(prefix);
        }
    }

    private static boolean isExcluded(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        String[] segments = lower.split("/");
        for (String segment : segments) {
            if (segment.equals(".git") || segment.equals("node_modules") || segment.equals("target")
                    || segment.equals("build") || segment.equals("dist") || segment.equals("out")
                    || segment.equals(".gradle") || segment.equals(".idea") || segment.equals(".vscode")
                    || segment.equals("coverage")) {
                return true;
            }
            if (segment.contains("credential") || segment.contains("secret")
                    || segment.equals("id_rsa") || segment.equals("id_ed25519")) {
                return true;
            }
        }
        String name = segments[segments.length - 1];
        if (name.equals(".env") || name.startsWith(".env.")) {
            return true;
        }
        return name.endsWith(".pem") || name.endsWith(".key") || name.endsWith(".p12")
                || name.endsWith(".pfx") || name.endsWith(".jks") || name.endsWith(".keystore")
                || name.endsWith(".crt") || name.endsWith(".cer");
    }

    private static boolean isBinary(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".pdf") || lower.endsWith(".zip")
                || lower.endsWith(".jar") || lower.endsWith(".class") || lower.endsWith(".woff")
                || lower.endsWith(".woff2") || lower.endsWith(".ttf") || lower.endsWith(".mp4");
    }
}
