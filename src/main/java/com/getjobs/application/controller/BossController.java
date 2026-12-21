package com.getjobs.application.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.getjobs.application.service.BossAccountService;
import com.getjobs.application.service.BossQuotaService;
import com.getjobs.application.service.ConfigService;
import com.getjobs.application.service.CookieService;
import com.getjobs.worker.boss.BossConfig;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.manager.PlaywrightManager;
import com.getjobs.worker.service.BossJobService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Boss 平台控制器（单平台合并版）：进度 SSE 与任务接口
 */
@Slf4j
@RestController
@RequestMapping("/api/boss")
@RequiredArgsConstructor
public class BossController {
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final BossJobService bossJobService;
    private final PlaywrightManager playwrightManager;
    private final CookieService cookieService;
    private final BossAccountService bossAccountService;
    private final BossQuotaService bossQuotaService;
    private final ConfigService configService;

    private final List<SseEmitter> bossProgressEmitters = new CopyOnWriteArrayList<>();

    /** SSE - Boss投递任务进度推送 */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamBossProgress() {
        SseEmitter emitter = new SseEmitter(0L); // 永不超时
        bossProgressEmitters.add(emitter);

        emitter.onCompletion(() -> {
            log.info("Boss进度SSE连接已完成");
            bossProgressEmitters.remove(emitter);
        });
        emitter.onTimeout(() -> {
            log.info("Boss进度SSE连接超时");
            bossProgressEmitters.remove(emitter);
        });
        emitter.onError(e -> {
            log.error("Boss进度SSE连接错误", e);
            bossProgressEmitters.remove(emitter);
        });

        try {
            emitter.send(SseEmitter.event().name("connected").data(Map.of("message", "已连接到Boss投递进度推送")));
        } catch (IOException e) {
            log.error("发送SSE连接消息失败", e);
        }
        return emitter;
    }

    /** POST - 启动Boss投递任务 */
    @PostMapping("/execute")
    public ResponseEntity<Map<String, Object>> executeBoss() {
        if (!bossJobService.startDelivery(this::sendBossProgress)) {
            return ResponseEntity.ok(Map.of(
                    "status", "already_running",
                    "message", "Boss投递任务已在运行中"
            ));
        }

        return ResponseEntity.ok(Map.of(
                "status", "started",
                "message", "Boss投递任务已启动"
        ));
    }

