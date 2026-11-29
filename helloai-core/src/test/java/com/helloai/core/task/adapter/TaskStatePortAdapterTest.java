package com.helloai.core.task.adapter;

import com.helloai.common.constant.TaskStatus;
import com.helloai.core.agent.port.TaskStatePort;
import com.helloai.core.agent.runtime.git.GitBoundarySyncService;
import com.helloai.core.task.entity.Task;
import com.helloai.core.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * {@link TaskStatePortAdapter} 的发布事实投影单测（`GT-2` 第①层）。
 *
 * <p>只钉「{@code task.context.gitPublished.ok} 如何映射到快照」：缺失 / 失败 / 非法形态一律
 * false——回收方向必须保守，没证明发布成功就不提前删。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TaskStatePort 发布事实投影（GT-2）")
class TaskStatePortAdapterTest {

    private static final Long TASK_ID = 100L;

    @Mock
    private TaskService taskService;

    private TaskStatePortAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new TaskStatePortAdapter(taskService);
    }

    @Test
    @DisplayName("gitPublished.ok=true ⇒ publishedRemote=true")
    void mapsPublishedTrue() {
        when(taskService.getById(TASK_ID)).thenReturn(task(TaskStatus.DONE, Map.of("ok", true)));

        TaskStatePort.TaskStateSnapshot snapshot = adapter.findState(TASK_ID);

        assertThat(snapshot.exists()).isTrue();
        assertThat(snapshot.status()).isEqualTo(TaskStatus.DONE);
        assertThat(snapshot.publishedRemote()).isTrue();
    }

    @Test
    @DisplayName("ok=false / 键缺失 / 非 Map 形态 ⇒ false")
    void mapsPublishedFalse() {
        when(taskService.getById(TASK_ID)).thenReturn(task(TaskStatus.DONE, Map.of("ok", false)));
        assertThat(adapter.findState(TASK_ID).publishedRemote()).isFalse();

        when(taskService.getById(TASK_ID)).thenReturn(task(TaskStatus.DONE, null));
        assertThat(adapter.findState(TASK_ID).publishedRemote()).isFalse();
    }

    @Test
    @DisplayName("任务行不存在 ⇒ absent，publishedRemote=false")
    void absentTaskIsNotPublished() {
        when(taskService.getById(TASK_ID)).thenReturn(null);

        TaskStatePort.TaskStateSnapshot snapshot = adapter.findState(TASK_ID);

        assertThat(snapshot.exists()).isFalse();
        assertThat(snapshot.publishedRemote()).isFalse();
    }

    private static Task task(TaskStatus status, Map<String, Object> published) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setStatus(status);
        Map<String, Object> context = new HashMap<>();
        if (published != null) {
            context.put(GitBoundarySyncService.KEY_PUBLISHED, published);
        }
        task.setContext(context);
        return task;
    }
}