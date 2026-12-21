package com.getjobs.worker.service;

import com.getjobs.application.service.ConfigService;
import com.getjobs.worker.boss.Boss;
import com.getjobs.worker.boss.BrowserPageInvalidException;
import com.getjobs.worker.boss.BossConfig;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.manager.BrowserSessionClosedException;
import com.getjobs.worker.manager.PlaywrightManager;
import com.microsoft.playwright.Page;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Boss直聘任务服务：每次投递独立保存状态和停止信号。 */
@Slf4j
@Service
public class BossJobService implements JobPlatformService {
    private static final String PLATFORM = "boss";
    private final PlaywrightManager playwrightManager;
    private final ConfigService configService;
    private final ObjectProvider<Boss> bossProvider;
    private final Executor taskExecutor;
    private final AtomicReference<DeliveryTask> activeTask = new AtomicReference<>();

    public BossJobService(PlaywrightManager playwrightManager, ConfigService configService,
                          ObjectProvider<Boss> bossProvider,
                          @Qualifier("taskExecutor") Executor taskExecutor) {
        this.playwrightManager = playwrightManager;
        this.configService = configService;
        this.bossProvider = bossProvider;
        this.taskExecutor = taskExecutor;
    }

    /** 在返回启动成功之前占用任务名额，避免多个 HTTP 请求重复排队。 */
    public boolean startDelivery(Consumer<JobProgressMessage> progressCallback) {
        DeliveryTask task = new DeliveryTask();
        if (!activeTask.compareAndSet(null, task)) {
            return false;
        }
        try {
            taskExecutor.execute(() -> runDelivery(task, progressCallback));
            return true;
        } catch (RuntimeException e) {
            activeTask.compareAndSet(task, null);
            throw e;
        }
    }

    @Override
    public void executeDelivery(Consumer<JobProgressMessage> progressCallback) {
        DeliveryTask task = new DeliveryTask();
        if (!activeTask.compareAndSet(null, task)) {
            progressCallback.accept(JobProgressMessage.warning(PLATFORM, "任务已在运行中"));
            return;
        }
        runDelivery(task, progressCallback);
    }

