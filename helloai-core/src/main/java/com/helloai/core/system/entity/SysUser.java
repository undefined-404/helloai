package com.helloai.core.system.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.helloai.common.base.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.OffsetDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_user")
public class SysUser extends BaseEntity {

    private String username;
    private String password;
    private String nickname;
    private String status;
    private OffsetDateTime lastLoginTime;
    private String lastLoginIp;
    private String email;
    private String phone;

    /** HRD-2：首次登录强制改密标记：1=必须先修改密码；0/null=正常（V173）。 */
    private Integer mustChangePassword;
}
