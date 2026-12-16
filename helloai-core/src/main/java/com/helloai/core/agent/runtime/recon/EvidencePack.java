package com.helloai.core.agent.runtime.recon;

import java.util.List;

/**
 * 仓库证据包（`RT-4` / Recon v1）：从 base commit 对象库确定性提取的规划输入。
 *
 * <p>每条事实都带 {@code evidenceRef}（commit:path:line 或 commit:path:factId），
 * 后续 Plan / TaskGraph 引用时可直接回溯到提交与文件位置。本对象不包含模型输出，
 * 也不包含密钥文件内容。</p>
 */
public record EvidencePack(
        String baseSha,
        String status,
        List<String> missing,
        List<ModuleFact> modules,
        List<TableFact> tables,
        List<EndpointFact> endpoints,
        List<TypeFact> types,
        List<TestFact> tests,
        List<DocFact> docs,
        List<ConfigFact> configs,
        List<String> directories) {

    /** 一条可达的证据引用（已固化成 commit:path:line / factId 字符串）。 */
    public record ModuleFact(
            String name,
            String path,
            String buildFile,
            String language,
            List<String> frameworks,
            List<String> dependencies,
            String evidenceRef) {
    }

    public record TableFact(
            String name,
            List<ColumnFact> columns,
            List<String> primaryKey,
            List<IndexFact> indexes,
            String evidenceRef) {
    }

    public record ColumnFact(String name, String type, boolean nullable, boolean primaryKey) {
    }

    public record IndexFact(String name, List<String> columns, boolean unique) {
    }

    public record EndpointFact(String method, String path, String handler, String evidenceRef) {
    }

    /** DTO / 实体 / Mapper 线索；{@code kind} 为 DTO / ENTITY / MAPPER。 */
    public record TypeFact(
            String kind,
            String name,
            String table,
            String superType,
            List<String> fields,
            String evidenceRef) {
    }

    public record TestFact(String module, String command, String evidenceRef) {
    }

    public record DocFact(String path, String title, List<String> rules, String evidenceRef) {
    }

    /** application*.yml 白名单键，绝不包含 password / secret / token 值。 */
    public record ConfigFact(String path, String key, String value, String evidenceRef) {
    }

    /** 当前证据包中所有可引用的事实的 evidenceRef（去重、保序）；供 PlanCheck 校验引用。 */
    public List<String> allEvidenceRefs() {
        java.util.LinkedHashSet<String> refs = new java.util.LinkedHashSet<>();
        addRefs(refs, modules == null ? List.of() : modules.stream().map(ModuleFact::evidenceRef).toList());
        addRefs(refs, tables == null ? List.of() : tables.stream().map(TableFact::evidenceRef).toList());
        addRefs(refs, endpoints == null ? List.of() : endpoints.stream().map(EndpointFact::evidenceRef).toList());
        addRefs(refs, types == null ? List.of() : types.stream().map(TypeFact::evidenceRef).toList());
        addRefs(refs, tests == null ? List.of() : tests.stream().map(TestFact::evidenceRef).toList());
        addRefs(refs, docs == null ? List.of() : docs.stream().map(DocFact::evidenceRef).toList());
        addRefs(refs, configs == null ? List.of() : configs.stream().map(ConfigFact::evidenceRef).toList());
        return List.copyOf(refs);
    }

    /** 证据包中可识别的模块名（去重）；用于 `G5_OVER_SPLIT` / 契约形态判断。 */
    public List<String> moduleNames() {
        if (modules == null) {
            return List.of();
        }
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        for (ModuleFact module : modules) {
            if (module != null && module.name() != null && !module.name().isBlank()) {
                names.add(module.name().trim());
            }
        }
        return List.copyOf(names);
    }

    private static void addRefs(java.util.Set<String> refs, List<String> values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                refs.add(value);
            }
        }
    }
}
