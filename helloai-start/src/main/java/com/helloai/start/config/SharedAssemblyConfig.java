package com.helloai.start.config;

import com.helloai.common.config.AgentProviderProperties;
import com.helloai.common.config.ContextWindowProperties;
import com.helloai.common.config.KbProperties;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * 生产与集成测试共用的跨模块装配入口（2026-11-29 引入）。
 *
 * <p><b>为什么单独成类，而不是写在启动类上</b>：本类承载的四条装配在生产
 * <code>HelloAIApplication</code> 与测试 {@code ItTestApplication} 里要求<b>完全一致</b>。
 * 此前它们是两份逐字复制的注解清单——「同一事实双写必分叉」，且已经分叉过一次：
 * 新增 {@code ContextWindowProperties} 时只注册到生产主类、测试类漏改，40 个 {@code *IT}
 * 全 ERROR、CI 门禁 5 红（2026-11-04 实测）。注释里写着「新增此类时必须同时改两处」，
 * 但靠注释约束等于没有约束（判据 1：规则存在≠全路径强制）。抽成唯一事实源后，
 * 「漏改」在物理上不可能发生。</p>
 *
 * <p><b>留在这里的四条，判据是「差异为零」</b>：</p>
 * <ul>
 *   <li>{@code @MapperScan} 9 包——被测 Mapper 与生产 Mapper 必须同一套；</li>
 *   <li>{@code @EnableConfigurationProperties} 3 类——无 {@code @Component} 的
 *       {@code @ConfigurationProperties} 只靠显式注册成 Bean，测试漏一个即上下文加载失败；</li>
 *   <li>{@code @EnableAsync(proxyTargetClass = true)}——异步执行器语义（CGLIB 代理）
 *       与生产一致，否则 {@code @Async} 自调用等边界行为不可比；</li>
 *   <li>（{@code cglib.cache.classes} 不是 Spring 配置，见 {@link CglibCachePolicy}。）</li>
 * </ul>
 *
 * <p><b>不在这里的两条，判据是「必须差异化」</b>：{@code @EnableScheduling} 留在生产启动类
 * （测试禁用调度，把时序交给用例手动触发），由 {@code ItTestApplication} 用
 * {@code excludeFilters} 排除整个 {@code HelloAIApplication} 来兑现——排除整个类而非某个
 * 开关类，是为了让它未来新增的任何生产专属注解都不会漏进测试上下文（fail-closed）。</p>
 *
 * <p><b>落点</b>：{@code helloai-start} 是唯一的组装层（依赖 core/api/job/mq），
 * 与 {@link MyBatisPlusConfig}、{@code AppEventExecutorConfig} 等同层同包。</p>
 *
 * <p><b>守卫</b>：{@code scripts/shell/verify-bootstrap-assembly.sh} 断言这三条注解在
 * 全仓 main 源码中<b>恰好各一处</b>、且<b>不在任何启动类上</b>。</p>
 */
@Configuration
@EnableConfigurationProperties({AgentProviderProperties.class, KbProperties.class,
        ContextWindowProperties.class})
@MapperScan({
        "com.helloai.core.agent.mapper",
        "com.helloai.core.agent.session.mapper",
        "com.helloai.core.agent.quality.mapper",
        "com.helloai.core.task.mapper",
        "com.helloai.core.task.workflow.mapper",
        "com.helloai.core.review.mapper",
        "com.helloai.core.system.mapper",
        "com.helloai.core.planner.mapper",
        "com.helloai.core.planner.memory.mapper"
})
@EnableAsync(proxyTargetClass = true)
public class SharedAssemblyConfig {
}