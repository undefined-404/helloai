package com.helloai.common.constant;

/**
 * 不确定性「猜错的代价」三档（`SP-9`）。
 *
 * <p><b>本枚举是 impact 值域的唯一定义源</b>：{@code task.entity.Uncertainty}、
 * {@code task.port.UncertaintyDraft}、{@code task.port.UncertaintyView} 的字段值均由此派生。
 * 放在 {@code helloai-common} 是因为拆解侧（planner 域）需要识别，而 planner 不能依赖
 * {@code task.entity}（反向依赖被架构守卫阻断）。</p>
 *
 * <p><b>三档语义（错了以后要付什么代价，不是「有多不确定」）</b>：</p>
 * <ul>
 *   <li>{@link #LOW}：猜错不改变交付结论，可事后修正（如命名、展示顺序）；</li>
 *   <li>{@link #MEDIUM}：猜错会导致局部返工或部分验收不达标（<b>缺省值</b>）；</li>
 *   <li>{@link #HIGH}：猜错会导致整体方向错误、核心验收失败或对外承诺失真。</li>
 * </ul>
 *
 * <p><b>非法 / 缺失值统一回落 {@code MEDIUM}</b>：既不把未标注的缺口当成可放行（LOW），
 * 也不把它升级成必须人工确认（HIGH）；缺省按中等代价保持既有阻塞语义。</p>
 */
public enum UncertaintyImpact {

    /** 低代价：猜错不改变交付结论，可事后修正。 */
    LOW,

    /** 中代价：猜错会导致局部返工或部分验收不达标（缺省值）。 */
    MEDIUM,

    /** 高代价：猜错会导致整体方向错误、核心验收失败或对外承诺失真。 */
    HIGH;

    /** 缺省：未标注 / 非法值统一归到此值。 */
    public static UncertaintyImpact DEFAULT() {
        return MEDIUM;
    }

    /** 是否为合法 impact（null / 空白 / 非法值均为 {@code false}）。 */
    public static boolean isKnown(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String upper = value.trim().toUpperCase();
        for (UncertaintyImpact impact : values()) {
            if (impact.name().equals(upper)) {
                return true;
            }
        }
        return false;
    }

    /** 归一化：合法值返回其 {@code name()}，非法值回落 {@code MEDIUM}。 */
    public static String normalize(String value) {
        return parse(value).name();
    }

    /** 解析：null / 空白 / 非法值回落 {@code MEDIUM}。 */
    public static UncertaintyImpact parse(String value) {
        if (value == null || value.isBlank()) {
            return MEDIUM;
        }
        String upper = value.trim().toUpperCase();
        for (UncertaintyImpact impact : values()) {
            if (impact.name().equals(upper)) {
                return impact;
            }
        }
        return MEDIUM;
    }
}
