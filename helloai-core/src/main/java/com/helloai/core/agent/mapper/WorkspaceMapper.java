package com.helloai.core.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.agent.runtime.workspace.Workspace;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * `G-066` 项目工作区（V167）。
 *
 * <p>并发首建走 {@code ON CONFLICT (project_id, base_branch) WHERE deleted = 0 DO NOTHING} + 回查：
 * 冲突目标必须带与部分唯一索引一致的谓词。插入 0 行 ⇒ 竞争失败，回查复用同一行
 * （两个任务同时首建不许各 clone 一份）。</p>
 */
@Mapper
public interface WorkspaceMapper extends BaseMapper<Workspace> {

    @Insert("""
            INSERT INTO workspace (id, project_id, base_branch,
                                   deleted, create_by, update_by, create_time, update_time, remark)
            VALUES (#{id}, #{projectId}, #{baseBranch}, 0, '', '', now(), now(), '')
            ON CONFLICT (project_id, base_branch) WHERE deleted = 0 DO NOTHING
            """)
    int insertIfAbsent(@Param("id") Long id, @Param("projectId") Long projectId,
                       @Param("baseBranch") String baseBranch);

    @Select("""
            SELECT * FROM workspace
            WHERE project_id = #{projectId} AND base_branch = #{baseBranch} AND deleted = 0
            LIMIT 1
            """)
    Workspace selectByProjectAndBranch(@Param("projectId") Long projectId,
                                       @Param("baseBranch") String baseBranch);
}
