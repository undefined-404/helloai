package com.helloai.core.agent.runtime.recon;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.agent.runtime.git.RepoTreeReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 仓库证据包确定性扫描（`RT-4` / Recon v1）的编排入口。
 *
 * <p>读取 base commit 文件树并分派给构建、SQL、Java、文档 / 配置解析器；不碰工作树、
 * 不调用 LLM、不做向量检索。无法确认的内容写入 `missing` 并输出 `PARTIAL`。</p>
 */
@Slf4j
@Component
public class RepoReconScanner {

    private static final int MAX_MODULES = 40;
    private static final int MAX_TESTS = 20;
    private static final int MAX_DOCS = 20;
    private static final int MAX_CONFIGS = 40;
    private static final Pattern HEADING = Pattern.compile("^#\\s+(.+)$");

    /** application*.yml 只允许这些无密钥键进入证据包。 */
    private static final Set<String> SAFE_CONFIG_KEYS = Set.of(
            "spring.application.name",
            "server.port",
            "spring.profiles.active",
            "spring.main.web-application-type",
            "management.server.port",
            "spring.datasource.driver-class-name",
            "spring.jpa.open-in-view");

    private final RepoTreeReader treeReader;
    private final ObjectMapper objectMapper;
    private final RepoReconSqlParser sqlParser = new RepoReconSqlParser();
    private final RepoReconJavaParser javaParser = new RepoReconJavaParser();

    public RepoReconScanner(RepoTreeReader treeReader, ObjectMapper objectMapper) {
        this.treeReader = treeReader;
        this.objectMapper = objectMapper;
    }

    public EvidencePack scan(Path repoDir, String baseSha) {
        RepoTreeReader.TreeSnapshot snapshot = treeReader.scan(repoDir, baseSha);
        RepoReconContext ctx = new RepoReconContext(repoDir, baseSha, snapshot, treeReader);
        List<String> missing = new ArrayList<>();
        List<EvidencePack.ModuleFact> modules = modules(ctx, missing);
        List<EvidencePack.TableFact> tables = sqlParser.tables(ctx);
        List<EvidencePack.EndpointFact> endpoints = javaParser.endpoints(ctx);
        List<EvidencePack.TypeFact> types = javaParser.types(ctx);
        List<EvidencePack.TestFact> tests = tests(ctx, modules);
        List<EvidencePack.DocFact> docs = docs(ctx);
        List<EvidencePack.ConfigFact> configs = configs(ctx);

        if (modules.isEmpty()) {
            missing.add("未发现 Maven / npm / Gradle 构建文件");
        }
        if (tables.isEmpty()) {
            missing.add("未发现 DDL / migration 表结构");
        }
        if (endpoints.isEmpty()) {
            missing.add("未发现 Controller / 路由");
        }
        if (types.isEmpty()) {
            missing.add("未发现 Entity / Mapper / DTO 线索");
        }
        if (tests.isEmpty()) {
            missing.add("未发现可执行测试 / 构建命令");
        }
        if (docs.isEmpty()) {
            missing.add("未发现 README / AGENTS / 架构文档");
        }
        if (snapshot.truncated()) {
            missing.add("文件树超过上限，可能存在未覆盖文件");
        }
        String status = missing.isEmpty() ? "READY" : "PARTIAL";
        return new EvidencePack(baseSha, status, List.copyOf(missing),
                modules, tables, endpoints, types, tests, docs, configs, snapshot.directories());
    }

    // ── 模块 / 构建文件 ─────────────────────────────────────────────

    private List<EvidencePack.ModuleFact> modules(RepoReconContext ctx, List<String> missing) {
        List<EvidencePack.ModuleFact> modules = new ArrayList<>();
        for (RepoTreeReader.TreeFile file : ctx.snapshot().files()) {
            if (modules.size() >= MAX_MODULES) {
                break;
            }
            if (file.binary()) {
                continue;
            }
            String path = file.path();
            String name = RepoReconContext.baseName(path);
            if ("pom.xml".equals(name)) {
                String text = ctx.read(path);
                if (text == null) {
                    continue;
                }
                PomInfo pom = parsePom(text);
                if (pom == null) {
                    missing.add("pom.xml 解析失败: " + path);
                    continue;
                }
                String modulePath = RepoReconContext.dirOf(path);
                String moduleName = pom.artifactId() == null || pom.artifactId().isBlank()
                        ? (modulePath.isBlank() ? "root" : modulePath) : pom.artifactId();
                modules.add(new EvidencePack.ModuleFact(moduleName, modulePath, path, "Java",
                        frameworks(pom.dependencies()), RepoReconContext.limit(pom.dependencies(), 20),
                        ctx.ref(path, 1)));
            } else if ("package.json".equals(name)) {
                JsonNode json = ctx.readJson(path, objectMapper);
                if (json == null) {
                    missing.add("package.json 解析失败: " + path);
                    continue;
                }
                List<String> deps = new ArrayList<>(RepoReconContext.keys(json.path("dependencies")));
                deps.addAll(RepoReconContext.keys(json.path("devDependencies")));
                String modulePath = RepoReconContext.dirOf(path);
                String moduleName = json.path("name").asText(modulePath.isBlank() ? "frontend" : modulePath);
                modules.add(new EvidencePack.ModuleFact(moduleName, modulePath, path, "JavaScript",
                        frameworks(deps), RepoReconContext.limit(deps, 20), ctx.ref(path, 1)));
            } else if ("build.gradle".equals(name) || "build.gradle.kts".equals(name)) {
                String modulePath = RepoReconContext.dirOf(path);
                modules.add(new EvidencePack.ModuleFact(
                        modulePath.isBlank() ? "root" : modulePath, modulePath, path,
                        name.endsWith(".kts") ? "Kotlin" : "Java/JVM", List.of(), List.of(),
                        ctx.ref(path, 1)));
            }
        }
        return List.copyOf(modules);
    }

