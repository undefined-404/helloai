package com.helloai.core.agent.mqconsumer;

import com.helloai.core.agent.runtime.sandbox.SandboxArtifact;
import com.helloai.core.agent.runtime.sandbox.SandboxExecutionService;
import com.helloai.core.agent.runtime.sandbox.SandboxRuntime;
import com.helloai.core.agent.runtime.sandbox.WorkspaceEntry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link DeliverableReader} 单测（`SL-9`，2026-11-13）。
 *
 * <p><b>为什么挑文件值得单独测</b>：任务级共享工作区里同时躺着上游旧稿与本轮草稿，
 * 「按大小取」会稳定选错（旧稿往往更大更完整），错误表现为「评审看到的是一份过期交付物」——
 * 不报错、不告警。这里把判据逐条钉死：mtime 优先、目录跳过、无 {@code .md} 才按体积兜底。</p>
 */
@DisplayName("DeliverableReader")
class DeliverableReaderTest {

    private final SandboxExecutionService sandboxExecutionService = mock(SandboxExecutionService.class);
    private final DeliverableReader reader = new DeliverableReader(sandboxExecutionService);

    @Test
    @DisplayName("pick：最新修改的 .md 优先（即便旧稿更大）")
    void pickShouldPreferLatestMarkdown() {
        OffsetDateTime base = OffsetDateTime.parse("2026-11-13T10:00:00Z");
        WorkspaceEntry oldDraft = new WorkspaceEntry("/workspace/old.md", 9_000L, base, "file");
        WorkspaceEntry newDraft = new WorkspaceEntry("/workspace/out/new.md", 1_200L,
                base.plusMinutes(30), "file");
        WorkspaceEntry logTxt = new WorkspaceEntry("/workspace/run.log", 50_000L,
                base.plusMinutes(40), "file");

        assertThat(DeliverableReader.pick(List.of(oldDraft, newDraft, logTxt))).isEqualTo(newDraft);
    }

    @Test
    @DisplayName("pick：没有 .md ⇒ 最大的非空文件（>200 字节），目录与碎片跳过")
    void pickShouldFallBackToLargestFile() {
        WorkspaceEntry dir = new WorkspaceEntry("/workspace/out", 0L, null, "directory");
        WorkspaceEntry fragment = new WorkspaceEntry("/workspace/tiny.txt", 12L, null, "file");
        WorkspaceEntry deliverable = new WorkspaceEntry("/workspace/report.html", 8_192L, null, "file");
        WorkspaceEntry smaller = new WorkspaceEntry("/workspace/body.txt", 900L, null, "file");

        assertThat(DeliverableReader.pick(List.of(dir, fragment, smaller, deliverable)))
                .isEqualTo(deliverable);
    }

    @Test
    @DisplayName("pick：克隆仓库子树里的 .md 不参与挑选（GT-2，防 README 被误当交付物）")
    void pickShouldIgnoreRepoSubtree() {
        OffsetDateTime base = OffsetDateTime.parse("2026-11-27T10:00:00Z");
        // 仓库自带的 README 比本轮草稿更新 —— 不排除的话它会被选中
        WorkspaceEntry repoReadme = new WorkspaceEntry("/workspace/repo/README.md", 4_000L,
                base.plusHours(2), "file");
        WorkspaceEntry repoNested = new WorkspaceEntry("/workspace/repo/docs/guide.md", 9_000L,
                base.plusHours(3), "file");
        WorkspaceEntry draft = new WorkspaceEntry("/workspace/draft.md", 800L, base, "file");

        assertThat(DeliverableReader.pick(List.of(repoReadme, repoNested, draft))).isEqualTo(draft);
    }

    @Test
    @DisplayName("pick：只有 repo 子树有 .md ⇒ 不选它，退回体积兜底的同级文件")
    void repoSubtreeOnlyShouldFallThroughToLargest() {
        WorkspaceEntry repoReadme = new WorkspaceEntry("/workspace/repo/README.md", 4_000L, null, "file");
        WorkspaceEntry sibling = new WorkspaceEntry("/workspace/report.html", 900L, null, "file");

        assertThat(DeliverableReader.pick(List.of(repoReadme, sibling))).isEqualTo(sibling);
        assertThat(DeliverableReader.pick(List.of(repoReadme))).isNull();
    }

    @Test
    @DisplayName("pick：名字里含 repo 但不在工作区根下的同名目录，仍参与挑选（不能按子串排除）")
    void repoLikeNamesOutsideRootStayEligible() {
        OffsetDateTime base = OffsetDateTime.parse("2026-11-27T10:00:00Z");
        WorkspaceEntry myRepo = new WorkspaceEntry("/workspace/my-repo/notes.md", 700L, base, "file");
        WorkspaceEntry innerRepo = new WorkspaceEntry("/workspace/out/repo/notes.md", 700L,
                base.plusMinutes(1), "file");

        assertThat(DeliverableReader.pick(List.of(myRepo))).isEqualTo(myRepo);
        assertThat(DeliverableReader.pick(List.of(innerRepo))).isEqualTo(innerRepo);
    }

