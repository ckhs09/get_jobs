package com.getjobs.worker.manager;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Tracks actual execution, including tasks that have not responded to cancellation. */
final class PlaywrightTaskExecutor {
    private final AtomicReference<Thread> worker = new AtomicReference<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "playwright-thread");
        thread.setDaemon(true);
        worker.set(thread);
        return thread;
    });
    private final AtomicInteger pending = new AtomicInteger();
    private final AtomicReference<Future<?>> current = new AtomicReference<>();

    boolean isWorkerThread() {
        return Thread.currentThread() == worker.get();
    }

    boolean isBusy() {
        return pending.get() > 0;
    }

    <T> Future<T> submit(Callable<T> callable) {
        pending.incrementAndGet();
        return enqueue(callable);
    }

    boolean tryExecute(Runnable runnable) {
        return trySubmit(() -> {
            runnable.run();
            return null;
        }) != null;
    }

    <T> Future<T> trySubmit(Callable<T> callable) {
        if (!pending.compareAndSet(0, 1)) {
            return null;
        }
        return enqueue(callable);
    }

    void cancelCurrent() {
        Future<?> task = current.get();
        if (task != null) {
            task.cancel(true);
        }
    }

    void shutdown() {
        for (Runnable queued : executor.shutdownNow()) {
            ((Future<?>) queued).cancel(false);
        }
    }

    private <T> Future<T> enqueue(Callable<T> callable) {
        TrackedTask<T> task = new TrackedTask<>(callable);
        try {
            executor.execute(task);
            return task;
        } catch (RuntimeException e) {
            task.cancel(false);
            throw e;
        }
    }

    private final class TrackedTask<T> extends FutureTask<T> {
        private boolean started;
        private boolean released;

        private TrackedTask(Callable<T> callable) {
            super(callable);
        }

        @Override
        public void run() {
            synchronized (this) {
                if (released) {
                    return;
                }
                started = true;
            }
            current.set(this);
            try {
                super.run();
            } finally {
                current.compareAndSet(this, null);
                release();
            }
        }

        @Override
        protected synchronized void done() {
            // A queued task can be cancelled before run(). A running task remains
            // busy until its callable actually returns, even after Future.cancel().
            if (!started) {
                release();
            }
        }

        private synchronized void release() {
            if (!released) {
                released = true;
                pending.decrementAndGet();
            }
        }
    }
}
