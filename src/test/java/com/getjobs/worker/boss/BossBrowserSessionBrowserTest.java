package com.getjobs.worker.boss;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("browser")
class BossBrowserSessionBrowserTest {
    @TempDir
    Path temporary;

    @Test
    @Timeout(45)
    void closingRealBrowserIsTreatedAsFatalSessionFailure() {
        try (Playwright playwright = Playwright.create()) {
            BrowserContext context = playwright.chromium().launchPersistentContext(
                    temporary.resolve("profile"),
                    new BrowserType.LaunchPersistentContextOptions()
                            .setChannel("chrome")
                            .setHeadless(true)
                            .setArgs(List.of("--no-first-run", "--disable-background-networking")));
            Page page = context.pages().getFirst();
            page.setContent("<main id='ready'>ready</main>");

            context.close();

            Exception failure = assertThrows(Exception.class,
                    () -> page.locator("#ready").textContent());
            assertTrue(Boss.isBrowserSessionClosedError(failure),
                    () -> "Real Playwright close error was not classified as fatal: " + failure);
        }
    }

    @Test
    @Timeout(45)
    void realBrowserDistinguishesValidListFromBlankAndNetworkErrorPages() {
        try (Playwright playwright = Playwright.create()) {
            BrowserContext context = playwright.chromium().launchPersistentContext(
                    temporary.resolve("health-profile"),
                    new BrowserType.LaunchPersistentContextOptions()
                            .setChannel("chrome")
                            .setHeadless(true)
                            .setArgs(List.of("--no-first-run", "--disable-background-networking")));
            Page page = context.pages().getFirst();

            page.route("https://www.zhipin.com/health/list",
                    route -> route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("<html><body><ul class='rec-job-list'>"
                                    + "<li class='job-card-box'>AI 应用工程师</li>"
                                    + "</ul></body></html>")));
            page.navigate("https://www.zhipin.com/health/list");
            assertEquals(BossPageState.Status.VALID,
                    BossPageState.classify(BossPageState.Stage.JOB_LIST,
                            BossPageState.inspect(page)));

            page.route("https://www.zhipin.com/health/blank",
                    route -> route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("<html><body></body></html>")));
            page.navigate("https://www.zhipin.com/health/blank");
            assertEquals(BossPageState.Status.BLANK,
                    BossPageState.classify(BossPageState.Stage.JOB_LIST,
                            BossPageState.inspect(page)));

            page.route("https://www.zhipin.com/health/network-error",
                    route -> route.fulfill(new Route.FulfillOptions()
                            .setContentType("text/html; charset=utf-8")
                            .setBody("<html><head><title>无法访问此网站</title></head>"
                                    + "<body>ERR_CONNECTION_RESET</body></html>")));
            page.navigate("https://www.zhipin.com/health/network-error");
            assertEquals(BossPageState.Status.NETWORK_ERROR,
                    BossPageState.classify(BossPageState.Stage.JOB_LIST,
                            BossPageState.inspect(page)));

            context.close();
        }
    }
}
