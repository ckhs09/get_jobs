package com.getjobs.worker.manager;

import com.google.gson.JsonObject;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Tag("browser")
class BackgroundBrowserWindowBrowserTest {
    @TempDir
    Path temporary;

    @Test
    @Timeout(45)
    void backgroundTabCanNavigateAndEnterTextInExistingWindow() {
        // An isolated headless browser exercises the real Patchright/Java/CDP path
        // without opening a desktop window or touching the user's login profile.
        try (Playwright playwright = Playwright.create();
             BrowserContext context = playwright.chromium().launchPersistentContext(
                     temporary.resolve("profile"), new BrowserType.LaunchPersistentContextOptions()
                             .setChannel("chrome").setHeadless(true)
                             .setArgs(List.of("--no-first-run", "--disable-background-networking")))) {
            context.addInitScript("window.focus = () => {};");
            context.onPage(opened -> BackgroundBrowserWindow.setState(context, "minimized"));
            Page initial = context.pages().getFirst();
            Page background = BackgroundBrowserWindow.newPage(context);
            assertNotSame(initial, background);
            assertEquals(2, context.pages().size());
            assertEquals(windowId(context, initial), windowId(context, background));

            background.navigate("data:text/html,<input id='message'><script>window.focus()</script>");
            background.locator("#message").fill("后台输入测试");
            assertEquals("后台输入测试", background.locator("#message").inputValue());
            assertEquals(true, background.evaluate("() => { document.querySelector('#message').focus(); return document.activeElement.id === 'message'; }"));
            background.navigate("data:text/html,<p id='chat'>chat</p><script>window.focus()</script>");
            assertEquals("chat", background.locator("#chat").textContent());
            background.close();
            assertFalse(initial.isClosed());
        }
    }

    private static int windowId(BrowserContext context, Page page) {
        CDPSession cdp = context.newCDPSession(page);
        try {
            JsonObject info = cdp.send("Browser.getWindowForTarget", new JsonObject());
            return info.get("windowId").getAsInt();
        } finally {
            cdp.detach();
        }
    }
}
