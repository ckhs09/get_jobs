package com.getjobs.worker.boss;

import com.getjobs.worker.manager.BrowserSessionClosedException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BossBrowserSessionTest {

    @Test
    void pageScriptTimeoutIsNotTreatedAsClosedBrowser() {
        assertFalse(Boss.isBrowserSessionClosedError(
                new RuntimeException("Timeout 30000ms exceeded")));
    }

    @Test
    void navigationWaitTimeoutIsRecoverableProbeFailure() {
        Exception navigationTimeout = new RuntimeException("""
                Timeout 3000ms exceeded.
                Call log:
                  - waiting for locator("html")
                    - waiting for "https://www.zhipin.com/guangzhou/?seoRefer=index" navigation to finish...
                """);
        assertTrue(BossPageState.isNavigationInProgressTimeout(navigationTimeout));
        assertFalse(BossPageState.isNavigationInProgressTimeout(
                new RuntimeException("Timeout 3000ms exceeded while evaluating script")));
    }

    @Test
    void playwrightTargetClosedMessagesAreFatal() {
        assertTrue(Boss.isBrowserSessionClosedError(
                new RuntimeException("Target page, context or browser has been closed")));
        assertTrue(Boss.isBrowserSessionClosedError(
                new RuntimeException("Browser has been closed")));
        assertTrue(Boss.isBrowserSessionClosedError(
                new RuntimeException("Target closed")));
        assertTrue(Boss.isBrowserSessionClosedError(
                new RuntimeException("Failed to read message from Playwright driver")));
        assertTrue(Boss.isBrowserSessionClosedError(
                new RuntimeException("Browser has disconnected")));
    }

    @Test
    void wrappedBrowserCloseAndTypedFailureAreFatal() {
        assertTrue(Boss.isBrowserSessionClosedError(
                new RuntimeException("automatic task failed",
                        new IllegalStateException("page has been closed"))));
        assertTrue(Boss.isBrowserSessionClosedError(
                new BrowserSessionClosedException("browser unavailable")));
        assertTrue(Boss.isBrowserSessionClosedError(
                new BrowserPageInvalidException("Chrome error page is not usable")));
    }
}
