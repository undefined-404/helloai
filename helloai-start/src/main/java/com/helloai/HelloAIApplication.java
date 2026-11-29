package com.helloai;

import com.helloai.start.config.CglibCachePolicy;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 生产启动类。
 *
 * <p><b>只留两条东西</b>，其余装配一律移出（2026-11-29 重构）：</p>
 * <ol>
 *   <li>{@code @EnableScheduling}——<b>生产专属、必须与测试差异化</b>的开关。集成测试禁用调度
 *       （把时序交给用例手动触发），因此它绝不能下沉到共享配置类里。</li>
 *   <li>{@code main()}——容器入口，顺带在 Spring 启动前套用 CGLIB 缓存策略。</li>
 * </ol>
 *
 * <p>移出去的四条（{@code @MapperScan} 9 包 / {@code @EnableConfigurationProperties} 3 类 /
 * {@code @EnableAsync} / {@code cglib.cache.classes} 默认值）在生产与测试两侧要求完全一致，
 * 统一收敛到 {@link com.helloai.start.config.SharedAssemblyConfig} 与 {@link CglibCachePolicy}。
 * 原先是两份逐字复制的注解清单，已因漏改分叉过一次（新增 {@code ContextWindowProperties}
 * 只注册到本类 ⇒ 40 个 {@code *IT} 全 ERROR）。</p>
 *
 * <p><b>为什么本类不能再承担共享装配</b>：{@code ItTestApplication} 为了让测试上下文里
 * 没有 {@code @EnableScheduling}，必须把本类整个从扫描中排除（{@code excludeFilters}，
 * 见该类注释）；排除是整类粒度，本类上的任何注解都会跟着一起被排掉。把共享装配留在本类，
 * 测试侧就只能再抄一份清单来补偿——这正是分叉的入口。</p>
 */
@SpringBootApplication(scanBasePackages = "com.helloai")
@EnableScheduling
public class HelloAIApplication {

    public static void main(String[] args) {
        // CGLIB 类缓存策略（JVM 系统属性，只能在这里或命令行给；写在 yml 里不生效）。
        // 取值语义与背景见 CglibCachePolicy 类注释。
        CglibCachePolicy.apply();
        SpringApplication.run(HelloAIApplication.class, args);
    }
}