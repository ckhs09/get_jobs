package com.getjobs.worker.manager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class PlaywrightTaskExecutorTest {
    private final PlaywrightTaskExecutor executor = new PlaywrightTaskExecutor();
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        release.countDown();
        executor.shutdown();
    }

    @Test
    void cancelledRunningTaskStaysBusyUntilItActuallyExits() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        Future<?> running = executor.submit(() -> {
            entered.countDown();
            awaitIgnoringInterrupts(release);
            return null;
        });
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        assertTrue(running.cancel(true));
        assertTrue(executor.isBusy(), "Cancellation does not imply execution has stopped");
        assertFalse(executor.tryExecute(() -> fail("Background work must not be admitted")));

        release.countDown();
        assertEquals(42, executor.submit(() -> 42).get(2, TimeUnit.SECONDS));
        awaitIdle();
    }

    @Test
    void cancellingQueuedTaskDoesNotCancelRunningTaskOrLeakBusyState() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        Future<?> running = executor.submit(() -> {
            entered.countDown();
            release.await();
            return null;
        });
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        Future<?> queued = executor.submit(() -> fail("Cancelled queued task must not execute"));
        assertTrue(queued.cancel(true));
        assertFalse(running.isCancelled());
        assertTrue(executor.isBusy());
        release.countDown();
        running.get(2, TimeUnit.SECONDS);
        awaitIdle();
    }

    @Test
    void concurrentBackgroundProbesAdmitOnlyOneTask() throws Exception {
        try (var callers = Executors.newFixedThreadPool(8)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                results.add(callers.submit(() -> {
                    start.await();
                    return executor.tryExecute(() -> awaitIgnoringInterrupts(release));
                }));
            }
            start.countDown();
            int admitted = 0;
            for (Future<Boolean> result : results) {
                if (result.get(2, TimeUnit.SECONDS)) admitted++;
            }
            assertEquals(1, admitted);
        }
        release.countDown();
        awaitIdle();
    }

    @Test
    void taskFailureDoesNotBlockLaterTasks() throws Exception {
        Future<?> failed = executor.submit(() -> { throw new IllegalStateException("failed"); });
        assertThrows(java.util.concurrent.ExecutionException.class, () -> failed.get(2, TimeUnit.SECONDS));
        assertEquals(42, executor.submit(() -> 42).get(2, TimeUnit.SECONDS));
        awaitIdle();
    }

    private void awaitIdle() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (executor.isBusy() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertFalse(executor.isBusy());
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        boolean done = false;
        while (!done) {
            try {
                latch.await();
                done = true;
            } catch (InterruptedException ignored) {
                // Reproduce a browser call that does not honour cancellation.
            }
        }
    }
}
