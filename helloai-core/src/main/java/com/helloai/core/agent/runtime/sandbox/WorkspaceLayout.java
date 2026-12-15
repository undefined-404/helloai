package com.helloai.core.agent.runtime.sandbox;

/**
 * 工作区宿主目录布局（`GT-2` 前置 A 的纯函数部分）。
 *
 * <p><b>为什么单独成类</b>：这条路径拼接有<b>两个</b>真实消费方，且它们在物理上分居两处——
 * 建容器时 `SandboxFactory` 要算出「挂哪个目录」，审计时 `GT-3` 的 git 工具要算出「读哪个目录」。
 * 两处各写一份 {@code {root}/{kind}-{ownerId}}，一旦哪天分隔符处理或叶名规则改了一边，
 * 症状是「工厂把卷挂在 task-7、工具去读 task7」——挂载成功、工具也成功、就是读不到文件，
 * 而日志上两处都显示「用到了工作区」。故本类是这条规则的<b>唯一实现</b>。</p>
 *
 * <p><b>为什么不放在 {@code workspaceRoot} 配置类里</b>：那是一份可序列化的配置载体
 * （{@code @ConfigurationProperties}），把路径拼装塞进去会让「配置值」与「派生规则」混在一起，
 * 单测还得构造配置对象。纯函数类无依赖、可直接断言边界（POSIX 根 {@code /}、
 * Windows 根 {@code E:\ws}、连尾分隔符）。</p>
 *
 * <p><b>叶名为什么带 kind</b>：{@link WorkspaceRef#ownerId()} 在不同 {@link WorkspaceRef.Kind}
 * 下指不同实体（taskId / conversationId / subTaskId），ID 空间各自独立、同值可指不同对象。
 * 只按 ownerId 建目录会让「任务 7」与「会话 7」共用一个工作区。</p>
 *
 * <p><b>★反向解析不在本类</b>：{@code task-123 → 123} / {@code workspace-123 → 123} 由
 * {@code WorkspaceRetentionService} 自己解析（唯一消费方）。一个类同时承担「拼路径」与「拆路径」，
 * 将来任一侧规则一改就会分叉，而分叉的症状是「回收算出了别人的 taskId」——那会删掉活任务的目录。</p>
 */
public final class WorkspaceLayout {

    /**
     * 仓库在工作区内的子目录名（`GT-2` 克隆落点）。
     *
     * <p><b>为什么这里是常量的家</b>：它同时被三处消费——克隆落点（`runtime.git`）、
     * 交付物回读的排除判据（`DeliverableReader`）、审计工具的读取根（`GitAuditTools`）。
     * 放在任一侧都会让另两处 import 一个语义不属于自己的类；放在「工作区布局」里则三者同源。</p>
     */
    public static final String REPO_LEAF = "repo";

    /**
     * 执行方独立 clone 的父目录名（`GT-8` 丙形态）。
     *
     * <p>与 {@link #REPO_LEAF} 同源消费：交付物回读的排除判据要跳过<b>整棵</b>
     * {@code exec/} 子树（那里每个子任务都有一份仓库，每份都带 {@code README.md}）。</p>
     */
    public static final String EXEC_LEAF = "exec";

    /** 执行方目录的叶名前缀：{@code exec/s{subTaskId}}（{@code s} 与分支名 {@code -s{sid}} 同义）。 */
    public static final String EXEC_LEAF_ITEM_PREFIX = "s";

    /** 候选集成独立 clone 的父目录名（`B4-2`）：{@code {root}/{kind}-{ownerId}/integration/repo}。 */
    public static final String INTEGRATION_LEAF = "integration";

    private WorkspaceLayout() {
    }

    /**
     * 工作区宿主目录：{@code {root}/{kind}-{ownerId}}。
     *
     * <p><b>目录名不可能是路径穿越</b>：{@code kind} 是枚举常量、{@code ownerId} 是 {@code Long}，
     * 两者拼出来不含 {@code /}、{@code \}、{@code ..}，故无需再做净化（净化反而会掩盖
     * 后续有人把 {@code ownerId} 换成字符串时的越界）。</p>
     *
     * @param root 隔离根（非空白；空白即抛 {@link IllegalArgumentException}）
     * @param ref  工作区句柄（非 null）
     * @return 宿主目录绝对路径
     */
    public static String dir(String root, WorkspaceRef ref) {
        String base = stripTrailingSeparators(root.trim());
        if (base.isEmpty()) {
            throw new IllegalArgumentException("workspaceRoot must not be blank");
        }
        return child(base, ref.kind().code() + "-" + ref.ownerId());
    }

    /**
     * 在给定基目录下拼一个叶子名，分隔符风格<b>跟随基目录</b>。
     *
     * <p><b>为什么跟随而不是固定 {@code /}</b>：Windows 绝对路径 {@code E:\ws} 拼成
     * {@code E:\ws/task-1} 在 Docker Desktop 上「一般也能跑」——正是那种能跑但不该出现在日志里的
     * 路径，排障时第一眼就会怀疑它。让拼出来的形态与用户填的形态一致，路径就不再是怀疑对象。</p>
     *
     * @param base 基目录（非空白；调用方已判）
     * @param leaf 叶子名（不含分隔符）
     * @return 拼接结果（基目录已有尾分隔符时不重复加）
     */
    public static String child(String base, String leaf) {
        char last = base.charAt(base.length() - 1);
        if (last == '/' || last == '\\') {
            return base + leaf;
        }
        return base + separatorOf(base) + leaf;
    }

