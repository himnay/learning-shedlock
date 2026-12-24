package com.org.shedlock.scheduler;

import net.javacrumbs.shedlock.core.LockAssert;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNoException;

/** What LockAssert does when the job is called without its Spring proxy, as in a self-invocation. */
@DisplayName("LockAssert in a job called without its proxy")
class NotificationSchedulerLockAssertTest {

    private final NotificationScheduler unproxied = new NotificationScheduler();

    @Test
    @DisplayName("the job refuses to run without a lock")
    void refusesToRunUnlocked() {
        assertThatIllegalStateException()
                .isThrownBy(unproxied::sendNotifications)
                .withMessage("The task is not locked.");
    }

    @Test
    @DisplayName("TestHelper lets a plain unit test run the job body")
    void testHelperMakesTheAssertPass() {
        LockAssert.TestHelper.makeAllAssertsPass(true);
        try {
            assertThatNoException().isThrownBy(unproxied::sendNotifications);
        } finally {
            LockAssert.TestHelper.makeAllAssertsPass(false);   // kept per thread, and JUnit reuses the thread
        }
    }
}
