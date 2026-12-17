package com.helloai.core.agent.runtime.git;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 分支命名契约（`GT-11` / `GT-7`）——<b>「什么名字合法」只在本类表达一次</b>。
 *
 * <h2>为什么必须是扁平名</h2>
 * <p>git ref 是目录树：父段一旦被当成分支名，其下永不能再建子段（{@code git branch a} 之后
 * {@code git branch a/b} 报 {@code cannot lock ref}，RC=128；反向同理）。原设想的三层
 * {@code master/subtask1127001/#1-llm-deepseek} 因此不可用——{@code #} 还会在 URL 里被当成
 * fragment 分隔符截断。三层语义<b>一层不少</b>，只是从「名字里的斜杠」搬到「名字里的连字符」：</p>
 *
 * <pre>
 *   主干          master                                  （人写）
 *   任务汇总      helloai/t{taskId}                        （平台独占写）
 *   执行者尝试    helloai/t{taskId}-s{subTaskId}-a{n}      （执行方写；n = 该子任务第 n 次执行）
 * </pre>
 *
 * <p><b>身份不进名字</b>：「谁做的」放 commit trailer {@code Agent-Id}，分支名保持纯机器可解析。
 * 同一 agent 返工也会进 {@code a2}——{@code n} 是「第几次执行」，不是「第几个 agent」。</p>
 *
 * <h2>为什么写成一条正则而不是几个字符串拼接</h2>
 * <p>拼接只会保证「我拼出来的都对」，保证不了「别人拼出来的都对我能认出来」。序号推导要<b>反向</b>
 * 从 ref 集合里认出「哪些是我的执行者分支、属哪个子任务、第几次」，这需要一个可逆的解析式。
 * 于是 `GT-7` 的守卫规格与本类的 `parse` 共用同一条正则——规则一处表达，守卫与解析不会分叉。</p>
 *
 * @see com.helloai.core.agent.runtime.git.ExecutorBranchService 序号的推导与原子创建
 */
public final class BranchNaming {

    /** 平台分支统一前缀（跨任务共用，便于守卫只扫这一段）。 */
    public static final String PREFIX = "helloai/";

    /** 被打回的执行者分支在 tag 命名空间下的前缀（`refs/tags/rejected/helloai/...`）。 */
    public static final String REJECTED_TAG_PREFIX = "rejected/";

    /** 未合入尝试分支的归档 tag 前缀（不占 `refs/heads/` 分支命名空间）。 */
    public static final String ARCHIVE_TAG_PREFIX = "helloai-archive/";

    /**
     * 全名合法形态：`helloai/t{数字}` 或 `helloai/t{数字}-s{数字}-a{数字}`，其余一切非法。
     *
     * <p>刻意与 `GT-7` 的守卫规格逐字一致：`^helloai/t[0-9]+(?:-s[0-9]+-a[0-9]+)?$`。
     * `taskId` 若将来改成非纯数字，须<b>同批</b>改正这里与守卫，否则守卫会对新名报红、而解析仍静默通过。</p>
     */
    private static final Pattern NAME = Pattern.compile("^helloai/t([0-9]+)(?:-s([0-9]+)-a([0-9]+))?$");

    private BranchNaming() {
    }

    /**
     * 任务汇总分支名：{@code helloai/t{taskId}}（由平台独占写）。
     *
     * @throws IllegalArgumentException {@code taskId} 非正数——这类入参只可能来自算错的调用方，
     *                                  早失败比在 ref 里留一个 {@code t0} 好排查
     */
    public static String task(long taskId) {
        requirePositive("taskId", taskId);
        return PREFIX + "t" + taskId;
    }

    /**
     * 执行者分支名：{@code helloai/t{taskId}-s{subTaskId}-a{attempt}}。
     *
     * <p><b>{@code attempt} 从 1 起</b>：正则本身是字符集判据（`[0-9]+` 含 0），语义下限在这里收口。
     * 两处刻意不同——正则回答「这串字符形态对不对」，本方法回答「这个序号能不能用」。</p>
     *
     * @throws IllegalArgumentException 任一参数非正
     */
    public static String executor(long taskId, long subTaskId, int attempt) {
        requirePositive("taskId", taskId);
        requirePositive("subTaskId", subTaskId);
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt 从 1 起（第几次执行），实际 " + attempt);
        }
        return PREFIX + "t" + taskId + "-s" + subTaskId + "-a" + attempt;
    }

    /** 全名是否合法（任务分支或执行者分支）。 */
    public static boolean isValid(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    /**
     * 反向解析 ref 短名（不带 {@code refs/heads/}）。
     *
     * @return 合法则给出结构化结果；非法（含嵌套 {@code helloai/t1/sub}、含 {@code #}、带空格）为空
     */
    public static Optional<Parsed> parse(String name) {
        if (name == null) {
            return Optional.empty();
        }
        Matcher m = NAME.matcher(name);
        if (!m.matches()) {
            return Optional.empty();
        }
        long taskId = Long.parseLong(m.group(1));
        if (m.group(2) == null) {
            return Optional.of(new Parsed(taskId, null, null));
        }
        return Optional.of(new Parsed(taskId, Long.parseLong(m.group(2)), Integer.parseInt(m.group(3))));
    }

    /**
     * 打回证据 tag 名：{@code rejected/helloai/t{..}-s{..}-a{n}}。
     *
     * <p>放在 tag 命名空间而不是分支命名空间：tag 不参与分支的 D/F 判定，且「打回」是<b>标记</b>
     * 不是「另起一条可继续提交的历史」。加 {@code rejected/} 前缀是为了能一次列出全部被打回的分支，
     * 而不必遍历所有 tag。</p>
     */
    public static String rejectedTag(String branchName) {
        if (!isValid(branchName)) {
            throw new IllegalArgumentException("不是合法的 helloai 分支名: " + branchName);
        }
        return REJECTED_TAG_PREFIX + branchName;
    }

    /**
     * 未合入/被打回的执行者分支归档 tag：{@code helloai-archive/t{taskId}-s{subTaskId}-a{n}}。
     *
     * <p>归档是删除远端执行者分支前的最后一份持久证据；有意不复用 {@link #rejectedTag}
     * 的 {@code rejected/} 前缀——那条是“被打回”的标记，本 tag 也可能用于“已放弃/未合入”
     * 的清理归档，语义更宽。tag 不含 {@code helloai/} 前缀，不会混入分支列表。</p>
     */
    public static String archiveTag(String branchName) {
        Optional<Parsed> parsed = parse(branchName);
        if (parsed.isEmpty() || !parsed.get().executor()) {
            throw new IllegalArgumentException("只有执行者分支可以生成归档 tag: " + branchName);
        }
        return ARCHIVE_TAG_PREFIX + branchName.substring(PREFIX.length());
    }

    private static void requirePositive(String what, long value) {
        if (value <= 0) {
            throw new IllegalArgumentException(what + " 必须为正数，实际 " + value);
        }
    }

    /**
     * 解析结果。
     *
     * @param taskId    任务 ID
     * @param subTaskId 子任务 ID；任务汇总分支为 {@code null}
     * @param attempt   第几次执行；任务汇总分支为 {@code null}
     */
    public record Parsed(long taskId, Long subTaskId, Integer attempt) {

        /** 是否执行者分支（三个分量齐全）。 */
        public boolean executor() {
            return subTaskId != null && attempt != null;
        }
    }
}
