package com.helloai.core.shared.constraint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 约束文档目录（`G-037` 任务约束类型化试点；shared 域，纯 IO + 解析，全域可用）。
 *
 * <p><b>角色</b>：平台级「可被任务引用的契约文档」白名单。拆解侧（planner 域）注入目录摘要
 * 供 LLM 声明引用；执行侧（agent 域）经 {@code internal_load_constraint_doc} 按 {@code ref}+
 * {@code scope} 读取正文。本类位于 {@code shared} 域，两个消费者都顺向依赖，无跨域问题。</p>
 *
 * <p><b>白名单怎么防「任意文件读取」</b>：{@code ref} 必须命中 classpath 上的
 * {@code constraint-docs/manifest.json}，{@code path} 只作为该注册条目内的相对路径解析——
 * 未登记 {@code ref}、未登记 {@code scope} 一律拒绝（未知引用返回「不可用」而非抛异常）。</p>
 *
 * <p><b>三路径语义（G-037 正式引入 §3.1）</b>：{@code path} = 平台侧读取路径，仅供内部工具与
 * 正文内联裁剪使用，<b>禁止注入任何执行上下文</b>（宿主绝对路径对沙箱执行器不可见——外部 agent
 * 据此猜路径造成伪造留痕是试点确认的缺陷）；{@code sandboxPath} = 执行侧卷内相对路径
 * （挂载点 /workspace 之下，外部 agent 辅形态「卷内读取」用）；{@code repoPath} = git 仓库相对
 * 路径（G-033 落地后第一通道，规范随仓库版本一致）。执行侧透出只允许后两者，绝不允许 {@code path}。</p>
 *
 * <p><b>章节为什么按标题匹配而不是行号</b>：docs 治理文档会持续增删改（行号必然漂移）；
 * manifest 只登记「章节标题前缀」这一稳定锚点，运行时解析首段正文、按标题行切分。
 * 文档改版时只需增删 manifest 条目，不维护行号快照（判据 11：模板/文本替换后必须可校验）。</p>
 *
 * <p><b>fail-open 纪律（判据 27：观测不得伤主链）</b>：文件缺失 / manifest 损坏 / 章节未命中
 * 一律返回 {@code unavailable} 结果，<b>绝不抛异常</b>——约束是增强项，读不到就让模型知道
 * 「约束不可用」，不允许把整个拆解 / 执行拖垮。</p>
 */
@Component
public class ConstraintDocCatalog {

    private static final Logger log = LoggerFactory.getLogger(ConstraintDocCatalog.class);

    /** classpath 上的 manifest 位置（与技能包 {@code skills/} 同级概念）。 */
    private static final String MANIFEST_LOCATION = "constraint-docs/manifest.json";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Path docRoot;

    /** manifest 解析结果缓存（静态注册表，volatile 防可见性问题；条目增删需重启）。 */
    private volatile List<ConstraintDocEntry> cachedEntries;

    public ConstraintDocCatalog() {
        this(resolveDocRoot());
    }

    /** 测试 / 定制 docRoot 直连构造。 */
    public ConstraintDocCatalog(Path docRoot) {
        this.docRoot = docRoot;
    }

