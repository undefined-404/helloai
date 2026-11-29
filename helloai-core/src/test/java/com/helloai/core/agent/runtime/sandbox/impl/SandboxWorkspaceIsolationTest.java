package com.helloai.core.agent.runtime.sandbox.impl;

import com.helloai.common.config.OpenSandboxProperties;
import com.helloai.core.agent.runtime.sandbox.WorkspaceLayout;
import com.helloai.core.agent.runtime.sandbox.WorkspaceRef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * `/workspace` 宿主目录按任务隔离（`GT-2` 前置 A，2026-11-27）。
 *
 * <p><b>为什么值得单测</b>：这一层唯一的失败形态是「两个任务挂到同一个目录」，而它在真机上的
 * 表现是<b>产出里混进别的任务的文件</b>——不看这里算出来的路径，就只能靠猜。且两处调用点
 * （槽池 opener / 一次性路径）都把「哪个目录」交给这里的纯函数，算错的后果一样。</p>
 *
 * <p><b>为什么同时钉「一次性不挂卷」</b>：一次性句柄的 {@code ownerId} 恒为
 * {@link WorkspaceRef#NO_OWNER}，若参与命名就会落成 {@code oneshot-0}——所有一次性沙箱共用
 * 一个目录，比不隔离更糟（它本来连持久工作区都不需要）。</p>
 */
@DisplayName("SandboxFactory 工作区隔离（GT-2 前置 A）")
class SandboxWorkspaceIsolationTest {

    private static final String ROOT = "/data/ws";

    // ---------------------------------------------------------------- 目录命名

    @Test
    @DisplayName("每个任务一个子目录：{root}/{kind}-{ownerId}")
    void taskWorkspaceGetsItsOwnSubdirectory() {
        assertThat(WorkspaceLayout.dir(ROOT, WorkspaceRef.task(7L, 101L)))
                .isEqualTo("/data/ws/task-7");
    }

    @Test
    @DisplayName("同一 ID 不同作用域 ⇒ 不同目录（ID 空间各自独立，同值不同实体）")
    void kindsShareIdSpaceButNotDirectory() {
        String task = WorkspaceLayout.dir(ROOT, WorkspaceRef.task(7L, 101L));
        String scope = WorkspaceLayout.dir(ROOT, WorkspaceRef.scope(7L, 101L));
        String subtask = WorkspaceLayout.dir(ROOT, WorkspaceRef.subtask(7L));

        assertThat(task).isEqualTo("/data/ws/task-7");
        assertThat(scope).isEqualTo("/data/ws/scope-7");
        assertThat(subtask).isEqualTo("/data/ws/subtask-7");
        assertThat(task).isNotEqualTo(scope).isNotEqualTo(subtask);
        assertThat(scope).isNotEqualTo(subtask);
    }

    @Test
    @DisplayName("根目录尾部多个分隔符不会拼出双斜杠")
    void trailingSeparatorIsNotDoubled() {
        assertThat(WorkspaceLayout.dir("/data/ws///", WorkspaceRef.task(7L, 101L)))
                .isEqualTo("/data/ws/task-7");
    }

    @Test
    @DisplayName("根就是 / 时保留它（削成空串会得到相对路径）")
    void posixRootIsPreserved() {
        assertThat(WorkspaceLayout.dir("/", WorkspaceRef.task(7L, 101L)))
                .isEqualTo("/task-7");
    }

    @Test
    @DisplayName("Windows 根目录沿用反斜杠，不拼出混用路径")
    void windowsRootKeepsBackslashStyle() {
        assertThat(WorkspaceLayout.dir("E:\\ws", WorkspaceRef.task(7L, 101L)))
                .isEqualTo("E:\\ws\\task-7");
        assertThat(WorkspaceLayout.dir("E:\\ws\\", WorkspaceRef.task(7L, 101L)))
                .isEqualTo("E:\\ws\\task-7");
    }

    @Test
    @DisplayName("空白根目录直接报错（不能静默拼成相对路径）")
    void blankRootIsRejected() {
        assertThatThrownBy(() -> WorkspaceLayout.dir("   ", WorkspaceRef.task(7L, 101L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("workspaceRoot");
    }

    // ---------------------------------------------------------------- 卷源解析

    @Test
    @DisplayName("配了 workspace-root ⇒ 池化句柄挂自己的子目录")
    void rootProducesPerWorkspaceHostPath() {
        SandboxFactory factory = new SandboxFactory(props(true, "", ROOT));

        SandboxFactory.VolumeSource source = factory.resolveVolumeSource(WorkspaceRef.task(7L, 101L));

        assertThat(source).isNotNull();
        assertThat(source.hostPath()).isEqualTo("/data/ws/task-7");
        assertThat(source.pvc()).isNull();
        assertThat(source.ossfs()).isNull();
    }

    @Test
    @DisplayName("一次性句柄配了 workspace-root 也不挂卷（ownerId 恒 0 ⇒ 会共用 oneshot-0）")
    void oneShotGetsNoVolumeWhenRootConfigured() {
        SandboxFactory factory = new SandboxFactory(props(true, "/data/shared", ROOT));

        assertThat(factory.resolveVolumeSource(WorkspaceRef.oneShot(9L))).isNull();
    }

    @Test
    @DisplayName("无归属句柄（null）配了 workspace-root 也不挂卷")
    void nullRefGetsNoVolumeWhenRootConfigured() {
        SandboxFactory factory = new SandboxFactory(props(true, "/data/shared", ROOT));

        assertThat(factory.resolveVolumeSource(null)).isNull();
    }

    @Test
    @DisplayName("未配 workspace-root ⇒ 沿用全局 host-path（零变化）")
    void hostPathStillUsedWhenNoRoot() {
        SandboxFactory factory = new SandboxFactory(props(true, "/data/shared", ""));

        SandboxFactory.VolumeSource source = factory.resolveVolumeSource(WorkspaceRef.task(7L, 101L));

        assertThat(source).isNotNull();
        assertThat(source.hostPath()).isEqualTo("/data/shared");
    }

    @Test
    @DisplayName("两个都配 ⇒ 隔离根胜出（不回落到共享目录）")
    void rootWinsOverHostPath() {
        SandboxFactory factory = new SandboxFactory(props(true, "/data/shared", ROOT));

        assertThat(factory.resolveVolumeSource(WorkspaceRef.task(7L, 101L)).hostPath())
                .isEqualTo("/data/ws/task-7");
    }

    @Test
    @DisplayName("隔离根也胜过 pvc：host 形态与服务器形态互斥，前者优先")
    void rootWinsOverPvc() {
        OpenSandboxProperties properties = props(true, "", ROOT);
        properties.getVolume().setPvc("helloai-sandbox");

        SandboxFactory.VolumeSource source =
                new SandboxFactory(properties).resolveVolumeSource(WorkspaceRef.task(7L, 101L));

        assertThat(source).isNotNull();
        assertThat(source.hostPath()).isEqualTo("/data/ws/task-7");
        assertThat(source.pvc()).isNull();
    }

    @Test
    @DisplayName("开关关闭 ⇒ 不挂卷（哪怕配了隔离根）")
    void disabledVolumeYieldsNothing() {
        SandboxFactory factory = new SandboxFactory(props(false, "", ROOT));

        assertThat(factory.resolveVolumeSource(WorkspaceRef.task(7L, 101L))).isNull();
    }

    @Test
    @DisplayName("开关开但三个来源全空 ⇒ 不挂卷（回落容器可写层）")
    void noVolumeSourceAtAllYieldsNothing() {
        SandboxFactory factory = new SandboxFactory(props(true, "", ""));

        assertThat(factory.resolveVolumeSource(WorkspaceRef.task(7L, 101L))).isNull();
    }

    @Test
    @DisplayName("未配隔离根时 pvc 仍可用（服务器形态不受影响）")
    void pvcStillUsedWhenNoRoot() {
        OpenSandboxProperties properties = props(true, "", "");
        properties.getVolume().setPvc("  helloai-sandbox  ");

        SandboxFactory.VolumeSource source =
                new SandboxFactory(properties).resolveVolumeSource(WorkspaceRef.task(7L, 101L));

        assertThat(source).isNotNull();
        assertThat(source.hostPath()).isNull();
        assertThat(source.pvc()).isEqualTo("helloai-sandbox");
    }

    // ---------------------------------------------------------------- 执行方独立 clone（GT-8 丙形态）

    @Test
    @DisplayName("执行方工作区按子任务分目录：{root}/{kind}-{ownerId}/exec/s{subTaskId}/repo")
    void executorCloneGetsOwnSubdirectory() {
        WorkspaceRef ref = WorkspaceRef.task(7L, 101L);

        assertThat(WorkspaceLayout.execRepoDir(ROOT, ref, 501L))
                .isEqualTo("/data/ws/task-7/exec/s501/repo");
        assertThat(WorkspaceLayout.execRepoDir(ROOT, ref, 502L))
                .isEqualTo("/data/ws/task-7/exec/s502/repo");
    }

    @Test
    @DisplayName("两个子任务的执行方 clone 互不相同，且都不等于平台仓（变更互覆的根因就是它们的同一性）")
    void executorClonesDoNotCollideWithPlatformRepo() {
        WorkspaceRef ref = WorkspaceRef.task(7L, 101L);
        String platform = WorkspaceLayout.repoDir(ROOT, ref);
        String s1 = WorkspaceLayout.execRepoDir(ROOT, ref, 501L);
        String s2 = WorkspaceLayout.execRepoDir(ROOT, ref, 502L);

        assertThat(platform).isEqualTo("/data/ws/task-7/repo");
        assertThat(s1).isNotEqualTo(platform).isNotEqualTo(s2);
        assertThat(s2).isNotEqualTo(platform);
    }

    @Test
    @DisplayName("执行方目录仍挂在任务目录下（同一容器、同一挂载点 ⇒ 只有写隔离，没有读隔离）")
    void executorCloneStaysUnderTaskDirectory() {
        WorkspaceRef ref = WorkspaceRef.task(7L, 101L);
        String taskDir = WorkspaceLayout.dir(ROOT, ref);

        assertThat(WorkspaceLayout.execRepoDir(ROOT, ref, 501L)).startsWith(taskDir + "/");
        assertThat(WorkspaceLayout.execRepoDir(ROOT, ref, 501L)).startsWith(
                WorkspaceLayout.execRoot(ROOT, ref) + "/");
    }

    @Test
    @DisplayName("subTaskId 非正直接报错（拼出 exec/s0 会让所有异常调用共用一份工作区）")
    void nonPositiveSubTaskIdIsRejected() {
        WorkspaceRef ref = WorkspaceRef.task(7L, 101L);

        assertThatThrownBy(() -> WorkspaceLayout.execRepoDir(ROOT, ref, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("subTaskId");
        assertThatThrownBy(() -> WorkspaceLayout.execRepoDir(ROOT, ref, -1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Windows 根目录下执行方路径同样沿用反斜杠")
    void executorCloneFollowsRootSeparator() {
        assertThat(WorkspaceLayout.execRepoDir("E:\\ws", WorkspaceRef.task(7L, 101L), 501L))
                .isEqualTo("E:\\ws\\task-7\\exec\\s501\\repo");
    }

    private static OpenSandboxProperties props(boolean volumeEnabled, String hostPath, String workspaceRoot) {
        OpenSandboxProperties properties = new OpenSandboxProperties();
        properties.setVolumeEnabled(volumeEnabled);
        OpenSandboxProperties.Volume volume = new OpenSandboxProperties.Volume();
        volume.setHostPath(hostPath);
        volume.setWorkspaceRoot(workspaceRoot);
        properties.setVolume(volume);
        return properties;
    }
}
