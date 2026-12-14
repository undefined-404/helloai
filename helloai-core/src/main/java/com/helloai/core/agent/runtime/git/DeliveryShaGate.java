package com.helloai.core.agent.runtime.git;

/**
 * 三 sha 交付闸门（`GT-13②`）：发布前断言「验过的 / 审过的 / 要发的」对得上。
 *
 * <h2>三条断言（与计划 §GT-13② 规则表一一对应）</h2>
 * <table border="1">
 *   <tr><th>断言</th><th>关系</th><th>违反</th></tr>
 *   <tr><td>{@code verifiedSha} vs 发布前任务分支 tip</td><td><b>等值</b></td><td>拦</td></tr>
 *   <tr><td>{@code reviewedSha}（执行者分支 tip）vs 待发布 tip</td><td><b>祖先</b>，不是等值</td><td>拦</td></tr>
 *   <tr><td>{@code reviewedSha} 缺失</td><td>—</td><td>fail-close（按违反处理）</td></tr>
 * </table>
 *
 * <h2>★复核补的两档（2026-12-13，原实现是 fail-open）</h2>
 * <ul>
 *   <li><b>验收已 {@code PASSED} 但 {@code verifiedSha} 为空</b> ⇒ {@code VERIFIED_SHA_MISSING}。
 *       原实现只判「非空且不等」，这个组合会掉进「文档档跳过断言 1」的分支，等于<b>跑过命令却不记
 *       sha 也能发布</b>。是否要求由 {@code verifiedShaRequired} 显式传入，避免本类复制分档表。</li>
 *   <li><b>读不到发布时 tip</b> ⇒ 独立原因 {@code TIP_UNREADABLE}。原实现复用了
 *       {@code VERIFIED_SHA_MISMATCH}，落库 {@code gateReason} 会把人引向「验收后分支被推进」，
 *       而真实原因是仓库 / ref 打不开——两者处置方向完全不同（判据 32）。</li>
 * </ul>
 *
 * <h2>★为什么 reviewedSha 按祖先而不是等值</h2>
 * <p>审核对象是<b>执行者分支</b>，发布对象是<b>合并后的任务分支 tip</b>——产生 merge 提交时两者
 * <b>永远不等</b>（只有快进才相等）。按等值实现会对正常的多子任务串行合并全部误拦。
 * 真正「验的 sha 就是发的 sha」需要候选集成（`GT-15`），本批只保证「任务分支 tip 与
 * {@code verifiedSha} 一致」+「审核过的提交确实在新 tip 的祖先链上」。</p>
 *
 * <h2>★能力边界（判据 37：不得写成「已验证按 sha 执行」）</h2>
 * <p>本类<b>只做「记录 + 比对 + 拦截」</b>，不改沙箱取代码方式：验收仍跑
 * {@code /workspace/repo} 当前工作区。因此严格说这是「事后比对」，不是「按 sha 验」——
 * 它拦得住「验收之后任务分支被推进」（等值断言）和「要发布的历史里不含审核过的提交」
 * （祖先断言），但拦不住「验收时工作区其实不是那个 sha」。</p>
 *
 * <h2>文档档为什么可以没有 {@code verifiedSha}</h2>
 * <p>文档类子任务的验收结论是 {@code NOT_APPLICABLE}（见 {@code PublishGate}），命令一次都没跑，
 * 自然没有 verifiedSha。对它们强求等值等于把「文档类放行」这条规则整条作废。故
 * {@code verifiedSha} 为空时<b>跳过断言 1</b>；断言 2/3 仍生效——发布内容必须包含审核过的提交。</p>
 */
public final class DeliveryShaGate {

    private DeliveryShaGate() {
    }

    /** 拦截原因（每一档处置方向不同，不合并）。 */
    public enum BlockReason {
        /** 验收对应的 sha 与发布时的任务分支 tip 不同 ⇒ 验收之后分支被推进过。 */
        VERIFIED_SHA_MISMATCH,
        /**
         * 验收结论是 {@code PASSED}（命令确实跑过且成功）却拿不到 {@code verifiedSha} ⇒
         * 报告与实际不符。与「文档档没跑命令」不是同一件事，不能按放行处理。
         */
        VERIFIED_SHA_MISSING,
        /** 发布时读不到任务分支 tip（仓库打不开 / ref 损坏）⇒ 做不了任何断言。 */
        TIP_UNREADABLE,
        /** 缺少 reviewedSha（执行者分支 tip 解析不到）⇒ 无法证明发布内容经过审核。 */
        REVIEWED_SHA_MISSING,
        /** reviewedSha 不是待发布 tip 的祖先 ⇒ 审核过的提交不在要发布的历史里。 */
        REVIEWED_SHA_NOT_ANCESTOR
    }

