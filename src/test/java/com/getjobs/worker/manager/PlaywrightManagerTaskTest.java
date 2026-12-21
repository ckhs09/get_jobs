package com.getjobs.worker.manager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class PlaywrightManagerTaskTest {
    private final PlaywrightManager manager = new PlaywrightManager();
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        release.countDown();
        manager.destroy();
    }

    @Test
    void nestedCallsExecuteOnSameWorkerWithoutDeadlock() {
        assertEquals(42, manager.callOnPlaywright(() ->
                manager.callOnPlaywrightIfIdle(() -> manager.callOnPlaywright(() -> 42))));
    }

    @Test
    void interruptingWaiterDoesNotDeclareUnresponsiveBrowserIdle() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                manager.callOnPlaywright(() -> {
                    entered.countDown();
                    while (release.getCount() > 0) {
                        try { release.await(); } catch (InterruptedException ignored) {}
                    }
                    return null;
                });
            } catch (RuntimeException e) {
                failure.set(e);
            }
        });
        waiter.start();
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            waiter.interrupt();
            waiter.join(2000);
            assertFalse(waiter.isAlive());
            assertNotNull(failure.get());
            assertTrue(manager.isPlaywrightBusy());
            assertThrows(IllegalStateException.class,
                    () -> manager.callOnPlaywrightIfIdle(() -> fail("Busy worker must reject delivery")));
            release.countDown();
            assertEquals(42, manager.callOnPlaywright(() -> 42));
        } finally {
            release.countDown();
            waiter.interrupt();
            waiter.join(2000);
        }
    }
}