    /** 目录视图：docRoot 解析——系统属性 / 环境变量优先，缺省相对运行目录的 {@code ../doc}。 */
    private static Path resolveDocRoot() {
        String prop = System.getProperty("helloai.constraint-doc-root");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop);
        }
        String env = System.getenv("HELLOAI_CONSTRAINT_DOC_ROOT");
        if (env != null && !env.isBlank()) {
            return Path.of(env);
        }
        return Path.of("..", "doc");
    }

    /** 全量白名单目录（{@code ref} / {@code title} / {@code summary} / sections 元数据，不含正文）。 */
    public List<ConstraintDocEntry> list() {
        List<ConstraintDocEntry> entries = cachedEntries;
        if (entries == null) {
            entries = loadManifest();
            cachedEntries = entries;
        }
        return entries;
    }

    /**
     * 按 {@code ref} + {@code scope} 读取章节正文（<b>平台通道</b>：读 {@code docRoot} 下的文件）。
     *
     * <p>入参 {@code scope} 为空 / null = 整文档；非空 = 只取命中的章节。
     * 未登记 ref / scope、文件缺失、解析失败均返回不可用结果（不抛异常）。</p>
     */
    public ConstraintDocLoadResult load(String ref, List<String> scope) {
        return load(ref, scope, null);
    }

    /**
     * 按 {@code ref} + {@code scope} 读取章节正文，<b>优先从任务仓库读</b>（`GT-3` 的第一通道）。
     *
     * <h2>为什么仓库通道优先</h2>
     * <p>{@code repoPath} 的语义是「规范随<b>仓库版本</b>一致」：代码任务的规范应当来自它自己仓库里
     * 那一个版本的规范文档，而不是平台当前装的那一份。平台文档随部署更新，仓库文档随分支更新——
     * 拿平台的新规范去审一个旧分支的代码，会得出「按新规这也不对」的结论，而那个分支当时根本没这条规则。</p>
     *
     * <h2>为什么仓库读不到要回落，而不是直接失败</h2>
     * <p>回落是这条通道能被信任的前提：仓库里没有该文档（多数仓库没有）、{@code repoPath} 未登记、
     * 章节标题在仓库版本里改了名——这三种都很常见。若一律失败，约束读取会从「能读到平台版」
     * 退化成「读不到」，那是**功能倒退**而不是安全增强。故本方法的失败语义只有一条：
     * <b>两条通道都读不到才 unavailable</b>。</p>
     *
     * <p>回落时结果里的 {@code source} 会如实标成 {@code platform}——让读的人知道自己拿到的是
     * 「平台那一版」，而不是任务仓库那一版。这个差别在评审结论里是有意义的。</p>
     *
     * @param repoRoot 任务仓库根（{@code null} ⇒ 只走平台通道，行为与单参重载逐字一致）
     */
    public ConstraintDocLoadResult load(String ref, List<String> scope, Path repoRoot) {
        ConstraintDocEntry entry = find(ref);
        if (entry == null) {
            return ConstraintDocLoadResult.unavailable(ref, "未登记的约束文档 ref: " + ref);
        }
        Path repoFile = resolveRepoFile(entry, repoRoot);
        if (repoFile != null && Files.isReadable(repoFile)) {
            ConstraintDocLoadResult fromRepo = read(entry, repoFile, scope, "repo");
            if (!fromRepo.unavailable()) {
                return fromRepo;
            }
            // 章节未命中 / 解析失败 ⇒ 回落平台版本（仓库版本文档可能改过标题）
            log.debug("约束文档仓库通道未命中，回落平台通道: ref={}, repoPath={}, reason={}",
                    ref, entry.repoPath(), fromRepo.reason());
        }
        Path platformFile = resolveFile(entry);
        if (platformFile == null || !Files.isReadable(platformFile)) {
            return ConstraintDocLoadResult.unavailable(ref,
                    "约束文档两处均不可读（repoRoot=" + repoRoot + ", repoPath=" + entry.repoPath()
                            + ", docRoot=" + docRoot + ", path=" + entry.path() + "）");
        }
        return read(entry, platformFile, scope, "platform");
    }

    /**
     * 统一的读 + 切分（两条通道共用），失败一律降级为 {@code unavailable}。
     *
     * @param source 通道标识（{@code repo} / {@code platform}），原样透出给调用方
     */
    private ConstraintDocLoadResult read(ConstraintDocEntry entry, Path file, List<String> scope,
                                        String source) {
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<LoadedSection> sections = cutSections(entry, lines, scope);
            if (sections.isEmpty()) {
                return ConstraintDocLoadResult.unavailable(entry.ref(),
                        "scope 未命中任何章节（来源=" + source + "，可用章节: " + sectionIds(entry) + "）");
            }
            return new ConstraintDocLoadResult(entry.ref(), entry.title(), sections, false, null, source);
        } catch (IOException e) {
            log.warn("约束文档读取失败（fail-open 降级）: ref={}, source={}, file={}, err={}",
                    entry.ref(), source, file, e.getMessage());
            return ConstraintDocLoadResult.unavailable(entry.ref(),
                    "约束文档读取失败（来源=" + source + "）: " + e.getMessage());
        }
    }

    /**
     * 仓库通道的文件路径；未登记 {@code repoPath} / 未给仓库根 / 越界 ⇒ {@code null}。
     *
     * <p><b>必须做越界校验</b>：{@code repoPath} 虽然来自入库的 manifest（不是用户输入），
     * 但它是「按仓库相对路径解析」的第一处落地点，将来若允许按任务声明扩展，这行校验就是
     * 阻止 {@code ../../etc/passwd} 的唯一一道。校验放在这里而不是调用方，是因为调用方会忘。</p>
     *
     * <p><b>为什么是包内可见而非 private</b>：越界分支无法从 {@link #load} 的公开入参触发
     * （{@code repoPath} 恒来自 classpath manifest，测试改不了它）——留 private 就只能靠
     * 反射或「不测」。同包单测直连本方法是有意义的：它断言的正是「越界必须返回 null」这条
     * 反例，而反例必须落在被禁的那条路径上。</p>
     */
    static Path resolveRepoFile(ConstraintDocEntry entry, Path repoRoot) {
        if (repoRoot == null || entry.repoPath() == null || entry.repoPath().isBlank()) {
            return null;
        }
        try {
            Path base = repoRoot.normalize();
            Path candidate = base.resolve(entry.repoPath()).normalize();
            return candidate.startsWith(base) ? candidate : null;
        } catch (Exception e) {
            // 非法路径（Windows 保留字 / 盘符错乱等）⇒ 视为未登记，回落平台通道
            return null;
        }
    }

    private ConstraintDocEntry find(String ref) {
        return list().stream().filter(e -> e.ref().equals(ref)).findFirst().orElse(null);
    }

    private Path resolveFile(ConstraintDocEntry entry) {
        if (entry.path() == null || entry.path().isBlank()) {
            return null;
        }
        Path p = Path.of(entry.path());
        return p.isAbsolute() ? p : docRoot.resolve(p).normalize();
    }

    /**
     * 按标题行切分章节：对每个 section，找到首条命中 {@code titlePattern} 的标题行，
     * 内容 = 该行之后直到下一个「同级或更高级标题行」（CODE_STYLE 的一级标题 {@code ^# N. }）
     * 或文件末尾。未命中的 section 跳过。
     */
    private List<LoadedSection> cutSections(ConstraintDocEntry entry, List<String> lines, List<String> scope) {
        // 定位所有「同级标题行」位置（CODE_STYLE 一级标题形态：`# N. xxx`）
        List<Integer> headingLines = new ArrayList<>();
        Pattern sameLevel = Pattern.compile("^# ");
        for (int i = 0; i < lines.size(); i++) {
            if (sameLevel.matcher(lines.get(i)).find()) {
                headingLines.add(i);
            }
        }
        List<LoadedSection> out = new ArrayList<>();
        for (ConstraintDocSectionMeta meta : entry.sections()) {
            if (scope != null && !scope.isEmpty() && !scope.contains(meta.id())) {
                continue;
            }
            Pattern p = Pattern.compile(meta.titlePattern());
            int start = -1;
            for (int i = 0; i < lines.size(); i++) {
                if (p.matcher(lines.get(i)).find()) {
                    start = i;
                    break;
                }
            }
            if (start < 0) {
                continue;
            }
            // 找到下一个同级标题
            int end = lines.size();
            for (int idx : headingLines) {
                if (idx > start) {
                    end = idx;
                    break;
                }
            }
            StringBuilder content = new StringBuilder();
            for (int i = start; i < end; i++) {
                content.append(lines.get(i)).append('\n');
            }
            out.add(new LoadedSection(meta.id(), meta.title(), content.toString()));
        }
        return out;
    }

    private String sectionIds(ConstraintDocEntry entry) {
        return entry.sections().stream().map(ConstraintDocSectionMeta::id)
                .reduce((a, b) -> a + "," + b).orElse("");
    }

    private List<ConstraintDocEntry> loadManifest() {
        try {
            ClassPathResource resource = new ClassPathResource(MANIFEST_LOCATION);
            if (!resource.exists()) {
                log.warn("约束文档 manifest 缺失（G-037 降级为空目录）: {}", MANIFEST_LOCATION);
                return List.of();
            }
            String json;
            try (var in = resource.getInputStream()) {
                json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            JsonNode root = objectMapper.readTree(json);
            List<ConstraintDocEntry> entries = new ArrayList<>();
            JsonNode docs = root.path("docs");
            if (docs.isArray()) {
                for (JsonNode doc : docs) {
                    List<ConstraintDocSectionMeta> sections = new ArrayList<>();
                    JsonNode secs = doc.path("sections");
                    if (secs.isArray()) {
                        for (JsonNode sec : secs) {
                            sections.add(new ConstraintDocSectionMeta(
                                    sec.path("id").asText(),
                                    sec.path("title").asText(""),
                                    sec.path("titlePattern").asText("")));
                        }
                    }
                    entries.add(new ConstraintDocEntry(
                            doc.path("ref").asText(),
                            doc.path("path").asText(),
                            doc.path("title").asText(),
                            doc.path("summary").asText(""),
                            sections,
                            doc.path("sandboxPath").asText(null),
                            doc.path("repoPath").asText(null)));
                }
            }
            return entries;
        } catch (IOException e) {
            log.warn("约束文档 manifest 解析失败（G-037 降级为空目录）: err={}", e.getMessage());
            return List.of();
        }
    }

    /** 目录条目（manifest 一行；不含正文）。 */
    public record ConstraintDocEntry(
            String ref,
            String path,
            String title,
            String summary,
            List<ConstraintDocSectionMeta> sections,
            String sandboxPath,
            String repoPath
    ) {
        /** 兼容构造：未声明执行侧路径（sandboxPath / repoPath 缺省为 null；老条目 / 测试直连）。 */
        public ConstraintDocEntry(String ref, String path, String title, String summary,
                                  List<ConstraintDocSectionMeta> sections) {
            this(ref, path, title, summary, sections, null, null);
        }
    }

    /** 章节元数据（manifest 登记；titlePattern 为标题前缀正则，运行时切分）。 */
    public record ConstraintDocSectionMeta(
            String id,
            String title,
            String titlePattern
    ) {
    }

    /**
     * 读取结果（正常 / 不可用两态；unavailable 时 reason 说明降级原因）。
     *
     * @param source 正文来源通道：{@code repo}（任务仓库里的版本，`GT-3` 首选）/
     *               {@code platform}（平台 docRoot 的版本，回落）；unavailable 时为 {@code null}。
     *               <b>这个字段是给人看的判断依据</b>——「按仓库版规范」与「按平台版规范」
     *               是两个不同的结论，光看章节正文分不出来。
     */
    public record ConstraintDocLoadResult(
            String ref,
            String title,
            List<LoadedSection> sections,
            boolean unavailable,
            String reason,
            String source
    ) {
        public static ConstraintDocLoadResult unavailable(String ref, String reason) {
            return new ConstraintDocLoadResult(ref, null, List.of(), true, reason, null);
        }
    }

    /** 已加载章节（id + title + 正文）。 */
    public record LoadedSection(
            String id,
            String title,
            String content
    ) {
    }
}