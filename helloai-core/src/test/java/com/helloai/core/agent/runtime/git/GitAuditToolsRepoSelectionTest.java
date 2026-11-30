package com.helloai.core.agent.runtime.git;

import com.helloai.core.agent.port.GitTaskContextPort;
import com.helloai.core.agent.port.SubTaskQueryPort;
import com.helloai.core.agent.port.SubTaskSnapshot;
import com.helloai.core.agent.tool.ToolInvocationContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审计读哪个仓库（`GT-3` / `GT-8` 丙形态）：载荷带 workDir ⇒ 执行方独立 clone。
 *
 * <p>只读平台仓会得到「工作区与基线一致」，而执行者明明在 {@code exec/s{id}/repo}
 * 写了文件——与代提交在平台仓算空提交是同一个错误的两面。</p>
 */
@DisplayName("git 审计仓库定位（GT-3）")
class GitAuditToolsRepoSelectionTest {

    private static final long TASK_ID = 7L;
    private static final long SUB_TASK_ID = 11L;
    private static final Path PLATFORM_REPO = Path.of("root", "task-7", "repo");
    private static final Path EXEC_REPO = Path.of("root", "task-7", "exec", "s11", "repo");

    private static GitAuditTools toolsWith(SubTaskSnapshot snapshot) {
        GitWorkspaceLocator locator = mock(GitWorkspaceLocator.class);
        when(locator.repoDir(TASK_ID)).thenReturn(PLATFORM_REPO);
        when(locator.execRepoDir(TASK_ID, SUB_TASK_ID)).thenReturn(EXEC_REPO);
        SubTaskQueryPort port = mock(SubTaskQueryPort.class);
        when(port.findById(SUB_TASK_ID)).thenReturn(snapshot);
        return new GitAuditTools(locator, mock(GitTaskContextPort.class), port);
    }

    private static ToolInvocationContext.Ids ids(Long subTaskId) {
        return new ToolInvocationContext.Ids(1L, TASK_ID, subTaskId, 0, false);
    }

    @Test
    @DisplayName("载荷带 workDir ⇒ 读执行方独立 clone")
    void usesExecutorCloneWhenWorkDirDeclared() {
        SubTaskSnapshot snapshot = mock(SubTaskSnapshot.class);
        when(snapshot.context()).thenReturn(Map.of(
                GitDispatchPayload.KEY, Map.of(GitDispatchPayload.KEY_WORK_DIR, "/workspace/exec/s11/repo")));

        assertThat(toolsWith(snapshot).resolveAuditRepoDir(ids(SUB_TASK_ID))).isEqualTo(EXEC_REPO);
    }

    @Test
    @DisplayName("未声明 workDir / 无子任务 ⇒ 回落平台仓")
    void fallsBackToPlatformRepo() {
        SubTaskSnapshot snapshot = mock(SubTaskSnapshot.class);
        when(snapshot.context()).thenReturn(Map.of());

        assertThat(toolsWith(snapshot).resolveAuditRepoDir(ids(SUB_TASK_ID))).isEqualTo(PLATFORM_REPO);
        assertThat(toolsWith(snapshot).resolveAuditRepoDir(ids(null))).isEqualTo(PLATFORM_REPO);
    }
}