    private PomInfo parsePom(String xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document document = builder.parse(new InputSource(new StringReader(xml)));
            Element root = document.getDocumentElement();
            String artifactId = directChildText(root, "artifactId");
            List<String> dependencies = new ArrayList<>();
            NodeList nodes = root.getElementsByTagName("dependency");
            for (int i = 0; i < nodes.getLength(); i++) {
                Node node = nodes.item(i);
                if (node instanceof Element dependency) {
                    String name = directChildText(dependency, "artifactId");
                    if (name != null && !name.isBlank()) {
                        dependencies.add(name.trim());
                    }
                }
            }
            return new PomInfo(artifactId, List.copyOf(dependencies));
        } catch (Exception e) {
            log.warn("pom.xml 解析失败: {}", e.getMessage());
            return null;
        }
    }

    private static String directChildText(Element parent, String tag) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == Node.ELEMENT_NODE && tag.equals(node.getNodeName())) {
                return node.getTextContent();
            }
        }
        return null;
    }

    private static List<String> frameworks(List<String> dependencies) {
        String all = String.join(" ", dependencies).toLowerCase(Locale.ROOT);
        List<String> frameworks = new ArrayList<>();
        if (all.contains("spring-boot")) {
            frameworks.add("Spring Boot");
        }
        if (all.contains("spring-web") || all.contains("spring-boot-starter-web")) {
            frameworks.add("Spring MVC");
        }
        if (all.contains("mybatis")) {
            frameworks.add("MyBatis");
        }
        if (all.contains("junit")) {
            frameworks.add("JUnit");
        }
        if (all.contains("spring-kafka") || all.contains("kafka-clients")) {
            frameworks.add("Kafka");
        }
        if (all.contains("redis")) {
            frameworks.add("Redis");
        }
        if (all.contains("vue")) {
            frameworks.add("Vue");
        }
        if (all.contains("react")) {
            frameworks.add("React");
        }
        if (all.contains("vite")) {
            frameworks.add("Vite");
        }
        if (all.contains("element-plus")) {
            frameworks.add("Element Plus");
        }
        return List.copyOf(frameworks);
    }

    // ── 测试 / 构建命令 ─────────────────────────────────────────────

    private List<EvidencePack.TestFact> tests(RepoReconContext ctx,
                                              List<EvidencePack.ModuleFact> modules) {
        List<EvidencePack.TestFact> tests = new ArrayList<>();
        for (EvidencePack.ModuleFact module : modules) {
            if (tests.size() >= MAX_TESTS) {
                break;
            }
            String buildFile = module.buildFile();
            if (buildFile.endsWith("pom.xml") && hasTestFiles(ctx, module.path())) {
                String command = module.path().isBlank() ? "mvn test" : "mvn -pl " + module.path() + " test";
                tests.add(new EvidencePack.TestFact(module.name(), command, module.evidenceRef()));
            } else if (buildFile.endsWith("package.json")) {
                JsonNode json = ctx.readJson(buildFile, objectMapper);
                if (json == null) {
                    continue;
                }
                String packageText = ctx.read(buildFile);
                String prefix = module.path().isBlank() ? "" : "npm --prefix " + module.path() + " ";
                JsonNode scripts = json.path("scripts");
                if (scripts.has("test")) {
                    tests.add(new EvidencePack.TestFact(module.name(), prefix + "test",
                            ctx.ref(buildFile, RepoReconContext.lineOf(packageText, "\"test\""))));
                }
                if (scripts.has("build")) {
                    tests.add(new EvidencePack.TestFact(module.name(), prefix + "run build",
                            ctx.ref(buildFile, RepoReconContext.lineOf(packageText, "\"build\""))));
                }
            } else if ((buildFile.endsWith("build.gradle") || buildFile.endsWith("build.gradle.kts"))
                    && hasTestFiles(ctx, module.path())) {
                String command = hasFile(ctx, "gradlew") ? "./gradlew test" : "gradle test";
                tests.add(new EvidencePack.TestFact(module.name(), command, module.evidenceRef()));
            }
        }
        return List.copyOf(tests);
    }

    private static boolean hasTestFiles(RepoReconContext ctx, String modulePath) {
        String prefix = modulePath == null || modulePath.isBlank() ? "" : modulePath + "/";
        return ctx.snapshot().files().stream().anyMatch(f -> {
            String path = f.path();
            if (!prefix.isEmpty() && !path.startsWith(prefix)) {
                return false;
            }
            return path.contains("/src/test/") || path.endsWith("Test.java") || path.endsWith("Tests.java");
        });
    }

    private static boolean hasFile(RepoReconContext ctx, String fileName) {
        return ctx.snapshot().files().stream().anyMatch(f -> f.path().equals(fileName));
    }

    // ── README / AGENTS 文档 ────────────────────────────────────────

    private List<EvidencePack.DocFact> docs(RepoReconContext ctx) {
        List<EvidencePack.DocFact> docs = new ArrayList<>();
        for (RepoTreeReader.TreeFile file : ctx.snapshot().files()) {
            if (docs.size() >= MAX_DOCS || file.binary() || !isDocCandidate(file.path())) {
                continue;
            }
            String text = ctx.read(file.path());
            if (text == null) {
                continue;
            }
            String title = RepoReconContext.baseName(file.path());
            int titleLine = 1;
            for (String line : text.split("\\R")) {
                Matcher matcher = HEADING.matcher(line);
                if (matcher.find()) {
                    title = matcher.group(1).trim();
                    break;
                }
                titleLine++;
            }
            List<String> rules = new ArrayList<>();
            for (String line : text.split("\\R")) {
                String trimmed = line.trim();
                if (!(trimmed.startsWith("- ") || trimmed.startsWith("* "))) {
                    continue;
                }
                String lower = trimmed.toLowerCase(Locale.ROOT);
                if (trimmed.contains("必须") || trimmed.contains("禁止") || trimmed.contains("规则")
                        || trimmed.contains("约束") || trimmed.contains("不得")
                        || lower.contains("must") || lower.contains("never")
                        || lower.contains("do not") || lower.contains("convention")) {
                    rules.add(trimmed);
                    if (rules.size() >= 5) {
                        break;
                    }
                }
            }
            docs.add(new EvidencePack.DocFact(file.path(), title, List.copyOf(rules),
                    ctx.ref(file.path(), Math.min(titleLine, RepoReconContext.lineCount(text)))));
        }
        return List.copyOf(docs);
    }

    private static boolean isDocCandidate(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        String name = RepoReconContext.baseName(lower);
        if (!(name.endsWith(".md") || name.endsWith(".markdown"))) {
            return false;
        }
        return name.equals("readme.md") || name.equals("readme")
                || name.equals("agents.md") || name.equals("claude.md")
                || name.equals("architecture.md") || name.equals("contributing.md")
                || lower.startsWith("docs/") || lower.startsWith("doc/");
    }

    // ── application*.yml 白名单键 ───────────────────────────────────

    private List<EvidencePack.ConfigFact> configs(RepoReconContext ctx) {
        List<EvidencePack.ConfigFact> configs = new ArrayList<>();
        for (RepoTreeReader.TreeFile file : ctx.snapshot().files()) {
            if (configs.size() >= MAX_CONFIGS || file.binary() || !isApplicationConfig(file.path())) {
                continue;
            }
            String text = ctx.read(file.path());
            if (text == null) {
                continue;
            }
            Map<String, Object> safe = new LinkedHashMap<>();
            try {
                LoaderOptions options = new LoaderOptions();
                options.setAllowDuplicateKeys(false);
                options.setMaxAliasesForCollections(50);
                Object loaded = new Yaml(new SafeConstructor(options)).load(text);
                if (loaded instanceof Map<?, ?> map) {
                    flattenConfig(map, "", safe);
                }
            } catch (RuntimeException e) {
                log.warn("application 配置解析失败（忽略）: path={}, err={}", file.path(), e.getMessage());
                continue;
            }
            for (Map.Entry<String, Object> entry : safe.entrySet()) {
                String key = entry.getKey();
                String value = String.valueOf(entry.getValue());
                if (!SAFE_CONFIG_KEYS.contains(key) || value.isBlank()
                        || value.toLowerCase(Locale.ROOT).matches(".*(password|secret|token).*")) {
                    continue;
                }
                int line = RepoReconContext.lineOf(text, lastSegment(key));
                configs.add(new EvidencePack.ConfigFact(file.path(), key, value,
                        ctx.ref(file.path(), Math.max(1, line))));
                if (configs.size() >= MAX_CONFIGS) {
                    break;
                }
            }
        }
        return List.copyOf(configs);
    }

    private static void flattenConfig(Map<?, ?> map, String prefix, Map<String, Object> out) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                continue;
            }
            String fullKey = prefix.isBlank() ? key : prefix + "." + key;
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> nested) {
                flattenConfig(nested, fullKey, out);
            } else if (value != null) {
                out.put(fullKey, value);
            }
        }
    }

    private static boolean isApplicationConfig(String path) {
        String name = RepoReconContext.baseName(path).toLowerCase(Locale.ROOT);
        return name.startsWith("application") && (name.endsWith(".yml") || name.endsWith(".yaml"));
    }

    private static String lastSegment(String key) {
        int dot = key.lastIndexOf('.');
        return dot < 0 ? key : key.substring(dot + 1);
    }

    private record PomInfo(String artifactId, List<String> dependencies) {
    }
}
