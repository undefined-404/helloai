package com.helloai.core.agent.runtime.config;

import com.helloai.common.config.AgentExecutionProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HRD-10：no-progress 检测默认值校准。
 *
 * <p>application.yml 已显式置 true，但 Java 默认构造此前仍是观察期 false ⇒ 默认按
 * runningTimeoutMinutes=10 总时长判超时，会把「慢但在推进」的合法长任务误杀。
 * 此处锁住默认值，防止回退。</p>
 */
@DisplayName("HRD-10 AgentExecutionProperties 默认值")
class AgentExecutionPropertiesDefaultsTest {

    @Test
    @DisplayName("默认启用 no-progress 判据（接管 10 分钟总时长判据）")
    void noProgressDetectionEnforcedByDefault() {
        AgentExecutionProperties p = new AgentExecutionProperties();
        assertThat(p.isNoProgressDetectionEnforced()).isTrue();
        assertThat(p.getNoProgressTimeoutMinutes()).isEqualTo(45);
    }
}