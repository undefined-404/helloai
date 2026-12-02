package com.helloai.core.task.entity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.helloai.core.planner.entity.UncertaintyDraftListTypeHandler;
import com.helloai.core.task.port.UncertaintyDraft;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * `SP-9`：impact 是 JSONB 可选键，存量行缺键必须按 `MEDIUM` 读取；写入侧要能原样保真。
 *
 * <p>两条路径都要钉住：执行期实体 {@link Uncertainty}（`sub_task.uncertainties`）与草案物料
 * {@link UncertaintyDraft}（`task_plan_draft.uncertainties`）。它们是两个独立 TypeHandler，
 * 只测其中一条会让另一条在存量行上返回 {@code null}。</p>
 */
@DisplayName("SP-9 不确定性 impact JSONB 缺省与保真")
class UncertaintyJsonbDefaultTest {

    @Test
    @DisplayName("实体 JSONB：存量行无 impact ⇒ 读取回落 MEDIUM；显式 HIGH ⇒ 原样保留")
    @SuppressWarnings("unchecked")
    void shouldReadEntityImpactWithMediumDefault() {
        UncertaintyListTypeHandler handler = new UncertaintyListTypeHandler(List.class);

        List<Uncertainty> legacy = (List<Uncertainty>) handler.parse(
                "[{\"kind\":\"UNCONFIRMED\",\"note\":\"存量缺口\"}]");
        List<Uncertainty> explicit = (List<Uncertainty>) handler.parse(
                "[{\"kind\":\"UNCONFIRMED\",\"note\":\"高代价缺口\",\"impact\":\"HIGH\"}]");

        assertThat(legacy).hasSize(1);
        assertThat(legacy.get(0).getImpact()).isEqualTo("MEDIUM");
        assertThat(explicit.get(0).getImpact()).isEqualTo("HIGH");
    }

    @Test
    @DisplayName("草案 JSONB：模型未写 impact ⇒ MEDIUM；非法值 ⇒ MEDIUM；合法值原样保留")
    @SuppressWarnings("unchecked")
    void shouldNormalizeDraftImpactOnParse() {
        UncertaintyDraftListTypeHandler handler = new UncertaintyDraftListTypeHandler(List.class);

        List<UncertaintyDraft> parsed = (List<UncertaintyDraft>) handler.parse(
                "[{\"kind\":\"UNCONFIRMED\",\"note\":\"未标注\"},"
                        + "{\"kind\":\"UNCONFIRMED\",\"note\":\"非法\",\"impact\":\"CRITICAL\"},"
                        + "{\"kind\":\"UNCONFIRMED\",\"note\":\"低代价\",\"impact\":\"low\"}]");

        assertThat(parsed).extracting(UncertaintyDraft::impact)
                .containsExactly("MEDIUM", "MEDIUM", "LOW");
    }

    @Test
    @DisplayName("releaseReason：请求可反序列化，写 JSONB 时不得落库")
    void shouldAcceptReleaseReasonButNeverPersistIt() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        Uncertainty parsed = mapper.readValue(
                "{\"kind\":\"ASSUMPTION\",\"note\":\"放行后假设\",\"impact\":\"LOW\","
                        + "\"releaseReason\":\"展示顺序可事后修正\"}",
                Uncertainty.class);
        assertThat(parsed.getReleaseReason()).isEqualTo("展示顺序可事后修正");

        Uncertainty withReason = new Uncertainty("ASSUMPTION", "放行后假设", "U1", null, "LOW");
        withReason.setReleaseReason("展示顺序可事后修正");
        assertThat(mapper.writeValueAsString(withReason)).doesNotContain("releaseReason");
    }
}
