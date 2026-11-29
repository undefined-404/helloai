package com.helloai.core.agent.runtime.git;

/**
 * commit trailer 契约（`GT-3` 读 / `GT-11` 写）——<b>键名只在这里出现一次</b>。
 *
 * <h2>为什么身份放 trailer 而不是分支名</h2>
 * <p>分支名要能被正则反向解析（序号推导依赖它），塞进 agent 名就不可解析了；而且 `GT-7` 的
 * ref 字符集不允许多数人名形态的字符。放 trailer 的另一个好处是<b>跨分支可聚合</b>：
 * 「这个子任务的所有执行」= 扫所有含 {@code SubTask-Id: N} 的提交，与分支名无关，
 * 于是外部 agent 自己另起一条分支也不会漏。</p>
 *
 * <h2>为什么必须与 {@link GitAuditReader} 共用同一组常量</h2>
 * <p>写侧拼 {@code "SubTask-Id"}、读侧解析 {@code "Sub Task Id"} 这种分叉不会有任何编译错误，
 * 只会表现为「聚合结果恒为空」——而空结果看着像「还没提交过」，不像缺陷（判据 9：空集恒真）。
 * 故键名收口在此，读写两侧都从这里取。</p>
 *
 * <h2>形态要求</h2>
 * <p>git 只把<b>最后一段</b>当 trailer 块，且块前必须空行。故 {@link #append} 在正文与 trailer
 * 之间插入一个空行；正文为空时不补前导空行（否则第一个字符就是换行，提交标题变空）。</p>
 */
public final class GitTrailers {

    /** 子任务 ID：跨分支聚合「同一子任务的全部执行」。({@code GT-3} 读取入口 {@code commitsByTrailer}) */
    public static final String SUB_TASK = "SubTask-Id";

    /** 执行者 ID：这个 commit 是谁做的（内部 LLM 也填，便于内外混跑时对齐）。 */
    public static final String AGENT = "Agent-Id";

    private GitTrailers() {
    }

    /**
     * 把 trailer 块追加到提交正文末尾。
     *
     * @param body      提交正文（可为 {@code null} / 空）
     * @param subTaskId 子任务 ID；{@code null} 表示不写这一行
     * @param agentId   执行者 ID；{@code null} 表示不写这一行
     * @return 正文 + 空行 + trailer 块；两个值都缺省时**原样返回正文**（不造一个空块，
     *         空块在 git 眼里就是「最后一段只有个空行」，解析侧会读到 null 而不是报错）
     */
    public static String append(String body, Long subTaskId, Long agentId) {
        String head = body == null ? "" : body.stripTrailing();
        StringBuilder block = new StringBuilder();
        if (subTaskId != null) {
            block.append(SUB_TASK).append(": ").append(subTaskId);
        }
        if (agentId != null) {
            if (block.length() > 0) {
                block.append('\n');
            }
            block.append(AGENT).append(": ").append(agentId);
        }
        if (block.length() == 0) {
            return head;
        }
        return head.isEmpty() ? block.toString() : head + "\n\n" + block;
    }
}
