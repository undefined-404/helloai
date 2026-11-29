package com.helloai.core.task.adapter;

import com.helloai.common.constant.SubTaskContextKeys;
import com.helloai.common.constant.SubTaskStatus;
import com.helloai.core.task.port.SubTaskView;
import com.helloai.core.task.service.SubTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 阶段提交登记端口单测（`GT-4②`）。
 *
 * <p>钉住「追加而不是覆盖」与「只保留最近 20 条」：登记是 reviewer 看到进度的唯一来源，
 * 整段覆盖会把前几次阶段提交抹掉，无限追加会让 context 随执行轮次膨胀。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("阶段提交登记（GT-4②）")
class SubTaskCommandPortAdapterTest {

    private static final Long SUB_TASK_ID = 22L;
    private static final Long TASK_ID = 10L;

    @Mock
    private SubTaskService subTaskService;

    private SubTaskCommandPortAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new SubTaskCommandPortAdapter(subTaskService);
    }

    @Test
    @DisplayName("追加到已有清单末尾（不覆盖前序阶段）")
    void appendsToExistingList() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(viewWith(List.of(
                Map.of("sha", "old-1"), Map.of("sha", "old-2"))));

        adapter.appendCodeCommit(SUB_TASK_ID, Map.of("sha", "new"));

        List<?> commits = capturedCommits();
        assertThat(commits).hasSize(3);
        assertThat(((Map<?, ?>) commits.get(2)).get("sha")).isEqualTo("new");
    }

    @Test
    @DisplayName("超过 20 条 ⇒ 丢弃最早一条，只保留最近 20 条")
    void capsAtTwenty() {
        List<Map<String, Object>> existing = IntStream.range(0, 20)
                .mapToObj(i -> Map.<String, Object>of("sha", "old-" + i))
                .toList();
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(viewWith(existing));

        adapter.appendCodeCommit(SUB_TASK_ID, Map.of("sha", "new"));

        List<?> commits = capturedCommits();
        assertThat(commits).hasSize(20);
        assertThat(((Map<?, ?>) commits.get(0)).get("sha")).isEqualTo("old-1");
        assertThat(((Map<?, ?>) commits.get(19)).get("sha")).isEqualTo("new");
    }

    @Test
    @DisplayName("子任务不存在 ⇒ 静默忽略，不写")
    void missingSubTaskIsIgnored() {
        when(subTaskService.getView(SUB_TASK_ID)).thenReturn(null);

        adapter.appendCodeCommit(SUB_TASK_ID, Map.of("sha", "new"));

        verify(subTaskService, never()).updateContextInNewTx(any(), any());
    }

    private List<?> capturedCommits() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(subTaskService).updateContextInNewTx(eq(SUB_TASK_ID), captor.capture());
        Object raw = captor.getValue().get(SubTaskContextKeys.CODE_COMMITS);
        assertThat(raw).isInstanceOf(List.class);
        return (List<?>) raw;
    }

    private static SubTaskView viewWith(List<Map<String, Object>> commits) {
        return new SubTaskView(SUB_TASK_ID, TASK_ID, SubTaskStatus.REVIEW, null, 0,
                "写接口文档", "整理 REST 接口清单", "接口文档", "覆盖全部端点", null,
                Map.of(SubTaskContextKeys.CODE_COMMITS, commits), List.of());
    }
}