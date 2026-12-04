package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class ScriptExecutionCoordinatorTest {
    @Test(timeout = 8000)
    public void inputWaitPausesDeadlineButRetainsCapacityAndResumesDeadline() throws Exception {
        ScriptExecutionCoordinator coordinator = new ScriptExecutionCoordinator(new ServerConfig.ScriptConfig(1, 1));
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        try (var callers = Executors.newSingleThreadExecutor()) {
            try {
                var first = callers.submit(() -> assertThrows(ScriptExecutionCoordinator.DeadlineException.class,
                        () -> coordinator.execute(control -> {
                            control.beginInput();
                            waiting.countDown();
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(e);
                            } finally {
                                control.endInput();
                            }
                            try {
                                Thread.sleep(1500);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(e);
                            }
                            return "late";
                        }, () -> cancelled.set(true))));
                assertTrue(waiting.await(2, TimeUnit.SECONDS));
                Thread.sleep(1300);
                assertFalse(first.isDone());
                assertThrows(ScriptExecutionCoordinator.BusyException.class,
                        () -> coordinator.execute(() -> "second", () -> fail("Unexpected cancellation")));
                release.countDown();
                first.get(3, TimeUnit.SECONDS);
                assertTrue(cancelled.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test(timeout = 10000)
    public void deadlineCancelsButKeepsSharedCapacityUntilCleanupFinishes() throws Exception {
        ScriptExecutionCoordinator coordinator = new ScriptExecutionCoordinator(new ServerConfig.ScriptConfig(1, 1));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        try (var callers = Executors.newSingleThreadExecutor()) {
            try {
                var first = callers.submit(() -> assertThrows(ScriptExecutionCoordinator.DeadlineException.class,
                        () -> coordinator.execute(() -> {
                            entered.countDown();
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(e);
                            }
                            return "first";
                        }, () -> cancelled.set(true))));
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertThrows(ScriptExecutionCoordinator.BusyException.class,
                        () -> coordinator.execute(() -> "second", () -> fail("Rejected work was cancelled")));
                first.get(3, TimeUnit.SECONDS);
                assertTrue(cancelled.get());
                assertThrows(ScriptExecutionCoordinator.BusyException.class,
                        () -> coordinator.execute(() -> "second", () -> fail("Rejected work was cancelled")));
                release.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (true) {
                    try {
                        assertEquals("second", coordinator.execute(() -> "second", () -> fail("Unexpected cancellation")));
                        break;
                    } catch (ScriptExecutionCoordinator.BusyException e) {
                        if (System.nanoTime() >= deadline) {
                            fail("Capacity was not released");
                        }
                        Thread.sleep(10);
                    }
                }
            } finally {
                release.countDown();
            }
        }
    }

    @Test(timeout = 5000)
    public void failuresReleaseCapacityAndArePropagated() {
        ScriptExecutionCoordinator coordinator = new ScriptExecutionCoordinator(new ServerConfig.ScriptConfig(1, 2));
        IllegalArgumentException failure = new IllegalArgumentException("failure");
        assertSame(failure, assertThrows(IllegalArgumentException.class,
                () -> coordinator.execute(() -> { throw failure; }, () -> fail("Unexpected cancellation"))));
        assertEquals("recovered", coordinator.execute(() -> "recovered", () -> fail("Unexpected cancellation")));
    }

    @Test(timeout = 5000)
    public void interruptionCancelsAndPreservesInterruptStatus() throws Exception {
        ScriptExecutionCoordinator coordinator = new ScriptExecutionCoordinator(new ServerConfig.ScriptConfig(1, 3));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread caller = Thread.ofPlatform().daemon().start(() -> {
            try {
                coordinator.execute(() -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return null;
                }, () -> cancelled.set(true));
            } catch (IllegalStateException e) {
                failure.set(e);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            caller.interrupt();
            caller.join(2000);
            assertFalse(caller.isAlive());
            assertTrue(failure.get() instanceof IllegalStateException);
            assertTrue(interrupted.get());
            assertTrue(cancelled.get());
            assertThrows(ScriptExecutionCoordinator.BusyException.class,
                    () -> coordinator.execute(() -> null, () -> fail("Rejected work was cancelled")));
        } finally {
            release.countDown();
            caller.interrupt();
            caller.join(2000);
        }
    }
}
