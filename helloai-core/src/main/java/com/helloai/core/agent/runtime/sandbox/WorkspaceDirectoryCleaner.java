package com.helloai.core.agent.runtime.sandbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 工作区目录递归删除（`GT-2`）——「先清只读位、再删、删不掉的必须留痕」的<b>唯一实现</b>。
 *
 * <h2>为什么值得单独成类</h2>
 * <p>这条删除有两个真实消费方，且失败后果不同但陷阱相同：</p>
 * <ul>
 *   <li>{@code GitRepoProvisioner} 的<b>清场</b>：clone 失败时删掉半个仓库。删不掉的后果是
 *       下次被幂等判据（「{@code .git} 存在即已就位」）当成成功，症状是「任务能跑、diff 全是缺失对象」；</li>
 *   <li>{@code WorkspaceRetentionService} 的<b>回收</b>：任务终态超窗后删整个任务目录。删不掉的后果是
 *       目录永久占盘，而配额上限会把压力转给别的任务。</li>
 * </ul>
 * <p>两处各写一份的结果不是「重复了 20 行」，而是<b>只改了一处</b>——最常见的形态是某天有人给清场加了
 * 只读位处理、回收那份没加，于是 Windows 上只有一条路径能删干净，而失败只表现为「目录还在」。
 * 故删除动作单源，失败留痕方式也单源。</p>
 *
 * <h2>★必须先清只读位</h2>
 * <p>JGit 把对象库里的文件写成只读，Windows 上 {@code Files.delete} 直接
 * {@code AccessDeniedException}。第一版（{@code GitRepoProvisioner}）把异常吞掉，结果是
 * 「清场了但目录还在」，而下一次会把它当成「已就位」——这正是清场要防的那件事。
 * 故此处先 {@code setWritable(true)} 再删。</p>
 *
 * <h2>★删不掉只 warn、绝不抛</h2>
 * <p>两个消费方都不能因为删除失败而改变主流程结论：清场失败不该盖掉真正的 clone 失败原因；
 * 回收失败不该让一轮扫描整体中断（其余目录还等着处理）。但<b>必须留痕</b>——静默即永久泄漏。</p>
 */
public final class WorkspaceDirectoryCleaner {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceDirectoryCleaner.class);

    private WorkspaceDirectoryCleaner() {
    }

    /**
     * 递归删除一个目录（尽力而为，绝不抛异常）。
     *
     * @param dir    目标目录（{@code null} / 不存在 ⇒ 直接返回空列表）
     * @param tag    留痕用的调用方标识（如 {@code "clone-cleanup"} / {@code "retention"}），
     *               只进日志——两处失败的处理动作不同，日志里必须能分清是谁删的
     * @return 未能删除的路径（空列表 = 全部删干净）；调用方据此决定「要不要重试 / 要不要人工介入」
     */
    public static List<Path> deleteRecursively(Path dir, String tag) {
        if (dir == null || !Files.exists(dir)) {
            return List.of();
        }
        List<Path> blocked = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            // 逆序 = 先删子项再删父目录（正序删父会在非空目录上失败，且失败原因会指向父目录，
            // 与真正删不掉的只读文件完全无关）
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    if (!Files.isWritable(p) && !p.toFile().setWritable(true)) {
                        blocked.add(p);
                        return;
                    }
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    // 尽力而为：保留现场比抛异常更有用（异常会盖掉调用方真正的失败原因）
                    blocked.add(p);
                }
            });
        } catch (IOException e) {
            log.warn("删除时遍历目录失败（目录仍在，后续判据会把它当成「仍存在」）: tag={}, dir={}, err={}",
                    tag, dir, e.getMessage());
            return List.of(dir);
        }
        if (!blocked.isEmpty()) {
            log.warn("删除未完成，以下路径残留（须人工清理，否则会被后续判据当成「仍存在」）: "
                    + "tag={}, dir={}, blocked={}", tag, dir, blocked);
        }
        return List.copyOf(blocked);
    }
}