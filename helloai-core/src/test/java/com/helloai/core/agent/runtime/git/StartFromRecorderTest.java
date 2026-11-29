package com.helloai.core.agent.runtime.git;

import static org.assertj.core.api.Assertions.assertThat;

import com.helloai.common.constant.SubTaskContextKeys;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * {@link StartFromRecorder} 单测（`GT-11` / `GT-4` 剩余动作③）。
 *
 * <p><b>本类要钉的不是「映射对不对」</b>（那是 {@link StartPointPolicyTest} 的事），
 * 而是「<b>写进去了没有、写的位置对不对、写坏了会不会把主链路带崩</b>」这三件事。
 * 起因是一个真实死锁：起点策略早就写好了但全仓零调用方 ⇒ 任何 git 任务返工一次后
 * 下一次派发读不到 {@code startFrom} ⇒ {@code START_POINT_UNDECIDED} ⇒ BLOCKED(precheck)
 * ⇒ 自动重派永久跳过。</p>
 */
@DisplayName("StartFromRecorder（GT-11 起点声明落地）")
class StartFromRecorderTest {

    private static final String KEY = SubTaskContextKeys.START_FROM;

    @Test
    @DisplayName("★审核驳回 ⇒ 写入 fresh（从任务基线重来，不继承被否的实现）")
    void reviewRejectedWritesFresh() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("plannerAgentId", 7L);

        Map<String, Object> out = StartFromRecorder.record(ctx, StartTrigger.REVIEW_REJECTED, null);

        assertThat(out).isNotNull();
        // 落在正确的键上：键写错了不报错，只会让派发侧继续读不到
        assertThat(out.get(KEY)).isEqualTo(RepoDeclaration.START_FROM_FRESH);
        // 既有键必须保留：返工不是重置上下文，只加一个「本次起点」
        assertThat(out.get("plannerAgentId")).isEqualTo(7L);
    }

    @ParameterizedTest
    @EnumSource(value = StartTrigger.class, names = {"LEASE_TIMEOUT", "AGENT_OFFLINE"})
    @DisplayName("★没跑完的两种原因 ⇒ 写入 continue（上次进展有效）")
    void incompleteWorkWritesContinue(StartTrigger trigger) {
        Map<String, Object> out = StartFromRecorder.record(new HashMap<>(), trigger, null);

        assertThat(out).isNotNull();
        assertThat(out.get(KEY)).isEqualTo(RepoDeclaration.START_FROM_CONTINUE);
    }

    @Test
    @DisplayName("★人工触发未给显式起点 ⇒ 不写、不抛异常（返工主链路优先）")
    void manualWithoutExplicitWritesNothing() {
        Map<String, Object> ctx = new HashMap<>();

        // 抛异常会把「已经改完状态、发完通知」的一次成功返工变成半途失败，
        // 故选择不写 + 告警，把错误暴露到下次派发的 BLOCKED 原因里（那里有可读文案）。
        assertThat(StartFromRecorder.record(ctx, StartTrigger.MANUAL_REWORK, null)).isNull();
        assertThat(ctx).doesNotContainKey(KEY);
    }

    @Test
    @DisplayName("★人工显式给起点 ⇒ 原样落地（人裁定覆盖机器推断）")
    void manualWithExplicitWritesItThrough() {
        Map<String, Object> out =
                StartFromRecorder.record(new HashMap<>(), StartTrigger.MANUAL_REWORK, StartFrom.CONTINUE);

        assertThat(out).isNotNull();
        assertThat(out.get(KEY)).isEqualTo(RepoDeclaration.START_FROM_CONTINUE);
    }

    @Test
    @DisplayName("★空 context 也不能崩：可能拿到 Map.of() 这类不可变实例")
    void immutableEmptyContextDoesNotThrow() {
        // 这是一个真实会踩的坑：sub_task.context 为空时 JSONB 反序列化可能给出
        // Map.of() / Collections.emptyMap()，就地 put 会抛 UnsupportedOperationException，
        // 症状是「点了返工报 500」，根因只是「空 context 恰好不可变」。
        Map<String, Object> immutable = Collections.emptyMap();

        Map<String, Object> out = StartFromRecorder.record(immutable, StartTrigger.REVIEW_REJECTED, null);

        assertThat(out).isNotNull();
        assertThat(out.get(KEY)).isEqualTo(RepoDeclaration.START_FROM_FRESH);
        // 原 map 不被改动（拷贝语义），否则调用方后续可能读到「凭空多出来」的键
        assertThat(immutable).doesNotContainKey(KEY);
    }

    @Test
    @DisplayName("★null context 视为空，不抛 NPE")
    void nullContextIsEmpty() {
        Map<String, Object> out = StartFromRecorder.record(null, StartTrigger.REVIEW_REJECTED, null);

        assertThat(out).isNotNull();
        assertThat(out.get(KEY)).isEqualTo(RepoDeclaration.START_FROM_FRESH);
    }

    @Test
    @DisplayName("★落库原文必须是 RepoDeclaration 能读回的那两个值（否则等于没写）")
    void writtenValueIsReadableByRepoDeclaration() {
        // 这条是「写入方 vs 读取方」的端到端对齐：写入侧用枚举、读取侧比对字符串字面量，
        // 两处不一致时**两侧都不报错**——写入成功、派发照样判「未声明」。
        Map<String, Object> fresh =
                StartFromRecorder.record(new HashMap<>(), StartTrigger.REVIEW_REJECTED, null);
        Map<String, Object> cont =
                StartFromRecorder.record(new HashMap<>(), StartTrigger.LEASE_TIMEOUT, null);

        assertThat(RepoDeclaration.fromContext(fresh).startFrom()).isEqualTo(RepoDeclaration.START_FROM_FRESH);
        assertThat(RepoDeclaration.fromContext(cont).startFrom()).isEqualTo(RepoDeclaration.START_FROM_CONTINUE);
        // 且不再被判为「缺项」
        assertThat(RepoDeclaration.fromContext(fresh).missingFields()).doesNotContain(KEY);
    }
}