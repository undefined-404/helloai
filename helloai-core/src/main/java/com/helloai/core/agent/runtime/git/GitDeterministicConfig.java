package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 平台代建仓库的<b>确定性配置</b>（`GT-1` / `G-058`）：把会让 JGit 误报的开关一律写死，
 * 不依赖宿主全局配置。
 *
 * <p><b>为什么必须写死而不是读宿主 {@code ~/.gitconfig}</b>：服务器上根本没有那个文件，
 * 而开发机上往往有（{@code autocrlf=true} 是 Windows Git 的安装默认）。同一份代码在两种环境得出
 * 不同的 diff 结论，是最难解释的一类缺陷——「本地好好的，服务器上多报了两个文件」。</p>
 *
 * <h2>三个开关 / 一个修正</h2>
 * <ul>
 *   <li><b>{@code core.fileMode=false}</b>：执行位不参与比对。实测 {@code ls-files -s} 全为
 *       {@code 100644}、容器内 {@code stat} 全 {@code 777}，都不影响判定。</li>
 *   <li><b>{@code core.autocrlf=false}</b>：<b>这个是真噪声源</b>。同一仓库只改 {@code text_lf.txt}，
 *       原生 git 报 1 个文件，JGit 额外把<b>未改动</b>的 {@code text_crlf.txt} 报成 {@code MODIFY}。</li>
 *   <li><b>{@link #normalizeWorktree}</b>：<b>光写配置不够</b>——{@code clone()} 已经把字节<b>落盘</b>了，
 *       配置只影响之后的索引写入，改不了既有工作区文件。`G-058` 真机实测：写配置后再 {@code add .}，
 *       仍产出 `2383 files changed` 的伪提交（agent 零改动）。</li>
 * </ul>
 *
 * <p><b>★对账纪律：JGit 与原生 git 的 {@code autocrlf} 取值必须一致。</b>
 * `GT-3` 的验收判据「JGit diff 与原生 git diff 一致」只在两侧同一 {@code autocrlf} 下成立。
 * 改一侧不改另一侧，会得到「平台说改了 2 个文件、原生说 1 个」这种最难归因的形态。</p>
 *
 * <p><b>为什么放在这个包</b>：架构守卫「组 5」规定 {@code org.eclipse.jgit} 只许出现在
 * {@code com.helloai.core.agent.runtime.git}（见 {@code scripts/ci/check-arch-freeze.sh}）。
 * JGit 的 {@link Repository} / {@link StoredConfig} 持有需显式关闭的资源，散落在业务包里
 * 就会出现「谁负责 close」无从追的问题；收口在一个包，生命周期才有唯一出口。</p>
 */
public final class GitDeterministicConfig {

    /** 工作区仓库相对宿主根的位置（`GT-2`：挂进沙箱的 `/workspace/repo`，**不是** `/workspace`）。 */
    public static final String REPO_DIR_NAME = "repo";

    /**
     * 单个文件参与行尾归一化的体积上限。
     *
     * <p>超过 16MB 的文件基本是二进制 / 媒体（本仓最大源码文件不到 1MB）。逐个读进内存只为判断
     * 「里面有没有 {@code \r}」不划算，且这类文件<b>本来也不该</b>被行尾转换——git 的
     * {@code autocrlf} 对超出 {b}{@code core.bigFileThreshold}（默认 512MB）的文件本就不转，
     * 这里的上限更保守。</p>
     */
    private static final long MAX_NORMALIZE_BYTES = 16L * 1024 * 1024;

    private GitDeterministicConfig() {
    }

    /**
     * 把确定性配置写进仓库并落盘（clone 结束后立即调用；重复调用幂等）。
     *
     * <p>调用时机很重要：必须在<b>任何 diff / status 之前</b>。写完再算，才谈得上「与原生 git 对账」；
     * 先算一次再改配置，那一轮的结论已经带着宿主 {@code autocrlf} 的影响，且无法从结果里看出来。</p>
     *
     * <p><b>★但它只管「今后」</b>：{@code clone()} 已经按宿主 {@code autocrlf} 把文件写到了磁盘上，
     * 配置改的是索引侧行为，不回头改既有字节。要让工作区也干净，必须再调
     * {@link #normalizeWorktree}——两者缺一，`G-058` 就复现。</p>
     *
     * @param repository 已打开或刚 clone 出的仓库；null 时静默返回（调用点常在 finally 语义里，
     *                   不希望一个空值把一条已经成功的 clone 变成异常）
     * @throws IOException 配置写盘失败——<b>必须上抛</b>：写不进去意味着后续 diff 的判据不可信，
     *                     此时「继续跑但结论是错的」比「失败」更危险
     */
    public static void apply(Repository repository) throws IOException {
        if (repository == null) {
            return;
        }
        StoredConfig config = repository.getConfig();
        config.setBoolean("core", null, "fileMode", false);
        config.setBoolean("core", null, "autocrlf", false);
        config.save();
    }

    /**
     * 归一化结果。
     *
     * @param scanned   基准树里的普通文件数（{@code 0} ⇒ 空仓库 / 无提交，没有可归一的基准）
     * @param rewritten 实际被改成 LF 的工作区文件数
     * @param skipped   含 {@code \r} 但与基准不一致、因此<b>刻意放过</b>的文件数
     *                  （这些是真实改动，不能覆盖）
     */
    public record NormalizeResult(int scanned, int rewritten, int skipped) {

        /** 是否发生了归一化（用于只在真改了东西时打日志）。 */
        public boolean changed() {
            return rewritten > 0;
        }
    }

    /**
     * 把<b>工作区</b>被 {@code autocrlf} 写坏的行尾还原成基准树里的形态（`G-058` 修法②）。
     *
     * <h2>为什么是「还原成基准树的字节」，而不是「把所有 {@code \r\n} 换成 {@code \n}」</h2>
     * <p>无条件 {@code \r\n → \n} 会<b>改写真实内容</b>：一个刻意以 CRLF 提交的文件，
     * 或是执行器刚写进去的、带 Windows 换行的新内容，都会被误解成「噪声」并抹掉差别。
     * 而 `G-058` 的症状恰恰是「问的是『改了什么』，却被答成『整仓都改了』」——
     * 用同样的手法（无依据地改写字节）去修它，等于把一类静默错误换成另一类。</p>
     *
     * <p>故这里只用<b>一个</b>判据：把工作区内容里的 {@code \r\n} 去掉后，若<b>逐字节等于</b>
     * 基准 blob，则这份工作区内容就是基准的换行变体 ⇒ 安全还原；否则一律不动。
     * 这条判据同时排除了三种危险情形：真实改动（内容不等）、二进制（含 {@code \r} 但与基准不等）、
     * 刻意 CRLF 提交（基准自身含 {@code \r}，故直接跳过）。</p>
     *
     * <h2>为什么必须在 clone 之后、切基线之后调</h2>
     * <p>{@code clone()} 落盘即受宿主 {@code autocrlf} 影响；而 {@code applyBaseSha} 的
     * {@code checkout} 会把工作区<b>再写一遍</b>。放在两者之后，一次调用同时覆盖两条路径；
     * 放在 clone 与 checkout 之间，checkout 会把归一化的结果冲掉。</p>
     *
     * <p><b>代价</b>：全仓一次约 2355 个文件、20s（`G-058` 探针实测，本仓 2383 文件 / 12956ms 的
     * clone 之后）。这是<b>一次性</b>成本，只在 clone 成功那一次发生，换掉的是「每次代提交都产出
     * 2383 文件伪 commit」。</p>
     *
     * @param repository 已 clone 且已切到基线提交的仓库；null ⇒ 静默返回
     * @return 归一化结果（调用方据此决定是否打日志 / 判定异常）
     * @throws IOException 读基准树或写工作区失败——<b>上抛</b>：写不进去意味着工作区仍与索引
     *                     不同构，后续 diff 必然掺噪声，此时静默继续等于交付一份错的结论
     */
    public static NormalizeResult normalizeWorktree(Repository repository) throws IOException {
        if (repository == null) {
            return new NormalizeResult(0, 0, 0);
        }
        ObjectId head = repository.resolve(Constants.HEAD);
        if (head == null) {
            // 空仓库：没有基准可比，「噪声」这个概念都还不存在
            return new NormalizeResult(0, 0, 0);
        }
        Path workTree = repository.getWorkTree().toPath();
        int scanned = 0;
        int rewritten = 0;
        int skipped = 0;
        List<String> failed = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repository);
             TreeWalk tw = new TreeWalk(repository);
             ObjectReader reader = repository.newObjectReader()) {
            RevCommit commit = walk.parseCommit(head);
            tw.addTree(commit.getTree());
            tw.setRecursive(true);
            while (tw.next()) {
                FileMode mode = tw.getFileMode(0);
                // 只处理普通文件：符号链接的内容是目标路径（改写它等于改语义），
                // gitlink 指向另一个仓库（那里不归我们管）
                if (!mode.equals(FileMode.REGULAR_FILE) && !mode.equals(FileMode.EXECUTABLE_FILE)) {
                    continue;
                }
                scanned++;
                ObjectLoader loader = reader.open(tw.getObjectId(0), Constants.OBJ_BLOB);
                if (loader.isLarge() || loader.getSize() > MAX_NORMALIZE_BYTES) {
                    continue;
                }
                byte[] blob = loader.getCachedBytes((int) MAX_NORMALIZE_BYTES);
                // 基准自身就含 \r（刻意 CRLF 提交 / 二进制）⇒ 不是我们该管的对象
                if (indexOfCarriageReturn(blob) >= 0) {
                    continue;
                }
                Path file = workTree.resolve(tw.getPathString());
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    // 工作区缺这个文件时不补：那是「被删了」还是「还没检出」由 checkout 语义决定，
                    // 本方法只管行尾，不承担补齐工作区的职责
                    continue;
                }
                byte[] actual = Files.readAllBytes(file);
                if (indexOfCarriageReturn(actual) < 0) {
                    continue;
                }
                byte[] asLf = stripCrLf(actual);
                if (!Arrays.equals(asLf, blob)) {
                    // ★唯一的「放过」分支：LF 化之后仍与基准不同 ⇒ 这是真实改动，绝不覆盖
                    skipped++;
                    continue;
                }
                try {
                    Files.write(file, asLf);
                    rewritten++;
                } catch (IOException e) {
                    // 单个文件写失败不静默：收集起来，最后一起报，避免「归一化做了 99%、剩 1 个
                    // 继续制造伪变更」却没人知道
                    failed.add(tw.getPathString() + " (" + e.getMessage() + ")");
                }
            }
        }
        if (!failed.isEmpty()) {
            throw new IOException("工作区行尾归一化未完成，以下文件写失败（它们会继续制造伪变更）: "
                    + failed.size() + " 个，示例 " + failed.subList(0, Math.min(5, failed.size())));
        }
        return new NormalizeResult(scanned, rewritten, skipped);
    }

    /** 去掉所有 {@code \r\n} 里的 {@code \r}（孤立 {@code \r} 保留：老 Mac 换行不在本缺陷范围内）。 */
    private static byte[] stripCrLf(byte[] in) {
        byte[] out = new byte[in.length];
        int n = 0;
        for (int i = 0; i < in.length; i++) {
            if (in[i] == '\r' && i + 1 < in.length && in[i + 1] == '\n') {
                continue;
            }
            out[n++] = in[i];
        }
        return n == in.length ? out : Arrays.copyOf(out, n);
    }

    private static int indexOfCarriageReturn(byte[] data) {
        for (int i = 0; i < data.length; i++) {
            if (data[i] == '\r') {
                return i;
            }
        }
        return -1;
    }
}