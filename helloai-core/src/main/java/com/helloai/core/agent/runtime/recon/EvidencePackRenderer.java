package com.helloai.core.agent.runtime.recon;

import java.util.List;

/**
 * EvidencePack → Planner Prompt 摘要（`RT-4`）。
 *
 * <p>摘要只做有界展示；事实本体仍在 {@link EvidencePack} / {@code workspace_recon.evidence_json}。
 * 这里不重新解释事实，也不补全缺失项；缺失项由 {@code status=PARTIAL} + {@code missing} 明示。</p>
 */
public final class EvidencePackRenderer {

    /** Prompt 内证据摘要的字符上限，避免把规划上下文撑爆。 */
    public static final int MAX_CHARS = 6000;

    private EvidencePackRenderer() {
    }

    public static String render(EvidencePack pack) {
        if (pack == null) {
            return "（无仓库证据）";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("- status：").append(pack.status()).append("；baseSha：").append(pack.baseSha()).append('\n');
        appendModules(sb, pack.modules());
        appendTables(sb, pack.tables());
        appendEndpoints(sb, pack.endpoints());
        appendTypes(sb, pack.types());
        appendTests(sb, pack.tests());
        appendDocs(sb, pack.docs());
        appendConfigs(sb, pack.configs());
        if (pack.missing() != null && !pack.missing().isEmpty()) {
            sb.append("- 缺失项：").append(String.join("；", pack.missing())).append('\n');
        }
        if (pack.directories() != null && !pack.directories().isEmpty()) {
            sb.append("- 目录骨架：").append(joinLimit(pack.directories(), 24)).append('\n');
        }
        String text = sb.toString().trim();
        return text.length() <= MAX_CHARS ? text : text.substring(0, MAX_CHARS) + "\n…（摘要已截断）";
    }

    private static void appendModules(StringBuilder sb, List<EvidencePack.ModuleFact> modules) {
        if (modules == null || modules.isEmpty()) {
            return;
        }
        sb.append("- 模块 / 构建：\n");
        modules.stream().limit(12).forEach(m -> {
            sb.append("  - ").append(m.name()).append(" [").append(m.buildFile()).append("]")
                    .append(" language=").append(m.language());
            if (m.frameworks() != null && !m.frameworks().isEmpty()) {
                sb.append(" frameworks=").append(joinLimit(m.frameworks(), 6));
            }
            if (m.dependencies() != null && !m.dependencies().isEmpty()) {
                sb.append(" deps=").append(joinLimit(m.dependencies(), 8));
            }
            sb.append(" (").append(m.evidenceRef()).append(")\n");
        });
    }

    private static void appendTables(StringBuilder sb, List<EvidencePack.TableFact> tables) {
        if (tables == null || tables.isEmpty()) {
            return;
        }
        sb.append("- 表结构 / DDL：\n");
        tables.stream().limit(12).forEach(t -> {
            sb.append("  - ").append(t.name()).append(" (")
                    .append(joinLimit(columnTexts(t.columns()), 24)).append(")");
            if (t.primaryKey() != null && !t.primaryKey().isEmpty()) {
                sb.append(" PK=").append(String.join(",", t.primaryKey()));
            }
            if (t.indexes() != null && !t.indexes().isEmpty()) {
                sb.append(" indexes=").append(joinLimit(indexTexts(t.indexes()), 8));
            }
            sb.append(" (").append(t.evidenceRef()).append(")\n");
        });
    }

    private static void appendEndpoints(StringBuilder sb, List<EvidencePack.EndpointFact> endpoints) {
        if (endpoints == null || endpoints.isEmpty()) {
            return;
        }
        sb.append("- 接口 / 路由线索：\n");
        endpoints.stream().limit(30).forEach(e -> sb.append("  - ").append(e.method()).append(' ')
                .append(e.path()).append(" -> ").append(e.handler())
                .append(" (").append(e.evidenceRef()).append(")\n"));
    }

    private static void appendTypes(StringBuilder sb, List<EvidencePack.TypeFact> types) {
        if (types == null || types.isEmpty()) {
            return;
        }
        sb.append("- 类型 / 实体 / Mapper 线索：\n");
        types.stream().limit(24).forEach(t -> {
            sb.append("  - ").append(t.kind()).append(' ').append(t.name());
            if (t.table() != null && !t.table().isBlank()) {
                sb.append(" table=").append(t.table());
            }
            if (t.superType() != null && !t.superType().isBlank()) {
                sb.append(" extends=").append(t.superType());
            }
            if (t.fields() != null && !t.fields().isEmpty()) {
                sb.append(" fields=").append(joinLimit(t.fields(), 10));
            }
            sb.append(" (").append(t.evidenceRef()).append(")\n");
        });
    }

    private static void appendTests(StringBuilder sb, List<EvidencePack.TestFact> tests) {
        if (tests == null || tests.isEmpty()) {
            return;
        }
        sb.append("- 测试 / 构建命令：\n");
        tests.stream().limit(12).forEach(t -> sb.append("  - ").append(t.module()).append(": ")
                .append(t.command()).append(" (").append(t.evidenceRef()).append(")\n"));
    }

    private static void appendDocs(StringBuilder sb, List<EvidencePack.DocFact> docs) {
        if (docs == null || docs.isEmpty()) {
            return;
        }
        sb.append("- 说明文档：\n");
        docs.stream().limit(8).forEach(d -> sb.append("  - ").append(d.title()).append(" [")
                .append(d.path()).append("]")
                .append(d.rules() == null || d.rules().isEmpty()
                        ? "" : "；规则：" + joinLimit(d.rules(), 5))
                .append(" (").append(d.evidenceRef()).append(")\n"));
    }

    private static void appendConfigs(StringBuilder sb, List<EvidencePack.ConfigFact> configs) {
        if (configs == null || configs.isEmpty()) {
            return;
        }
        sb.append("- 配置白名单键：\n");
        configs.stream().limit(12).forEach(c -> sb.append("  - ").append(c.path()).append(" ")
                .append(c.key()).append('=').append(c.value())
                .append(" (").append(c.evidenceRef()).append(")\n"));
    }

    private static List<String> columnTexts(List<EvidencePack.ColumnFact> columns) {
        if (columns == null) {
            return List.of();
        }
        return columns.stream().map(c -> {
            String text = c.name() + ":" + c.type();
            if (c.primaryKey()) {
                text += " PK";
            }
            if (!c.nullable()) {
                text += " NOT NULL";
            }
            return text;
        }).toList();
    }

    private static List<String> indexTexts(List<EvidencePack.IndexFact> indexes) {
        return indexes.stream().map(i -> (i.unique() ? "UNIQUE " : "") + i.name()
                + "(" + String.join(",", i.columns() == null ? List.of() : i.columns()) + ")").toList();
    }

    private static String joinLimit(List<String> values, int limit) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        String joined = String.join("；", values.subList(0, Math.min(values.size(), limit)));
        return values.size() > limit ? joined + "；…" : joined;
    }
}
