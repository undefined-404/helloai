package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.core.system.port.TaskWorkspacePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GitWorkspaceLocator（GT-14 双路径）")
class GitWorkspaceLocatorTest {

    @TempDir
    Path root;

    private GitProperties gitProperties;
    private OpenSandboxProperties sandboxProperties;
    private StubPort port;
    private GitWorkspaceLocator locator;

    @BeforeEach
    void setUp() {
        gitProperties = new GitProperties();
        gitProperties.setEnabled(true);
        sandboxProperties = new OpenSandboxProperties();
        sandboxProperties.setVolumeEnabled(true);
        OpenSandboxProperties.Volume volume = new OpenSandboxProperties.Volume();
        volume.setWorkspaceRoot(root.toString());
        sandboxProperties.setVolume(volume);
        port = new StubPort();
        locator = new GitWorkspaceLocator(gitProperties, sandboxProperties, port);
    }

    @Test
    @DisplayName("未绑定 workspace ⇒ 旧路径 task-{T}/repo（不判存在）")
    void unboundUsesLegacyPath() {
        Path expected = root.resolve("task-7").resolve("repo");
        assertThat(locator.repoDir(7L)).isEqualTo(expected);
        assertThat(locator.boundRepoDir(7L)).isEqualTo(expected);
        assertThat(Files.exists(expected)).as("定位不等于必须存在").isFalse();
    }

    @Test
    @DisplayName("已绑定且 workspace-{W}/repo 在盘 ⇒ 走新路径")
    void boundUsesWorkspacePath() throws IOException {
        port.bind(7L, 70L);
        Path workspaceRepo = root.resolve("workspace-70").resolve("repo");
        Files.createDirectories(workspaceRepo.resolve(".git"));

        assertThat(locator.repoDir(7L)).isEqualTo(workspaceRepo);
        assertThat(locator.boundRepoDir(7L)).isEqualTo(workspaceRepo);
        assertThat(locator.execRepoDir(7L, 9L))
                .isEqualTo(root.resolve("workspace-70").resolve("exec").resolve("s9").resolve("repo"));
    }

    @Test
    @DisplayName("★已绑定但 workspace-{W}/repo 不在盘 ⇒ 回退旧路径（fail-soft，不抛、不重 clone）")
    void boundButMissingFallsBack() {
        port.bind(7L, 70L);

        assertThat(locator.repoDir(7L)).isEqualTo(root.resolve("task-7").resolve("repo"));
        assertThat(locator.execRepoDir(7L, 9L))
                .isEqualTo(root.resolve("task-7").resolve("exec").resolve("s9").resolve("repo"));
    }

    @Test
    @DisplayName("workspace 查询抛异常 ⇒ 按未绑定处理（纯定位不阻断执行链）")
    void portFailureFallsBack() {
        port.fail = true;
        assertThat(locator.repoDir(7L)).isEqualTo(root.resolve("task-7").resolve("repo"));
    }

    @Test
    @DisplayName("git 未启用 / taskId 为空 ⇒ null")
    void disabledOrNullReturnsNull() {
        assertThat(locator.repoDir(null)).isNull();
        assertThat(locator.execRepoDir(7L, null)).isNull();
        gitProperties.setEnabled(false);
        assertThat(locator.repoDir(7L)).isNull();
    }

    @Test
    @DisplayName("workspaceRepoPath：按绑定路径拼 workspace-{W}/repo（不判存在）；未配置根 / null id ⇒ null")
    void workspaceRepoPathBuildsBoundPath() {
        assertThat(locator.workspaceRepoPath(70L))
                .isEqualTo(root.resolve("workspace-70").resolve("repo"));
        assertThat(locator.workspaceRepoPath(null)).isNull();
        sandboxProperties.setVolume(null);
        assertThat(locator.workspaceRepoPath(70L)).isNull();
    }

    private static final class StubPort implements TaskWorkspacePort {

        private final Map<Long, Long> bindings = new HashMap<>();
        private boolean fail;

        void bind(Long taskId, Long workspaceId) {
            bindings.put(taskId, workspaceId);
        }

        @Override
        public Long findWorkspaceIdByTaskId(Long taskId) {
            if (fail) {
                throw new IllegalStateException("simulated db failure");
            }
            return bindings.get(taskId);
        }

        @Override
        public Long findOwnerIdByTaskId(Long taskId) {
            return null;
        }

        @Override
        public boolean bindWorkspace(Long taskId, Long workspaceId) {
            bindings.put(taskId, workspaceId);
            return true;
        }

        @Override
        public void evictWorkspace(Long workspaceId) {
            bindings.values().removeIf(v -> v.equals(workspaceId));
        }
    }
}
