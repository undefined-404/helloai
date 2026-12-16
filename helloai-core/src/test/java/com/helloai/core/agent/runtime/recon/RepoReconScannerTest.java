package com.helloai.core.agent.runtime.recon;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.agent.runtime.git.RepoTreeReader;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("RepoReconScanner（RT-4）")
class RepoReconScannerTest {

    @TempDir
    Path tempDir;

    private final RepoReconScanner scanner = new RepoReconScanner(new RepoTreeReader(), new ObjectMapper());

    @Test
    @DisplayName("多模块夹具：表/列/索引、路由、实体/映射、测试命令与安全排除")
    void scansMultiModuleFixture() throws Exception {
        Path repo = copyFixture(tempDir.resolve("repo"));
        writeSecrets(repo);
        String head = initAndCommit(repo);

        EvidencePack pack = scanner.scan(repo, head);

        assertThat(pack.status()).isEqualTo("READY");
        assertThat(pack.modules()).extracting(EvidencePack.ModuleFact::name)
                .contains("trade-cloud", "trade-mall", "trade-ui");
        assertThat(pack.modules()).anySatisfy(m -> {
            if ("trade-mall".equals(m.name())) {
                assertThat(m.frameworks()).contains("Spring Boot", "Spring MVC", "MyBatis", "JUnit");
            }
        });
        assertThat(pack.modules()).anySatisfy(m -> {
            if ("trade-ui".equals(m.name())) {
                assertThat(m.frameworks()).contains("Vue", "Vite", "Element Plus");
            }
        });

        assertThat(pack.tables()).anySatisfy(t -> {
            if ("order_info".equals(t.name())) {
                assertThat(t.columns()).extracting(EvidencePack.ColumnFact::name)
                        .contains("id", "order_no", "status", "created_at");
                assertThat(t.primaryKey()).containsExactly("id");
                assertThat(t.indexes()).anySatisfy(i -> {
                    if ("idx_order_no".equals(i.name())) {
                        assertThat(i.columns()).containsExactly("order_no");
                        assertThat(i.unique()).isFalse();
                    }
                });
                assertThat(t.evidenceRef()).contains("db/migration/V1__order.sql:2");
            }
        });

        assertThat(pack.endpoints()).extracting(EvidencePack.EndpointFact::path)
                .contains("/api/orders/{id}", "/api/orders");
        assertThat(pack.endpoints()).anySatisfy(e -> {
            if ("/api/orders/{id}".equals(e.path())) {
                assertThat(e.method()).isEqualTo("GET");
                assertThat(e.handler()).contains("OrderController#get");
            }
        });
        assertThat(pack.types()).anySatisfy(t -> {
            if ("OrderEntity".equals(t.name())) {
                assertThat(t.kind()).isEqualTo("ENTITY");
                assertThat(t.table()).isEqualTo("order_info");
            }
        });
        assertThat(pack.types()).anySatisfy(t -> {
            if ("OrderMapper".equals(t.name())) {
                assertThat(t.kind()).isEqualTo("MAPPER");
                assertThat(t.superType()).isEqualTo("BaseMapper<OrderEntity>");
            }
        });
        assertThat(pack.types()).anySatisfy(t -> {
            if ("OrderRequest".equals(t.name())) {
                assertThat(t.kind()).isEqualTo("DTO");
                assertThat(t.fields()).contains("orderNo", "status");
            }
        });

        assertThat(pack.tests()).extracting(EvidencePack.TestFact::command)
                .contains("mvn test", "mvn -pl trade-mall test",
                        "npm --prefix trade-ui test", "npm --prefix trade-ui run build");
        assertThat(pack.docs()).extracting(EvidencePack.DocFact::title)
                .contains("Trade Cloud", "Agent Rules", "Architecture Notes");
        assertThat(pack.configs()).anySatisfy(c -> {
            if ("spring.application.name".equals(c.key())) {
                assertThat(c.value()).isEqualTo("trade-mall");
            }
        });
        assertThat(pack.configs()).anySatisfy(c -> {
            if ("server.port".equals(c.key())) {
                assertThat(c.value()).isEqualTo("8080");
            }
        });

        String json = new ObjectMapper().writeValueAsString(pack);
        assertThat(json).doesNotContain("SUPER_SECRET");
        assertThat(json).doesNotContain(".env");
        assertThat(json).doesNotContain("server.key");
        assertThat(json).doesNotContain("credentials.json");
    }

    @Test
    @DisplayName("无 DDL / 无测试命令 → PARTIAL，并写缺失项")
    void marksPartialWhenEvidenceMissing() throws Exception {
        Path repo = tempDir.resolve("partial");
        Files.createDirectories(repo);
        Files.writeString(repo.resolve("README.md"), "# Tiny\n\n- 必须保持简单\n");
        String head = initAndCommit(repo);

        EvidencePack pack = scanner.scan(repo, head);

        assertThat(pack.status()).isEqualTo("PARTIAL");
        assertThat(pack.missing()).contains("未发现 DDL / migration 表结构")
                .contains("未发现可执行测试 / 构建命令")
                .contains("未发现 Maven / npm / Gradle 构建文件");
        assertThat(pack.tables()).isEmpty();
    }

    private Path copyFixture(Path target) throws Exception {
        URL resource = getClass().getClassLoader().getResource("planner-eval/repo-fixture");
        assertThat(resource).as("夹具仓库必须存在").isNotNull();
        Path source = Path.of(resource.toURI());
        try (Stream<Path> stream = Files.walk(source)) {
            for (Path path : stream.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        return target;
    }

    private static void writeSecrets(Path repo) throws Exception {
        Files.writeString(repo.resolve(".env"), "DB_PASSWORD=SUPER_SECRET_ENV\n");
        Files.createDirectories(repo.resolve("certs"));
        Files.writeString(repo.resolve("certs/server.key"), "SUPER_SECRET_KEY\n");
        Files.createDirectories(repo.resolve("credentials"));
        Files.writeString(repo.resolve("credentials/credentials.json"),
                "{\"token\":\"SUPER_SECRET_CREDENTIAL\"}\n");
    }

    private static String initAndCommit(Path repo) throws Exception {
        try (Git git = Git.init().setDirectory(repo.toFile()).setInitialBranch("master").call()) {
            git.add().addFilepattern(".").call();
            git.commit().setMessage("fixture").setAuthor("t", "t@local").call();
            return git.getRepository().resolve("HEAD").name();
        }
    }
}
