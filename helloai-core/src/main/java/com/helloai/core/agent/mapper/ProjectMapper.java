package com.helloai.core.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.agent.runtime.workspace.Project;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * `G-066` 云端项目（V167）。
 *
 * <p>并发首建走 {@code ON CONFLICT (repo_url) WHERE deleted = 0 DO NOTHING} + 回查：
 * 唯一索引是<b>部分索引</b>，冲突目标必须带同样的谓词，否则 PostgreSQL 不匹配该索引。
 * 插入 0 行不是错误，表示「别人先建了」——调用方必须回查并复用同一行。</p>
 */
@Mapper
public interface ProjectMapper extends BaseMapper<Project> {

    @Insert("""
            INSERT INTO project (id, name, repo_url, default_branch, credential_binding_id,
                                 deleted, create_by, update_by, create_time, update_time, remark)
            VALUES (#{id}, #{name}, #{repoUrl}, #{defaultBranch}, #{credentialBindingId},
                    0, '', '', now(), now(), '')
            ON CONFLICT (repo_url) WHERE deleted = 0 DO NOTHING
            """)
    int insertIfAbsent(@Param("id") Long id, @Param("name") String name,
                       @Param("repoUrl") String repoUrl, @Param("defaultBranch") String defaultBranch,
                       @Param("credentialBindingId") Long credentialBindingId);

    @Select("SELECT * FROM project WHERE repo_url = #{repoUrl} AND deleted = 0 LIMIT 1")
    Project selectByRepoUrl(@Param("repoUrl") String repoUrl);
}
