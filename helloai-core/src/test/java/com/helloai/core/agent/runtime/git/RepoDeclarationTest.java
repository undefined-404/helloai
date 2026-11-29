package com.helloai.core.agent.runtime.git;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RepoDeclaration} 单测（`GT-2` 输入契约 / `GT-11` 派发载荷四字段）。
 *
 * <p><b>这个类只有一件事值得钉：缺项要说得出缺哪几个。</b>{@code GT-5} 的阻塞原因直接取自
 * {@link RepoDeclaration#missingFields()}；若这里把「没声明」与「声明了空串」混为一谈，
 * 或者缺省补一个默认值（比如 {@code startFrom} 默认 {@code continue}），阻塞原因就会变成
 * 「看着齐全、其实用了猜的值」——那比不校验更糟。</p>
 */
@DisplayName("RepoDeclaration（GT-11 派发载荷契约）")
class RepoDeclarationTest {

    @Test
    @DisplayName("四项齐全 ⇒ complete() true 且 missingFields 为空")
    void completeDeclarationParsesAllFields() {
        Map<String, Object> context = new HashMap<>();
        context.put("repoUrl", "https://gitee.com/acme/helloai");
        context.put("baseSha", "abc1234");
        context.put("branchName", "helloai/t7-s101-a1");
        context.put("startFrom", "continue");

        RepoDeclaration decl = RepoDeclaration.fromContext(context);

        assertThat(decl.repoUrl()).isEqualTo("https://gitee.com/acme/helloai");
        assertThat(decl.baseSha()).isEqualTo("abc1234");
        assertThat(decl.branchName()).isEqualTo("helloai/t7-s101-a1");
        assertThat(decl.startFrom()).isEqualTo("continue");
        assertThat(decl.complete()).isTrue();
        assertThat(decl.missingFields()).isEmpty();
    }

    @Test
    @DisplayName("context 为空 / null ⇒ 四项全缺（不补默认值）")
    void emptyContextYieldsAllMissing() {
        assertThat(RepoDeclaration.fromContext(null).missingFields())
                .containsExactly("repoUrl", "baseSha", "branchName", "startFrom");
        assertThat(RepoDeclaration.fromContext(Map.of()).complete()).isFalse();
        assertThat(RepoDeclaration.empty().hasRepoUrl()).isFalse();
    }

    @Test
    @DisplayName("★缺项指名到具体字段（GT-5 阻塞原因的唯一来源）")
    void missingFieldsNamesEachAbsentKey() {
        Map<String, Object> context = new HashMap<>();
        context.put("repoUrl", "https://gitee.com/acme/helloai");

        RepoDeclaration decl = RepoDeclaration.fromContext(context);

        assertThat(decl.complete()).isFalse();
        assertThat(decl.missingFields()).containsExactly("baseSha", "branchName", "startFrom");
        assertThat(decl.hasRepoUrl()).isTrue();
    }

    @Test
    @DisplayName("空白串视为未声明（不把它当成合法值放过）")
    void blankValuesCountAsMissing() {
        Map<String, Object> context = new HashMap<>();
        context.put("repoUrl", "   ");
        context.put("baseSha", "");
        context.put("branchName", "\t");
        context.put("startFrom", " ");

        RepoDeclaration decl = RepoDeclaration.fromContext(context);

        assertThat(decl.missingFields())
                .containsExactly("repoUrl", "baseSha", "branchName", "startFrom");
    }

    @Test
    @DisplayName("非标量值（对象 / 数组）⇒ 视为未声明，不做字符串化")
    void nonScalarValuesCountAsMissing() {
        Map<String, Object> context = new HashMap<>();
        context.put("repoUrl", Map.of("nested", "x"));
        context.put("baseSha", List.of("a", "b"));

        RepoDeclaration decl = RepoDeclaration.fromContext(context);

        // 刻意不把 Map.toString() 当地址：那会得到一个永远命中不了白名单的「地址」，
        // 而错误会出现在 clone 阶段（离真正的原因很远）
        assertThat(decl.missingFields()).contains("repoUrl", "baseSha");
        assertThat(decl.hasRepoUrl()).isFalse();
    }

    @Test
    @DisplayName("值两端空白被裁剪（避免「多了个空格就不在白名单」）")
    void valuesAreTrimmed() {
        Map<String, Object> context = new HashMap<>();
        context.put("repoUrl", "  https://gitee.com/acme/helloai  ");

        assertThat(RepoDeclaration.fromContext(context).repoUrl())
                .isEqualTo("https://gitee.com/acme/helloai");
    }
}
