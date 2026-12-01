package com.helloai.core.agent.runtime.git;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import static org.assertj.core.api.Assertions.assertThat;

/** 远端 git 失败归因：类型优先、认证兜底、消息最后。 */
@DisplayName("GitTransportErrors 归因")
class GitTransportErrorsTest {

    private static class NoRemoteRepositoryException extends RuntimeException {
        NoRemoteRepositoryException(String message) {
            super(message);
        }
    }

    @Test
    @DisplayName("认证失败：类型名命中（NotAuthorized）")
    void classifiesNotAuthorizedByType() {
        assertThat(GitTransportErrors.classify(new RuntimeException("boom", new NotAuthorizedException())))
                .isEqualTo(GitTransportErrors.Kind.AUTH_FAILED);
    }

    @Test
    @DisplayName("仓库不存在：NoRemoteRepository 类型")
    void classifiesRepositoryNotFoundByType() {
        assertThat(GitTransportErrors.classify(new NoRemoteRepositoryException("gone")))
                .isEqualTo(GitTransportErrors.Kind.REPO_NOT_FOUND);
    }

    @Test
    @DisplayName("网络类：DNS / 连接拒绝 / 超时都归 NETWORK（可重试）")
    void classifiesNetworkByType() {
        assertThat(GitTransportErrors.classify(new UnknownHostException("gitee.com")))
                .isEqualTo(GitTransportErrors.Kind.NETWORK);
        assertThat(GitTransportErrors.classify(new ConnectException("refused")))
                .isEqualTo(GitTransportErrors.Kind.NETWORK);
        assertThat(GitTransportErrors.classify(new SocketTimeoutException("timeout")))
                .isEqualTo(GitTransportErrors.Kind.NETWORK);
        assertThat(GitTransportErrors.Kind.NETWORK.nonSelfHealing()).isFalse();
    }

    @Test
    @DisplayName("消息兜底：401 / not authorized / login 页（InvalidPktLen）归认证")
    void classifiesAuthByMessage() {
        assertThat(GitTransportErrors.classify(new RuntimeException("HTTP 401 Unauthorized")))
                .isEqualTo(GitTransportErrors.Kind.AUTH_FAILED);
        assertThat(GitTransportErrors.classify(new RuntimeException("not authorized")))
                .isEqualTo(GitTransportErrors.Kind.AUTH_FAILED);
        assertThat(GitTransportErrors.classify(new RuntimeException("invalid pkt-len")))
                .isEqualTo(GitTransportErrors.Kind.AUTH_FAILED);
    }

    @Test
    @DisplayName("未知异常不误伤：归 UNKNOWN 且允许重试")
    void unknownByDefault() {
        assertThat(GitTransportErrors.classify(new IllegalStateException("weird")))
                .isEqualTo(GitTransportErrors.Kind.UNKNOWN);
        assertThat(GitTransportErrors.classify(null)).isEqualTo(GitTransportErrors.Kind.UNKNOWN);
        assertThat(GitTransportErrors.Kind.UNKNOWN.nonSelfHealing()).isFalse();
    }

    @Test
    @DisplayName("不自愈档位：认证 / 不存在 / 本地策略都不应无限重试")
    void nonSelfHealingKinds() {
        assertThat(GitTransportErrors.Kind.AUTH_FAILED.nonSelfHealing()).isTrue();
        assertThat(GitTransportErrors.Kind.REPO_NOT_FOUND.nonSelfHealing()).isTrue();
        assertThat(GitTransportErrors.Kind.NOT_ALLOWED.nonSelfHealing()).isTrue();
        assertThat(GitTransportErrors.Kind.HOST_MISMATCH.nonSelfHealing()).isTrue();
    }

    /** 仅用于类型名匹配的最小夹具。 */
    private static class NotAuthorizedException extends RuntimeException {
        NotAuthorizedException() {
            super("not authorized");
        }
    }
}