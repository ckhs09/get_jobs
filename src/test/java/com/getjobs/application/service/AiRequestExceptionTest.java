package com.getjobs.application.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiRequestExceptionTest {

    @Test
    void dailyLimit429IsQuotaExhaustedAndNotRetryable() {
        String body = "{\"code\":\"USAGE_LIMIT_EXCEEDED\",\"message\":"
                + "\"error: code=429 reason=\\\"DAILY_LIMIT_EXCEEDED\\\" "
                + "message=\\\"daily usage limit exceeded\\\"\"}";

        AiRequestException error = AiRequestException.httpFailure("主", 429, body, 0L);

        assertTrue(error.isQuotaExhausted());
        assertFalse(error.isRetryable());
    }

    @Test
    void ordinaryRateLimitCanBeRetried() {
        AiRequestException error = AiRequestException.httpFailure(
                "主", 429, "{\"message\":\"too many requests\"}", 1_000L);

        assertFalse(error.isQuotaExhausted());
        assertTrue(error.isRetryable());
    }

    @Test
    void gatewayFailureCanBeRetried() {
        AiRequestException error = AiRequestException.httpFailure(
                "主", 503, "{\"message\":\"service unavailable\"}", 0L);

        assertFalse(error.isQuotaExhausted());
        assertTrue(error.isRetryable());
    }
}
