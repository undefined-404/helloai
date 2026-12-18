package com.helloai.api.interceptor;

import com.helloai.common.base.BizException;
import com.helloai.core.agent.port.AgentAuthPort;
import com.helloai.core.system.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * HRD-2：默认管理员首次登录强制改密的后端守门。
 *
 * <p>登录响应只给前端提示；真正的拦截在拦截器：mustChangePassword=true 时除改密 / 登出 / me
 * 外一律 403，不能靠前端跳过。</p>
 */
@DisplayName("HRD-2: AuthInterceptor 强制改密守门")
class AuthInterceptorForcedPasswordChangeTest {

    private static AuthService authService(boolean mustChange) {
        AuthService authService = mock(AuthService.class);
        when(authService.authenticateAdmin("tok"))
                .thenReturn(new AuthService.AdminSession("tok", 1L, "admin", "管理员", mustChange));
        return authService;
    }

    private static HttpServletRequest adminRequest(String uri) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getHeader("X-Admin-Token")).thenReturn("tok");
        when(request.getRequestURI()).thenReturn(uri);
        when(request.getContextPath()).thenReturn("");
        return request;
    }

    @Test
    @DisplayName("★ mustChangePassword=true：业务接口 403，改密 / 登出 / me 放行")
    void forcedChangeBlocksBusinessEndpointsButAllowsPasswordChange() {
        AuthInterceptor interceptor = new AuthInterceptor(authService(true), mock(AgentAuthPort.class));

        assertDoesNotThrow(() -> interceptor.preHandle(
                adminRequest("/api/auth/changePassword"), null, null));
        assertDoesNotThrow(() -> interceptor.preHandle(
                adminRequest("/api/auth/logout"), null, null));
        assertDoesNotThrow(() -> interceptor.preHandle(
                adminRequest("/api/auth/me"), null, null));

        BizException blocked = assertThrows(BizException.class, () -> interceptor.preHandle(
                adminRequest("/api/tasks"), null, null));
        org.junit.jupiter.api.Assertions.assertEquals(403, blocked.getCode());
        org.junit.jupiter.api.Assertions.assertTrue(blocked.getMessage().contains("修改密码"));
    }

    @Test
    @DisplayName("mustChangePassword=false：业务接口正常放行；旧 4 参 AdminSession 构造器默认可放行")
    void normalSessionIsNotBlocked() {
        AuthInterceptor interceptor = new AuthInterceptor(authService(false), mock(AgentAuthPort.class));
        assertDoesNotThrow(() -> interceptor.preHandle(adminRequest("/api/tasks"), null, null));

        AuthService legacy = mock(AuthService.class);
        when(legacy.authenticateAdmin("tok"))
                .thenReturn(new AuthService.AdminSession("tok", 1L, "admin", "管理员"));
        AuthInterceptor legacyInterceptor = new AuthInterceptor(legacy, mock(AgentAuthPort.class));
        assertDoesNotThrow(() -> legacyInterceptor.preHandle(adminRequest("/api/tasks"), null, null));
    }
}
