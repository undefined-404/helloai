package com.helloai.core.task.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.common.constant.TaskStatus;
import com.helloai.core.agent.service.ProjectCatalogService;
import com.helloai.core.task.port.TaskDraft;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** GT-14-F2：任务创建继承到已下架项目的 workspace ⇒ fail-close（禁回落 task-{T}）。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TaskServiceImpl.createFromDraft（GT-14-F2 创建守卫）")
class TaskServiceImplCreateFromDraftGuardTest {

    private static final Long WORKSPACE_ID = 9001L;

    @Mock
    private ProjectCatalogService projectCatalogService;

    private TaskServiceImpl service() {
        return spy(new TaskServiceImpl(
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, projectCatalogService));
    }

    @Test
    @DisplayName("workspace 所属项目已下架 ⇒ 400 明确文案，不落库、不回落旧目录")
    void rejectsRetiredProjectWorkspace() {
        when(projectCatalogService.isWorkspaceUsable(WORKSPACE_ID)).thenReturn(false);
        TaskDraft draft = new TaskDraft("换目录任务", "描述", TaskStatus.PENDING, Map.of(),
                "BUILD", List.of(), 1001L, WORKSPACE_ID);
        TaskServiceImpl impl = service();

        BizException ex = catchThrowableOfType(() -> impl.createFromDraft(draft), BizException.class);

        assertThat(ex).isNotNull();
        assertThat(ex.getCode()).isEqualTo(400);
        assertThat(ex.getMessage()).isEqualTo("所属项目已下架，请重新选择项目");
        verify(impl, never()).save(any());
    }
}