    private void runDelivery(DeliveryTask task, Consumer<JobProgressMessage> progressCallback) {
        task.bindThread();
        try {
            task.checkStopped();
            // Future 取消后，底层浏览器调用可能仍未退出；不能排在卡死任务后无限等待。
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (playwrightManager.isPlaywrightBusy() && System.nanoTime() < deadline) {
                Thread.sleep(50);
                task.checkStopped();
            }
            if (playwrightManager.isPlaywrightBusy()) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM,
                        "浏览器正在执行其他操作，请稍后重试；若长时间无响应，请重启后端进程"));
                return;
            }
            playwrightManager.pauseBossMonitoring();
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            AtomicBoolean stoppedByRisk = new AtomicBoolean(false);
            int deliveredCount = playwrightManager.callOnPlaywrightIfIdle(() -> {
                task.checkStopped();
                playwrightManager.ensureReady();
                task.checkStopped();
                Page page = playwrightManager.getBossPage();
                if (page == null) {
                    throw new IllegalStateException("Boss页面未初始化");
                }
                if (!playwrightManager.isLoggedIn(PLATFORM)) {
                    throw new IllegalStateException("请先登录Boss直聘");
                }
                BossConfig config = configService.getBossConfig();
                progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));
                try {
                    playwrightManager.minimizeBrowserWindow();
                } catch (Exception e) {
                    task.checkStopped();
                    log.debug("投递开始时最小化浏览器失败: {}", e.getMessage());
                }
                Boss boss = bossProvider.getObject();
                boss.setPage(page);
                boss.setConfig(config);
                boss.setProgressCallback((message, current, total) -> {
                    if (task.stopRequested) {
                        return;
                    }
                    if (current != null && total != null) {
                        progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                    } else {
                        progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                    }
                });
                boss.setShouldStopCallback(() -> task.stopRequested);
                boss.prepare();
                task.checkStopped();
                progressCallback.accept(JobProgressMessage.info(PLATFORM, "开始投递任务..."));
                int count = boss.execute();
                stoppedByRisk.set(boss.isRiskStopped());
                return count;
            });
            task.checkStopped();
            if (stoppedByRisk.get()) {
                String message = String.format("投递因 Boss 安全校验/账号风控提前停止，共发起%d个聊天", deliveredCount);
                log.warn(message);
                progressCallback.accept(JobProgressMessage.warning(PLATFORM, message));
            } else {
                progressCallback.accept(JobProgressMessage.success(PLATFORM,
                        String.format("投递任务完成，共发起%d个聊天", deliveredCount)));
            }
        } catch (Exception e) {
            if (task.stopRequested || isUserCancelled(e)) {
                log.info("Boss投递任务已停止");
                progressCallback.accept(JobProgressMessage.success(PLATFORM, "已停止投递"));
            } else if (findCause(e, BrowserPageInvalidException.class) != null) {
                BrowserPageInvalidException pageInvalid =
                        findCause(e, BrowserPageInvalidException.class);
                log.error("Boss当前页面已失效，本次投递终止: {}", pageInvalid.getMessage());
                progressCallback.accept(JobProgressMessage.error(PLATFORM,
                        pageInvalid.getMessage()));
            } else if (hasCause(e, BrowserSessionClosedException.class)) {
                log.error("Boss浏览器会话已关闭，本次投递终止", e);
                progressCallback.accept(JobProgressMessage.error(PLATFORM,
                        "浏览器已退出，本次投递已停止；请重新点击开始投递以重建浏览器"));
            } else {
                log.error("Boss投递任务执行失败", e);
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "投递失败: " + e.getMessage()));
            }
        } finally {
            task.unbindThread();
            try {
                playwrightManager.resumeBossMonitoring();
            } finally {
                // 旧任务只能释放自己的名额，不可复位新任务的状态。
                activeTask.compareAndSet(task, null);
            }
        }
    }

    @Override
    public void stopDelivery() {
        DeliveryTask task = activeTask.get();
        if (task != null) {
            log.info("收到停止Boss投递任务的请求");
            // 中断本任务的等待方，由浏览器调度器取消它自己的 Future。
            task.requestStop();
        }
    }

    public long runningForMillis() {
        DeliveryTask task = activeTask.get();
        return task == null ? 0L : (System.nanoTime() - task.startedAt) / 1_000_000L;
    }

    @Override
    public Map<String, Object> getStatus() {
        DeliveryTask task = activeTask.get();
        Map<String, Object> status = new HashMap<>();
        status.put("platform", PLATFORM);
        status.put("isRunning", task != null);
        status.put("isStopping", task != null && task.stopRequested);
        status.put("isLoggedIn", playwrightManager.isLoggedIn(PLATFORM));
        return status;
    }

    @Override
    public String getPlatformName() {
        return PLATFORM;
    }

    @Override
    public boolean isRunning() {
        return activeTask.get() != null;
    }

    private static boolean isUserCancelled(Throwable e) {
        return hasCause(e, InterruptedException.class)
                || hasCause(e, CancellationException.class);
    }

    private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
        while (e != null) {
            if (type.isInstance(e)) {
                return true;
            }
            e = e.getCause();
        }
        return false;
    }

    private static <T extends Throwable> T findCause(Throwable e, Class<T> type) {
        while (e != null) {
            if (type.isInstance(e)) {
                return type.cast(e);
            }
            e = e.getCause();
        }
        return null;
    }

    private static final class DeliveryTask {
        private final long startedAt = System.nanoTime();
        private volatile boolean stopRequested;
        private Thread thread;

        synchronized void bindThread() {
            thread = Thread.currentThread();
        }

        synchronized void unbindThread() {
            thread = null;
        }

        synchronized void requestStop() {
            stopRequested = true;
            if (thread != null) {
                thread.interrupt();
            }
        }

        void checkStopped() {
            if (stopRequested || Thread.currentThread().isInterrupted()) {
                throw new CancellationException("用户取消投递");
            }
        }
    }
}
