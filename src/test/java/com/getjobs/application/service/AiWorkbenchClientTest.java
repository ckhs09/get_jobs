package com.getjobs.application.service;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.*;

public class AiWorkbenchClientTest {
    private HttpServer server;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicReference<String> response = new AtomicReference<>("{\"data\":[{\"id\":\"model-z\"},{\"id\":\"model-a\"}]}");
    private String base;
    private volatile String path, body, authorization;
    @BeforeEach public void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls.incrementAndGet(); path = exchange.getRequestURI().toString();
            body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (path.contains("slow")) try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            byte[] data = response.get().getBytes(StandardCharsets.UTF_8);
            if (status.get() == 302) exchange.getResponseHeaders().set("Location", base + "/other");
            try { exchange.sendResponseHeaders(status.get(), data.length); exchange.getResponseBody().write(data); }
            catch (java.io.IOException ignored) {} finally { exchange.close(); }
        });
        server.start(); base = "http://127.0.0.1:" + server.getAddress().getPort();
    }
    @AfterEach public void close() { server.stop(0); }
    @Test public void rootAndV1HaveExactlyOneVersionPrefix() {
        assertEquals(base+"/v1/models", AiWorkbenchClient.endpoint(base,"models",false));
        assertEquals(base+"/v1/models", AiWorkbenchClient.endpoint(base+"/v1/","models",false));
        assertEquals(base+"/proxy/v1/chat/completions", AiWorkbenchClient.endpoint(base+"/proxy/v1","test",false));
    }
    @Test public void modelsAreExplicitSortedAndUseAuthorizationHeader() {
        assertEquals(Arrays.asList("model-a","model-z"),new AiWorkbenchClient(false).models(base+"/v1","fictional-key"));
        assertEquals("/v1/models",path); assertEquals("Bearer fictional-key", authorization);
        assertFalse(path.contains("fictional-key")); assertEquals(1,calls.get());
    }
    @Test public void singleModelTestSendsOnlyTinyPromptAndNeverFallback() {
        response.set("{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}");
        assertEquals("OK",new AiWorkbenchClient(false).test(base,"fictional-key","chosen-model"));
        assertTrue(body.contains("chosen-model")); assertTrue(body.contains("Reply with OK only."));
        assertFalse(body.contains("resume")); assertEquals(1,calls.get());
    }
    @Test public void explicitBalanceIsDifferentFromGeneric429() {
        assertEquals("RATE_LIMIT",AiWorkbenchClient.classify(429,"{}").category);
        assertEquals("RATE_LIMIT",AiWorkbenchClient.classify(429,"{\"error\":{\"code\":\"insufficient_quota\"}}").category);
        assertEquals("BALANCE",AiWorkbenchClient.classify(400,"{\"error\":{\"message\":\"余额不足\"}}").category);
        assertEquals("SERVICE_ERROR",AiWorkbenchClient.classify(402,"{}").category);
    }
    @Test public void authAndModelFailuresHaveSpecificCategories() {
        assertEquals("AUTH",AiWorkbenchClient.classify(401,"{}").category);
        assertEquals("MODEL_UNAVAILABLE",AiWorkbenchClient.classify(403,"{\"error\":{\"code\":\"model_access_denied\"}}").category);
        status.set(401); response.set("{\"error\":{\"message\":\"fictional-key\"}}");
        try { new AiWorkbenchClient(false).models(base,"fictional-key"); fail("expected auth failure"); }
        catch(AiWorkbenchClient.Failure e) { assertEquals("AUTH",e.category); assertFalse(e.getMessage().contains("fictional-key")); }
    }
    @Test public void timeoutIsNotBalanceOrAuthentication() {
        try { new AiWorkbenchClient(false,100,40,150).models(base+"/slow","fictional-key"); fail("expected timeout"); }
        catch(AiWorkbenchClient.Failure e) { assertEquals("TIMEOUT",e.category); }
    }
    @Test public void redirectNeverForwardsCredential() {
        status.set(302);
        try { new AiWorkbenchClient(false).models(base,"fictional-key"); fail("expected redirect refusal"); }
        catch(AiWorkbenchClient.Failure e) { assertEquals("REDIRECT",e.category); }
        assertEquals(1,calls.get());
    }
    @Test public void invalidResponsesAreNotConnectionFailures() {
        response.set("not json");
        try { new AiWorkbenchClient(false).models(base,"fictional-key"); fail("expected invalid JSON"); }
        catch(AiWorkbenchClient.Failure e) { assertEquals("INVALID_RESPONSE",e.category); }
    }
    @Test public void queryAndUserInfoAreRejectedBeforeAnyNetwork() {
        for (String url: Arrays.asList(base+"?key=fictional-key","https://user:pass@example.invalid/v1")) {
            try { AiWorkbenchClient.endpoint(url,"models",false); fail("expected rejection"); }
            catch(AiWorkbenchClient.Failure e) { assertEquals("INVALID_CONFIG",e.category); }
        }
        assertEquals(0,calls.get());
    }
    @Test public void emptyModelListIsValidAndNoModelIsAutomaticallyChosen() {
        response.set("{\"data\":[]}");
        assertTrue(new AiWorkbenchClient(false).models(base,"fictional-key").isEmpty());
    }
    @Test public void keyInPathIsRejectedWithoutSendingOrEchoing() {
        try { new AiWorkbenchClient(false).models(base + "/fictional-key", "fictional-key"); fail("expected rejection"); }
        catch(AiWorkbenchClient.Failure e) { assertEquals("INVALID_CONFIG", e.category); assertFalse(e.getMessage().contains("fictional-key")); }
        assertEquals(0,calls.get());
        assertFalse(AiWorkbenchClient.safe("echo fictional-key", " fictional-key ").contains("fictional-key"));
    }
    @Test public void encodedKeyInPathIsAlsoRejectedBeforeSending() {
        try { new AiWorkbenchClient(false).models(base + "/fictional%2Dkey", "fictional-key"); fail("expected rejection"); }
        catch(AiWorkbenchClient.Failure e) { assertEquals("INVALID_CONFIG", e.category); }
        assertEquals(0,calls.get());
    }
}
