package com.getjobs.application.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class CorsConfigTest {
    @Test
    void localManagementOriginsCanReadApiWithoutCredentialSharing() throws Exception {
        for (String origin : new String[]{"http://localhost:6866", "http://127.0.0.1:6866",
                "http://[::1]:6866", "http://localhost:9527"}) {
            MockHttpServletRequest request = request("GET", origin);
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicBoolean reachedApi = new AtomicBoolean();
            new CorsConfig(9527).corsFilter().doFilter(request, response,
                    (req, res) -> reachedApi.set(true));
            assertTrue(reachedApi.get());
            if ("http://localhost:9527".equals(origin)) {
                assertNull(response.getHeader("Access-Control-Allow-Origin")); // Same-origin request.
            } else {
                assertEquals(origin, response.getHeader("Access-Control-Allow-Origin"));
            }
            assertNull(response.getHeader("Access-Control-Allow-Credentials"));
        }
    }

    @Test
    void externalWebsiteCannotReadCookiesOrSubmitCommands() throws Exception {
        for (String method : new String[]{"GET", "POST", "OPTIONS"}) {
            MockHttpServletRequest request = request(method, "https://example.com");
            if ("OPTIONS".equals(method)) request.addHeader("Access-Control-Request-Method", "POST");
            MockHttpServletResponse response = new MockHttpServletResponse();
            new CorsConfig(9527).corsFilter().doFilter(request, response,
                    (req, res) -> fail("Untrusted origin reached API"));
            assertEquals(403, response.getStatus());
            assertNull(response.getHeader("Access-Control-Allow-Origin"));
        }
    }

    @Test
    void trustedPreflightAndLocalRequestsWithoutOriginStillWork() throws Exception {
        MockHttpServletRequest preflight = request("OPTIONS", "http://localhost:6866");
        preflight.addHeader("Access-Control-Request-Method", "POST");
        preflight.addHeader("Access-Control-Request-Headers", "content-type");
        MockHttpServletResponse response = new MockHttpServletResponse();
        new CorsConfig(9527).corsFilter().doFilter(preflight, response,
                (req, res) -> fail("Preflight must not execute a controller"));
        assertEquals(200, response.getStatus());
        assertTrue(response.getHeader("Access-Control-Allow-Methods").contains("POST"));

        AtomicBoolean reachedApi = new AtomicBoolean();
        new CorsConfig(9527).corsFilter().doFilter(new MockHttpServletRequest("GET", "/api/config"),
                new MockHttpServletResponse(), (req, res) -> reachedApi.set(true));
        assertTrue(reachedApi.get());
    }

    private static MockHttpServletRequest request(String method, String origin) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/api/cookie/boss");
        request.setServerName("localhost");
        request.setServerPort(9527);
        request.addHeader("Origin", origin);
        return request;
    }
}
