package com.helloai.start.config;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.CoreErrorCode;
import org.flywaydb.core.api.ErrorDetails;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 旧库 checksum 漂移自愈策略：只有校验失败才 repair 并重试一次，其余路径与默认 Flyway 行为一致。
 */
@DisplayName("FlywayMigrationConfig：旧库 checksum 漂移自动 repair 后重试")
class FlywayMigrationConfigTest {

    private static FlywayValidateException validateFailure() {
        return new FlywayValidateException(
                new ErrorDetails(CoreErrorCode.VALIDATE_ERROR,
                        "Migration checksum mismatch for migration version 1"),
                "Validate failed: Migrations have failed validation");
    }

    @Test
    @DisplayName("健康库：只 migrate，不触发 repair")
    void healthyDatabase_migratesWithoutRepair() {
        Flyway flyway = mock(Flyway.class);

        FlywayMigrationConfig.migrate(flyway, true);

        verify(flyway, times(1)).migrate();
        verify(flyway, never()).repair();
        verifyNoMoreInteractions(flyway);
    }

    @Test
    @DisplayName("校验失败：先 repair 对齐 history，再重试 migrate，且顺序为 migrate→repair→migrate")
    void validateFailure_repairsThenRetriesMigrate() {
        Flyway flyway = mock(Flyway.class);
        when(flyway.migrate()).thenThrow(validateFailure()).thenReturn(null);

        FlywayMigrationConfig.migrate(flyway, true);

        InOrder order = inOrder(flyway);
        order.verify(flyway).migrate();
        order.verify(flyway).repair();
        order.verify(flyway).migrate();
        verifyNoMoreInteractions(flyway);
    }

    @Test
    @DisplayName("repair 后仍失败：异常原样抛出，不吞掉（不能假装自愈成功）")
    void stillFailingAfterRepair_propagates() {
        Flyway flyway = mock(Flyway.class);
        FlywayException retryFailure = new FlywayException("migration V179 failed");
        when(flyway.migrate()).thenThrow(validateFailure()).thenThrow(retryFailure);

        assertThatThrownBy(() -> FlywayMigrationConfig.migrate(flyway, true))
                .isSameAs(retryFailure);

        verify(flyway, times(1)).repair();
        verify(flyway, times(2)).migrate();
        verifyNoMoreInteractions(flyway);
    }

    @Test
    @DisplayName("非校验类异常（连接/SQL 失败）：不进入 repair 分支")
    void nonValidateFailure_doesNotRepair() {
        Flyway flyway = mock(Flyway.class);
        FlywayException connectionLost = new FlywayException("connection refused");
        when(flyway.migrate()).thenThrow(connectionLost);

        assertThatThrownBy(() -> FlywayMigrationConfig.migrate(flyway, true))
                .isSameAs(connectionLost);

        verify(flyway, never()).repair();
        verify(flyway, times(1)).migrate();
        verifyNoMoreInteractions(flyway);
    }

    @Test
    @DisplayName("关闭自愈时：校验失败原样抛出，不 repair")
    void autoRepairDisabled_propagatesValidateFailureWithoutRepair() {
        Flyway flyway = mock(Flyway.class);
        FlywayValidateException failure = validateFailure();
        when(flyway.migrate()).thenThrow(failure);

        assertThatThrownBy(() -> FlywayMigrationConfig.migrate(flyway, false))
                .isSameAs(failure);

        verify(flyway, never()).repair();
        verify(flyway, times(1)).migrate();
        verifyNoMoreInteractions(flyway);
    }

    @Test
    @DisplayName("Bean 入口：默认开启自愈；关闭时原样失败（开关穿透到策略）")
    void beanWiresStrategyWithFlag() {
        FlywayMigrationConfig config = new FlywayMigrationConfig();

        Flyway healed = mock(Flyway.class);
        when(healed.migrate()).thenThrow(validateFailure()).thenReturn(null);
        FlywayMigrationStrategy tolerant = config.flywayMigrationStrategy(true);
        tolerant.migrate(healed);
        verify(healed, times(1)).repair();
        verify(healed, times(2)).migrate();

        Flyway strictFlyway = mock(Flyway.class);
        when(strictFlyway.migrate()).thenThrow(validateFailure());
        FlywayMigrationStrategy strict = config.flywayMigrationStrategy(false);
        assertThatThrownBy(() -> strict.migrate(strictFlyway))
                .isInstanceOf(FlywayValidateException.class);
        verify(strictFlyway, never()).repair();
    }
}
