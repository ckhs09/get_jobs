package com.getjobs.application.service;

import java.util.Locale;

/**
 * AI 服务端返回的 HTTP 错误。
 *
 * <p>把“可重试”和“额度耗尽”显式建模，避免调用方把所有失败都当成暂时性故障，
 * 也避免把“AI 没回话”误判成“AI 明确拒绝”。</p>
 */
public final class AiRequestException extends RuntimeException {
    private final int statusCode;
    private final boolean retryable;
    private final boolean quotaExhausted;
    private final long retryAfterMs;

    public AiRequestException(String message, int statusCode, boolean retryable,
                              boolean quotaExhausted, long retryAfterMs) {
        super(message);
        this.statusCode = statusCode;
        this.retryable = retryable;
        this.quotaExhausted = quotaExhausted;
        this.retryAfterMs = Math.max(0L, retryAfterMs);
    }

    public int getStatusCode() {
        return statusCode;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public boolean isQuotaExhausted() {
        return quotaExhausted;
    }

    public long getRetryAfterMs() {
        return retryAfterMs;
    }

    public static AiRequestException httpFailure(String label, int statusCode, String body,
                                                 long retryAfterMs) {
        String lowerBody = body == null ? "" : body.toLowerCase(Locale.ROOT);
        boolean quotaExhausted = statusCode == 402 || (statusCode == 429 && isQuotaBody(lowerBody));
        boolean retryable = !quotaExhausted
                && (statusCode == 408 || statusCode == 409 || statusCode == 425
                || statusCode == 429 || statusCode >= 500);
        String message = label + "AI请求失败，状态码: " + statusCode + ", 详情: " + body;
        return new AiRequestException(message, statusCode, retryable, quotaExhausted, retryAfterMs);
    }

    public static boolean isRetryable(Throwable error) {
        AiRequestException aiError = find(error);
        return aiError == null || aiError.isRetryable();
    }

    public static boolean isQuotaExhausted(Throwable error) {
        AiRequestException aiError = find(error);
        return aiError != null && aiError.isQuotaExhausted();
    }

    public static long retryAfterMs(Throwable error) {
        AiRequestException aiError = find(error);
        return aiError == null ? 0L : aiError.getRetryAfterMs();
    }

    private static AiRequestException find(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof AiRequestException aiError) {
                return aiError;
            }
            current = current.getCause();
        }
        return null;
    }

    private static boolean isQuotaBody(String lowerBody) {
        return lowerBody.contains("daily_limit_exceeded")
                || lowerBody.contains("daily usage limit exceeded")
                || lowerBody.contains("usage_limit_exceeded")
                || lowerBody.contains("insufficient_quota")
                || lowerBody.contains("quota_exceeded")
                || lowerBody.contains("exceeded your current quota")
                || lowerBody.contains("余额不足")
                || lowerBody.contains("额度已用尽");
    }
}
