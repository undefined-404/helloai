package com.helloai.core.task.entity;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.helloai.common.constant.UncertaintyImpact;
import com.helloai.common.constant.UncertaintyKind;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 子任务不确定性申报（G-011 显式 JSONB 列 {@code sub_task.uncertainties} 的元素）。
 *
 * <p>kind 四值分级（`TD-7` 由二值扩为四值；**值域唯一定义源 = {@link UncertaintyKind}**，
 * 本类的 {@code KIND_*} 字符串常量只是它的别名，供既有调用方与测试沿用）：
 * <ul>
 *   <li>{@link #KIND_ASSUMPTION}：已申报假设——拆解时做出的推断，执行者可自行验证 /
 *       推翻；审查侧不因该假设的存在而驳回（按「假设是否被产出尊重」核验）；</li>
 *   <li>{@link #KIND_UNCONFIRMED}：待确认缺口——无法由现有信息证实，也**不知去哪查 / 怎么算**，
 *       执行者须先确认再动手，确认不了走既有 BLOCKED 链上报；审查侧核验产出须含验证结论
 *       或上报痕迹；</li>
 *   <li>{@link #KIND_TO_LOOK_UP}：待检索事实——知道去哪儿查（联网 / 附件 / 知识库），
 *       执行者应先检索再动手（`TD-10` ledger 的 {@code facts-to-look-up}）；</li>
 *   <li>{@link #KIND_TO_DERIVE}：待推导事实——知道怎么算 / 怎么推，执行者应先推导再动手
 *       （{@code facts-to-derive}）。</li>
 * </ul>
 * 非法 kind 由落库侧降级 UNCONFIRMED（fail-close，不丢弃——note 为自由文本，
 * 标注本身有信息量；见设计 D3）。空数组=无申报，执行/审查侧零注入。</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class Uncertainty {

    /** 已申报假设（拆解时做出的推断，执行者可自行验证 / 推翻）。 */
    public static final String KIND_ASSUMPTION = UncertaintyKind.ASSUMPTION.name();

    /** 待确认缺口（不知去哪查 / 怎么算，执行者须先确认再动手）。 */
    public static final String KIND_UNCONFIRMED = UncertaintyKind.UNCONFIRMED.name();

    /** 待检索事实（知道去哪查：联网 / 附件 / 知识库；执行者应先检索再动手）。 */
    public static final String KIND_TO_LOOK_UP = UncertaintyKind.TO_LOOK_UP.name();

    /** 待推导事实（知道怎么算 / 怎么推；执行者应先推导再动手）。 */
    public static final String KIND_TO_DERIVE = UncertaintyKind.TO_DERIVE.name();

    /** 低代价（猜错不改变交付结论，可事后修正；`SP-9`）。 */
    public static final String IMPACT_LOW = UncertaintyImpact.LOW.name();

    /** 中代价（猜错导致局部返工或部分验收不达标；`SP-9` 缺省值）。 */
    public static final String IMPACT_MEDIUM = UncertaintyImpact.MEDIUM.name();

    /** 高代价（猜错导致整体方向错误或核心验收失败；`SP-9`）。 */
    public static final String IMPACT_HIGH = UncertaintyImpact.HIGH.name();

    /** 不确定性类别：ASSUMPTION / UNCONFIRMED / TO_LOOK_UP / TO_DERIVE（非法值由落库侧降级 UNCONFIRMED）。 */
    private String kind;

    /** 不确定性描述（自由文本，标注本身有信息量，降级不丢弃）。 */
    private String note;

    /**
     * 缺口引用标签（`TD-11`，形如 {@code U1} / {@code U2}；可空，存量行无此键）。
     *
     * <p>与 {@code task.port.UncertaintyDraft#ref()} 同名同形（该 record 是写入物料，
     * 本类是 JSONB 元素实体，字段名一变即静默改变拆解行为）。语义与约束见那边的说明：
     * <b>只当标签用、不当主键用</b>；{@code acceptancePreconditions} 用它指回缺口原文。
     * {@code @JsonIgnoreProperties(ignoreUnknown = true)} 保证读取存量 JSONB 时不因缺键失败。</p>
     */
    private String ref;

    /**
     * 该缺口**卡住本批哪几条草案**（`TD-13 S2`，本批 1-based 草案序号数组；可空 = 未申报）。
     *
     * <p>与 {@code task.port.UncertaintyDraft#blockedBy()} 同名同形（该 record 是写入物料，
     * 本类是 JSONB 元素实体）。**纯 JSONB 键，零迁移**；{@code @JsonIgnoreProperties} 保证
     * 读取存量行时不因缺键失败。</p>
     *
     * <p><b>为什么不能拿 {@code dependsOn} 代替</b>：{@code dependsOn} 是执行顺序（谁先跑），
     * {@code blockedBy} 是信息缺口的影响范围（谁被卡）。一个缺口可以卡住 3 条彼此无依赖的草案，
     * 一个草案也可以被 2 个不同缺口卡住。把 `blockedBy` 反写成依赖边会造出并不存在的执行顺序。</p>
     */
    private List<Integer> blockedBy;

    /**
     * 猜错该缺口的代价（`SP-9`）：{@code LOW} / {@code MEDIUM} / {@code HIGH}，缺省 {@code MEDIUM}。
     *
     * <p><b>这是「猜错的代价」，不是「有多不确定」</b>：LOW 才允许确认页一键按 ASSUMPTION 放行；
     * MEDIUM / HIGH 保持既有阻塞语义。字段是 JSONB 可选键、零迁移；存量行缺键由 getter
     * 统一回落 {@code MEDIUM}，与拆解侧缺失值的缺省口径一致。</p>
     */
    private String impact = UncertaintyImpact.MEDIUM.name();

    /**
     * 按 ASSUMPTION 放行的理由（`SP-9`）。
     *
     * <p>这是<b>请求专用字段</b>：只从 {@code PUT .../updateDraftByCode} 反序列化，
     * 由服务端写入时间线审计后丢弃，不落 JSONB（{@code WRITE_ONLY} 保证序列化时不出现）。
     * 放行是否合法以服务端暂存区旧值为准，客户端无法通过改包绕过。</p>
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String releaseReason;

    /**
     * 归一化读取：存量 JSONB 缺键、人工编辑传 null、非法值一律回落 {@code MEDIUM}。
     *
     * <p>不交给 Lombok 生成 getter：Jackson 反序列化可能显式写入 null，
     * 而「未标注 = MEDIUM」是跨写入 / 落库 / 读取三段的同一口径，只能在出口收口一次。</p>
     */
    public String getImpact() {
        return UncertaintyImpact.normalize(impact);
    }

    /**
     * 不写 {@code ref} 的便捷构造（`TD-11` 之前的调用方沿用；{@code @AllArgsConstructor}
     * 生成的五参构造与之并存，不冲突）。
     */
    public Uncertainty(String kind, String note) {
        this(kind, note, null, null);
    }

    /** 兼容构造：`SP-9` 之前的调用方与测试沿用（impact 缺省 {@code MEDIUM}）。 */
    public Uncertainty(String kind, String note, String ref, List<Integer> blockedBy) {
        this(kind, note, ref, blockedBy, UncertaintyImpact.MEDIUM.name());
    }

    /** 兼容构造：不含请求专用 {@code releaseReason}（`SP-9` UI 专用字段上线前的调用方沿用）。 */
    public Uncertainty(String kind, String note, String ref, List<Integer> blockedBy, String impact) {
        this(kind, note, ref, blockedBy, impact, null);
    }
}
