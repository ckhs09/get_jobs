package com.getjobs.worker.boss;

import com.getjobs.application.service.AiService;
import com.getjobs.application.service.BossService;
import com.getjobs.application.service.BossQuotaService;
import com.getjobs.worker.manager.PlaywrightManager;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BossWindowTest {
    @Test
    @Timeout(10)
    void securityVerificationStopsDeliveryWithoutTouchingWindow() {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        Boss boss = new Boss(mock(BossService.class), mock(AiService.class), manager);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.zhipin.com/web/geek/jobs?query=AI&_security_check=1_123");
        List<String> messages = new ArrayList<>();
        boss.setPage(page);
        boss.setShouldStopCallback(() -> false);
        boss.setProgressCallback((message, current, total) -> messages.add(message));
        ReflectionTestUtils.invokeMethod(boss, "stopIfAccountRestricted", "AI");

        assertTrue(boss.isRiskStopped());
        assertTrue(messages.stream().anyMatch(message -> message.contains("已停止本轮投递")));
        verify(manager, never()).restoreBrowserWindowOnPlaywrightThread();
        verifyNoInteractions(manager);
    }

    @Test
    void hourlyLimitWaitsOnCurrentAccountWithoutRotation() {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        BossQuotaService quotaService = mock(BossQuotaService.class);
        Boss boss = new Boss(mock(BossService.class), mock(AiService.class), manager, quotaService);
        Page page = mock(Page.class);

        when(manager.getActiveBossAccountId()).thenReturn(1L);
        when(quotaService.countToday(1L)).thenReturn(0);
        when(quotaService.countLastHour(1L)).thenReturn(9, 0);
        when(quotaService.nextHourlyAvailableAt(1L, 9)).thenReturn(System.currentTimeMillis());

        List<String> messages = new ArrayList<>();
        boss.setPage(page);
        boss.setShouldStopCallback(() -> false);
        boss.setProgressCallback((message, current, total) -> messages.add(message));

        Boolean available = ReflectionTestUtils.invokeMethod(boss, "waitForHourlySlotIfNeeded");
        assertTrue(available);
        verify(manager, never()).rotateToNextBossAccount(any());
        assertTrue(messages.stream().anyMatch(message -> message.contains("不切换账号")));
    }
}
