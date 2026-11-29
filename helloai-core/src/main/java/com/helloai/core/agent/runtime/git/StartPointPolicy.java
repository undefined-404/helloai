package com.helloai.core.agent.runtime.git;

/**
 * 起点策略（`GT-11`）：把「为什么又要跑一次」映射成「从哪拉出新分支」。
 *
 * <p><b>映射表（唯一一处，改这里就改全部路径）</b>：</p>
 *
 * <table border="1">
 *   <caption>触发原因 → 起点</caption>
 *   <tr><th>触发</th><th>起点</th><th>理由</th></tr>
 *   <tr><td>{@link StartTrigger#LEASE_TIMEOUT}</td><td>{@link StartFrom#CONTINUE}</td>
 *       <td>活儿没干完，上次进展有效</td></tr>
 *   <tr><td>{@link StartTrigger#AGENT_OFFLINE}</td><td>{@link StartFrom#CONTINUE}</td>
 *       <td>同上（掉线不等于做错）</td></tr>
 *   <tr><td>{@link StartTrigger#REVIEW_REJECTED}</td><td>{@link StartFrom#FRESH}</td>
 *       <td>这版实现被否，继承它等于继承错误</td></tr>
 *   <tr><td>{@link StartTrigger#MANUAL_REWORK}</td><td><b>无默认</b></td>
 *       <td rowspan="2">人裁定：他知道是「没干完」还是「干错了」，平台猜反而更可能猜错</td></tr>
 *   <tr><td>{@link StartTrigger#MANUAL_REDISPATCH}</td><td><b>无默认</b></td></tr>
 * </table>
 *
 * <p><b>为什么人工触发要抛异常而不是给个默认值</b>：这两个入口由人点按钮触发，而按钮上的语义
 * （返工 vs 重派）并不能说明「那版代码还能不能用」。给默认值就等于替人做了判断，且<b>不会报错</b>
 * ——产生一批「看起来在返工、其实在错误基线上接着改」的任务。故这里 fail-close：调用方要么显式给
 * 起点，要么在派发前就把理由问清楚。</p>
 *
 * <p><b>为什么异常是 checked</b>：这是编译期就能拦住的用法错误，而不是运行期偶发。若用运行时异常，
 * 「忘了传显式起点」只有在那个人工路径被真正点到时才暴露——可能是几个月后，且现场已经乱了。</p>
 */
public final class StartPointPolicy {

    private StartPointPolicy() {
    }

    /**
     * 解析本次执行应使用的起点。
     *
     * @param trigger  触发原因，不可为空
     * @param explicit 调用方显式指定的起点（人裁定时必须有值）；{@code null} 表示未指定
     * @return 本次起点
     * @throws StartPointUnresolvedException 触发原因无默认值且调用方未显式指定
     */
    public static StartFrom resolve(StartTrigger trigger, StartFrom explicit)
            throws StartPointUnresolvedException {
        if (trigger == null) {
            throw new StartPointUnresolvedException("未知的触发原因：null（无法判断这是「没干完」还是「干错了」）");
        }
        // 显式值恒优先：人裁定覆盖机器推断，且这是人工触发唯一的合法来源
        if (explicit != null) {
            return explicit;
        }
        return switch (trigger) {
            case LEASE_TIMEOUT, AGENT_OFFLINE -> StartFrom.CONTINUE;
            case REVIEW_REJECTED -> StartFrom.FRESH;
            case MANUAL_REWORK, MANUAL_REDISPATCH -> throw new StartPointUnresolvedException(
                    "触发原因 " + trigger + " 由人裁定，必须显式指定起点（CONTINUE / FRESH）——"
                            + "平台无法从「返工」或「重派」这两个动作本身判断上次那版代码还能不能用");
        };
    }

    /** 起点未定：调用方必须显式给出，平台不猜。 */
    public static final class StartPointUnresolvedException extends Exception {

        private static final long serialVersionUID = 1L;

        public StartPointUnresolvedException(String message) {
            super(message);
        }
    }
}