    /** POST - 启动Boss投递任务（前端使用的接口）*/
    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!playwrightManager.isLoggedIn("boss")) {
                response.put("success", false);
                response.put("message", "请先登录Boss直聘");
                response.put("status", "not_logged_in");
                return ResponseEntity.badRequest().body(response);
            }
            if (!bossJobService.startDelivery(pm -> {
                sendBossProgress(pm);
                log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
            })) {
                long seconds = bossJobService.runningForMillis() / 1000;
                response.put("success", false);
                response.put("message", String.format(
                        "Boss任务已在运行中（已运行 %d 分 %d 秒）。如果长时间没有进展，先点\"停止投递\"再重新开始",
                        seconds / 60, seconds % 60));
                response.put("status", "running");
                response.put("runningSeconds", seconds);
                return ResponseEntity.badRequest().body(response);
            }
            response.put("success", true);
            response.put("message", "Boss任务启动成功");
            response.put("status", "started");
            log.info("通过API启动Boss任务成功");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("启动Boss任务失败", e);
            response.put("success", false);
            response.put("message", "启动Boss任务失败: " + e.getMessage());
            response.put("error", e.getClass().getSimpleName());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** POST - 停止Boss投递任务 */
    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!bossJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "没有正在运行的Boss任务");
                return ResponseEntity.badRequest().body(response);
            }
            bossJobService.stopDelivery();
            response.put("success", true);
            response.put("message", "Boss任务停止请求已发送");
            log.info("通过API停止Boss任务");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("停止Boss任务失败", e);
            response.put("success", false);
            response.put("message", "停止Boss任务失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** POST - 退出Boss登录 */
    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.clearActiveBossAccountCookie("manual logout");
            cookieService.clearCookieByPlatform("boss", "manual logout");
            try {
                playwrightManager.clearBossCookies();
            } catch (Exception e) {
                log.warn("清理Boss上下文Cookie异常: {}", e.getMessage());
            }
            response.put("success", true);
            response.put("message", "已清空 Boss 登录态，请在浏览器里重新扫码登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("退出登录失败", e);
            response.put("success", false);
            response.put("message", "退出登录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** GET - 获取Boss任务状态 */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getBossStatus() {
        Map<String, Object> status = bossJobService.getStatus();
        long accountId = playwrightManager.getActiveBossAccountId();
        BossConfig config = configService.getBossConfig();
        int hourlyLimit = config.getHourlyGreetLimit() == null ? 9 : config.getHourlyGreetLimit();
        int dailyLimit = config.getDailyGreetLimit() == null ? 70 : config.getDailyGreetLimit();
        status.put("accountId", accountId);
        status.put("accountName", bossAccountService.getAccountName(accountId));
        status.put("quota", bossQuotaService.snapshot(accountId, hourlyLimit, dailyLimit));
        return ResponseEntity.ok(status);
    }

    /** 获取可用的 Boss 账号，不返回 Cookie 内容。 */
    @GetMapping("/accounts")
    public ResponseEntity<Map<String, Object>> getBossAccounts() {
        long activeId = playwrightManager.getActiveBossAccountId();
        BossConfig config = configService.getBossConfig();
        int hourlyLimit = config.getHourlyGreetLimit() == null ? 9 : config.getHourlyGreetLimit();
        int dailyLimit = config.getDailyGreetLimit() == null ? 70 : config.getDailyGreetLimit();
        List<Map<String, Object>> accounts = bossAccountService.listAccounts(activeId);
        for (Map<String, Object> account : accounts) {
            Object id = account.get("id");
            if (id instanceof Number number) {
                account.put("quota", bossQuotaService.snapshot(number.longValue(), hourlyLimit, dailyLimit));
            }
        }
        return ResponseEntity.ok(Map.of(
                "success", true,
                "activeAccountId", activeId,
                "accounts", accounts));
    }

    /** 创建一个空的 Boss 账号，创建后切换到该账号扫码登录。 */
    @PostMapping("/accounts")
    public ResponseEntity<Map<String, Object>> createBossAccount(@RequestBody Map<String, String> body) {
        try {
            long id = bossAccountService.createAccount(body == null ? null : body.get("name"));
            return ResponseEntity.ok(Map.of("success", true, "id", id, "message", "账号创建成功"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("创建Boss账号失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "创建账号失败: " + e.getMessage()));
        }
    }

    /** 切换当前浏览器上下文使用的 Boss 账号。 */
    @PutMapping("/accounts/{id}/select")
    public ResponseEntity<Map<String, Object>> selectBossAccount(@PathVariable long id) {
        if (bossJobService.isRunning()) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "投递任务运行中，不能切换账号"));
        }
        try {
            playwrightManager.switchBossAccount(id);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "accountId", id,
                    "accountName", bossAccountService.getAccountName(id),
                    "loggedIn", playwrightManager.isLoggedIn("boss"),
                    "message", "Boss账号已切换"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("切换Boss账号失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "切换账号失败: " + e.getMessage()));
        }
    }

    private void sendBossProgress(JobProgressMessage message) {
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : bossProgressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("progress").data(objectMapper.writeValueAsString(message)));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("Boss进度 SSE 客户端已断开，移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送Boss进度消息失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        bossProgressEmitters.removeAll(deadEmitters);
    }

    /** 心跳 - Boss进度 SSE */
    @Scheduled(fixedRate = 30000)
    public void heartbeatBossProgress() {
        if (bossProgressEmitters.isEmpty()) return;
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : bossProgressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("ping").data("keep-alive"));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("Boss进度 SSE 客户端已断开（心跳），移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送Boss进度心跳失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        bossProgressEmitters.removeAll(deadEmitters);
    }
}
