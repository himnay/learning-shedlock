package com.org.shedlock.scheduler;

import com.org.shedlock.config.LockNames;
import com.org.shedlock.support.AbstractPostgresIT;

import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.SimpleLock;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * While somebody else holds a scheduler's lock, its job must not run. The log line written by the
 * job body is the evidence: looking at the lock row alone would not notice a job that ran anyway.
 */
@SpringBootTest
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("A held lock stops the job")
class HeldLockStopsJobIT extends AbstractPostgresIT {

    @Autowired
    private JdbcTemplateLockProvider lockProvider;

    @Autowired
    private ReportScheduler reportScheduler;

    @Autowired
    private CleanupScheduler cleanupScheduler;

    @Autowired
    private NotificationScheduler notificationScheduler;

    @Autowired
    private CustomLockScheduler customLockScheduler;

    @Test
    @DisplayName("report: @SchedulerLock")
    void report(CapturedOutput output) {
        assertRunsOnlyWithoutTheHeldLock(
                LockNames.REPORT, reportScheduler::runReportGeneration, "Generating daily report", output);
    }

    @Test
    @DisplayName("cleanup: @SchedulerLock with the KeepAlive provider")
    void cleanup(CapturedOutput output) {
        assertRunsOnlyWithoutTheHeldLock(
                LockNames.CLEANUP, cleanupScheduler::runDataCleanup, "Starting data cleanup", output);
    }

    @Test
    @DisplayName("notification: @SchedulerLock")
    void notification(CapturedOutput output) {
        assertRunsOnlyWithoutTheHeldLock(
                LockNames.NOTIFICATION, notificationScheduler::sendNotifications, "Sending email notifications", output);
    }

    @Test
    @DisplayName("custom lock: LockingTaskExecutor")
    void customLock(CapturedOutput output) {
        assertRunsOnlyWithoutTheHeldLock(
                LockNames.CUSTOM_LOCK, customLockScheduler::runWithProgrammaticLock, "Acquired lock, executing task", output);
    }

    private void assertRunsOnlyWithoutTheHeldLock(String lockName, Runnable job, String jobLogLine, CapturedOutput output) {
        SimpleLock held = takeLock(lockName);
        int start = output.getAll().length();
        try {
            job.run();
            assertThat(output.getAll().substring(start)).doesNotContain(jobLogLine);
        } finally {
            held.unlock();
        }

        // the background schedule may win the freed lock; then its run writes the line a moment later
        job.run();
        Awaitility.await().untilAsserted(() ->
                assertThat(output.getAll().substring(start)).contains(jobLogLine));
    }

    /** The app's own schedule uses the same locks in the background, so wait for a free moment. */
    private SimpleLock takeLock(String name) {
        return Awaitility.await()
                .atMost(Duration.ofSeconds(20))
                .until(() -> lockProvider.lock(new LockConfiguration(
                                Instant.now(), name, Duration.ofMinutes(5), Duration.ZERO)),
                        Optional::isPresent)
                .orElseThrow();
    }
}
