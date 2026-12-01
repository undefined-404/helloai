package com.helloai.core.agent.runtime.git;

import com.baomidou.mybatisplus.annotation.TableName;
import com.helloai.common.base.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 用户自带的 Git 凭证绑定（`G-060`，V162）。
 *
 * <p><b>为什么按 repo_url 精确绑定</b>：换仓库不得静默复用旧 token —— 那是跨仓泄露；
 * 解析时 repo 不一致即视为「未绑定」，由前端提示重新绑定。</p>
 *
 * <p>只存 AES 密文（{@code encryptedToken}）；明文仅在签发响应里短暂出现。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("git_credential_binding")
public class GitCredentialBinding extends BaseEntity {

    /** CONVERSATION：绑定到需求会话（ref_id = conversation id）。 */
    public static final String SCOPE_CONVERSATION = "CONVERSATION";

    /** USER：用户默认凭据（ref_id = 0），按 owner + repo 复用。 */
    public static final String SCOPE_USER = "USER";

    private Long ownerId;

    private String scope;

    private Long refId;

    private String repoUrl;

    private String host;

    private String username;

    private String encryptedToken;
}