    @Test
    @DisplayName("pick：执行方独立 clone 子树（GT-8 丙形态 exec/s*/repo）里的 .md 也不参与挑选")
    void pickShouldIgnoreExecutorCloneSubtree() {
        OffsetDateTime base = OffsetDateTime.parse("2026-11-27T10:00:00Z");
        // 执行方 clone 是刚建出来的，mtime 必然比草稿新 —— 不排除的话它稳定胜出
        WorkspaceEntry execReadme = new WorkspaceEntry("/workspace/exec/s501/repo/README.md", 5_000L,
                base.plusHours(4), "file");
        WorkspaceEntry execNested = new WorkspaceEntry("/workspace/exec/s501/repo/docs/x.md", 7_000L,
                base.plusHours(5), "file");
        WorkspaceEntry draft = new WorkspaceEntry("/workspace/draft.md", 700L, base, "file");

        assertThat(DeliverableReader.pick(List.of(execReadme, execNested, draft))).isEqualTo(draft);
        // 只有 exec 子树有 .md ⇒ 不选它（退回体积兜底也拿不到就把 null 交出去）
        assertThat(DeliverableReader.pick(List.of(execReadme, execNested))).isNull();
    }

    @Test
    @DisplayName("pick：名字像 exec 但不在工作区根下的目录仍参与挑选（与 repo 同一口径，不能按子串排）")
    void execLikeNamesOutsideRootStayEligible() {
        OffsetDateTime base = OffsetDateTime.parse("2026-11-27T10:00:00Z");
        WorkspaceEntry myExec = new WorkspaceEntry("/workspace/my-exec/notes.md", 700L, base, "file");
        WorkspaceEntry innerExec = new WorkspaceEntry("/workspace/out/exec/notes.md", 700L,
                base.plusMinutes(1), "file");

        assertThat(DeliverableReader.pick(List.of(myExec))).isEqualTo(myExec);
        assertThat(DeliverableReader.pick(List.of(innerExec))).isEqualTo(innerExec);
    }

    @Test
    @DisplayName("pick：空列表 / null / 全是目录与碎片 ⇒ null（保守，不乱猜）")
    void pickShouldReturnNullWithoutCandidates() {
        assertThat(DeliverableReader.pick(null)).isNull();
        assertThat(DeliverableReader.pick(List.of())).isNull();
        assertThat(DeliverableReader.pick(List.of(
                new WorkspaceEntry("/workspace/out", 0L, null, "dir"),
                new WorkspaceEntry("/workspace/tiny.txt", 10L, null, "file")))).isNull();
    }

    @Test
    @DisplayName("readLatestMarkdown：按选中路径回读正文（UTF-8，最多 60000 字节）")
    void shouldReadPickedFile() {
        WorkspaceEntry picked = new WorkspaceEntry("/workspace/out/draft.md", 64L,
                OffsetDateTime.parse("2026-11-13T10:00:00Z"), "file");
        when(sandboxExecutionService.listWorkspaceFiles(22L, SandboxRuntime.WORKSPACE_DIR))
                .thenReturn(List.of(picked));
        when(sandboxExecutionService.readArtifact(22L, "/workspace/out/draft.md", 60_000))
                .thenReturn(new SandboxArtifact("/workspace/out/draft.md",
                        "# 正文".getBytes(StandardCharsets.UTF_8), "text/markdown", "sha256:x", false));

        assertThat(reader.readLatestMarkdown(22L)).isEqualTo("# 正文");
        verify(sandboxExecutionService).readArtifact(eq(22L), eq("/workspace/out/draft.md"), anyInt());
    }

    @Test
    @DisplayName("readLatestMarkdown：null 句柄 / 无候选 / 回读失败 / 空白正文 ⇒ null 且不抛异常")
    void shouldDegradeToNull() {
        assertThat(reader.readLatestMarkdown(null)).isNull();
        verifyNoInteractions(sandboxExecutionService);

        when(sandboxExecutionService.listWorkspaceFiles(23L, SandboxRuntime.WORKSPACE_DIR))
                .thenReturn(List.of());
        assertThat(reader.readLatestMarkdown(23L)).isNull();

        when(sandboxExecutionService.listWorkspaceFiles(24L, SandboxRuntime.WORKSPACE_DIR))
                .thenThrow(new IllegalStateException("sandbox gone"));
        assertThat(reader.readLatestMarkdown(24L)).isNull();

        WorkspaceEntry picked = new WorkspaceEntry("/workspace/draft.md", 64L, null, "file");
        when(sandboxExecutionService.listWorkspaceFiles(25L, SandboxRuntime.WORKSPACE_DIR))
                .thenReturn(List.of(picked));
        when(sandboxExecutionService.readArtifact(eq(25L), anyString(), anyInt())).thenReturn(null);
        assertThat(reader.readLatestMarkdown(25L)).isNull();

        when(sandboxExecutionService.readArtifact(eq(25L), anyString(), anyInt()))
                .thenReturn(new SandboxArtifact("/workspace/draft.md",
                        "   ".getBytes(StandardCharsets.UTF_8), "text/markdown", "sha256:y", false));
        assertThat(reader.readLatestMarkdown(25L)).isNull();
    }
}
