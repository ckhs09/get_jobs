package com.getjobs.application.service;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Explicit, single-provider diagnostics. No settings, DB, browser, logging or fallback. */
public final class AiWorkbenchClient {
    public static final class Failure extends RuntimeException {
        public final String category;
        public final int status;
        Failure(String category, int status, String detail) { super(detail); this.category = category; this.status = status; }
    }
    private final int connectMs, readMs;
    private final boolean allowHttp;
    private final long deadline;
    public int successfulRequests;
    public Failure lastFailure;
    public AiWorkbenchClient(boolean allowHttp) { this(allowHttp, 5000, 20000, 90000); }
    public AiWorkbenchClient(boolean allowHttp, int connectMs, int readMs, long budgetMs) {
        this.allowHttp = allowHttp; this.connectMs = connectMs; this.readMs = readMs;
        deadline = System.nanoTime() + budgetMs * 1000000L;
    }
    public static String endpoint(String base, String operation, boolean allowHttp) {
        try {
            URI uri = new URI(base.trim());
            String scheme = uri.getScheme(), host = uri.getHost();
            if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null)
                throw new IllegalArgumentException();
            boolean local = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host) || "::1".equals(host);
            if (!("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme) && (allowHttp || local)))
                throw new IllegalArgumentException();
            String path = uri.getPath() == null ? "" : uri.getPath().replaceAll("/+$", "");
            if (path.endsWith("/models") || path.endsWith("/chat/completions")) throw new IllegalArgumentException();
            if (!path.endsWith("/v1")) path += "/v1";
            String suffix = "models".equals(operation) ? "/models" : "/chat/completions";
            return new URI(scheme, null, host, uri.getPort(), path + suffix, null, null).toASCIIString();
        } catch (Exception e) { throw new Failure("INVALID_CONFIG", 0, "地址无效：填写根地址或 Base URL，不含账号、查询参数或片段；远程服务默认要求 HTTPS。"); }
    }
    public static String safe(String text, String key) {
        String value = text == null ? "" : text;
        if (key != null && !key.trim().isEmpty()) value = value.replace(key.trim(), "[已隐藏密钥]");
        return value.replaceAll("(?i)Bearer\\s+[^\\s\"']+", "Bearer [已隐藏]")
                .replaceAll("sk-[A-Za-z0-9_-]{8,}", "[已隐藏密钥]");
    }
    public List<String> models(String base, String key) {
        JSONObject root = request(base, key, "models", null);
        JSONArray data = root.optJSONArray("data");
        if (data == null) throw fail("INVALID_RESPONSE", 200, "服务响应缺少 data 模型列表。");
        Set<String> ids = new TreeSet<>();
        for (int i = 0; i < Math.min(data.length(), 2000); i++) {
            JSONObject row = data.optJSONObject(i);
            String id = row == null ? "" : row.optString("id", "");
            if (!id.isEmpty() && id.length() <= 256 && !id.contains(key.trim()) && !id.contains("\n")) ids.add(id);
        }
        return new ArrayList<>(ids);
    }
    public String complete(String base, String key, String model, String prompt, int tokens) {
        if (model == null || model.trim().isEmpty()) throw fail("INVALID_CONFIG", 0, "请明确选择或输入模型。");
        JSONObject body;
        try {
            body = new JSONObject().put("model", model.trim()).put("stream", false)
                    .put("max_tokens", tokens).put("temperature", 0.4)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt)));
        } catch (Exception e) { throw fail("INVALID_CONFIG", 0, "无法构造请求，请核对模型和输入。"); }
        JSONObject root = request(base, key, "chat", body);
        JSONArray choices = root.optJSONArray("choices");
        JSONObject row = choices == null || choices.length() == 0 ? null : choices.optJSONObject(0);
        JSONObject message = row == null ? null : row.optJSONObject("message");
        Object content = message == null ? null : message.opt("content");
        String text = content instanceof String ? (String) content : "";
        if (content instanceof JSONArray) {
            StringBuilder parts = new StringBuilder();
            for (int i = 0; i < ((JSONArray) content).length(); i++) {
                JSONObject part = ((JSONArray) content).optJSONObject(i);
                if (part != null) parts.append(part.optString("text", ""));
            }
            text = parts.toString();
        }
        if (text.trim().isEmpty()) throw fail("INVALID_RESPONSE", 200, "服务已响应，但没有聊天文本；可能不支持此聊天接口或输出格式不兼容。");
        return safe(text.trim(), key);
    }
    public String test(String base, String key, String model) {
        return complete(base, key, model, "Reply with OK only.", 16);
    }
    private Failure fail(String category, int status, String text) {
        lastFailure = new Failure(category, status, text); return lastFailure;
    }
    public static Failure classify(int status, String body) {
        String code = "", message = "";
        try {
            JSONObject root = new JSONObject(body); JSONObject error = root.optJSONObject("error");
            if (error != null) { code = error.optString("code", ""); message = error.optString("message", ""); }
        } catch (Exception ignored) {}
        String all = (code + " " + message).toLowerCase(Locale.ROOT);
        if (all.contains("insufficient_balance") || all.contains("insufficient balance") || all.contains("余额不足") || all.contains("balance_not_enough"))
            return new Failure("BALANCE", status, "服务明确返回余额不足，请到该服务核对。");
        if (all.contains("model_not_found") || all.contains("model_not_available") || all.contains("model_access_denied") || all.contains("model not found")
                || all.contains("model does not exist") || all.contains("not a chat model")
                || all.contains("does not support chat"))
            return new Failure("MODEL_UNAVAILABLE", status, "所选模型不存在、不可用或没有权限。");
        if (status == 401 || status == 403) return new Failure("AUTH", status, "鉴权或权限失败，请确认当前地址与对应 API Key。");
        if (status == 408 || status == 504) return new Failure("TIMEOUT", status, "服务或网关报告请求超时，请稍后再试。");
        if (status == 429) return new Failure("RATE_LIMIT", status, "服务限流或配额限制；未据此推断余额不足。");
        if (status == 404) return new Failure("MODEL_UNAVAILABLE", status, "模型或接口不可用，请核对模型名称与 Base URL。");
        if (status >= 300 && status < 400) return new Failure("REDIRECT", status, "服务要求重定向；为保护密钥已拒绝跟随，请人工核对地址。");
        return new Failure("SERVICE_ERROR", status, "服务返回错误（HTTP " + status + "），未将其推断为连接失败或余额不足。");
    }
    private JSONObject request(String base, String key, String operation, JSONObject body) {
        if (key == null || key.trim().isEmpty() || key.contains("\r") || key.contains("\n")) throw fail("INVALID_CONFIG", 0, "请填写并确认当前服务的 API Key。");
        if (base != null && base.contains(key.trim())) throw fail("INVALID_CONFIG", 0, "服务地址疑似含 API Key，已在联网前拒绝。请仅填写服务根地址或 Base URL。");
        HttpURLConnection connection = null;
        try {
            long remaining = (deadline - System.nanoTime()) / 1000000L;
            if (remaining <= 0) throw new SocketTimeoutException();
            String target = endpoint(base, operation, allowHttp);
            if (target.contains(key.trim())) throw fail("INVALID_CONFIG", 0, "服务地址疑似含 API Key，已拒绝联网。");
            URL url = new URL(target);
            connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout((int) Math.min(connectMs, remaining));
            connection.setReadTimeout((int) Math.min(readMs, remaining));
            connection.setRequestProperty("Authorization", "Bearer " + key.trim());
            connection.setRequestProperty("Accept", "application/json");
            if (body != null) {
                connection.setRequestMethod("POST"); connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream out = connection.getOutputStream()) { out.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (stream != null) try (InputStream input = stream) {
                byte[] buffer = new byte[4096]; int n;
                while ((n = input.read(buffer)) != -1) {
                    if (System.nanoTime() > deadline) throw new SocketTimeoutException();
                    if (bytes.size() + n > 1024 * 1024) throw fail("INVALID_RESPONSE", status, "服务响应超过 1 MB，已停止读取。");
                    bytes.write(buffer, 0, n);
                }
            }
            String response = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            if (status < 200 || status >= 300) { lastFailure = classify(status, response); throw lastFailure; }
            successfulRequests++;
            try {
                JSONObject parsed = new JSONObject(response);
                if (parsed.optJSONObject("error") != null) { lastFailure = classify(status,response); throw lastFailure; }
                return parsed;
            } catch (Failure failure) { throw failure; }
            catch (Exception e) { throw fail("INVALID_RESPONSE", status, "服务已响应，但返回内容不是有效 JSON。"); }
        } catch (Failure e) { lastFailure = e; throw e; }
        catch (SocketTimeoutException e) { throw fail("TIMEOUT", 0, "请求超时，请稍后重试或核对服务状态。"); }
        catch (IOException e) { throw fail("CONNECTION", 0, "连接、DNS 或 TLS 失败，请核对地址、网络和证书。"); }
        catch (Exception e) { throw fail("INVALID_RESPONSE", 0, "请求或响应格式异常。"); }
        finally { if (connection != null) connection.disconnect(); }
    }
}