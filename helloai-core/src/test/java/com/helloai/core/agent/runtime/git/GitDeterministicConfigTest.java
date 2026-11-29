package com.helloai.core.agent.runtime.git;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GitDeterministicConfig} 单测（`GT-1`）：真建一个本地仓库再读回配置。
 *
 * <p><b>为什么必须真跑 JGit 而不 mock</b>：这里要证的是「写进 {@code .git/config} 并且
 * <b>重新打开仓库后读得出来</b>」——mock 掉 {@code Repository} 就只能证明「我调了 setBoolean」，
 * 证不了落盘。`GT-1` 的验收判据原文就是「clone 出的仓库 {@code core.autocrlf=false} /
 * {@code core.fileMode=false} 且 {@code git config --get} 可核」，可核两个字是重点。</p>
 *
 * <p><b>不依赖网络</b>：{@code Git.init()} 只建本地仓库，不 clone、不拉取，
 * 因此在无网 CI 上同样可跑（沙箱默认禁网，若这里需要联网就说明用例选错了手段）。</p>
 */
@DisplayName("GitDeterministicConfig（GT-1 确定性配置）")
class GitDeterministicConfigTest {

    @Test
    @DisplayName("两个开关写入 .git/config，重新打开仓库仍读得到（真落盘）")
    void shouldPersistDeterministicConfig(@TempDir Path tempDir) throws Exception {
        try (Git git = Git.init().setDirectory(tempDir.toFile()).call()) {
            GitDeterministicConfig.apply(git.getRepository());
        }

        // 重新打开：不复用上面那个 Repository 实例，否则读到的是同一份内存对象，证明不了落盘
        try (Git reopened = Git.open(tempDir.toFile())) {
            Repository repository = reopened.getRepository();
            // 第三个参数是「键不存在时的默认值」——刻意给 true，
            // 这样「压根没写进去」会表现为断言失败，而不是碰巧因为默认值 false 而假绿
            assertThat(repository.getConfig().getBoolean("core", null, "fileMode", true)).isFalse();
            assertThat(repository.getConfig().getBoolean("core", null, "autocrlf", true)).isFalse();
        }
    }

    @Test
    @DisplayName("重复调用幂等（clone 重试 / 多处调用结论不变）")
    void shouldBeIdempotent(@TempDir Path tempDir) throws Exception {
        try (Git git = Git.init().setDirectory(tempDir.toFile()).call()) {
            GitDeterministicConfig.apply(git.getRepository());
            GitDeterministicConfig.apply(git.getRepository());
        }

        try (Git reopened = Git.open(tempDir.toFile())) {
            String text = reopened.getRepository().getConfig().toText();
            // 幂等的判据是「结论不变」而非「只有一行」：JGit init 自己也可能写入 autocrlf，
            // 此时纠结行数是在测别人的行为
            assertThat(text).as("落盘 config 不得残留 autocrlf=true：%s", text)
                    .doesNotContain("autocrlf = true");
            assertThat(reopened.getRepository().getConfig()
                    .getBoolean("core", null, "autocrlf", true)).isFalse();
            assertThat(reopened.getRepository().getConfig()
                    .getBoolean("core", null, "fileMode", true)).isFalse();
        }
    }

    @Test
    @DisplayName("repository 为 null 时静默返回（不把已成功的 clone 变成异常）")
    void shouldTolerateNullRepository() throws IOException {
        GitDeterministicConfig.apply(null);
        // 无断言即通过：契约是「不抛异常」，抛了这条就红
    }

    @Test
    @DisplayName("工作区仓库目录名恒为 repo（挂 /workspace/repo，不是 /workspace）")
    void repoDirNameIsRepoNotWorkspaceRoot() {
        // 挂到 /workspace 会让 DeliverableReader 按 depth=2 挑最新 .md 时捞到 README.md，
        // 把仓库自带文档当成交付物（GT-2 已记的坑）——常量在这里钉住，改它必须是有意的
        assertThat(GitDeterministicConfig.REPO_DIR_NAME).isEqualTo("repo");
    }
}
