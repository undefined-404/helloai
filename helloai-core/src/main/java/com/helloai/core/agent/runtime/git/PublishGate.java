package com.helloai.core.agent.runtime.git;

import com.helloai.common.constant.AcceptanceKind;

/**
 * 发布闸门：把「验收结论」与「子任务性质」合成一个可发布与否的决定（`GT-13①`）。
 *
 * <h2>为什么不能再用一个无上下文的布尔</h2>
 * <p>原 {@code Result#publishable()} 只看验收结论：{@code PASSED} 与 {@code NOT_APPLICABLE}
 * 都放行。但「没有命令」对<b>文档类</b>子任务是合法结论、对<b>代码类</b>子任务是缺陷
 * （`D4`：没写测试不许发）。同一个结论、两种任务性质、两种处置——判定必须同时看到两者，
 * 否则「代码任务没写验收命令」会被静默放行。</p>
 *
 * <h2>规则表（唯一一份）</h2>
 * <table border="1">
 *   <caption>发布判定</caption>
 *   <tr><th>任务性质</th><th>验收结论</th><th>是否可发布</th></tr>
 *   <tr><td>代码档（{@code verifiesCode=true} 或 kind=AUTOMATED）</td><td>PASSED</td><td>可</td></tr>
 *   <tr><td>代码档</td><td>NOT_DECLARED / NOT_EXECUTED / NOT_APPLICABLE / FAILED</td><td>拦</td></tr>
 *   <tr><td>文档档（kind ∈ STRUCTURAL / REVIEWED / ATTESTED 且 verifiesCode=false）</td>
 *       <td>NOT_APPLICABLE</td><td>可</td></tr>
 *   <tr><td>任意</td><td>ENVIRONMENT_UNAVAILABLE（含超时）</td><td>一律拦</td></tr>
 * </table>
 *
 * <p><b>{@code STRUCTURAL} 属文档档</b>：它的定义是「文档 / 报告 / 清单」；把它并入代码档
 * 会让所有文档类子任务按代码任务被拦发布。</p>
 *
 * <p><b>未知状态一律拦</b>（fail-close）：本类不设 default 放行分支。新增状态时编译器会
 * 在 {@code switch} 上强制表态，而不是静默沿用旧口径。</p>
 */
public final class PublishGate {

    private PublishGate() {
    }

    /** 拦截类别——调用方据此选人工标记原因码与处置文案（不在这里拼码，避免双源）。 */
    public enum BlockReason {
        /** 代码类子任务没有可执行的验收命令。 */
        NOT_DECLARED,
        /** 命令跑了但退出码不符（唯一该触发返工的一档）。 */
        FAILED,
        /** 平台侧未执行 / 环境不满足（含超时）。 */
        ENVIRONMENT_UNAVAILABLE
    }

    /**
     * 判定结论。
     *
     * @param publishable 是否允许继续发布
     * @param blockReason 拦截类别；{@code publishable=true} 时为 {@code null}
     * @param message     人可读原因（进人工标记 / 时间线）
     */
    public record Decision(boolean publishable, BlockReason blockReason, String message) {

        static Decision allow(String message) {
            return new Decision(true, null, message);
        }

        static Decision block(BlockReason reason, String message) {
            return new Decision(false, reason, message);
        }
    }

    /**
     * 合成发布判定。
     *
     * @param result       验收结论（{@code null} ⇒ fail-close，按环境不可用处理）
     * @param kind         子任务验收类型（{@code null} 按 {@code AUTOMATED} = 代码档处理）
     * @param verifiesCode 生效的「是否验证代码」（显式声明优先，见
     *                     {@code AcceptanceCommand#effectiveVerifiesCode()}）
     */
    public static Decision judge(AcceptanceVerifier.Result result, AcceptanceKind kind,
                                 boolean verifiesCode) {
        if (result == null) {
            return Decision.block(BlockReason.ENVIRONMENT_UNAVAILABLE,
                    "验收结论缺失，无法证明「验过」⇒ 拒绝发布");
        }
        boolean docKind = kind == AcceptanceKind.STRUCTURAL
                || kind == AcceptanceKind.REVIEWED
                || kind == AcceptanceKind.ATTESTED;
        boolean codeTask = !docKind || verifiesCode;
        return switch (result.status()) {
            case PASSED -> Decision.allow("验收通过（退出码 " + result.exitCode() + "）");
            case ENVIRONMENT_UNAVAILABLE -> Decision.block(BlockReason.ENVIRONMENT_UNAVAILABLE,
                    "验收环境不满足，命令未取得有效结论 ⇒ 拒绝发布（★这不是代码不通过）："
                            + result.message());
            case FAILED -> Decision.block(BlockReason.FAILED,
                    "验收命令未通过 ⇒ 拒绝发布：" + result.message());
            case NOT_DECLARED -> Decision.block(BlockReason.NOT_DECLARED,
                    "代码类子任务未声明可执行的验收命令 ⇒ 拒绝发布：" + result.message());
            case NOT_EXECUTED -> Decision.block(BlockReason.ENVIRONMENT_UNAVAILABLE,
                    "已声明验收命令但未取得执行记录（平台侧）⇒ 拒绝发布：" + result.message());
            case NOT_APPLICABLE -> codeTask
                    ? Decision.block(BlockReason.NOT_DECLARED,
                            "代码类子任务没有可执行的验收命令 ⇒ 拒绝发布（没写测试不等于测试通过）")
                    : Decision.allow("文档类子任务未声明验收命令，按审核结论放行");
        };
    }
}