    /**
     * 仓库宿主目录：{@code {root}/{kind}-{ownerId}/repo}。
     *
     * <p>克隆落点与审计读取点必须由<b>同一个方法</b>给出：一处写
     * {@code root + "/task-" + id + "/repo"}、另一处写 {@code Paths.get(root, "task-"+id, "repo")}，
     * 在 Windows 上就是 {@code E:\ws\task-7\repo} 与 {@code E:/ws/task-7/repo} 两种形态——
     * 文件系统不区分，但「哪边算错了」在日志里无从比对。</p>
     *
     * @param root 隔离根（非空白；空白即抛 {@link IllegalArgumentException}）
     * @param ref  工作区句柄（非 null）
     * @return 仓库宿主目录绝对路径
     */
    public static String repoDir(String root, WorkspaceRef ref) {
        return child(dir(root, ref), REPO_LEAF);
    }

    /**
     * 执行方独立 clone 的父目录：{@code {root}/{kind}-{ownerId}/exec}（`GT-8` 丙形态）。
     *
     * <h3>为什么要按执行方再分一层</h3>
     * <p>同一个任务的两个子任务可能被并发派给两个 agent，而它们<b>共用一个容器</b>
     * （`SL-1` 任务级复用、槽键不含子任务）⇒ 只有一个 {@code /workspace}、一份
     * {@link #repoDir}。两者都往同一份工作区里写时，先提交的那个会把另一个还在改的文件一起
     * 提进去，而<b>两边都成功、都不报错</b>——这正是 `GT-8` 要治的「变更互覆」。</p>
     *
     * <h3>★它买到的是「写隔离」，不是「读隔离」</h3>
     * <p>挂载在容器创建那一刻定死，且挂的是<b>整个任务目录</b> ⇒ {@code exec/s1} 与
     * {@code exec/s2} 在容器里都可见。故「互不可见」这一档<b>丙形态兑现不了</b>
     * （要它必须让容器按子任务分开，那是动 `SL-1` 的甲形态）。验收判据按写隔离读。</p>
     */
    public static String execRoot(String root, WorkspaceRef ref) {
        return child(dir(root, ref), EXEC_LEAF);
    }

    /**
     * 某个子任务执行方的独立 clone 父目录：{@code {root}/{kind}-{ownerId}/exec/s{subTaskId}}。
     *
     * @param subTaskId 子任务 ID（{@code null} / 非正 ⇒ 抛 {@link IllegalArgumentException}）
     */
    public static String execDir(String root, WorkspaceRef ref, long subTaskId) {
        if (subTaskId <= 0) {
            throw new IllegalArgumentException("subTaskId 必须为正数，实际 " + subTaskId);
        }
        return child(execRoot(root, ref), EXEC_LEAF_ITEM_PREFIX + subTaskId);
    }

    /**
     * 某个子任务执行方的仓库目录：{@code {root}/{kind}-{ownerId}/exec/s{subTaskId}/repo}。
     *
     * <p><b>为什么执行方 clone 仍叫 {@code repo}</b>：容器内路径因此是
     * {@code /workspace/exec/s123/repo}——与平台仓 {@code /workspace/repo} 只差中间两段，
     * 排障时一眼能对上；换成别的叶名会让「两个 repo 哪个是哪个」变成需要查文档的问题。</p>
     */
    public static String execRepoDir(String root, WorkspaceRef ref, long subTaskId) {
        return child(execDir(root, ref, subTaskId), REPO_LEAF);
    }

    /**
     * 候选集成独立 clone 的仓库目录：{@code {root}/{kind}-{ownerId}/integration/repo}（`B4-2`）。
     *
     * <p>容器内挂载根为该任务工作区目录，叶名仍是 {@code repo}，故候选验收 / reviewer 只读路径为
     * {@code /workspace/integration/repo}；任务分支只在最后 FF 推进，候选合并与验收不触碰平台仓。</p>
     */
    public static String integrationRepoDir(String root, WorkspaceRef ref) {
        return child(child(dir(root, ref), INTEGRATION_LEAF), REPO_LEAF);
    }

    /** 去掉尾部路径分隔符（保留一个字符：{@code "/"} 是合法根，不能削成空串）。 */
    private static String stripTrailingSeparators(String text) {
        int end = text.length();
        while (end > 1 && isSeparator(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    /**
     * 跟随根目录的分隔符风格：Windows 绝对路径（{@code E:\ws}）用 {@code \}，其余用 {@code /}。
     */
    private static char separatorOf(String base) {
        return base.indexOf('/') < 0 && base.indexOf('\\') >= 0 ? '\\' : '/';
    }

    private static boolean isSeparator(char c) {
        return c == '/' || c == '\\';
    }
}
