package com.org.shedlock.config;

import com.org.shedlock.scheduler.CleanupScheduler;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;

/** Checks on the lock settings in application.yml. None of them reaches the database. */
@DisplayName("ShedlockConfig with application.yml")
class ShedlockConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(ShedlockConfig.class)
            .withBean(CleanupScheduler.class)
            .withBean(SimpleMeterRegistry.class)
            .withBean(DataSource.class, () -> mock(DataSource.class));

    @Test
    @DisplayName("fixed-rate jobs release their lock before their own next run")
    void lockAtLeastForIsShorterThanTheFixedRate() {
        runner.run(context -> {
            ShedlockProperties properties = context.getBean(ShedlockProperties.class);
            assertThat(properties.getCleanup().getLockAtLeastFor())
                    .isLessThan(Duration.ofMillis(properties.getCleanup().getFixedRateMs()));
            assertThat(properties.getCustomLock().getLockAtLeastFor())
                    .isLessThan(Duration.ofMillis(properties.getCustomLock().getFixedRateMs()));
        });
    }

    @Test
    @DisplayName("the lock meters exist from startup under the configured lock name")
    void metersFollowTheConfiguredLockName() {
        runner.withPropertyValues("shedlock.report.lock-name=nightlyReport").run(context ->
                assertThat(context.getBean(MeterRegistry.class).find("shedlock.lock.acquired")
                        .tag("lock.name", "nightlyReport").counter()).isNotNull());
    }

    @Test
    @DisplayName("cleanup locks through KeepAliveLockProvider, which refuses a lockAtMostFor under 30 s")
    void cleanupUsesTheKeepAliveProvider() {
        runner.withPropertyValues("shedlock.cleanup.lock-at-most-for=29s", "shedlock.cleanup.lock-at-least-for=1s")
                .run(context -> assertThatIllegalArgumentException()
                        .isThrownBy(context.getBean(CleanupScheduler.class)::runDataCleanup)
                        .withMessageContaining("KeepAliveLockProvider"));
    }
}
