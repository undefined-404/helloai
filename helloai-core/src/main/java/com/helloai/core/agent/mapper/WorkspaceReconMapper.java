package com.helloai.core.agent.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.agent.runtime.recon.WorkspaceRecon;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

/**
 * `RT-4` 仓库证据包缓存（V172）。
 *
 * <p>读取用 LambdaQueryWrapper（实体上已声明 JSONB typeHandler，避免自定义 select 的
 * 结果映射漏处理器）；写入用显式 ON CONFLICT DO NOTHING，保证同一 (workspace, baseSha)
 * 并发扫描只留一行。</p>
 */
@Mapper
public interface WorkspaceReconMapper extends BaseMapper<WorkspaceRecon> {

    default WorkspaceRecon selectActive(Long workspaceId, String baseSha) {
        return selectOne(new LambdaQueryWrapper<WorkspaceRecon>()
                .eq(WorkspaceRecon::getWorkspaceId, workspaceId)
                .eq(WorkspaceRecon::getBaseSha, baseSha)
                .last("LIMIT 1"));
    }

    @Insert("""
            INSERT INTO workspace_recon
                (id, workspace_id, base_sha, status, evidence_json, missing_json,
                 deleted, create_by, update_by, create_time, update_time, remark)
            VALUES (#{id}, #{workspaceId}, #{baseSha}, #{status},
                    #{evidenceJson,typeHandler=com.helloai.core.shared.handler.PgJsonbTypeHandler},
                    #{missingJson,typeHandler=com.helloai.core.shared.handler.PgJsonbTypeHandler},
                    0, '', '', now(), now(), '')
            ON CONFLICT (workspace_id, base_sha) WHERE deleted = 0 DO NOTHING
            """)
    int insertIfAbsent(WorkspaceRecon row);
}
