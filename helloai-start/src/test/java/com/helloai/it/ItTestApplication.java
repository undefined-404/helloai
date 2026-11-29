package com.helloai.it;

import com.helloai.HelloAIApplication;
import com.helloai.start.config.CglibCachePolicy;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;

/**
 * B 级集成测试专用启动类（2026-09-29 引入，审计建议 #5）。
 *
 * <p><b>本类现在只剩两件事</b>（2026-11-29 重构后）：<b>排除生产启动类</b>，
 * 以及<b>复用共享装配</b>。不再持有任何注解清单。</p>
 *
 * <p><b>为什么排除 {@link HelloAIApplication}</b>：本类 {@code scanBasePackages=com.helloai}
 * 会把它当普通组件扫入，并连带激活其上的 {@code @EnableScheduling}。生产挂了 3 个
 * {@code @Scheduled} 巡检（OutboxRelayTask 1s / OrphanScanTask 60s /
 * InboxExpireCleanupTask 5min 等），自动触发会与断言竞态（2026-09-29 本机 Docker 实跑暴露：
 * OutboxRelayTask 1s / ExecutionCommandPoller 1s 自动运行）。测试把调度显式交给用例手动调用
 * （如 {@code OutboxRelayTask.relay()}），保证时序可控（协作规约 §25：可控性优先于真实性）。</p>
 *
 * <p><b>为什么排除是整类粒度，而不是排除某个开关</b>：{@code @ComponentScan.Filter} 只能按类/注解
 * 过滤，排不掉单个注解。所以判定标准变成「生产启动类上只允许放<b>绝不能进测试</b>的东西」——
 * 现在只有 {@code @EnableScheduling} 一条，且用它实现 fail-closed：未来往启动类上加的任何
 * 生产专属开关，都会自动随整类被排除，不需要回来改本类。</p>
 *
 * <p><b>共享装配从哪来</b>：{@code @MapperScan} 9 包 / {@code @EnableConfigurationProperties}
 * 3 类 / {@code @EnableAsync} 全部在 {@link com.helloai.start.config.SharedAssemblyConfig}，
 * 由本类的 {@code scanBasePackages} 扫入（同属 {@code com.helloai} 树），与生产拿到的是
 * <b>同一份代码</b>而非复制的副本（CODE_STYLE §47.2：被测装配 == 生产装配）。</p>
 *
 * <p><b>历史教训（本次重构的直接动因）</b>：此前本类有一份与生产主类逐字对齐的注解清单，
 * 注释写着「新增此类时必须同时改两处」。2026-11-04 仍漏改（{@code ContextWindowProperties}
 * 只注册到生产主类）⇒ 40 个 {@code *IT} 全 ERROR、CI 门禁 5 红。靠注释约束等于没有约束
 * （判据 1：规则存在≠全路径强制），故把清单移出，让「漏改」不可能发生。</p>
 */
@SpringBootApplication
@ComponentScan(basePackages = "com.helloai",
        excludeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = HelloAIApplication.class))
public class ItTestApplication {

    static {
        // @SpringBootTest 不经过 main()，所以这里必须自己套用一次 CGLIB 缓存策略，
        // 否则测试与生产在「代理类生成策略」上静默分叉。逻辑只有一份（CglibCachePolicy）。
        CglibCachePolicy.apply();
    }
}