package com.helloai.core.agent.runtime.recon;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.agent.runtime.git.RepoTreeReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 单次 Recon 的只读扫描上下文（`RT-4`）：base commit 文件树 + 文本读取 + 引用拼装。
 *
 * <p>只提供确定性读取；不解析业务语义。文件读取异常记 WARN 后返回 null，避免单个坏文件
 * 阻断整包证据；真正的仓库 / base 不存在在进入本上下文前已经 fail-close。</p>
 */
record RepoReconContext(Path repoDir, String baseSha, RepoTreeReader.TreeSnapshot snapshot,
                        RepoTreeReader treeReader) {

    private static final Logger log = LoggerFactory.getLogger(RepoReconContext.class);

    String read(String path) {
        try {
            return treeReader.readText(repoDir, baseSha, path);
        } catch (RuntimeException e) {
            log.warn("读取仓库文件失败（跳过）: path={}, err={}", path, e.getMessage());
            return null;
        }
    }

    JsonNode readJson(String path, ObjectMapper mapper) {
        String text = read(path);
        if (text == null) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(text);
            return node == null || node.isNull() ? null : node;
        } catch (Exception e) {
            log.warn("JSON 解析失败: path={}, err={}", path, e.getMessage());
            return null;
        }
    }

    String ref(String path, int line) {
        return baseSha + ":" + path + ":" + Math.max(1, line);
    }

    static List<String> limit(List<String> values, int max) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        return List.copyOf(values.subList(0, Math.min(values.size(), max)));
    }

    static List<String> keys(JsonNode node) {
        if (node == null || !node.isObject()) {
            return List.of();
        }
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    static int lineAt(String text, int index) {
        if (text == null || index <= 0) {
            return 1;
        }
        int line = 1;
        int safe = Math.min(index, text.length());
        for (int i = 0; i < safe; i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    static int lineOf(String text, String needle) {
        if (text == null || needle == null || needle.isEmpty()) {
            return 1;
        }
        int index = text.indexOf(needle);
        return index < 0 ? 1 : lineAt(text, index);
    }

    static int lineCount(String text) {
        return text == null || text.isEmpty() ? 1 : text.split("\\R", -1).length;
    }

    static String baseName(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    static String dirOf(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }
}
