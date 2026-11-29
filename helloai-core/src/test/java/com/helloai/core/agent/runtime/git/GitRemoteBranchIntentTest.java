package com.helloai.core.agent.runtime.git;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GitRemoteBranchIntent} 的记账判据（`GT-7`）。
 *
 * <h2>这些断言在防什么</h2>
 * <p>两个键（意图 / 就绪值）之间的判据一旦写错，形态是<b>静默</b>的：</p>
 * <ul>
 *   <li>「有意图就算就绪」⇒ 派发前置在 job 还没跑完时放行外部 agent，它按载荷里的分支名
 *       clone 发现远端没有、于是<b>自建</b>一条落在别的起点的分支 ⇒ 分叉，而派发与执行都「成功」；</li>
 *   <li>「意图置空不算清除」⇒ job 每轮重扫同一任务，幂等命中被记成「本轮又建成了」
 *       ⇒ 统计越来越好看，实际什么也没做。</li>
 * </ul>
 * <p>故这里刻意把「未声明 / 已清除 / 脏值」三种边界都钉住，而不是只测正常路径。</p>
 */
class GitRemoteBranchIntentTest {

    @Test
    @DisplayName("未落任何键 ⇒ 无待办也未就绪（非 git 任务的默认形态，零副作用）")
    void emptyContextMeansNothingToDo() {
        assertThat(GitRemoteBranchIntent.isPending(null)).isFalse();
        assertThat(GitRemoteBranchIntent.readySha(null)).isNull();
        assertThat(GitRemoteBranchIntent.isPending(new HashMap<>())).isFalse();
        assertThat(GitRemoteBranchIntent.failures(new HashMap<>())).isZero();
        assertThat(GitRemoteBranchIntent.exhausted(new HashMap<>())).isFalse();
    }

    @Test
    @DisplayName("只有意图 ⇒ 待办成立，但**不就绪**（job 没跑完时不得放行外部 agent）")
    void intentAloneIsNotReady() {
        Map<String, Object> context = new HashMap<>();
        context.put(GitRemoteBranchIntent.KEY_INTENT, "2026-11-27T20:00:00+08:00");

        assertThat(GitRemoteBranchIntent.isPending(context)).isTrue();
        // ★这条是本类的核心判据：意图存在 ≠ 分支已建成
        assertThat(GitRemoteBranchIntent.readySha(context)).isNull();
    }

    @Test
    @DisplayName("意图被置 null（JSON null）⇒ 视为已消费，不再扫出来")
    void nullIntentMeansConsumed() {
        Map<String, Object> context = new HashMap<>();
        // 与 DB 里 '{"k": null}'::jsonb->>'k' 得到 SQL NULL 的语义对齐：
        // 内存侧这里收到的是真正的 null
        context.put(GitRemoteBranchIntent.KEY_INTENT, null);

        assertThat(GitRemoteBranchIntent.isPending(context)).isFalse();
    }

    @Test
    @DisplayName("空串 / 纯空白意图 ⇒ 视为已消费（不让 job 空转）")
    void blankIntentMeansConsumed() {
        Map<String, Object> context = new HashMap<>();
        context.put(GitRemoteBranchIntent.KEY_INTENT, "   ");

        assertThat(GitRemoteBranchIntent.isPending(context)).isFalse();
    }

    @Test
    @DisplayName("就绪值存在 ⇒ readySha 给出它（派发前置据此放行）")
    void readyShaIsReturned() {
        Map<String, Object> context = new HashMap<>();
        context.put(GitRemoteBranchIntent.KEY_READY, "abc1234def5678");

        assertThat(GitRemoteBranchIntent.readySha(context)).isEqualTo("abc1234def5678");
    }

    @Test
    @DisplayName("★嵌套对象形式不被当成已声明（否则 '{}' 这种值会被当成 sha 传给 git）")
    void nestedObjectIsNotTreatedAsDeclared() {
        Map<String, Object> intent = new HashMap<>();
        intent.put(GitRemoteBranchIntent.KEY_INTENT, Map.of("at", "2026-11-27"));
        assertThat(GitRemoteBranchIntent.isPending(intent)).isFalse();

        Map<String, Object> ready = new HashMap<>();
        ready.put(GitRemoteBranchIntent.KEY_READY, Map.of("sha", "abc"));
        assertThat(GitRemoteBranchIntent.readySha(ready)).isNull();
    }

    @Test
    @DisplayName("失败计数：缺键 / 脏值一律按 0（不把没失败过的任务判成已耗尽）")
    void failuresTreatGarbageAsZero() {
        Map<String, Object> missing = new HashMap<>();
        assertThat(GitRemoteBranchIntent.failures(missing)).isZero();

        Map<String, Object> dirty = new HashMap<>();
        dirty.put(GitRemoteBranchIntent.KEY_FAILURES, "not-a-number");
        assertThat(GitRemoteBranchIntent.failures(dirty)).isZero();

        Map<String, Object> map = new HashMap<>();
        map.put(GitRemoteBranchIntent.KEY_FAILURES, Map.of("n", 5));
        assertThat(GitRemoteBranchIntent.failures(map)).isZero();
    }

    @Test
    @DisplayName("失败计数达阈值 ⇒ exhausted 成立（派发前置据此转阻塞而不是继续缓办）")
    void exhaustedAtThreshold() {
        Map<String, Object> below = new HashMap<>();
        below.put(GitRemoteBranchIntent.KEY_FAILURES,
                GitRemoteBranchIntent.CONFIG_FAILURE_THRESHOLD - 1);
        assertThat(GitRemoteBranchIntent.exhausted(below)).isFalse();

        Map<String, Object> at = new HashMap<>();
        at.put(GitRemoteBranchIntent.KEY_FAILURES,
                GitRemoteBranchIntent.CONFIG_FAILURE_THRESHOLD);
        assertThat(GitRemoteBranchIntent.exhausted(at)).isTrue();

        // 数字形态也要认（JSONB 里可能是 Number 而不是 String）
        Map<String, Object> numeric = new HashMap<>();
        numeric.put(GitRemoteBranchIntent.KEY_FAILURES,
                GitRemoteBranchIntent.CONFIG_FAILURE_THRESHOLD);
        assertThat(GitRemoteBranchIntent.failures(numeric))
                .isEqualTo(GitRemoteBranchIntent.CONFIG_FAILURE_THRESHOLD);
    }
}