package com.helloai.core.agent.runtime.git;

import com.helloai.common.constant.SubTaskContextKeys;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 任务仓库声明（`GT-2` 输入：**任务级**，来自 {@code task.context}）。
 *
 * <p><b>与 {@link GitDispatchPayload} 的分工</b>：本类是「人怎么声明这个任务的仓库」，
 * 载荷是「平台算好后交给执行方的那一份」。两者字段名重合但语义不同（尤其 {@code branchName}），
 * 故分成两个类型——详见 {@link GitDispatchPayload} 的同名不同义对照表。</p>
 *
 * <p><b>为什么四个字段是这四个</b>：外部 agent 在<b>自己机器</b>上执行，平台无法约束它「用哪个仓库、
 * 从哪个基线、往哪个分支写」。这三件事只能在派发时写死下去，否则 diff 不可比、留痕不可核：
 * <ul>
 *   <li>{@code repoUrl}——拉哪个仓库（同时是白名单校验对象）；</li>
 *   <li>{@code baseSha}——基线 commit（diff 的另一头；没有它，「改了什么」只能靠猜）；</li>
 *   <li>{@code branchName}——<b>克隆哪个分支</b>（任务基线所在的那条，如
 *       {@code helloai/t{taskId}} 或 {@code master}）；<b>不是执行者分支</b>。
 *       两者同名不同义：执行者分支全名由平台算好、写在派发载荷里，见
 *       {@link GitDispatchPayload}——混用会让 agent 把提交写到 {@code master} 上，
 *       而且不会报错；</li>
 *   <li>{@code startFrom}——起点策略（{@code continue} / {@code fresh}，语义见 `GT-11`），
 *       决定基线是「上一次尝试的 HEAD」还是「任务基线」。</li>
 * </ul></p>
 *
 * <p><b>为什么从 {@code task.context} 读而不是加列</b>：`GT-5` 已定「`CreateTaskRequest` 写
 * {@code context} 通道」，而 {@code task.context} 是既有 JSONB 自由结构。加四列等于把
 * 「派发载荷」这件本就按任务不同而变化的事固化成表结构，还要配一套「缺项时列值为 null」的
 * 判据（null 与「没声明」不可区分）。<b>落库字段数是成本，不是收益。</b></p>
 *
 * <p><b>解析纪律：不猜、不归一、不填默认值</b>。缺项就是缺项——返回空串而不是 {@code null}
 * 会让「没声明」与「声明了空」混为一谈，而 {@link #missingFields()} 是 `GT-5` 阻塞原因的唯一来源，
 * 它必须能指名到底缺哪几个。{@code startFrom} 缺省<b>不</b>补 {@code continue}：起点策略选错
 * 会让返工变成「在上次失败的基础上继续改」，这个错误不该由平台替人默认。</p>
 */
public record RepoDeclaration(String repoUrl, String baseSha, String branchName, String startFrom) {

    /** context 中的键名（与 `GT-11` 派发载荷逐字一致；改这里等于改对外契约）。 */
    public static final String KEY_REPO_URL = "repoUrl";
    public static final String KEY_BASE_SHA = "baseSha";
    public static final String KEY_BRANCH_NAME = "branchName";

    /**
     * 自动建档标记（`GT-14`）：{@code true} = 本任务首次派发时自动创建 project / workspace
     * 并回填 {@code task.workspace_id}。
     *
     * <p><b>为什么需要显式标记而不是「有 repoUrl 就建」</b>：V167 之前的存量 git 任务同样带
     * {@code context.repoUrl}，但它们的仓库已在 {@code task-{T}/repo}——按「有地址就建」会把
     * 存量任务引到一个空的新 workspace 里重新 clone（55M × N），且存量目录永不回收。
     * 标记只由终稿建任务写入（新任务），存量任务没有它 ⇒ 回退旧路径（计划 §0.4 口径）。</p>
     */
    public static final String KEY_WORKSPACE_AUTO = "workspaceAuto";

    /**
     * 起点策略的键名——<b>转发 {@link SubTaskContextKeys#START_FROM}，此处不是第二份定义</b>。
     *
     * <p>本键的两侧不在同一域：写入方在 task 域（返工三入口），读取方在 agent 域（本包）。
     * 依赖链 {@code task(2) > agent(4)} 决定键名只能落在 {@code common}——放这里会让
     * task 域反向依赖 agent 域（被 {@code check-arch-freeze} 阻断）。本常量保留是为了
     * 让本包内的读侧（{@link #fromContext} / {@link #missingFields}）继续按同族命名书写，
     * 但它<b>与那个常量是同一个字符串对象</b>，不存在两处各改各的可能。</p>
     */
    public static final String KEY_START_FROM = SubTaskContextKeys.START_FROM;

    /** 起点策略取值（`GT-11` 两档；`null` / 其他值一律视为缺项，不做兜底）。 */
    public static final String START_FROM_CONTINUE = "continue";
    public static final String START_FROM_FRESH = "fresh";

    /**
     * 从 {@code task.context} 解析声明。
     *
     * @param context 任务的 {@code context} JSONB（反序列化为 Map；null / 空 ⇒ 全缺项）
     * @return 声明（字段可能为 null，用 {@link #missingFields()} 判完整度）
     */
    public static RepoDeclaration fromContext(Map<String, Object> context) {
        if (context == null || context.isEmpty()) {
            return new RepoDeclaration(null, null, null, null);
        }
        return new RepoDeclaration(
                text(context.get(KEY_REPO_URL)),
                text(context.get(KEY_BASE_SHA)),
                text(context.get(KEY_BRANCH_NAME)),
                text(context.get(KEY_START_FROM)));
    }

    /** 空声明（未声明任何字段）。 */
    public static RepoDeclaration empty() {
        return new RepoDeclaration(null, null, null, null);
    }

    /**
     * 缺哪些字段（<b>任务级声明的完整度</b>，用于「这条任务到底是不是 git 任务 / 声明得够不够」）。
     *
     * <p><b>这不是派发阻塞判据</b>：阻塞看的是 {@link GitDispatchPayload#missingFields()}——
     * 任务级 {@code baseSha} / {@code branchName} 本就是可缺省的（clone 后取 tip / 用默认分支），
     * 把它们当阻塞条件会让所有正常任务都被拦下。两个 {@code missingFields()} 回答的是两个问题：
     * 「人声明齐了吗」与「平台算好了吗」。</p>
     *
     * <p>返回的是<b>对外可见的字段名</b>（{@code repoUrl} 等），不是中文说明——排查时要能
     * 直接对上「该填哪个键」，而人看到的字段名与他在 {@code CreateTaskRequest.context} 里写的一致。</p>
     */
    public List<String> missingFields() {
        List<String> missing = new ArrayList<>(4);
        if (isBlank(repoUrl)) {
            missing.add(KEY_REPO_URL);
        }
        if (isBlank(baseSha)) {
            missing.add(KEY_BASE_SHA);
        }
        if (isBlank(branchName)) {
            missing.add(KEY_BRANCH_NAME);
        }
        if (isBlank(startFrom)) {
            missing.add(KEY_START_FROM);
        }
        return missing;
    }

    /** 四项是否齐全。 */
    public boolean complete() {
        return missingFields().isEmpty();
    }

    /** 是否声明了仓库地址（clone 的唯一必要项；其余三项供校验与写回用）。 */
    public boolean hasRepoUrl() {
        return !isBlank(repoUrl);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * JSONB 值转字符串：<b>只接受字符串标量</b>，其余（数字 / 布尔 / 对象 / 数组）一律视为未声明。
     *
     * <p>不做 {@code String.valueOf} 兜底的原因：{@code Map.of(...).toString()} 会得到一个
     * 「像地址但永远命中不了白名单」的字符串，而错误会推迟到 clone 阶段才暴露——
     * 那时离真正的原因（context 里塞了嵌套对象）已经很远了。</p>
     */
    private static String text(Object value) {
        if (!(value instanceof CharSequence chars)) {
            return null;
        }
        String s = chars.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
