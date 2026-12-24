package com.org.shedlock.scheduler;

import com.org.shedlock.config.ShedlockConfig;
import com.org.shedlock.support.AbstractPostgresIT;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two application contexts with the app's real ShedlockConfig stand in for two nodes. They share
 * nothing but the database, and each test counts how often the job body really runs.
 */
@DisplayName("Two nodes, one job")
class OnlyOneNodeRunsTheJobIT extends AbstractPostgresIT {

    private static ConfigurableApplicationContext contextA;
    private static ConfigurableApplicationContext contextB;
    private static Jobs nodeA;
    private static Jobs nodeB;

    @BeforeAll
    static void startTwoNodes() {
        contextA = startNode();
        contextB = startNode();
        nodeA = contextA.getBean(Jobs.class);
        nodeB = contextB.getBean(Jobs.class);
    }

    @AfterAll
    static void stopNodes() {
        contextA.close();
        contextB.close();
    }

    @Test
    @DisplayName("both nodes fire at the same moment: the job runs once per tick")
    void sameTickRunsOnce() {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(contextA.getBean(DataSource.class));

        for (int tick = 1; tick <= 20; tick++) {
            AtomicInteger runs = new AtomicInteger();
            CyclicBarrier sameMoment = new CyclicBarrier(2);

            CompletableFuture.allOf(
                    CompletableFuture.runAsync(() -> { await(sameMoment); nodeA.heldAtLeast10s(runs::incrementAndGet); }),
                    CompletableFuture.runAsync(() -> { await(sameMoment); nodeB.heldAtLeast10s(runs::incrementAndGet); })
            ).join();

            assertThat(runs).as("runs in tick %d", tick).hasValue(1);

            // jump to the next tick instead of waiting for lockAtLeastFor to pass
            jdbcTemplate.update("UPDATE shedlock SET lock_until = timezone('utc', now()) WHERE name = 'heldAtLeast10s'");
        }
    }

    @Test
    @DisplayName("a node that fires late repeats a short job, unless lockAtLeastFor still holds the lock")
    void lockAtLeastForStopsTheLateNode() {
        AtomicInteger runs = new AtomicInteger();
        nodeA.releasedAtOnce(runs::incrementAndGet);
        nodeB.releasedAtOnce(runs::incrementAndGet);
        assertThat(runs).as("without lockAtLeastFor").hasValue(2);

        runs.set(0);
        nodeA.heldAtLeast10sLate(runs::incrementAndGet);
        nodeB.heldAtLeast10sLate(runs::incrementAndGet);
        assertThat(runs).as("with lockAtLeastFor").hasValue(1);
    }

    @Test
    @DisplayName("a node dies while holding the lock: the other one takes over after lockAtMostFor")
    void deadNodeBlocksTheJobOnlyUntilLockAtMostFor() {
        // a killed process never unlocks, so take node A's lock and simply forget it
        assertThat(contextA.getBean(JdbcTemplateLockProvider.class).lock(new LockConfiguration(
                Instant.now(), "deadNode", Duration.ofSeconds(3), Duration.ZERO))).isPresent();

        AtomicInteger runs = new AtomicInteger();
        nodeB.deadNode(runs::incrementAndGet);
        assertThat(runs).as("lock of the dead node still valid").hasValue(0);

        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            nodeB.deadNode(runs::incrementAndGet);
            assertThat(runs).as("lock expired").hasPositiveValue();
        });
    }

    @Test
    @DisplayName("a job that outlives lockAtMostFor runs on both nodes at the same time")
    void jobThatOutlivesItsLockRunsTwice() {
        // Each run waits inside the job body for the other one: both get out only if they overlap.
        CountDownLatch bothInside = new CountDownLatch(2);
        Runnable slowJob = () -> {
            bothInside.countDown();
            await(bothInside);
        };

        CompletableFuture<Void> slowRunOnA = CompletableFuture.runAsync(() -> nodeA.outlivesItsLock(slowJob));
        Awaitility.await().until(() -> bothInside.getCount() == 1);

        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> {
            nodeB.outlivesItsLock(slowJob);
            return bothInside.getCount() == 0;
        });
        slowRunOnA.join();
    }

    private static ConfigurableApplicationContext startNode() {
        return new SpringApplicationBuilder(Node.class)
                .web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword());
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the other node never entered the job");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
    @Import({ShedlockConfig.class, SimpleMeterRegistry.class, Jobs.class})
    static class Node {
    }

    /** One job per lock setting. The test passes the job body in, so that it can see it run. */
    static class Jobs {

        @SchedulerLock(name = "heldAtLeast10s", lockAtMostFor = "30s", lockAtLeastFor = "10s")
        public void heldAtLeast10s(Runnable body) {
            body.run();
        }

        @SchedulerLock(name = "heldAtLeast10sLate", lockAtMostFor = "30s", lockAtLeastFor = "10s")
        public void heldAtLeast10sLate(Runnable body) {
            body.run();
        }

        @SchedulerLock(name = "releasedAtOnce", lockAtMostFor = "30s", lockAtLeastFor = "0s")
        public void releasedAtOnce(Runnable body) {
            body.run();
        }

        @SchedulerLock(name = "deadNode", lockAtMostFor = "3s", lockAtLeastFor = "0s")
        public void deadNode(Runnable body) {
            body.run();
        }

        @SchedulerLock(name = "outlivesItsLock", lockAtMostFor = "1s", lockAtLeastFor = "0s")
        public void outlivesItsLock(Runnable body) {
            body.run();
        }
    }
}
