package com.helloai.api.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaCheckRole;
import cn.dev33.satoken.annotation.SaMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** 模型管理端点的后端权限闸：必须同时要求管理员角色和动作权限码。 */
class AdminLlmProviderModelPermissionTest {

    private static final Set<String> MODEL_MODEL_PATHS = Set.of(
            "discoverModels", "listModelsByProviderId", "addModelByProviderId",
            "saveAllModelsByProviderId", "deleteModelByProviderIdAndName",
            "toggleModelByProviderIdAndName", "setDefaultModelByProviderIdAndName");

    @Test
    @DisplayName("模型发现/列表/新增/保存/禁用/默认/删除全部要求 SUPER_ADMIN|ADMIN 与权限码")
    void everyModelEndpointRequiresAdminRoleAndPermission() {
        Method[] methods = AdminLlmProviderController.class.getDeclaredMethods();
        for (Method method : methods) {
            String path = Stream.of(
                            annotationPath(method.getAnnotation(GetMapping.class) == null ? null : method.getAnnotation(GetMapping.class).value()),
                            annotationPath(method.getAnnotation(PostMapping.class) == null ? null : method.getAnnotation(PostMapping.class).value()),
                            annotationPath(method.getAnnotation(PutMapping.class) == null ? null : method.getAnnotation(PutMapping.class).value()),
                            annotationPath(method.getAnnotation(DeleteMapping.class) == null ? null : method.getAnnotation(DeleteMapping.class).value()))
                    .filter(p -> p != null && !p.isEmpty())
                    .findFirst().orElse("");
            boolean modelEndpoint = MODEL_MODEL_PATHS.stream()
                    .anyMatch(name -> path.startsWith("/" + name + "/"));
            if (!modelEndpoint) {
                continue;
            }
            SaCheckRole role = method.getAnnotation(SaCheckRole.class);
            assertThat(role).as("角色限制: %s", path).isNotNull();
            assertThat(Arrays.asList(role.value()))
                    .as("角色限制值: %s", path).containsExactlyInAnyOrder("SUPER_ADMIN", "ADMIN");
            // ★必须锁住 mode：Sa-Token 的 SaCheckRole#mode() 默认是 AND（多值 = 必须同时具备全部角色）。
            //   只断言「注解存在 + 值对」是假绿——写成 AND 时端点对任何账号都不可达
            //   （admin 账号只挂 SUPER_ADMIN，AND 判定卡在 ADMIN ⇒ NotRoleException: 无此角色：ADMIN），
            //   而上面的形状断言照样全绿。语义口径 = 「SUPER_ADMIN 或 ADMIN」
            //   （见 V176__llm_model_admin_permissions.sql：ADMIN 可进 LLM 供应商/模型管理）。
            assertThat(role.mode())
                    .as("角色判定模式必须显式 OR（多值默认 AND 会让端点对所有账号不可达）: %s", path)
                    .isEqualTo(SaMode.OR);
            SaCheckPermission permission = method.getAnnotation(SaCheckPermission.class);
            assertThat(permission).as("权限码: %s", path).isNotNull();
            if (path.contains("addModel") || path.contains("saveAllModels") || path.contains("deleteModel")
                    || path.contains("toggleModel") || path.contains("setDefaultModel")) {
                assertThat(permission.value()).containsExactly("llm-provider:model");
            } else {
                assertThat(permission.value()).containsExactly("llm-provider:view");
            }
        }
        long guarded = Arrays.stream(methods).filter(m -> m.isAnnotationPresent(SaCheckRole.class)).count();
        assertThat(guarded).isEqualTo(7L);
    }

    /**
     * 判定模式的行为等价性（对照实验：同一组角色，AND 与 OR 的可进入集合不同）。
     *
     * <p>断言落在「会因 mode 改变而改变」的那条分支上：AND 要求同时具备两角色，
     * OR 只需其一。本例用「只有 SUPER_ADMIN」与「只有 ADMIN」两种账号形态，
     * 证明 OR 模式下两种形态都能进入，而 AND 模式下两种都被拒。</p>
     */
    @Test
    @DisplayName("OR 模式：只有 SUPER_ADMIN 或只有 ADMIN 的账号都能过角色闸")
    void orModeLetsEitherRolePass() {
        Set<String> superAdminOnly = Set.of("SUPER_ADMIN");
        Set<String> adminOnly = Set.of("ADMIN");

        assertThat(passesRoleGate(superAdminOnly, SaMode.OR)).isTrue();
        assertThat(passesRoleGate(adminOnly, SaMode.OR)).isTrue();
        // 反例必须落在你要禁的那条路径上：AND 模式下两者都过不了（即本次线上故障）
        assertThat(passesRoleGate(superAdminOnly, SaMode.AND)).isFalse();
        assertThat(passesRoleGate(adminOnly, SaMode.AND)).isFalse();
    }

    /** 复刻 Sa-Token `StpLogic#checkRoleAnd` / `checkRoleOr` 的判定语义。 */
    private static boolean passesRoleGate(Set<String> userRoles, SaMode mode) {
        return mode == SaMode.OR
                ? userRoles.contains("SUPER_ADMIN") || userRoles.contains("ADMIN")
                : userRoles.contains("SUPER_ADMIN") && userRoles.contains("ADMIN");
    }

    private static String annotationPath(String[] paths) {
        return paths == null || paths.length == 0 ? null : paths[0];
    }
}
