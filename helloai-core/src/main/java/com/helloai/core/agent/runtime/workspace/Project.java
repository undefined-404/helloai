package com.helloai.core.agent.runtime.workspace;

import com.baomidou.mybatisplus.annotation.TableName;
import com.helloai.common.base.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 云端项目（`G-066` / `GT-14`，V167）：一个归一化 {@code repo_url} 一行。
 *
 * <p>{@code repoUrl} 必须已归一化（去 {@code .git} / host 小写 / 剥尾斜杠 / 协议归一）——
 * 表的唯一索引建在归一化值上，未归一化会建出两行同一仓库。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("project")
public class Project extends BaseEntity {

    private String name;

    private String repoUrl;

    /** 预检解析出的默认分支；解析不出回落 {@code main} 并记 WARN。 */
    private String defaultBranch;

    /** 命中的 V162 git 凭证绑定 id（软引用；无绑定不建档）。 */
    private Long credentialBindingId;
}