    /**
     * 闸门结论。
     *
     * @param publishable 是否允许发布
     * @param blockReason 拦截原因（放行时为 {@code null}）
     * @param message     人可读说明（进人工标记 / 时间线）
     */
    public record Decision(boolean publishable, BlockReason blockReason, String message) {

        static Decision allow() {
            return new Decision(true, null, "三 sha 断言通过");
        }

        static Decision block(BlockReason reason, String message) {
            return new Decision(false, reason, message);
        }
    }

    /**
     * 判定一次发布是否满足三 sha 断言。
     *
     * @param verifiedSha        验收结论携带的 sha
     * @param reviewedSha        审核对象（执行者分支）tip
     * @param tipSha             <b>发布时</b>重新读取的任务分支 tip
     * @param reviewedAncestor   {@code reviewedSha} 是否为 {@code tipSha} 的祖先（由调用方用仓库判定）
     * @param verifiedShaRequired <b>本次验收是否真的跑过命令</b>（{@code status == PASSED} 时为
     *                           {@code true}）。为 {@code true} 时 {@code verifiedSha} 为空即视为违反。
     *                           <p>★为什么不由本类判断：区分「文档档没跑命令」与「代码档跑过了却没记 sha」
     *                           要看验收结论而非任务性质——本类不持有结论，硬判会把分档表复制成第二
     *                           事实源（判据 4）。调用方按 {@code status == PASSED} 传入即可，语义精确：
     *                           <b>跑过并成功，就必须有 sha</b>。</p>
     */
    public static Decision judge(String verifiedSha, String reviewedSha, String tipSha,
                                 boolean reviewedAncestor, boolean verifiedShaRequired) {
        if (tipSha == null || tipSha.isBlank()) {
            // 读不到待发布 tip 就无法做任何等值 / 祖先断言：fail-close，不退回「信 mergedSha」
            return Decision.block(BlockReason.TIP_UNREADABLE,
                    "读取任务分支 tip 失败，无法确认待发布提交；" + "按 fail-close 拒绝发布");
        }
        if (verifiedSha == null || verifiedSha.isBlank()) {
            if (verifiedShaRequired) {
                // ★复核补（2026-12-13）：验收已 PASSED 却没有 sha ⇒ 报告与事实不符，不能静默放行。
                //   原实现只判「非空且不等」，这个组合会掉进「跳过断言 1」的文档档分支（fail-open）。
                return Decision.block(BlockReason.VERIFIED_SHA_MISSING,
                        "验收结论为 PASSED 但未携带 verifiedSha，无法证明发布内容就是验收过的版本；"
                                + "按 fail-close 拒绝发布");
            }
            // 文档档（NOT_APPLICABLE，命令一次都没跑）本就没有 sha：跳过断言 1，断言 2/3 仍生效。
        } else if (!verifiedSha.equals(tipSha)) {
            return Decision.block(BlockReason.VERIFIED_SHA_MISMATCH,
                    "验收对应的提交 " + verifiedSha + " 与发布时的任务分支 tip " + tipSha
                            + " 不一致（验收之后分支被推进），本次不发布");
        }
        if (reviewedSha == null || reviewedSha.isBlank()) {
            return Decision.block(BlockReason.REVIEWED_SHA_MISSING,
                    "缺少审核对象（执行者分支 tip）sha，无法证明发布内容经过审核；按 fail-close 拒绝发布");
        }
        if (!reviewedAncestor) {
            return Decision.block(BlockReason.REVIEWED_SHA_NOT_ANCESTOR,
                    "审核过的提交 " + reviewedSha + " 不在待发布历史（" + tipSha
                            + "）的祖先链上，本次不发布");
        }
        return Decision.allow();
    }
}
