package com.helloai.core.agent.runtime.git;

/**
 * 发布侧的 ref 白名单（`GT-12B`）——<b>「能推哪些 ref」只在本类表达一次</b>。
 *
 * <h2>为什么需要一条独立的运行时判据，而不是只靠「拼名字时小心」</h2>
 * <p>防止越权推 {@code master} 的手段有两个层次，<b>缺一不可</b>：</p>
 * <ol>
 *   <li><b>拼名字时只用 {@link BranchNaming}</b>——它只会产出 {@code helloai/...}；</li>
 *   <li><b>推之前再判一次</b>——因为将来可能有人传入「从库/配置读来的分支名」，
 *       那就不经过 {@code BranchNaming} 了。只靠第 1 层，一次 {@code setRefSpecs}
 *       从别处传进来的字符串就能推主干，且<b>不会报错</b>。</li>
 * </ol>
 * <p>这与 {@code GT-12B} 的「{@code setForceUpdate(true)} 全仓零命中」静态守卫是同一思路的两半：
 * 静态守卫防「代码里写了强推」，本类防「运行时传进来的名字不对」。</p>
 *
 * <h2>为什么只放行任务分支与执行者分支</h2>
 * <p>按写者切分（`GT-8`）：{@code helloai/t{taskId}} 归平台、{@code helloai/t{taskId}-s{subId}-a{n}}
 * 归执行方（执行方不执行 git 时由平台代写）。两者都是平台该写的东西。
 * {@code master} 归人，<b>任何情况下平台都不推</b>。</p>
 *
 * @see BranchNaming 分支名的唯一构造函数（正则与本类共用同一条）
 */
public final class GitPublishPolicy {

    private GitPublishPolicy() {
    }

    /**
     * 该 ref 短名是否允许发布到远端。
     *
     * <p><b>直接复用 {@link BranchNaming#isValid}</b>，不另写正则：`GT-7` 已把
     * 「合法形态」定义成 {@code ^helloai/t[0-9]+(?:-s[0-9]+-a[0-9]+)?$}，
     * 并明确要求「规则只有一处表达」。这里若抄一份，两处迟早分叉——
     * 而分叉的症状是「建得出来但发不出去」（或更糟：发得出去但守卫不认）。</p>
     *
     * <p>语义上还排除了 {@code master}：它不匹配 {@code helloai/} 前缀，天然被拒。
     * 也排除了嵌套形态 {@code helloai/t1/sub}（ref D/F 冲突，见 {@code research §7.6.2}）。</p>
     *
     * @param branchName ref 短名（不带 {@code refs/heads/}）
     * @return 是否可发布
     */
    public static boolean isPublishableRef(String branchName) {
        return BranchNaming.isValid(branchName);
    }

    /**
     * 该 ref 是否属任务汇总层（{@code helloai/t{taskId}}，<b>平台独占写</b>）。
     *
     * <p>发布入口用它区分「发的是任务分支还是执行者分支」——两者都允许发布，
     * 但只有任务分支的 push 意味着「下游 agent 能 clone 到」这一语义（`GT-12B` 的落点）。</p>
     */
    public static boolean isTaskBranch(String branchName) {
        return BranchNaming.parse(branchName)
                .map(parsed -> !parsed.executor())
                .orElse(false);
    }

    /**
     * 该 ref 是否属执行者层（{@code helloai/t{taskId}-s{subId}-a{n}}）。
     *
     * <p>平台代内部 LLM 提交时写的就是这一层（`GT-8` 豁免条款）。</p>
     */
    public static boolean isExecutorBranch(String branchName) {
        return BranchNaming.parse(branchName)
                .map(BranchNaming.Parsed::executor)
                .orElse(false);
    }
}