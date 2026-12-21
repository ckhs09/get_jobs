package com.getjobs.worker.manager;

import com.google.gson.JsonObject;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Page;
import lombok.extern.slf4j.Slf4j;

import java.util.HashSet;
import java.util.Set;

/** Chrome window operations that do not activate a tab or a native window. */
@Slf4j
final class BackgroundBrowserWindow {
    private BackgroundBrowserWindow() {}

    static Page newPage(BrowserContext context) {
        return newPage(context, null);
    }

    static Page newPage(BrowserContext context, Page preferredAnchor) {
        Page anchor = preferredAnchor != null && !preferredAnchor.isClosed() ? preferredAnchor : null;
        if (anchor == null) {
            anchor = context.pages().stream().filter(page -> !page.isClosed()).findFirst().orElse(null);
        }
        if (anchor == null) {
            // 正常路径必须有 anchor 才能走 CDP 后台建页。这里仅在 context 的页面列表
            // 暂时为空时兜底恢复；否则投递会连续跳过整批岗位。
            log.warn("浏览器上下文没有可用页面，使用普通 newPage 恢复一个工作页面");
            return context.newPage();
        }
        CDPSession cdp = context.newCDPSession(anchor);
        String[] createdTarget = new String[1];
        try {
            JsonObject params = new JsonObject();
            params.addProperty("url", "about:blank");
            params.addProperty("background", true);
            params.addProperty("newWindow", false);
            return context.waitForPage(new BrowserContext.WaitForPageOptions().setTimeout(10_000), () -> {
                JsonObject result = cdp.send("Target.createTarget", params);
                createdTarget[0] = result.get("targetId").getAsString();
            });
        } catch (RuntimeException e) {
            if (createdTarget[0] != null) {
                try {
                    JsonObject params = new JsonObject();
                    params.addProperty("targetId", createdTarget[0]);
                    cdp.send("Target.closeTarget", params);
                } catch (RuntimeException ignored) {}
            }
            // Do not fall back to context.newPage(): it can activate Chrome.
            throw e;
        } finally {
            detach(cdp);
        }
    }

    static void setState(BrowserContext context, String state) {
        Set<Integer> handledWindows = new HashSet<>();
        for (Page page : context.pages()) {
            if (page.isClosed()) continue;
            CDPSession cdp = null;
            try {
                cdp = context.newCDPSession(page);
                JsonObject info = cdp.send("Browser.getWindowForTarget", new JsonObject());
                if (info == null || !info.has("windowId")) continue;
                int windowId = info.get("windowId").getAsInt();
                if (!handledWindows.add(windowId)) continue;
                JsonObject bounds = info.getAsJsonObject("bounds");
                if (bounds != null && bounds.has("windowState")
                        && state.equals(bounds.get("windowState").getAsString())) continue;
                JsonObject params = new JsonObject();
                params.addProperty("windowId", windowId);
                JsonObject requestedBounds = new JsonObject();
                requestedBounds.addProperty("windowState", state);
                params.add("bounds", requestedBounds);
                cdp.send("Browser.setWindowBounds", params);
            } catch (RuntimeException e) {
                log.debug("设置 Chrome 窗口状态失败({}): {}", state, e.getMessage());
            } finally {
                detach(cdp);
            }
        }
    }

    private static void detach(CDPSession cdp) {
        if (cdp != null) {
            try { cdp.detach(); } catch (RuntimeException ignored) {}
        }
    }
}
