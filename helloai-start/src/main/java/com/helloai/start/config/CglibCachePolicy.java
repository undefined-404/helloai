package com.helloai.start.config;

/**
 * CGLIB 类缓存开关的<b>唯一</b>设置点（2026-11-29 引入）。
 *
 * <p><b>为什么必须抽出来</b>：{@code cglib.cache.classes} 是 JVM 系统属性、不是 Spring 配置项
 * （Spring 不把配置项反射成系统属性），所以只能由 Java 代码在 Spring 启动<b>之前</b>设置。
 * 这段逻辑此前在生产 {@code HelloAIApplication.main()} 与测试 {@code ItTestApplication}
 * 的 {@code static} 块里各写了一份（测试那份要 static 块，因为 {@code @SpringBootTest} 不调 main）。
 * 两份一旦有一处被改（比如某次排障临时改成 {@code true} 忘了改回），生产与测试的代理类
 * 生成策略就静默分叉——而它恰恰是「异常退出后 cglib cache item 加载失败」的开关。</p>
 *
 * <p><b>调用方</b>：生产在 {@code main()} 里、测试在 {@code static} 块里各调用一次。
 * 调用点必须是「早于 Spring 启动」，所以本类只提供静态方法、不做 Bean。</p>
 *
 * <p><b>取值语义</b>：{@code false}（默认，本类设定值）每次启动重新生成代理类，多花 ~2s，
 * 但 {@code kill -9} / OOM / 断电后不会残留损坏缓存；{@code true} 启动更快，但偶发
 * {@code Unable to load cache item}，需先清 {@code %TEMP%\cglib*} 才能启动。
 * 外部已显式设置时不覆盖——命令行/IDEA VM options/Docker {@code JAVA_TOOL_OPTIONS} 优先。</p>
 *
 * <p>背景：spring-ai 1.x + spring-boot 3.4 + McpAuthFilterConfig 的 CGLIB 增强；
 * 详见项目 memory「Spring Boot CGLIB 缓存污染诊断与修复」。</p>
 */
public final class CglibCachePolicy {

    /** 系统属性名。改动此处等于改全仓唯一来源。 */
    public static final String PROPERTY = "cglib.cache.classes";

    private CglibCachePolicy() {
    }

    /**
     * 未显式设置时兜底为 {@code false}（重新生成代理类，规避异常退出后的缓存损坏）。
     * 幂等：已设置过则原值不动，重复调用无副作用。
     */
    public static void apply() {
        if (System.getProperty(PROPERTY) == null) {
            System.setProperty(PROPERTY, "false");
        }
    }
}