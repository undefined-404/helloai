package com.helloai.core.agent.runtime.workspace;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("RepoUrlNormalizer（GT-14 project 去重键）")
class RepoUrlNormalizerTest {

    @Test
    @DisplayName("https 写法：host 小写 / 去 .git / 去尾斜杠 / 去 userinfo")
    void normalizesHttpsForms() {
        assertThat(RepoUrlNormalizer.normalize("https://GitHub.com/Org/Repo.git"))
                .isEqualTo("https://github.com/Org/Repo");
        assertThat(RepoUrlNormalizer.normalize("https://github.com/org/repo/"))
                .isEqualTo("https://github.com/org/repo");
        assertThat(RepoUrlNormalizer.normalize("https://user:pwd@github.com/org/repo.git"))
                .isEqualTo("https://github.com/org/repo");
        assertThat(RepoUrlNormalizer.normalize("  https://github.com/org/repo  "))
                .isEqualTo("https://github.com/org/repo");
    }

    @Test
    @DisplayName("scp / ssh 写法统一转 https 形态")
    void normalizesSshForms() {
        assertThat(RepoUrlNormalizer.normalize("git@github.com:org/repo.git"))
                .isEqualTo("https://github.com/org/repo");
        assertThat(RepoUrlNormalizer.normalize("ssh://git@github.com/org/repo.git"))
                .isEqualTo("https://github.com/org/repo");
    }

    @Test
    @DisplayName("非默认端口保留；443 视为默认")
    void keepsNonDefaultPort() {
        assertThat(RepoUrlNormalizer.normalize("https://git.example.com:8443/o/r.git"))
                .isEqualTo("https://git.example.com:8443/o/r");
        assertThat(RepoUrlNormalizer.normalize("https://git.example.com:443/o/r.git"))
                .isEqualTo("https://git.example.com/o/r");
    }

    @Test
    @DisplayName("非法 / 空白 / 无路径 ⇒ null（调用方 fail-close）")
    void rejectsInvalid() {
        assertThat(RepoUrlNormalizer.normalize(null)).isNull();
        assertThat(RepoUrlNormalizer.normalize("   ")).isNull();
        assertThat(RepoUrlNormalizer.normalize("not a url")).isNull();
        assertThat(RepoUrlNormalizer.normalize("https://github.com")).isNull();
        assertThat(RepoUrlNormalizer.normalize("https://github.com/   ")).isNull();
    }
}
