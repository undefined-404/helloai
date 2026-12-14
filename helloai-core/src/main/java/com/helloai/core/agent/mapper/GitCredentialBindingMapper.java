package com.helloai.core.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.agent.runtime.git.GitCredentialBinding;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** `G-060` 用户自带 Git 凭证绑定（V162）。 */
@Mapper
public interface GitCredentialBindingMapper extends BaseMapper<GitCredentialBinding> {

    /** GT-14-F2：当前用户绑定的去重仓库地址（owner_id 隔离，排除软删绑定）。 */
    @Select("SELECT DISTINCT repo_url FROM git_credential_binding WHERE owner_id = #{ownerId} AND deleted = 0")
    List<String> selectDistinctRepoUrlsByOwner(@Param("ownerId") Long ownerId);
}