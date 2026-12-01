package com.helloai.core.planner.service.impl;

import com.helloai.common.base.BizException;
import com.helloai.core.planner.entity.RequirementConversation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** G-059 创建任务闸门：确认修改仓库后，必须有成功且仓库匹配的预检。 */
@DisplayName("创建任务 · 仓库预检闸门（G-059）")
class ClarifyFinalizeGitGateTest {

    private static RequirementConversation conversation(String decision, String repo,
                                                       Map<String, Object> preflight) {
        RequirementConversation c = new RequirementConversation();
        c.setGitIntentDecision(decision);
        c.setGitRepoUrl(repo);
        c.setGitPreflight(preflight);
        return c;
    }

    @Test
    @DisplayName("未确认 / 确认否 ⇒ 不拦（非 git 任务）")
    void allowsWhenNotConfirmedOrNo() {
        assertThatCode(() -> ClarifyFinalizeServiceImpl.assertGitPreflightIfNeeded(
                conversation(null, null, null))).doesNotThrowAnyException();
        assertThatCode(() -> ClarifyFinalizeServiceImpl.assertGitPreflightIfNeeded(
                conversation("NO", null, null))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("确认为是 + 预检成功 + 仓库一致 ⇒ 放行")
    void allowsWhenPreflightSucceededForSameRepo() {
        assertThatCode(() -> ClarifyFinalizeServiceImpl.assertGitPreflightIfNeeded(
                conversation("YES", "https://gitee.com/a/r",
                        Map.of("success", true, "repoUrl", "https://gitee.com/a/r"))))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("★确认是 ⇒ 仓库声明透传进任务上下文（repoUrl + startFrom=fresh）")
    void propagatesRepoDeclarationWhenConfirmed() {
        java.util.Map<String, Object> context = new java.util.HashMap<>();
        ClarifyFinalizeServiceImpl.applyGitRepoDeclaration(context,
                conversation("YES", "https://gitee.com/a/r", null));
        assertThatCode(() -> {
        }).doesNotThrowAnyException();
        org.assertj.core.api.Assertions.assertThat(context)
                .containsEntry("repoUrl", "https://gitee.com/a/r")
                .containsEntry("startFrom", "fresh");
    }

    @Test
    @DisplayName("未确认 / 确认否 ⇒ 不写仓库声明（保持普通任务）")
    void doesNotPropagateWhenNotConfirmed() {
        java.util.Map<String, Object> context = new java.util.HashMap<>();
        ClarifyFinalizeServiceImpl.applyGitRepoDeclaration(context, conversation(null, null, null));
        ClarifyFinalizeServiceImpl.applyGitRepoDeclaration(context,
                conversation("NO", "https://gitee.com/a/r", null));
        org.assertj.core.api.Assertions.assertThat(context).isEmpty();
    }

    @Test
    @DisplayName("★确认为是但预检未做 / 失败 ⇒ 拒绝创建任务")
    void rejectsWhenPreflightMissingOrFailed() {
        assertThatThrownBy(() -> ClarifyFinalizeServiceImpl.assertGitPreflightIfNeeded(
                conversation("YES", "https://gitee.com/a/r", null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("预检");
        assertThatThrownBy(() -> ClarifyFinalizeServiceImpl.assertGitPreflightIfNeeded(
                conversation("YES", "https://gitee.com/a/r",
                        Map.of("success", false, "errorKind", "AUTH_FAILED"))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("预检未通过");
    }

    @Test
    @DisplayName("★确认仓库与预检仓库不一致 ⇒ 拒绝（换仓库需重新预检）")
    void rejectsWhenRepoMismatch() {
        assertThatThrownBy(() -> ClarifyFinalizeServiceImpl.assertGitPreflightIfNeeded(
                conversation("YES", "https://gitee.com/a/r1",
                        Map.of("success", true, "repoUrl", "https://gitee.com/a/r2"))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不一致");
    }
}