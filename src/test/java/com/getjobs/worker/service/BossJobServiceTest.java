package com.getjobs.worker.service;

import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.manager.BrowserSessionClosedException;
import com.getjobs.worker.manager.PlaywrightManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Timeout(10)
class BossJobServiceTest {
    @Test
    void concurrentStartsReserveOnlyOneTaskBeforeItRuns() throws Exception {
        ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
        BossJobService service = new BossJobService(mock(PlaywrightManager.class), null, null, queue::add);
        try (var callers = Executors.newFixedThreadPool(8)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                results.add(callers.submit(() -> {
                    start.await();
                    return service.startDelivery(message -> {});
                }));
            }
            start.countDown();
            int accepted = 0;
            for (Future<Boolean> result : results) {
                if (result.get(2, TimeUnit.SECONDS)) accepted++;
            }
            assertEquals(1, accepted);
        }
        assertEquals(1, queue.size());
        assertTrue(service.isRunning());
    }

    @Test
    void stoppingQueuedTaskPreventsBrowserWorkAndDoesNotStopNextTask() {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
        List<JobProgressMessage> messages = new ArrayList<>();
        BossJobService service = new BossJobService(manager, null, null, queue::add);
        assertTrue(service.startDelivery(messages::add));
        service.stopDelivery();
        assertEquals(true, service.getStatus().get("isStopping"));
        assertFalse(service.startDelivery(messages::add));
        queue.remove().run();
        assertFalse(service.isRunning());
        verify(manager, never()).callOnPlaywrightIfIdle(any());
        assertTrue(messages.stream().anyMatch(m -> "已停止投递".equals(m.getMessage())));
        assertTrue(service.startDelivery(messages::add));
        assertEquals(false, service.getStatus().get("isStopping"));
    }

    @Test
    void rejectedSubmissionReleasesReservation() {
        AtomicInteger submissions = new AtomicInteger();
        Executor executor = task -> {
            submissions.incrementAndGet();
            throw new RejectedExecutionException("full");
        };
        BossJobService service = new BossJobService(mock(PlaywrightManager.class), null, null, executor);
        assertThrows(RejectedExecutionException.class, () -> service.startDelivery(message -> {}));
        assertFalse(service.isRunning());
        assertThrows(RejectedExecutionException.class, () -> service.startDelivery(message -> {}));
        assertEquals(2, submissions.get());
    }

    @Test
    void stoppingRunningTaskInterruptsItsOwnerAndReleasesReservation() throws Exception {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        when(manager.callOnPlaywrightIfIdle(any())).thenAnswer(invocation -> {
            entered.countDown();
            new CountDownLatch(1).await();
            return 0;
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            List<JobProgressMessage> messages = new java.util.concurrent.CopyOnWriteArrayList<>();
            BossJobService service = new BossJobService(manager, null, null,
                    task -> executor.execute(() -> {
                        try { task.run(); } finally { finished.countDown(); }
                    }));
            assertTrue(service.startDelivery(messages::add));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            service.stopDelivery();
            assertTrue(finished.await(2, TimeUnit.SECONDS));
            assertFalse(service.isRunning());
            assertTrue(messages.stream().anyMatch(m -> "已停止投递".equals(m.getMessage())));
            verify(manager, never()).cancelCurrentPlaywrightWork(any());
        }
    }

    @Test
    void busyBrowserFailsPromptlyWithoutQueueingMoreWork() {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        when(manager.isPlaywrightBusy()).thenReturn(true);
        List<JobProgressMessage> messages = new ArrayList<>();
        BossJobService service = new BossJobService(manager, null, null, Runnable::run);
        service.executeDelivery(messages::add);
        assertFalse(service.isRunning());
        verify(manager, never()).callOnPlaywrightIfIdle(any());
        verify(manager, never()).cancelCurrentPlaywrightWork(any());
        assertTrue(messages.stream().anyMatch(m -> "error".equals(m.getType())
                && m.getMessage().contains("重启后端")));
    }

    @Test
    void closedBrowserReportsFatalStopInsteadOfSuccess() {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        when(manager.callOnPlaywrightIfIdle(any())).thenThrow(
                new BrowserSessionClosedException("browser has been closed"));
        List<JobProgressMessage> messages = new ArrayList<>();
        BossJobService service = new BossJobService(manager, null, null, Runnable::run);

        service.executeDelivery(messages::add);

        assertFalse(service.isRunning());
        assertTrue(messages.stream().anyMatch(m -> "error".equals(m.getType())
                && m.getMessage().contains("浏览器已退出")
                && m.getMessage().contains("重新点击开始投递")));
        assertFalse(messages.stream().anyMatch(m -> "success".equals(m.getType())));
    }
}
