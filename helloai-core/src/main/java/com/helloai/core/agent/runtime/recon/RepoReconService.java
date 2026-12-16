package com.helloai.core.agent.runtime.recon;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.common.base.BizException;
import com.helloai.core.agent.mapper.WorkspaceReconMapper;
import com.helloai.core.agent.runtime.git.GitWorkspaceLocator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 仓库证据包服务（`RT-4`）：按 `(workspace_id, base_sha)` 缓存，未命中才做确定性扫描。
 *
 * <p>缓存命中不重扫；base 前进后 baseSha 不同，自然产生新行，旧行保留。服务不调用 LLM、
 * 不占 `workspace_lease`，只读取 base commit 的 Git 对象库（扫描器内部不 checkout）。</p>
 */
@Slf4j
@Service
public class RepoReconService {

    private final WorkspaceReconMapper mapper;
    private final RepoReconScanner scanner;
    private final GitWorkspaceLocator locator;
    private final ObjectMapper objectMapper;

    public RepoReconService(WorkspaceReconMapper mapper, RepoReconScanner scanner,
                            GitWorkspaceLocator locator, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.scanner = scanner;
        this.locator = locator;
        this.objectMapper = objectMapper;
    }

    /**
     * 取得指定 base 的证据包；无缓存时扫描并写入。
     *
     * @throws BizException 仓库目录 / base commit 不可用，或证据包无法落库缓存
     */
    public EvidencePack ensureRecon(Long workspaceId, String baseSha) {
        if (workspaceId == null || baseSha == null || baseSha.isBlank()) {
            throw new BizException("仓库证据包缺少 workspaceId 或 baseSha");
        }
        WorkspaceRecon cached = mapper.selectActive(workspaceId, baseSha);
        if (cached != null) {
            EvidencePack pack = fromRow(cached);
            if (pack != null) {
                log.debug("仓库证据包缓存命中: workspaceId={}, baseSha={}", workspaceId, baseSha);
                return pack;
            }
            log.warn("仓库证据包缓存行无法解析，重新扫描: workspaceId={}, baseSha={}",
                    workspaceId, baseSha);
        }
        Path repoDir = locator.workspaceRepoPath(workspaceId);
        if (repoDir == null || !Files.isDirectory(repoDir)) {
            throw new BizException("仓库工作区目录不存在，无法勘查: workspaceId=" + workspaceId
                    + ", dir=" + repoDir);
        }
        EvidencePack pack;
        try {
            pack = scanner.scan(repoDir, baseSha);
        } catch (RuntimeException e) {
            throw new BizException("仓库证据包扫描失败: " + e.getMessage());
        }
        WorkspaceRecon row = new WorkspaceRecon();
        row.setId(IdWorker.getId());
        row.setWorkspaceId(workspaceId);
        row.setBaseSha(baseSha);
        row.setStatus(pack.status());
        row.setEvidenceJson(toMap(pack));
        row.setMissingJson(pack.missing());
        try {
            int inserted = mapper.insertIfAbsent(row);
            if (inserted == 0) {
                WorkspaceRecon raced = mapper.selectActive(workspaceId, baseSha);
                EvidencePack existing = raced == null ? null : fromRow(raced);
                if (existing != null) {
                    return existing;
                }
            }
        } catch (RuntimeException e) {
            throw new BizException("仓库证据包缓存写入失败: " + e.getMessage());
        }
        log.info("仓库证据包扫描完成: workspaceId={}, baseSha={}, status={}, missing={}",
                workspaceId, baseSha, pack.status(), pack.missing().size());
        return pack;
    }

    private Map<String, Object> toMap(EvidencePack pack) {
        return objectMapper.convertValue(pack, new TypeReference<Map<String, Object>>() { });
    }

    private EvidencePack fromRow(WorkspaceRecon row) {
        if (row.getEvidenceJson() == null) {
            return null;
        }
        try {
            return objectMapper.convertValue(row.getEvidenceJson(), EvidencePack.class);
        } catch (RuntimeException e) {
            log.warn("仓库证据包缓存反序列化失败: workspaceId={}, baseSha={}, err={}",
                    row.getWorkspaceId(), row.getBaseSha(), e.getMessage());
            return null;
        }
    }
}
