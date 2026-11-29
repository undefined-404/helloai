package com.helloai.core.agent.projection;

import com.helloai.common.constant.AgentAccessType;
import com.helloai.common.constant.AgentRole;
import com.helloai.common.constant.AgentStatus;
import com.helloai.core.agent.AgentCapability;
import com.helloai.core.agent.entity.Agent;
import com.helloai.core.agent.port.AgentProfileSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AgentProfileSnapshotProjection} 的两处<b>提供方派生字段</b>单测（`G-055` ① / §7.2 W11）。
 *
 * <p>这个类原本没有单测：字段都是逐项透传、错不了。但两处派生例外一旦错了，
 * <b>没人会在调用点发现</b>——{@code localExecutionCapable} 错了是「任务派给不能执行的
 * Agent」，{@code imageUnderstandable} 错了是「图送进不看图的 reviewer」，
 * 两者都表现为「跑完得了个莫名其妙的结果」。故这两条必须有测试钉住 null 语义，
 * 尤其它们是<b>相反</b>的（一个缺省 true、一个缺省 false）。</p>
 */
@DisplayName("AgentProfileSnapshotProjection 派生字段（G-055 ①）")
class AgentProfileSnapshotProjectionTest {

    private static Agent agent(Map<String, Object> capabilities) {
        Agent agent = new Agent();
        agent.setId(7L);
        agent.setName("reviewer");
        agent.setRole(AgentRole.REVIEWER);
        agent.setAccessType(AgentAccessType.API_KEY_LLM);
        agent.setStatus(AgentStatus.ACTIVE);
        agent.setScore(90);
        agent.setModelType("deepseek");
        agent.setCapabilities(capabilities);
        return agent;
    }

    private static Map<String, Object> caps(Object imageValue) {
        Map<String, Object> map = new HashMap<>();
        if (imageValue != null) {
            map.put(AgentCapability.SUPPORTS_IMAGE_UNDERSTANDING, imageValue);
        }
        return map;
    }

    @Test
    @DisplayName("imageUnderstandable=true：能力位为 true 时快照为 true（图能被送进评审）")
    void shouldProjectImageCapabilityTrue() {
        AgentProfileSnapshot snapshot = AgentProfileSnapshotProjection.toSnapshot(agent(caps(Boolean.TRUE)));

        assertThat(snapshot.imageUnderstandable()).isTrue();
    }

    @Test
    @DisplayName("imageUnderstandable=false：能力位缺失（运营未勾）⇒ false，不凭空放大能力")
    void shouldProjectImageCapabilityFalseWhenAbsent() {
        assertThat(AgentProfileSnapshotProjection.toSnapshot(agent(caps(null))).imageUnderstandable())
                .isFalse();
        assertThat(AgentProfileSnapshotProjection.toSnapshot(agent(null)).imageUnderstandable())
                .isFalse();
    }

    @Test
    @DisplayName("imageUnderstandable：显式 false 恒为 false（撤销勾选后链路必须跟着变）")
    void shouldProjectExplicitCapabilityFalse() {
        assertThat(AgentProfileSnapshotProjection.toSnapshot(agent(caps(Boolean.FALSE)))
                .imageUnderstandable()).isFalse();
    }

    @Test
    @DisplayName("两个派生位 null 语义相反：localExecutionCapable 缺省 true（CLI）/ imageUnderstandable 缺省 false")
    void shouldKeepOppositeNullSemantics() {
        // 「缺省允许本机执行」是既有行为契约 —— 但只对 CLI_CLIENT 成立：
        // API_KEY_LLM 走的是「必须显式 supportsMCP=true」的严格口径（hasLocalExecutionCapability），
        // 故这里必须用 CLI_CLIENT 才验证得出「null ⇒ true」这一侧。
        Agent cli = agent(null);
        cli.setAccessType(AgentAccessType.CLI_CLIENT);
        AgentProfileSnapshot cliSnapshot = AgentProfileSnapshotProjection.toSnapshot(cli);

        AgentProfileSnapshot llmSnapshot = AgentProfileSnapshotProjection.toSnapshot(agent(null));

        // 同一个「capabilities 为空」的输入，两个派生位结论相反：
        // 「缺省允许本机执行」是既有契约，「缺省允许看图」会凭空放大能力
        assertThat(cliSnapshot.localExecutionCapable()).isTrue();
        assertThat(cliSnapshot.imageUnderstandable()).isFalse();
        assertThat(llmSnapshot.imageUnderstandable()).isFalse();
        // API_KEY_LLM 没有 supportsMCP ⇒ 本机执行能力为 false（严格口径，非缺省 true）
        assertThat(llmSnapshot.localExecutionCapable()).isFalse();
    }

    @Test
    @DisplayName("逐项透传字段不被派生逻辑影响（id/name/role/modelType/score）")
    void shouldPassThroughBaseFields() {
        AgentProfileSnapshot snapshot = AgentProfileSnapshotProjection.toSnapshot(agent(caps(Boolean.TRUE)));

        assertThat(snapshot.id()).isEqualTo(7L);
        assertThat(snapshot.name()).isEqualTo("reviewer");
        assertThat(snapshot.role()).isEqualTo(AgentRole.REVIEWER);
        assertThat(snapshot.modelType()).isEqualTo("deepseek");
        assertThat(snapshot.score()).isEqualTo(90);
    }

    @Test
    @DisplayName("null / 空批量：返回空表而非 null（绝不返回 null 的契约）")
    void shouldReturnEmptyListForNullOrEmptyBatch() {
        assertThat(AgentProfileSnapshotProjection.toSnapshots(null)).isEmpty();
        assertThat(AgentProfileSnapshotProjection.toSnapshots(List.of())).isEmpty();
        assertThat(AgentProfileSnapshotProjection.toSnapshot(null)).isNull();
    }

    @Test
    @DisplayName("批量映射逐条带出派生位，null 元素跳过")
    void shouldProjectCapabilityInBatch() {
        Map<String, Object> withImage = caps(Boolean.TRUE);

        List<AgentProfileSnapshot> snapshots = AgentProfileSnapshotProjection.toSnapshots(
                java.util.Arrays.asList(agent(withImage), null, agent(null)));

        assertThat(snapshots).hasSize(2);
        assertThat(snapshots.get(0).imageUnderstandable()).isTrue();
        assertThat(snapshots.get(1).imageUnderstandable()).isFalse();
    }
}