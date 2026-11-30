package com.helloai.core.task.adapter;

import com.helloai.core.task.port.TaskView;
import com.helloai.core.task.service.TaskService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link GitTaskContextPortAdapter} 单测（`GT-6` / `GT-7`）。
 *
 * <p><b>为什么必须单独测这一层</b>：`GitAuditToolsResolveBaseTest` 把端口 mock 掉了，
 * 于是「脏值（数字 / 对象 / JSON null）不算有效基线」这条判据<b>落在 mock 的 thenAnswer 里</b>
 * ——实现真错了也测不出来。适配器是那条判据的唯一实现点，只能在这一层钉。</p>
 *
 * <p><b>同时钉「薄委托」</b>：四个转发方法都必须把入参原样交给 {@code TaskService}，
 * 不得自己补默认值。补默认值等于在端口两侧各有一份规则（判据 4：同一事实双写必分叉）。</p>
 */
@DisplayName("GitTaskContextPortAdapter（GT-6/7 端口实现）")
class GitTaskContextPortAdapterTest {

    private static final Long TASK_ID = 9L;
    private static final String KEY = "gitAuditBase";

    // ---------------------------------------------------------------- findContextText 的取值判据

    @Test
    @DisplayName("★非字符串值不算有效基线（数字 / 对象 / 布尔 一律 null）")
    void nonStringValuesAreNotValid() {
        Fixture f = new Fixture();
        f.context.put(KEY, 12345);
        assertThat(f.adapter.findContextText(TASK_ID, KEY)).isNull();

        f.context.put(KEY, Map.of("sha", "abc"));
        assertThat(f.adapter.findContextText(TASK_ID, KEY)).isNull();

        f.context.put(KEY, Boolean.TRUE);
        assertThat(f.adapter.findContextText(TASK_ID, KEY)).isNull();
    }

    @Test
    @DisplayName("空白字符串不算有效基线（JSONB 里存进来的空串同样是「没有」）")
    void blankStringIsNotValid() {
        Fixture f = new Fixture();
        f.context.put(KEY, "   ");
        assertThat(f.adapter.findContextText(TASK_ID, KEY)).isNull();
    }

    @Test
    @DisplayName("正常值去空白后返回")
    void trimsValue() {
        Fixture f = new Fixture();
        f.context.put(KEY, "  deadbeef  ");
        assertThat(f.adapter.findContextText(TASK_ID, KEY)).isEqualTo("deadbeef");
    }

    @Test
    @DisplayName("任务不存在 ⇒ null（不编一个值出来）")
    void missingTaskYieldsNull() {
        Fixture f = new Fixture();
        when(f.taskService.getView(any())).thenReturn(null);
        assertThat(f.adapter.findContextText(TASK_ID, KEY)).isNull();
    }

    @Test
    @DisplayName("入参为空 ⇒ 直接 null，且不查库（空参数不该产生一次 IO）")
    void nullArgsDoNotHitStore() {
        Fixture f = new Fixture();
        assertThat(f.adapter.findContextText(null, KEY)).isNull();
        assertThat(f.adapter.findContextText(TASK_ID, null)).isNull();
        assertThat(f.adapter.findContextText(TASK_ID, "  ")).isNull();
        verify(f.taskService, never()).getView(any());
    }

    @Test
    @DisplayName("★findContext 返回副本：调用方改了不会污染端口内部状态")
    void findContextReturnsCopy() {
        Fixture f = new Fixture();
        f.context.put(KEY, "abc");

        Map<String, Object> got = f.adapter.findContext(TASK_ID);

        assertThat(got).containsEntry(KEY, "abc");
        // 试图改返回值：Java 不可变 map 会抛，可变实现则不该影响源
        try {
            got.put("injected", "1");
        } catch (UnsupportedOperationException expected) {
            // 不可变实现也满足「调用方改不动」
        }
        assertThat(f.context).doesNotContainKey("injected");
    }

    @Test
    @DisplayName("★findContext 容忍 JSONB null 值（Map.copyOf 会在这里 NPE）")
    void findContextToleratesNullValues() {
        Fixture f = new Fixture();
        f.context.put("gitRemoteBranchIntent", null);
        f.context.put("repoUrl", "https://gitee.com/org/repo");

        Map<String, Object> got = f.adapter.findContext(TASK_ID);

        assertThat(got).containsEntry("repoUrl", "https://gitee.com/org/repo");
        assertThat(got).containsKey("gitRemoteBranchIntent");
        assertThat(got.get("gitRemoteBranchIntent")).isNull();
    }

    // ---------------------------------------------------------------- 写侧：薄委托

    @Test
    @DisplayName("patchContext 原样转交 TaskService.updateContext（不补键、不删键）")
    void patchIsDelegatedVerbatim() {
        Fixture f = new Fixture();
        Map<String, Object> patch = Map.of(KEY, "sha1");

        f.adapter.patchContext(TASK_ID, patch);

        verify(f.taskService).updateContext(eq(TASK_ID), eq(patch));
    }

    @Test
    @DisplayName("★patchContextInNewTx 必须走独立事务入口（审计写点专用）")
    void patchInNewTxUsesDedicatedEntry() {
        Fixture f = new Fixture();
        Map<String, Object> patch = Map.of(KEY, "sha1");

        f.adapter.patchContextInNewTx(TASK_ID, patch);

        verify(f.taskService).updateContextInNewTx(eq(TASK_ID), eq(patch));
        // 关键反向断言：绝不能退化成同事务入口——那会让核验回滚时基线一并消失
        verify(f.taskService, never()).updateContext(any(), any());
    }

    @Test
    @DisplayName("空 map / 空 taskId ⇒ 空操作，不产生一次写库")
    void emptyPatchIsNoop() {
        Fixture f = new Fixture();
        f.adapter.patchContext(TASK_ID, Map.of());
        f.adapter.patchContext(null, Map.of(KEY, "x"));
        f.adapter.patchContextInNewTx(TASK_ID, Map.of());

        verify(f.taskService, never()).updateContext(any(), any());
        verify(f.taskService, never()).updateContextInNewTx(any(), any());
    }

    // ---------------------------------------------------------------- 查询：null 收敛为只读空列表

    @Test
    @DisplayName("listTasksPendingRemoteBranch 的 null 收敛为空列表（调用方不必再判空）")
    void pendingListNeverReturnsNull() {
        Fixture f = new Fixture();
        when(f.taskService.listTasksPendingRemoteBranch(anyInt())).thenReturn(null);

        assertThat(f.adapter.listTasksPendingRemoteBranch(10)).isEmpty();
    }

    @Test
    @DisplayName("listTasksPendingRemoteBranch 正常透传")
    void pendingListPassesThrough() {
        Fixture f = new Fixture();
        when(f.taskService.listTasksPendingRemoteBranch(anyInt())).thenReturn(List.of(1L, 2L));

        assertThat(f.adapter.listTasksPendingRemoteBranch(10)).containsExactly(1L, 2L);
    }

    // ---------------------------------------------------------------- 夹具

    private static final class Fixture {

        final TaskService taskService = mock(TaskService.class);
        final Map<String, Object> context = new HashMap<>();
        final GitTaskContextPortAdapter adapter;

        Fixture() {
            this.adapter = new GitTaskContextPortAdapter(taskService);
            TaskView view = mock(TaskView.class);
            when(view.context()).thenReturn(context);
            when(taskService.getView(any())).thenReturn(view);
        }
    }
}