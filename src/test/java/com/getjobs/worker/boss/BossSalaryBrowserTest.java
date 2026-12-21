package com.getjobs.worker.boss;

import com.getjobs.application.service.AiService;
import com.getjobs.application.service.BossService;
import com.getjobs.worker.manager.PlaywrightManager;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@Tag("browser")
class BossSalaryBrowserTest {
    @TempDir
    Path temporary;

    @Test
    @Timeout(45)
    void changedCardMarkupAndMissingSalaryDoNotRejectMatchingJobs() {
        Boss boss = new Boss(mock(BossService.class), mock(AiService.class), mock(PlaywrightManager.class));
        try (Playwright playwright = Playwright.create();
             BrowserContext context = playwright.chromium().launchPersistentContext(
                     temporary.resolve("profile"), new BrowserType.LaunchPersistentContextOptions()
                             .setChannel("chrome").setHeadless(true))) {
            Page page = context.pages().getFirst();
            page.setContent("""
                    <article id="em"><a class="job-name">AI应用工程师</a><em class="salary">10-18K·13薪</em></article>
                    <article id="variant"><div class="salary-text">8-12K</div></article>
                    <article id="fallback">AI应用工程师 2027届 300个岗位 12-20K</article>
                    <article id="missing">AI应用工程师 2027届 300个岗位 3-5年经验</article>
                    """);
            assertSalary(boss, page, "em", "10-18K·13薪");
            assertSalary(boss, page, "variant", "8-12K");
            assertSalary(boss, page, "fallback", "12-20K");
            assertSalary(boss, page, "missing", "");
            // Reproduce the reported failure: an empty list salary must reach
            // the detail stage, where a known matching salary can pass.
            assertEquals(false, ReflectionTestUtils.invokeMethod(boss, "isListSalaryOutsideExpected", ""));
            assertEquals(false, ReflectionTestUtils.invokeMethod(boss, "isSalaryNotExpected", "12-20K"));
            assertEquals(true, ReflectionTestUtils.invokeMethod(boss, "isSalaryNotExpected", ""));
        }
    }

    private static void assertSalary(Boss boss, Page page, String cardId, String salary) {
        assertEquals(salary, ReflectionTestUtils.invokeMethod(boss, "resolveListSalary",
                page.locator("#" + cardId), null));
    }
}
