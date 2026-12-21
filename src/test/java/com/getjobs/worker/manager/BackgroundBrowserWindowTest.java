package com.getjobs.worker.manager;

import com.google.gson.JsonObject;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackgroundBrowserWindowTest {
    @Test
    void newTabIsCreatedInBackgroundInExistingWindow() {
        BrowserContext context = mock(BrowserContext.class);
        Page anchor = mock(Page.class);
        Page created = mock(Page.class);
        CDPSession cdp = mock(CDPSession.class);
        when(context.pages()).thenReturn(List.of(anchor));
        when(context.newCDPSession(anchor)).thenReturn(cdp);
        JsonObject target = new JsonObject();
        target.addProperty("targetId", "created-target");
        when(cdp.send(eq("Target.createTarget"), any(JsonObject.class))).thenReturn(target);
        when(context.waitForPage(any(BrowserContext.WaitForPageOptions.class), any(Runnable.class)))
                .thenAnswer(invocation -> {
                    invocation.getArgument(1, Runnable.class).run();
                    return created;
                });

        assertSame(created, BackgroundBrowserWindow.newPage(context));
        ArgumentCaptor<JsonObject> params = ArgumentCaptor.forClass(JsonObject.class);
        verify(cdp).send(eq("Target.createTarget"), params.capture());
        assertTrue(params.getValue().get("background").getAsBoolean());
        assertFalse(params.getValue().get("newWindow").getAsBoolean());
        verify(context, never()).newPage();
        verify(cdp).detach();
    }

    @Test
    void failedTabCreationCleansUpWithoutForegroundFallback() {
        BrowserContext context = mock(BrowserContext.class);
        Page anchor = mock(Page.class);
        CDPSession cdp = mock(CDPSession.class);
        when(context.pages()).thenReturn(List.of(anchor));
        when(context.newCDPSession(anchor)).thenReturn(cdp);
        JsonObject target = new JsonObject();
        target.addProperty("targetId", "created-target");
        when(cdp.send(eq("Target.createTarget"), any(JsonObject.class))).thenReturn(target);
        when(context.waitForPage(any(BrowserContext.WaitForPageOptions.class), any(Runnable.class)))
                .thenAnswer(invocation -> {
                    invocation.getArgument(1, Runnable.class).run();
                    throw new PlaywrightException("page event timed out");
                });

        assertThrows(PlaywrightException.class, () -> BackgroundBrowserWindow.newPage(context));
        ArgumentCaptor<JsonObject> params = ArgumentCaptor.forClass(JsonObject.class);
        verify(cdp).send(eq("Target.closeTarget"), params.capture());
        assertEquals("created-target", params.getValue().get("targetId").getAsString());
        verify(context, never()).newPage();
        verify(cdp).detach();
    }

    @Test
    void everyWindowIsMinimizedIncludingPopupsWithoutDuplicatingTabs() {
        BrowserContext context = mock(BrowserContext.class);
        Page first = mock(Page.class);
        Page sameWindow = mock(Page.class);
        Page popup = mock(Page.class);
        CDPSession firstCdp = sessionFor(context, first, 1, "normal");
        CDPSession sameCdp = sessionFor(context, sameWindow, 1, "normal");
        CDPSession popupCdp = sessionFor(context, popup, 2, "normal");
        when(context.pages()).thenReturn(List.of(first, sameWindow, popup));

        BackgroundBrowserWindow.setState(context, "minimized");
        ArgumentCaptor<JsonObject> params = ArgumentCaptor.forClass(JsonObject.class);
        verify(firstCdp).send(eq("Browser.setWindowBounds"), params.capture());
        assertEquals("minimized", params.getValue().getAsJsonObject("bounds").get("windowState").getAsString());
        verify(sameCdp, never()).send(eq("Browser.setWindowBounds"), any(JsonObject.class));
        verify(popupCdp).send(eq("Browser.setWindowBounds"), params.capture());
        assertEquals(2, params.getValue().get("windowId").getAsInt());
        verify(firstCdp).detach();
        verify(sameCdp).detach();
        verify(popupCdp).detach();
    }

    @Test
    void alreadyMinimizedWindowIsLeftAlone() {
        BrowserContext context = mock(BrowserContext.class);
        Page page = mock(Page.class);
        CDPSession cdp = sessionFor(context, page, 1, "minimized");
        when(context.pages()).thenReturn(List.of(page));
        BackgroundBrowserWindow.setState(context, "minimized");
        verify(cdp, never()).send(eq("Browser.setWindowBounds"), any(JsonObject.class));
        verify(cdp).detach();
    }

    @Test
    void closedWindowDoesNotPreventRemainingWindowsFromBeingMinimized() {
        BrowserContext context = mock(BrowserContext.class);
        Page closing = mock(Page.class);
        Page live = mock(Page.class);
        when(context.newCDPSession(closing)).thenThrow(new PlaywrightException("Target closed"));
        CDPSession liveCdp = sessionFor(context, live, 2, "normal");
        when(context.pages()).thenReturn(List.of(closing, live));
        BackgroundBrowserWindow.setState(context, "minimized");
        verify(liveCdp).send(eq("Browser.setWindowBounds"), any(JsonObject.class));
    }

    private static CDPSession sessionFor(BrowserContext context, Page page, int windowId, String state) {
        CDPSession cdp = mock(CDPSession.class);
        when(context.newCDPSession(page)).thenReturn(cdp);
        JsonObject info = new JsonObject();
        info.addProperty("windowId", windowId);
        JsonObject bounds = new JsonObject();
        bounds.addProperty("windowState", state);
        info.add("bounds", bounds);
        when(cdp.send(eq("Browser.getWindowForTarget"), any(JsonObject.class))).thenReturn(info);
        return cdp;
    }
}
