package com.helloai.core.agent.runtime.git;

import com.helloai.common.config.GitProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 仓库白名单判定单测（`GT-1`）。
 *
 * <p><b>为什么放在 core 模块测</b>：{@link GitProperties} 属 {@code helloai-common}，而该模块
 * 目前<b>没有测试目录与 test 依赖</b>（0 个测试文件）。为一个配置类给叶子模块引入整套测试基建
 * 不划算；core 已依赖 common 且有完整 junit 栈，放在这里等价且零额外成本。</p>
 *
 * <p><b>本类的核心不是「能匹配」，而是「不该匹配的匹配不上」</b>：白名单是安全边界，
 * 少判一个字符的后果是任意仓库都能被代 clone 且在日志里完全看不出来。
 * 故重点用例是 {@link Prefix#shouldNotCrossRepositoryBoundary} 与
 * {@link Normalize#shouldKeepPathCaseSensitive}。</p>
 */
@DisplayName("GitProperties 仓库白名单（GT-1）")
class GitPropertiesAllowlistTest {

    private static GitProperties properties(List<String> allowlist) {
        GitProperties properties = new GitProperties();
        properties.setAllowedRepositories(new ArrayList<>(allowlist));
        return properties;
    }

    @Nested
    @DisplayName("fail-close：没配就全拒")
    class FailClose {

        @Test
        @DisplayName("空白名单 ⇒ 任何地址都不放行（含看起来最正当的那个）")
        void emptyAllowlistDeniesEverything() {
            GitProperties properties = properties(List.of());

            assertThat(properties.isAllowed("https://gitee.com/undefined_404/helloai")).isFalse();
            assertThat(properties.isAllowed("")).isFalse();
            assertThat(properties.isAllowed(null)).isFalse();
        }

        @Test
        @DisplayName("白名单全是空条目 ⇒ 等同空表，不得因「有一条」就放行")
        void blankEntriesAreIgnored() {
            GitProperties properties = properties(List.of("", "   "));

            assertThat(properties.isAllowed("https://gitee.com/anything/repo")).isFalse();
        }

        @Test
        @DisplayName("allowedRepositories 为 null（YAML 显式 null）⇒ 不 NPE，判拒绝")
        void nullListDenies() {
            GitProperties properties = new GitProperties();
            properties.setAllowedRepositories(null);

            assertThat(properties.isAllowed("https://gitee.com/a/b")).isFalse();
        }
    }

    @Nested
    @DisplayName("精确匹配")
    class Exact {

        @Test
        @DisplayName("命中即放行；同 host 的其它仓库不放行")
        void matchesOnlyExactRepository() {
            GitProperties properties = properties(List.of("https://gitee.com/undefined_404/helloai"));

            assertThat(properties.isAllowed("https://gitee.com/undefined_404/helloai")).isTrue();
            assertThat(properties.isAllowed("https://gitee.com/undefined_404/other")).isFalse();
            assertThat(properties.isAllowed("https://gitee.com/someone/helloai")).isFalse();
        }

        @Test
        @DisplayName("末尾 .git / 末尾斜杠 / 首尾空白 视为同一仓库")
        void normalizesTrailingNoise() {
            GitProperties properties = properties(List.of("https://gitee.com/acme/app.git"));

            assertThat(properties.isAllowed("https://gitee.com/acme/app")).isTrue();
            assertThat(properties.isAllowed("  https://gitee.com/acme/app/  ")).isTrue();
            assertThat(properties.isAllowed("https://gitee.com/acme/app.git")).isTrue();
        }
    }

    @Nested
    @DisplayName("前缀匹配（条目以 / 结尾）")
    class Prefix {

        @Test
        @DisplayName("同组织下任意仓库放行")
        void allowsAnyRepoUnderOrg() {
            GitProperties properties = properties(List.of("https://gitee.com/acme/"));

            assertThat(properties.isAllowed("https://gitee.com/acme/one")).isTrue();
            assertThat(properties.isAllowed("https://gitee.com/acme/two.git")).isTrue();
            // 前缀条目本身（不带仓库名）也算命中：它就是「那个组织」
            assertThat(properties.isAllowed("https://gitee.com/acme")).isTrue();
        }

        @Test
        @DisplayName("★不得跨过仓库名边界：acme/ 不能放行 acmex/（漏一个 / 就是任意仓库）")
        void shouldNotCrossRepositoryBoundary() {
            GitProperties properties = properties(List.of("https://gitee.com/acme/"));

            // 这条是本类最重要的断言：把 startsWith(normalized + "/") 写成 startsWith(normalized)
            // 时，下面两个断言会转红——而那种写法在正向用例上全绿
            assertThat(properties.isAllowed("https://gitee.com/acmex/repo")).isFalse();
            assertThat(properties.isAllowed("https://gitee.com/acme-evil/repo")).isFalse();
        }

        @Test
        @DisplayName("前缀条目不外溢到别的 host")
        void prefixDoesNotLeakToOtherHost() {
            GitProperties properties = properties(List.of("https://gitee.com/acme/"));

            assertThat(properties.isAllowed("https://github.com/acme/repo")).isFalse();
            assertThat(properties.isAllowed("https://evil.example.com/https://gitee.com/acme/repo")).isFalse();
        }
    }

    @Nested
    @DisplayName("规范化口径")
    class Normalize {

        @Test
        @DisplayName("host 大小写不敏感，path 大小写敏感（不替服务端下结论）")
        void shouldKeepPathCaseSensitive() {
            GitProperties properties = properties(List.of("https://gitee.com/acme/app"));

            assertThat(properties.isAllowed("HTTPS://Gitee.COM/acme/app")).isTrue();
            // path 大小写由服务端决定：Gitee 不敏感，但别的托管可能敏感 ⇒ 平台不擅自放宽
            assertThat(properties.isAllowed("https://gitee.com/ACME/app")).isFalse();
        }

        @Test
        @DisplayName("无 scheme 的串按原样比对（不猜它的协议）")
        void keepsSchemeLessStringAsIs() {
            GitProperties properties = properties(List.of("git@gitee.com:acme/app.git"));

            assertThat(properties.isAllowed("git@gitee.com:acme/app")).isTrue();
            assertThat(properties.isAllowed("git@gitee.com:acme/other")).isFalse();
        }
    }

    @Nested
    @DisplayName("enabled 与白名单是两个判断")
    class EnabledVsAllowlist {

        @Test
        @DisplayName("isAllowed 只回答「在不在白名单」，不掺功能开关")
        void allowlistIgnoresEnabledFlag() {
            GitProperties properties = properties(List.of("https://gitee.com/acme/app"));

            // 默认 enabled=false，但 isAllowed 仍应返回 true ——
            // 否则调用方无法区分「功能没开」和「仓库不在白名单」，两种拒绝的排障动作完全不同
            assertThat(properties.isEnabled()).isFalse();
            assertThat(properties.isAllowed("https://gitee.com/acme/app")).isTrue();
        }
    }
}
