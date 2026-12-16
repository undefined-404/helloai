package com.helloai.core.agent.runtime.recon;

import com.helloai.core.agent.runtime.git.RepoTreeReader;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Java 源文件的轻量线索解析（`RT-4`）：Controller 路由、Entity / Mapper / DTO。
 *
 * <p>只做约定命名与注解的确定性提取，不构造完整 AST；拿不到的内容不出现在证据里。</p>
 */
final class RepoReconJavaParser {

    private static final int MAX_ENDPOINTS = 80;
    private static final int MAX_TYPES = 80;
    private static final Pattern MAPPING = Pattern.compile(
            "(?m)@(GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping|RequestMapping)\\b\\s*(?:\\(([^)]*)\\))?");
    private static final Pattern MAPPING_STRING = Pattern.compile("\"([^\"]*)\"");
    private static final Pattern METHOD_SIGNATURE = Pattern.compile(
            "\\b(?:public|protected|private)\\s+[\\w<>\\[\\], ?]+\\s+(\\w+)\\s*\\(");
    private static final Pattern TABLE_NAME = Pattern.compile("@TableName\\s*\\(\\s*\"([^\"]+)\"\\s*\\)");
    private static final Pattern BASE_MAPPER = Pattern.compile(
            "extends\\s+BaseMapper\\s*<\\s*([\\w.]+)\\s*>");
    private static final Pattern FIELD = Pattern.compile(
            "(?m)^\\s*private\\s+[\\w<>\\[\\], ?.]+\\s+(\\w+)\\s*(?:=|;)");

    List<EvidencePack.EndpointFact> endpoints(RepoReconContext ctx) {
        List<EvidencePack.EndpointFact> endpoints = new ArrayList<>();
        for (RepoTreeReader.TreeFile file : ctx.snapshot().files()) {
            if (endpoints.size() >= MAX_ENDPOINTS) {
                break;
            }
            if (file.binary() || !file.path().endsWith("Controller.java")) {
                continue;
            }
            String text = ctx.read(file.path());
            if (text == null) {
                continue;
            }
            String className = RepoReconContext.baseName(file.path()).replace(".java", "");
            int classIndex = text.indexOf("class ");
            String basePath = "";
            Matcher baseScan = MAPPING.matcher(text);
            while (baseScan.find()) {
                if (classIndex >= 0 && baseScan.start() < classIndex
                        && "RequestMapping".equals(baseScan.group(1))) {
                    basePath = firstString(baseScan.group(2));
                }
            }
            Matcher mappings = MAPPING.matcher(text);
            while (mappings.find()) {
                if (mappings.start() < classIndex) {
                    continue;
                }
                String method = methodOf(mappings.group(1));
                String path = combinePath(basePath, firstString(mappings.group(2)));
                if (path.isBlank()) {
                    continue;
                }
                String handler = className + handlerSuffix(text, mappings.end());
                int line = RepoReconContext.lineAt(text, mappings.start());
                endpoints.add(new EvidencePack.EndpointFact(method, path, handler,
                        ctx.ref(file.path(), line)));
                if (endpoints.size() >= MAX_ENDPOINTS) {
                    break;
                }
            }
        }
        return List.copyOf(endpoints);
    }

    List<EvidencePack.TypeFact> types(RepoReconContext ctx) {
        List<EvidencePack.TypeFact> types = new ArrayList<>();
        for (RepoTreeReader.TreeFile file : ctx.snapshot().files()) {
            if (types.size() >= MAX_TYPES) {
                break;
            }
            if (file.binary()) {
                continue;
            }
            String kind = typeKind(file.path());
            if (kind == null) {
                continue;
            }
            String text = ctx.read(file.path());
            if (text == null) {
                continue;
            }
            String name = RepoReconContext.baseName(file.path()).replace(".java", "");
            String table = null;
            String superType = null;
            if ("ENTITY".equals(kind)) {
                Matcher tableMatcher = TABLE_NAME.matcher(text);
                table = tableMatcher.find() ? tableMatcher.group(1) : null;
            } else if ("MAPPER".equals(kind)) {
                Matcher mapperMatcher = BASE_MAPPER.matcher(text);
                superType = mapperMatcher.find() ? "BaseMapper<" + mapperMatcher.group(1) + ">" : null;
            }
            List<String> fields = new ArrayList<>();
            Matcher fieldMatcher = FIELD.matcher(text);
            while (fieldMatcher.find() && fields.size() < 12) {
                fields.add(fieldMatcher.group(1));
            }
            types.add(new EvidencePack.TypeFact(kind, name, table, superType, List.copyOf(fields),
                    ctx.ref(file.path(), 1)));
        }
        return List.copyOf(types);
    }

    private static String methodOf(String annotation) {
        return switch (annotation) {
            case "GetMapping" -> "GET";
            case "PostMapping" -> "POST";
            case "PutMapping" -> "PUT";
            case "DeleteMapping" -> "DELETE";
            case "PatchMapping" -> "PATCH";
            default -> "ANY";
        };
    }

    private static String firstString(String args) {
        if (args == null) {
            return "";
        }
        Matcher matcher = MAPPING_STRING.matcher(args);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static String handlerSuffix(String text, int from) {
        Matcher matcher = METHOD_SIGNATURE.matcher(text);
        if (matcher.find(Math.min(from, text.length()))) {
            return "#" + matcher.group(1);
        }
        return "";
    }

    private static String combinePath(String base, String path) {
        String left = base == null ? "" : base.trim();
        String right = path == null ? "" : path.trim();
        if (left.isEmpty()) {
            return right.startsWith("/") ? right : "/" + right;
        }
        if (right.isEmpty()) {
            return left;
        }
        return (left.endsWith("/") ? left.substring(0, left.length() - 1) : left)
                + (right.startsWith("/") ? right : "/" + right);
    }

    private static String typeKind(String path) {
        String name = RepoReconContext.baseName(path);
        if (name.endsWith("Entity.java") || name.endsWith("DO.java")) {
            return "ENTITY";
        }
        if (name.endsWith("Mapper.java")) {
            return "MAPPER";
        }
        if (name.endsWith("Request.java") || name.endsWith("Response.java")
                || name.endsWith("DTO.java") || name.endsWith("Dto.java")) {
            return "DTO";
        }
        return null;
    }
}
