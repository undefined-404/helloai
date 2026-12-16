package com.helloai.core.agent.runtime.recon;

import com.helloai.core.agent.runtime.git.RepoTreeReader;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SQL / migration 的轻量确定性解析（`RT-4`）：只提取 CREATE TABLE 的列 / 主键与
 * CREATE INDEX / 内联索引；不执行 SQL、不推断未写明的约束。
 */
final class RepoReconSqlParser {

    private static final int MAX_TABLES = 60;
    private static final Pattern CREATE_TABLE = Pattern.compile(
            "(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([`\"\\[]?[\\w.]+[`\"\\]]?)\\s*\\(");
    private static final Pattern CREATE_INDEX = Pattern.compile(
            "(?i)\\bCREATE\\s+(UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?"
                    + "([`\"\\[]?[\\w.]+[`\"\\]]?)\\s+ON\\s+([`\"\\[]?[\\w.]+[`\"\\]]?)\\s*\\(([^)]*)\\)");

    List<EvidencePack.TableFact> tables(RepoReconContext ctx) {
        List<EvidencePack.TableFact> tables = new ArrayList<>();
        for (RepoTreeReader.TreeFile file : ctx.snapshot().files()) {
            if (tables.size() >= MAX_TABLES) {
                break;
            }
            if (file.binary() || !file.path().toLowerCase(Locale.ROOT).endsWith(".sql")) {
                continue;
            }
            String sql = ctx.read(file.path());
            if (sql == null) {
                continue;
            }
            tables.addAll(parseSql(ctx, file.path(), sql));
        }
        return List.copyOf(tables.stream().limit(MAX_TABLES).toList());
    }

    private List<EvidencePack.TableFact> parseSql(RepoReconContext ctx, String path, String sql) {
        String masked = maskSqlComments(sql);
        Map<String, TableBuilder> builders = new LinkedHashMap<>();
        Matcher tableMatcher = CREATE_TABLE.matcher(masked);
        while (tableMatcher.find()) {
            String tableName = stripIdentifier(tableMatcher.group(1));
            int open = masked.indexOf('(', tableMatcher.start());
            int close = open < 0 ? -1 : findClosingParen(masked, open);
            if (close < 0) {
                continue;
            }
            TableBuilder builder = new TableBuilder(tableName,
                    ctx.ref(path, RepoReconContext.lineAt(sql, tableMatcher.start())));
            parseTableBody(masked.substring(open + 1, close), builder);
            builders.putIfAbsent(tableName.toLowerCase(Locale.ROOT), builder);
        }
        Matcher indexMatcher = CREATE_INDEX.matcher(masked);
        while (indexMatcher.find()) {
            String tableName = stripIdentifier(indexMatcher.group(3));
            TableBuilder builder = builders.get(tableName.toLowerCase(Locale.ROOT));
            if (builder == null) {
                continue;
            }
            builder.indexes().add(new EvidencePack.IndexFact(
                    stripIdentifier(indexMatcher.group(2)),
                    columnList(indexMatcher.group(4)),
                    indexMatcher.group(1) != null));
        }
        List<EvidencePack.TableFact> result = new ArrayList<>();
        for (TableBuilder builder : builders.values()) {
            result.add(new EvidencePack.TableFact(builder.name(),
                    List.copyOf(builder.columns()), List.copyOf(builder.primaryKey()),
                    List.copyOf(builder.indexes()), builder.ref()));
        }
        return result;
    }

    private void parseTableBody(String body, TableBuilder builder) {
        for (String raw : splitTopLevel(body, ',')) {
            String segment = raw.trim();
            if (segment.isEmpty()) {
                continue;
            }
            String upper = segment.toUpperCase(Locale.ROOT).trim();
            if (upper.startsWith("PRIMARY KEY")) {
                builder.primaryKey().addAll(columnList(segment));
                continue;
            }
            if (upper.startsWith("CONSTRAINT")) {
                if (upper.contains("PRIMARY KEY")) {
                    builder.primaryKey().addAll(columnList(segment));
                }
                continue;
            }
            if (upper.startsWith("FOREIGN KEY")) {
                continue;
            }
            if (upper.startsWith("KEY ") || upper.startsWith("INDEX ")
                    || upper.startsWith("UNIQUE KEY") || upper.startsWith("UNIQUE INDEX")) {
                parseInlineIndex(segment, builder);
                continue;
            }
            String[] tokens = segment.split("\\s+", 3);
            if (tokens.length < 2) {
                continue;
            }
            String columnName = stripIdentifier(tokens[0]);
            String type = tokens[1];
            boolean primaryKey = upper.contains("PRIMARY KEY");
            boolean nullable = !primaryKey && !upper.contains("NOT NULL");
            builder.columns().add(new EvidencePack.ColumnFact(columnName, type, nullable, primaryKey));
            if (primaryKey) {
                builder.primaryKey().add(columnName);
            }
        }
    }

