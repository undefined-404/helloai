package com.helloai.core.agent.runtime.recon;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.agent.mapper.WorkspaceReconMapper;
import com.helloai.core.agent.runtime.git.GitWorkspaceLocator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("RepoReconService（RT-4 缓存）")
class RepoReconServiceTest {

    @TempDir
    Path tempDir;

    private WorkspaceReconMapper mapper;
    private RepoReconScanner scanner;
    private GitWorkspaceLocator locator;
    private ObjectMapper objectMapper;
    private RepoReconService service;

    @BeforeEach
    void setUp() {
        mapper = mock(WorkspaceReconMapper.class);
        scanner = mock(RepoReconScanner.class);
        locator = mock(GitWorkspaceLocator.class);
        objectMapper = new ObjectMapper();
        service = new RepoReconService(mapper, scanner, locator, objectMapper);
    }

    @Test
    @DisplayName("缓存命中 → 直接反序列化，不重扫")
    void cacheHitDoesNotScan() {
        EvidencePack pack = pack("abc", "READY", List.of());
        when(mapper.selectActive(70L, "abc")).thenReturn(row(pack));

        EvidencePack result = service.ensureRecon(70L, "abc");

        assertThat(result.baseSha()).isEqualTo("abc");
        assertThat(result.status()).isEqualTo("READY");
        verify(scanner, never()).scan(any(), anyString());
        verify(mapper, never()).insertIfAbsent(any());
    }

    @Test
    @DisplayName("未命中 → 扫描并落缓存；缓存行保留结构化证据与缺失项")
    void cacheMissScansAndInserts() {
        when(mapper.selectActive(70L, "abc")).thenReturn(null);
        when(locator.workspaceRepoPath(70L)).thenReturn(tempDir);
        EvidencePack pack = pack("abc", "PARTIAL", List.of("未发现 DDL / migration 表结构"));
        when(scanner.scan(tempDir, "abc")).thenReturn(pack);
        when(mapper.insertIfAbsent(any(WorkspaceRecon.class))).thenReturn(1);

        EvidencePack result = service.ensureRecon(70L, "abc");

        assertThat(result).isEqualTo(pack);
        ArgumentCaptor<WorkspaceRecon> captor = ArgumentCaptor.forClass(WorkspaceRecon.class);
        verify(mapper).insertIfAbsent(captor.capture());
        assertThat(captor.getValue().getWorkspaceId()).isEqualTo(70L);
        assertThat(captor.getValue().getBaseSha()).isEqualTo("abc");
        assertThat(captor.getValue().getStatus()).isEqualTo("PARTIAL");
        assertThat(captor.getValue().getMissingJson()).containsExactly("未发现 DDL / migration 表结构");
        assertThat(captor.getValue().getEvidenceJson()).containsKey("tables");
    }

    @Test
    @DisplayName("baseSha 变化 → 不同缓存键，各自扫描")
    void changedBaseShaRescans() {
        when(mapper.selectActive(eq(70L), anyString())).thenReturn(null);
        when(locator.workspaceRepoPath(70L)).thenReturn(tempDir);
        when(mapper.insertIfAbsent(any(WorkspaceRecon.class))).thenReturn(1);
        when(scanner.scan(tempDir, "aaa")).thenReturn(pack("aaa", "READY", List.of()));
        when(scanner.scan(tempDir, "bbb")).thenReturn(pack("bbb", "READY", List.of()));

        EvidencePack first = service.ensureRecon(70L, "aaa");
        EvidencePack second = service.ensureRecon(70L, "bbb");

        assertThat(first.baseSha()).isEqualTo("aaa");
        assertThat(second.baseSha()).isEqualTo("bbb");
        verify(scanner, times(1)).scan(tempDir, "aaa");
        verify(scanner, times(1)).scan(tempDir, "bbb");
    }

    private WorkspaceRecon row(EvidencePack pack) {
        WorkspaceRecon row = new WorkspaceRecon();
        row.setId(1L);
        row.setWorkspaceId(70L);
        row.setBaseSha(pack.baseSha());
        row.setStatus(pack.status());
        row.setMissingJson(pack.missing());
        row.setEvidenceJson(objectMapper.convertValue(pack,
                new TypeReference<Map<String, Object>>() { }));
        return row;
    }

    private static EvidencePack pack(String baseSha, String status, List<String> missing) {
        return new EvidencePack(baseSha, status, missing, List.of(),
                List.of(new EvidencePack.TableFact("order_info",
                        List.of(new EvidencePack.ColumnFact("id", "bigint", false, true)),
                        List.of("id"), List.of(), baseSha + ":db/V1.sql:1")),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    }
}
