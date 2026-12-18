package com.helloai.api.controller;

import com.helloai.api.dto.auth.ChangePasswordRequest;
import com.helloai.api.dto.auth.LoginRequest;
import com.helloai.api.dto.auth.LoginResponse;
import com.helloai.api.dto.auth.RegisterRequest;
import com.helloai.api.interceptor.AuthInterceptor;
import com.helloai.common.base.R;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.port.AgentAuthPort;
import com.helloai.core.system.service.AuthService;
import com.helloai.core.system.service.SysConfigService;
import com.helloai.core.system.service.SysPermissionQueryService;
import com.helloai.core.system.service.SysUserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final AgentAuthPort agentAuthPort;
    private final SysUserService sysUserService;
    private final SysPermissionQueryService sysPermissionQueryService;
    private final SysConfigService sysConfigService;

    /** 自助注册默认角色码（最小权限：只读）。 */
    private static final String REGISTER_DEFAULT_ROLE = "GUEST";

    /**
     * 自助注册（BASE-4.5）：**默认关闭**，由 {@code sys_config.auth.register.enabled} 门控。
     *
     * <p>开启后任何人可建号，故注册账号固定绑定 {@link #REGISTER_DEFAULT_ROLE}（只读、零写码），
     * 不开放角色选择；需要更高权限须由管理员通过用户管理开通。</p>
     */
    @PostMapping("/register")
    public R<Void> register(@Valid @RequestBody RegisterRequest req) {
        if (!sysConfigService.isRegisterEnabled()) {
            return R.fail(403, "自助注册未开放，请联系平台管理员开通账号");
        }
        sysUserService.create(req.getUsername(), req.getPassword(), req.getNickname(),
                REGISTER_DEFAULT_ROLE, "自助注册");
        log.info("自助注册成功: username={}, role={}", req.getUsername(), REGISTER_DEFAULT_ROLE);
        return R.ok();
    }

    @PostMapping("/login")
    public R<LoginResponse> login(@Valid @RequestBody LoginRequest req, HttpServletRequest httpReq) {
        return switch (req.getType()) {
            case "admin" -> {
                AuthService.AdminSession session = authService.adminLogin(
                        req.getUsername() != null ? req.getUsername() : "admin", req.getCredential());
                // 记录最后登录信息
                sysUserService.updateLoginInfo(session.id(), httpReq.getRemoteAddr());
                yield R.ok(buildAdminResponse(session));
            }
            case "agent" -> {
                Agent agent = agentAuthPort.validateApiKey(req.getCredential());
                yield R.ok(new LoginResponse(agent.getApiKey(), "agent", agent.getName(),
                        List.of(), List.of()));
            }
            default -> R.fail("登录类型无效，仅支持 admin/agent");
        };
    }

    @PostMapping("/logout")
    public R<Void> logout(@RequestHeader("X-Admin-Token") String token) {
        authService.adminLogout(token);
        return R.ok();
    }

    @PostMapping("/changePassword")
    public R<Void> changePassword(
            @Valid @RequestBody ChangePasswordRequest req,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            HttpServletRequest httpReq) {
        String authType = (String) httpReq.getAttribute(AuthInterceptor.AUTH_TYPE_KEY);
        if (!"admin".equals(authType)) {
            return R.fail(403, "只有管理员账号支持修改密码");
        }
        Long userId = (Long) httpReq.getAttribute(AuthInterceptor.AUTH_ID_KEY);
        sysUserService.changePassword(userId, req.getCurrentPassword(), req.getNewPassword());
        if (token != null && !token.isBlank()) {
            authService.adminLogout(token);
        }
        return R.ok();
    }

    @GetMapping("/me")
    public R<?> me(
            @RequestHeader(value = "X-Admin-Token", required = false) String adminToken,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (adminToken != null && !adminToken.isBlank()) {
            AuthService.AdminSession session = authService.validateAdminToken(adminToken);
            return R.ok(buildAdminResponse(session));
        }
        if (authorization != null && authorization.startsWith("Bearer ")) {
            String apiKey = authorization.substring(7);
            Agent agent = agentAuthPort.validateApiKey(apiKey);
            return R.ok(new LoginResponse(agent.getApiKey(), "agent", agent.getName(),
                    List.of(), List.of()));
        }
        return R.fail(401, "未登录");
    }

    /**
     * 组装 admin 登录响应：附带该用户的权限码与角色码（供前端按权限码过滤菜单）。
     */
    private LoginResponse buildAdminResponse(AuthService.AdminSession session) {
        List<String> permissions = sysPermissionQueryService.listPermissionCode(session.id());
        List<String> roles = sysPermissionQueryService.listRoleCode(session.id());
        return new LoginResponse(session.token(), "admin", session.displayName(), permissions, roles,
                session.mustChangePassword());
    }
}