    private static void parseInlineIndex(String segment, TableBuilder builder) {
        String upper = segment.toUpperCase(Locale.ROOT);
        boolean unique = upper.startsWith("UNIQUE");
        String rest = segment;
        if (unique) {
            rest = rest.substring(6).trim();
            upper = upper.substring(6).trim();
        }
        if (upper.startsWith("KEY")) {
            rest = rest.substring(3).trim();
        } else if (upper.startsWith("INDEX")) {
            rest = rest.substring(5).trim();
        } else {
            return;
        }
        int open = rest.indexOf('(');
        if (open <= 0) {
            return;
        }
        String name = rest.substring(0, open).trim();
        builder.indexes().add(new EvidencePack.IndexFact(stripIdentifier(name),
                columnList(rest.substring(open)), unique));
    }

    private static String maskSqlComments(String sql) {
        char[] out = sql.toCharArray();
        boolean lineComment = false;
        boolean blockComment = false;
        boolean singleQuote = false;
        boolean doubleQuote = false;
        for (int i = 0; i < out.length; i++) {
            char c = out[i];
            char next = i + 1 < out.length ? out[i + 1] : '\0';
            if (lineComment) {
                if (c == '\n') {
                    lineComment = false;
                } else {
                    out[i] = ' ';
                }
            } else if (blockComment) {
                if (c == '*' && next == '/') {
                    out[i] = ' ';
                    out[i + 1] = ' ';
                    blockComment = false;
                    i++;
                } else if (c != '\n') {
                    out[i] = ' ';
                }
            } else if (singleQuote) {
                if (c == '\'' && (i == 0 || out[i - 1] != '\\')) {
                    singleQuote = false;
                }
            } else if (doubleQuote) {
                if (c == '"') {
                    doubleQuote = false;
                }
            } else if (c == '-' && next == '-') {
                out[i] = ' ';
                out[i + 1] = ' ';
                lineComment = true;
                i++;
            } else if (c == '/' && next == '*') {
                out[i] = ' ';
                out[i + 1] = ' ';
                blockComment = true;
                i++;
            } else if (c == '\'') {
                singleQuote = true;
            } else if (c == '"') {
                doubleQuote = true;
            }
        }
        return new String(out);
    }

    private static int findClosingParen(String text, int open) {
        int depth = 0;
        boolean singleQuote = false;
        boolean doubleQuote = false;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (singleQuote) {
                if (c == '\'' && (i == 0 || text.charAt(i - 1) != '\\')) {
                    singleQuote = false;
                }
                continue;
            }
            if (doubleQuote) {
                if (c == '"') {
                    doubleQuote = false;
                }
                continue;
            }
            if (c == '\'') {
                singleQuote = true;
            } else if (c == '"') {
                doubleQuote = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static List<String> splitTopLevel(String body, char delimiter) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        boolean singleQuote = false;
        boolean doubleQuote = false;
        int start = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (singleQuote) {
                if (c == '\'' && (i == 0 || body.charAt(i - 1) != '\\')) {
                    singleQuote = false;
                }
                continue;
            }
            if (doubleQuote) {
                if (c == '"') {
                    doubleQuote = false;
                }
                continue;
            }
            if (c == '\'') {
                singleQuote = true;
            } else if (c == '"') {
                doubleQuote = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == delimiter && depth == 0) {
                parts.add(body.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(body.substring(start));
        return parts;
    }

    private static List<String> columnList(String text) {
        int open = text.indexOf('(');
        int close = open < 0 ? -1 : findClosingParen(text, open);
        String inside = close > open ? text.substring(open + 1, close) : text;
        List<String> columns = new ArrayList<>();
        for (String part : splitTopLevel(inside, ',')) {
            String name = stripIdentifier(part.trim());
            if (!name.isBlank()) {
                columns.add(name);
            }
        }
        return columns;
    }

    private static String stripIdentifier(String value) {
        String text = value == null ? "" : value.trim();
        if (text.length() >= 2 && ((text.startsWith("`") && text.endsWith("`"))
                || (text.startsWith("\"") && text.endsWith("\""))
                || (text.startsWith("[") && text.endsWith("]")))) {
            text = text.substring(1, text.length() - 1);
        }
        return text;
    }

    private static final class TableBuilder {
        private final String name;
        private final List<EvidencePack.ColumnFact> columns = new ArrayList<>();
        private final List<String> primaryKey = new ArrayList<>();
        private final List<EvidencePack.IndexFact> indexes = new ArrayList<>();
        private final String ref;

        private TableBuilder(String name, String ref) {
            this.name = name;
            this.ref = ref;
        }

        private String name() {
            return name;
        }

        private List<EvidencePack.ColumnFact> columns() {
            return columns;
        }

        private List<String> primaryKey() {
            return primaryKey;
        }

        private List<EvidencePack.IndexFact> indexes() {
            return indexes;
        }

        private String ref() {
            return ref;
        }
    }
}
