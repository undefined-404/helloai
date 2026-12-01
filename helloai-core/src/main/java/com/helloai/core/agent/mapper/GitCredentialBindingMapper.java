package com.helloai.core.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.helloai.core.agent.runtime.git.GitCredentialBinding;
import org.apache.ibatis.annotations.Mapper;

/** `G-060` 用户自带 Git 凭证绑定（V162）。 */
@Mapper
public interface GitCredentialBindingMapper extends BaseMapper<GitCredentialBinding> {
}