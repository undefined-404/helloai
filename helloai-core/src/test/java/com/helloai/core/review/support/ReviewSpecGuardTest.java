package com.helloai.core.review.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 规范命中路径守卫单测（`GT-6②` 第三问）。
 *
 * <p>规则是纯函数：路径进、违规出。这里只钉「该拦的拦、不该拦的不误伤」，
 * 仓库定位与降级分支由服务层/真机覆盖。</p>
 */
@DisplayName("规范命中路径守卫（GT-6②）")
class ReviewSpecGuardTest {

    @Test
    @DisplayName("敏感文件命中：.env / 私钥 / 证书 / 凭据")
    void blocksSecretFiles() {
        assertThat(ReviewSpecGuard.violations(List.of(
                ".env",
                "deploy/.env.production",
                "id_rsa",
                "keys/server.pem",
                "secrets/app.key",
                "certs/client.p12",
                "credentials.json"))).hasSize(7);
    }

    @Test
    @DisplayName("模板文件放行：.env.example / .sample / .template")
    void allowsSecretTemplates() {
        assertThat(ReviewSpecGuard.violations(List.of(
                ".env.example",
                "deploy/.env.sample",
                ".env.template"))).isEmpty();
    }

    @Test
    @DisplayName("构建产物命中：node_modules / target / .gradle / class / jar")
    void blocksArtifacts() {
        assertThat(ReviewSpecGuard.violations(List.of(
                "node_modules/react/index.js",
                "helloai-core/target/classes/A.class",
                ".gradle/cache/x.bin",
                "lib/dependency.jar",
                "web/app.war"))).hasSize(5);
    }

    @Test
    @DisplayName("普通源码 / 文档 / 构建脚本放行（不得误伤）")
    void allowsNormalFiles() {
        assertThat(ReviewSpecGuard.violations(List.of(
                "src/main/java/com/acme/A.java",
                "README.md",
                "docs/guide.md",
                "pom.xml",
                ".gitignore",
                "scripts/build.sh"))).isEmpty();
    }

    @Test
    @DisplayName("去重且最多回报 10 条（防事件 payload 膨胀）")
    void deduplicatesAndCaps() {
        List<String> paths = new ArrayList<>();
        paths.add(".env");
        paths.add(".env");
        for (int i = 0; i < 12; i++) {
            paths.add("id_rsa_" + i);
        }

        List<String> hits = ReviewSpecGuard.violations(paths);

        assertThat(hits).hasSize(10);
        assertThat(hits).doesNotHaveDuplicates();
        assertThat(hits.get(0)).isEqualTo(".env");
    }

    @Test
    @DisplayName("空 / null 输入 ⇒ 空结果")
    void nullSafe() {
        assertThat(ReviewSpecGuard.violations(null)).isEmpty();
        assertThat(ReviewSpecGuard.violations(List.of())).isEmpty();
    }
}