package com.helloai.start.config;

import lombok.extern.slf4j.Slf4j;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Flyway 启动迁移策略：历史库 checksum 漂移时自动 repair 后重试，避免「pull 下来起不来」。
 *
 * <p><b>为什么需要（2026-12-18，HRD-3 打开校验后的直接后果）</b>：{@code validate-on-migrate=true}
 * 会让 Flyway 在 migrate 前把库中 {@code flyway_schema_history} 与仓库现有脚本逐一比对。仓库历史里
 * 存在被改过的已应用迁移（V1 增补 credential_vault、V134 菜单项草稿、V167/V168 等），因此早期
 * 初始化的开发机/老库里记录的是旧 checksum —— 校验一开，这些机器全部启动失败（实测 V1
 * {@code -692775409 → -1864716344}、V134 {@code -546143578 → 1710342014}）。根因在别人电脑的库里，
 * 仓库侧无法改历史脚本（已 apply 迁移不能改，否则新库又与老库分叉），只能在启动时把历史记录
 * 对齐回仓库当前值。</p>
 *
 * <p><b>做法</b>：正常路径与默认策略完全一致（直接 {@code migrate()}）；只有 {@code migrate()}
 * 抛出 {@link FlywayValidateException} 时才调用 {@code repair()} 对齐 {@code flyway_schema_history}
 * （更新 checksum、清理失败记录），随后重试 {@code migrate()}。repair <b>只动 history 表</b>，
 * 不会重跑/补跑任何已应用迁移的 SQL；因此每次自愈都会打 WARN（含原始报错，列出漂移的版本与
 * 两侧 checksum），若漂移实际来自「改过已应用迁移的真实 DDL」，需按日志人工核对后补新迁移。</p>
 *
 * <p><b>严格模式</b>：{@code helloai.flyway.auto-repair-on-validate-failure=false} 时关闭自愈，
 * 校验失败原样抛出让启动失败（生产若要求 checksum 任何变化都阻断，可这样配）。</p>
 *
 * <p><b>与首次迁移失败的区别</b>：非校验类异常（连不上库、SQL 执行失败、迁移命名非法等）不进入
 * repair 分支，原样抛出；repair 后重试仍失败也原样抛出，不吞异常。</p>
 */
@Slf4j
@Configuration
public class FlywayMigrationConfig {

    /** 自愈开关属性名（默认 true；false=校验失败硬失败）。 */
    public static final String AUTO_REPAIR_PROPERTY = "helloai.flyway.auto-repair-on-validate-failure";

    @Bean
    public FlywayMigrationStrategy flywayMigrationStrategy(
            @Value("${helloai.flyway.auto-repair-on-validate-failure:true}") boolean autoRepairOnValidateFailure) {
        return flyway -> migrate(flyway, autoRepairOnValidateFailure);
    }

    /**
     * 先按默认语义 migrate；仅当校验失败且开关打开时 repair 后重试一次。
     */
    static void migrate(Flyway flyway, boolean autoRepairOnValidateFailure) {
        try {
            flyway.migrate();
        } catch (FlywayValidateException e) {
            if (!autoRepairOnValidateFailure) {
                throw e;
            }
            // repair 只改写 flyway_schema_history（对齐 checksum / 清失败行），不执行任何迁移 SQL。
            log.warn("[Flyway] 启动校验未通过（常见于旧库历史迁移 checksum 漂移，或存在中途失败的迁移）。"
                            + "自动 repair 对齐 schema history 后重试 migrate；repair 不改表结构，"
                            + "若漂移来自修改已应用迁移的真实 DDL，请人工核对后补新迁移。原始报错：{}",
                    e.getMessage());
            flyway.repair();
            flyway.migrate();
        }
    }
}
