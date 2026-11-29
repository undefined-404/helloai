package com.helloai.core.agent.runtime.git;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 派发载荷（`GT-11` 四项 / `GT-5` 阻塞判据）——**外部 agent 拿到的那一份 git 语义**。
 *
 * <h2>为什么不复用 {@link RepoDeclaration}</h2>
 * <p>两者字段名高度重合，但<b>同名不同义的两处</b>，合在一个 record 里必然被写串：</p>
 *
 * <table border="1">
 *   <caption>同名不同义</caption>
 *   <tr><th>字段</th><th>{@link RepoDeclaration}（任务级输入）</th><th>本类（派发载荷）</th></tr>
 *   <tr><td>{@code branchName}</td><td>克隆哪个分支（基线所在的分支）</td>
 *       <td><b>执行者分支全名</b> {@code helloai/t{..}-s{..}-a{n}}</td></tr>
 *   <tr><td>{@code baseSha}</td><td>任务基线（可缺省，clone 后取 tip）</td>
 *       <td><b>本次执行的基线</b>（{@code continue} 时是上一次的 HEAD）</td></tr>
 * </table>
 *
 * <p>串了不会报错：agent 会把提交写到 {@code master} 或写到错基线上，而平台只能在
 * 「找不到产出」时才发现。故用两个类型强制区分——<b>类型是最便宜的一道编译期守卫</b>。</p>
 *
 * <h2>为什么落在 {@code sub_task.context.gitDispatch}（嵌套一份）而不是四个平铺键</h2>
 * <p>{@code sub_task.context} 已有 {@code gateFindings} / {@code dispatchSnapshot} /
 * {@code restructureHistory} 等写方，键名平铺意味着任何一次抄错都会静默落到别人的命名空间。
 * 嵌套一份让「读全 / 写全 / 判缺项」三件事都只碰一个键，也让 {@link #missingFields()} 能一次
 * 说清「缺哪几个」而不是靠逐个探测。</p>
 *
 * <p><b>缺项语义</b>：本类的 {@code null} 与空串一律视为缺项（`GT-5` 据此指名阻塞原因）。
 * 不填默认值——`startFrom` 默认成 {@code continue} 会让返工变成「在上次失败的基线上继续改」，
 * 这个判断不该由平台替人做（与 {@link StartPointPolicy} 同一口径）。</p>
 */
public record GitDispatchPayload(String repoUrl, String baseSha, String branchName, String startFrom,
                                 String workDir) {

    /**
     * 兼容构造：不带执行方工作目录（四项口径，`GT-11` 原样）。
     *
     * <p><b>★为什么这个构造器必须存在</b>：{@link #missingFields()} 是 `GT-5` 阻塞判据的
     * <b>唯一来源</b>。若把 {@code workDir} 做成必填，库里<b>所有在飞的旧任务</b>
     * （{@code sub_task.context.gitDispatch} 只有四项）会在下一次派发时被判「载荷残缺」→
     * 一起 {@code BLOCKED}。故它只能是<b>可选</b>：缺省即回落旧行为（执行方与平台共用
     * {@code /workspace/repo}），四个必填项的判据一个字不改。</p>
     */
    public GitDispatchPayload(String repoUrl, String baseSha, String branchName, String startFrom) {
        this(repoUrl, baseSha, branchName, startFrom, null);
    }

    /**
     * 在 {@code sub_task.context} 里的键名（唯一写点 / 唯一读点都用它）。
     *
     * <p><b>为什么不像其它键那样登记进 {@code SubTaskContextKeys}</b>：那一处的规则是「键名落在
     * 两侧域都可依赖的最低层」，因为写方和读方分处两个互相不可依赖的域。本键不满足这个前提——
     * 写方与读方都在 {@code task} 域（读写都在派发服务里完成，外部 agent 读到的是 JSON 而非常量），
     * 且 {@code task} 可以依赖 {@code agent}。此时把它搬进 {@code helloai-common} 只会让
     * 同一件事出现两个字面量（判据 4）。<b>定义载荷形状的类，拥有它的键。</b></p>
     */
    public static final String KEY = "gitDispatch";

    /** 起点取值（字符串形态，与 {@link RepoDeclaration#START_FROM_CONTINUE} 同源）。 */
    public static final String START_FROM_CONTINUE = RepoDeclaration.START_FROM_CONTINUE;
    public static final String START_FROM_FRESH = RepoDeclaration.START_FROM_FRESH;

    /**
     * 执行方工作目录在 {@code sub_task.context} 里的键（`GT-8` 丙形态，<b>可选</b>）。
     *
     * <p>值是<b>容器内绝对路径</b>（{@code /workspace/exec/s123/repo}），不是宿主路径：
     * 执行方（内部 LLM）在容器里读写文件，宿主路径对它没有意义；而平台侧要用的宿主路径由
     * {@code WorkspaceLayout.execRepoDir} 现算，不从载荷读（两处各存一份必然分叉）。</p>
     */
    public static final String KEY_WORK_DIR = "workDir";

    /**
     * 转成可写入 {@code sub_task.context} 的 map（<b>缺项整键省略</b>）。
     *
     * <p>不写 {@code null} 值：JSONB 里 {@code "baseSha": null} 与「没有这个键」在
     * {@link #from(Object)} 侧等价，但前者会让读 JSON 的人以为「声明了但是空」。</p>
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>(8);
        putIfPresent(out, RepoDeclaration.KEY_REPO_URL, repoUrl);
        putIfPresent(out, RepoDeclaration.KEY_BASE_SHA, baseSha);
        putIfPresent(out, RepoDeclaration.KEY_BRANCH_NAME, branchName);
        putIfPresent(out, RepoDeclaration.KEY_START_FROM, startFrom);
        putIfPresent(out, KEY_WORK_DIR, workDir);
        return out;
    }

    /**
     * 从 {@code sub_task.context.get("gitDispatch")} 反解。
     *
     * @param raw 该键的原始值（应为 {@code Map}）；null / 类型不符 / 空 ⇒ {@code null}（= 未派发过）
     */
    public static GitDispatchPayload from(Object raw) {
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            return null;
        }
        return new GitDispatchPayload(
                text(map.get(RepoDeclaration.KEY_REPO_URL)),
                text(map.get(RepoDeclaration.KEY_BASE_SHA)),
                text(map.get(RepoDeclaration.KEY_BRANCH_NAME)),
                text(map.get(RepoDeclaration.KEY_START_FROM)),
                text(map.get(KEY_WORK_DIR)));
    }

    /**
     * 缺哪些字段（`GT-5` 阻塞原因的<b>唯一来源</b>，返回对外可见的键名）。
     *
     * <p>四项都必须齐：少 {@code repoUrl} 就不知道拉哪个仓库；少 {@code baseSha} 则 diff 没有另一头；
     * 少 {@code branchName} 则 agent 自己起名、平台找不到产出；少 {@code startFrom} 则无法回答
     * 「它是在上次的基础上改，还是重写」。</p>
     */
    public List<String> missingFields() {
        List<String> missing = new ArrayList<>(4);
        addIfBlank(missing, RepoDeclaration.KEY_REPO_URL, repoUrl);
        addIfBlank(missing, RepoDeclaration.KEY_BASE_SHA, baseSha);
        addIfBlank(missing, RepoDeclaration.KEY_BRANCH_NAME, branchName);
        addIfBlank(missing, RepoDeclaration.KEY_START_FROM, startFrom);
        return missing;
    }

    /** 四项是否齐全。 */
    public boolean complete() {
        return missingFields().isEmpty();
    }

    /** 与 {@link StartFrom} 的互转（写侧唯一入口，避免两处各写一遍字符串）。 */
    public static String codeOf(StartFrom startFrom) {
        return startFrom == StartFrom.CONTINUE ? START_FROM_CONTINUE : START_FROM_FRESH;
    }

    /**
     * 字符串转 {@link StartFrom}；不认识的值 ⇒ {@code null}（视为未声明，不猜）。
     */
    public static StartFrom parseStartFrom(String code) {
        if (START_FROM_CONTINUE.equalsIgnoreCase(code)) {
            return StartFrom.CONTINUE;
        }
        if (START_FROM_FRESH.equalsIgnoreCase(code)) {
            return StartFrom.FRESH;
        }
        return null;
    }

    private static void putIfPresent(Map<String, Object> out, String key, String value) {
        if (value != null && !value.isBlank()) {
            out.put(key, value);
        }
    }

    private static void addIfBlank(List<String> missing, String key, String value) {
        if (value == null || value.isBlank()) {
            missing.add(key);
        }
    }

    private static String text(Object value) {
        if (!(value instanceof CharSequence chars)) {
            return null;
        }
        String s = chars.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
