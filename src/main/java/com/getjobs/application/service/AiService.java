package com.getjobs.application.service;

import com.getjobs.application.entity.AiEntity;
import com.getjobs.application.mapper.AiMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AI 服务（Spring 管理）
 * 主通道（BASE_URL）优先；主通道连接失败、认证失效或额度耗尽时自动切备用通道（FALLBACK_*）。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class AiService {
    private final ConfigService configService;
    private final AiMapper aiMapper;

    /** 主站连续连不上次数；达到阈值后短时跳过主站，少白等 */
    private final AtomicInteger primaryFailStreak = new AtomicInteger(0);
    /** 跳过主站直到该时刻（epoch ms） */
    private final AtomicLong skipPrimaryUntilMs = new AtomicLong(0);
    private static final int PRIMARY_FAIL_THRESHOLD = 2;
    private static final long SKIP_PRIMARY_MS = 30_000;
    private static final long SKIP_PRIMARY_QUOTA_MS = 10 * 60_000L;

    /**
     * 发送 AI 请求（非流式）并返回回复内容。
     */
    public String sendRequest(String content) {
        return sendRequest(content, null);
    }

    /**
     * @param maxOutputTokens 限制生成长度；列表 true/false 初筛传小值可明显加速。null 表示不限制。
     */
    public String sendRequest(String content, Integer maxOutputTokens) {
        var cfg = configService.getAiConfigs();
        String primaryUrl = cfg.get("BASE_URL");
        String primaryKey = cfg.get("API_KEY");
        String primaryModel = cfg.get("MODEL");

        String fallbackUrl = blankToNull(cfg.get("FALLBACK_BASE_URL"));
        String fallbackKey = blankToNull(cfg.get("FALLBACK_API_KEY"));
        String fallbackModel = blankToNull(cfg.get("FALLBACK_MODEL"));
        boolean hasFallback = fallbackUrl != null && fallbackKey != null && fallbackModel != null;

        boolean skipPrimary = hasFallback && System.currentTimeMillis() < skipPrimaryUntilMs.get();
        if (skipPrimary) {
            log.info("主AI通道暂不可用，本请求直走备用：{}", fallbackUrl);
            return sendToProvider("备用", fallbackUrl, fallbackKey, fallbackModel, content, maxOutputTokens);
        }

        try {
            String result = sendToProvider("主", primaryUrl, primaryKey, primaryModel, content, maxOutputTokens);
            primaryFailStreak.set(0);
            return result;
        } catch (Exception primaryEx) {
            boolean connectivityFailure = isConnectivityFailure(primaryEx);
            boolean authenticationFailure = isAuthenticationFailure(primaryEx);
            boolean quotaExhausted = AiRequestException.isQuotaExhausted(primaryEx);
            boolean retryableFailure = AiRequestException.isRetryable(primaryEx);
            if (!hasFallback || (!connectivityFailure && !authenticationFailure
                    && !quotaExhausted && !retryableFailure)) {
                throw wrap(primaryEx);
            }
            if (quotaExhausted) {
                long skipMs = Math.max(AiRequestException.retryAfterMs(primaryEx), SKIP_PRIMARY_QUOTA_MS);
                skipPrimaryUntilMs.accumulateAndGet(System.currentTimeMillis() + skipMs,
                        (current, candidate) -> Math.max(current, candidate));
                log.warn("主AI通道额度已耗尽，后续{}分钟优先走备用：{}",
                        skipMs / 60_000, fallbackUrl);
            } else {
                int streak = primaryFailStreak.incrementAndGet();
                if (authenticationFailure || streak >= PRIMARY_FAIL_THRESHOLD) {
                    skipPrimaryUntilMs.set(System.currentTimeMillis() + SKIP_PRIMARY_MS);
                    log.warn("主AI通道{}，后续{}秒优先走备用",
                            authenticationFailure ? "认证失败" : "连续" + streak + "次不可用",
                            SKIP_PRIMARY_MS / 1000);
                }
            }
            log.warn("主AI通道不可用，切换备用：{} | 原因：{}", fallbackUrl, rootMessage(primaryEx));
            try {
                return sendToProvider("备用", fallbackUrl, fallbackKey, fallbackModel, content, maxOutputTokens);
            } catch (Exception fallbackEx) {
                log.error("备用AI通道也失败", fallbackEx);
                throw wrap(fallbackEx);
            }
        }
    }

    private String sendToProvider(String label, String baseUrl, String apiKey, String model,
                                  String content, Integer maxOutputTokens) {
        String endpoint = isResponsesModel(model)
                ? buildResponsesEndpoint(baseUrl)
                : buildChatCompletionsEndpoint(baseUrl);

        int connectTimeoutSec = 5;
        int requestTimeoutSec = 30;

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(connectTimeoutSec))
                .build();

        JSONObject requestData = new JSONObject();
        requestData.put("model", model);
        requestData.put("temperature", 0.5);
        if (endpoint.endsWith("/responses")) {
            requestData.put("input", content);
            if (maxOutputTokens != null && maxOutputTokens > 0) {
                requestData.put("max_output_tokens", maxOutputTokens);
            }
        } else {
            JSONArray messages = new JSONArray();
            JSONObject message = new JSONObject();
            message.put("role", "user");
            message.put("content", content);
            messages.put(message);
            requestData.put("messages", messages);
            // GLM / DeepSeek V4 的 reasoning token 也计入 max_tokens。列表初筛只需要 true/false，
            // 若不关闭思考，16 个 token 可能全部被 reasoning_content 消耗，最终 content 为空。
            if (isGlmModel(model) || isDeepSeekV4Model(model)) {
                JSONObject thinking = new JSONObject();
                thinking.put("type", "disabled");
                requestData.put("thinking", thinking);
            }
            if (maxOutputTokens != null && maxOutputTokens > 0) {
                requestData.put("max_tokens", maxOutputTokens);
            }
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .header("api-key", apiKey)
                .timeout(Duration.ofSeconds(requestTimeoutSec))
                .POST(HttpRequest.BodyPublishers.ofString(requestData.toString()))
                .build();

        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                try {
                    return parseSuccessBody(endpoint, response.body());
                } catch (TruncatedReasoningException e) {
                    if ((!isGlmModel(model) && !isDeepSeekV4Model(model))
                            || maxOutputTokens == null || maxOutputTokens >= 256) {
                        throw e;
                    }
                    log.warn("思考输出截断且没有最终内容，使用 256 tokens 重试一次");
                    return sendToProvider(label, baseUrl, apiKey, model, content, 256);
                }
            }
            log.error("{}AI请求失败: status={}, endpoint={}, body={}",
                    label, response.statusCode(), endpoint, response.body());
            if (!endpoint.endsWith("/responses") && containsReasoningParamError(response.body())) {
                String responsesEndpoint = buildResponsesEndpoint(baseUrl);
                log.warn("检测到 reasoning 相关参数错误，自动切换到 Responses API 重试: {}", responsesEndpoint);
                return sendRequestViaResponses(content, apiKey, model, responsesEndpoint, maxOutputTokens);
            }
            throw AiRequestException.httpFailure(label, response.statusCode(), response.body(),
                    retryAfterMs(response));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            log.warn("{}AI调用异常: {} | {}", label, endpoint, rootMessage(e));
            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        }
    }

    private String parseSuccessBody(String endpoint, String body) {
        JSONObject responseObject = new JSONObject(body);
        String requestId = responseObject.optString("id");
        long created = responseObject.optLong("created", 0);
        String usedModel = responseObject.optString("model");

        String responseContent;
        if (endpoint.endsWith("/responses")) {
            responseContent = extractResponsesText(responseObject);
        } else {
            responseContent = extractChatCompletionsText(responseObject);
        }

        if (responseContent == null || responseContent.isBlank()) {
            if (!endpoint.endsWith("/responses") && isTruncatedReasoning(responseObject)) {
                throw new TruncatedReasoningException();
            }
            // 绝不能把整段 HTTP JSON 当招呼语返回（否则会原样打进 Boss 聊天框）
            log.error("AI响应解析失败，未提取到文本内容: endpoint={}, bodySnippet={}",
                    endpoint, body != null && body.length() > 400 ? body.substring(0, 400) + "..." : body);
            throw new RuntimeException("AI响应解析失败：未提取到文本内容");
        }

        JSONObject usageObject = responseObject.optJSONObject("usage");
        int promptTokens = usageObject != null ? usageObject.optInt("prompt_tokens", -1) : -1;
        int completionTokens = usageObject != null ? usageObject.optInt("completion_tokens", -1) : -1;
        int totalTokens = usageObject != null ? usageObject.optInt("total_tokens", -1) : -1;

        LocalDateTime createdTime = created > 0
                ? Instant.ofEpochSecond(created).atZone(ZoneId.systemDefault()).toLocalDateTime()
                : LocalDateTime.now();
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

        log.info("AI响应: id={}, time={}, model={}, promptTokens={}, completionTokens={}, totalTokens={}, contentLen={}",
                requestId, createdTime.format(formatter), usedModel, promptTokens, completionTokens, totalTokens,
                responseContent.length());

        return responseContent;
    }

    /**
     * Chat Completions：choices[0].message.content，兼容 content 为 string 或多段数组。
     */
    private String extractChatCompletionsText(JSONObject responseObject) {
        // Responses API 没有 choices；作为兜底调用时不要打 WARN，避免刷屏误导
        if (responseObject == null || !responseObject.has("choices")) {
            return null;
        }
        try {
            JSONObject messageObject = responseObject.getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message");
            return extractMessageContent(messageObject.opt("content"));
        } catch (Exception e) {
            log.warn("解析 chat/completions 文本失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Responses API：优先 output_text；否则遍历 output[].content[].text。
     * 旧逻辑在解析失败时直接 return 整段 body，会导致 Boss 聊天框发出完整 JSON。
     */
    private String extractResponsesText(JSONObject responseObject) {
        String outputText = responseObject.optString("output_text", "").trim();
        if (!outputText.isEmpty()) {
            return outputText;
        }

        // 少数网关仍包一层 choices
        String fromChoices = extractChatCompletionsText(responseObject);
        if (fromChoices != null && !fromChoices.isBlank()) {
            return fromChoices;
        }

        JSONArray output = responseObject.optJSONArray("output");
        if (output == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < output.length(); i++) {
            JSONObject item = output.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String type = item.optString("type", "");
            // message / output_text 等
            if ("message".equals(type) || item.has("content")) {
                Object content = item.opt("content");
                String text = extractMessageContent(content);
                if (text != null && !text.isBlank()) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(text);
                }
            } else if ("output_text".equals(type) || item.has("text")) {
                String text = item.optString("text", "").trim();
                if (!text.isEmpty()) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(text);
                }
            }
        }
        String joined = sb.toString().trim();
        return joined.isEmpty() ? null : joined;
    }

    /** content 可能是 String，也可能是 [{type,text}] / [{type,output_text}] */
    private String extractMessageContent(Object content) {
        if (content == null || content == JSONObject.NULL) {
            return null;
        }
        if (content instanceof String s) {
            return s;
        }
        if (content instanceof JSONArray arr) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                Object part = arr.opt(i);
                if (part instanceof String ps) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(ps);
                    continue;
                }
                if (!(part instanceof JSONObject obj)) {
                    continue;
                }
                String text = obj.optString("text", "");
                if (text.isEmpty()) {
                    text = obj.optString("output_text", "");
                }
                if (text.isEmpty() && obj.opt("content") instanceof String cs) {
                    text = cs;
                }
                if (!text.isEmpty()) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(text);
                }
            }
            String joined = sb.toString().trim();
            return joined.isEmpty() ? null : joined;
        }
        return String.valueOf(content);
    }

    /** 连接超时、EOF、网关挂掉等 —— 值得切备用 */
    private boolean isConnectivityFailure(Throwable e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof HttpConnectTimeoutException
                    || cur instanceof HttpTimeoutException
                    || cur instanceof ConnectException) {
                return true;
            }
            if (cur instanceof IOException) {
                String msg = cur.getMessage() == null ? "" : cur.getMessage().toLowerCase();
                if (msg.contains("timed out")
                        || msg.contains("timeout")
                        || msg.contains("eof")
                        || msg.contains("connection")
                        || msg.contains("网关异常")
                        || msg.contains("reset")) {
                    return true;
                }
            }
            String msg = cur.getMessage() == null ? "" : cur.getMessage().toLowerCase();
            if (msg.contains("timed out") || msg.contains("eof reached")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /** 401/403 或明确的无效密钥：继续重试没有意义，直接使用备用通道。 */
    private boolean isAuthenticationFailure(Throwable e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof AiRequestException aiError
                    && (aiError.getStatusCode() == 401 || aiError.getStatusCode() == 403)) {
                return true;
            }
            String msg = cur.getMessage() == null ? "" : cur.getMessage().toLowerCase();
            if (msg.contains("status=401")
                    || msg.contains("status=403")
                    || msg.contains("状态码: 401")
                    || msg.contains("状态码: 403")
                    || msg.contains("invalid_api_key")
                    || msg.contains("invalid api key")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static long retryAfterMs(HttpResponse<?> response) {
        long retryAfter = parseRetryAfterMs(response.headers().firstValue("retry-after").orElse(null));
        if (retryAfter > 0) {
            return retryAfter;
        }
        return parseRetryAfterMs(response.headers().firstValue("x-ratelimit-reset").orElse(null));
    }

    private static long parseRetryAfterMs(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            long seconds = Long.parseLong(value.trim());
            if (seconds > 1_000_000_000_000L) {
                return Math.max(0L, seconds - System.currentTimeMillis());
            }
            if (seconds > 1_000_000_000L) {
                return Math.max(0L, seconds * 1000L - System.currentTimeMillis());
            }
            return Math.max(0L, seconds * 1000L);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String rootMessage(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.getClass().getSimpleName() + ": " + cur.getMessage();
    }

    private static RuntimeException wrap(Exception e) {
        return e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
    }

    private String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) return "";
        String trimmed = baseUrl.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private String buildChatCompletionsEndpoint(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (normalized.endsWith("/v1") || normalized.contains("/v1/")) {
            return normalized + "/chat/completions";
        }
        return normalized + "/v1/chat/completions";
    }

    private String buildResponsesEndpoint(String baseUrl) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (normalized.endsWith("/v1") || normalized.contains("/v1/")) {
            return normalized + "/responses";
        }
        return normalized + "/v1/responses";
    }

    private boolean isResponsesModel(String model) {
        if (model == null) return false;
        String m = model.toLowerCase();
        return m.contains("o1") || m.contains("o3") || m.contains("o4")
                || m.contains("4.1") || m.contains("reasoner")
                || m.contains("4o-mini") || m.contains("gpt-4o-mini")
                || m.startsWith("gpt-5");
    }

    private boolean isGlmModel(String model) {
        return model != null && model.toLowerCase().startsWith("glm-");
    }

    private boolean isDeepSeekV4Model(String model) {
        return model != null && model.toLowerCase().startsWith("deepseek-v4");
    }

    private boolean isTruncatedReasoning(JSONObject responseObject) {
        try {
            JSONObject choice = responseObject.getJSONArray("choices").getJSONObject(0);
            JSONObject message = choice.getJSONObject("message");
            return "length".equals(choice.optString("finish_reason"))
                    && message.optString("content", "").isBlank()
                    && !message.optString("reasoning_content", "").isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    private static final class TruncatedReasoningException extends RuntimeException {
        private TruncatedReasoningException() {
            super("GLM reasoning content was truncated before final content was generated");
        }
    }

    private boolean containsReasoningParamError(String body) {
        if (body == null) return false;
        String s = body.toLowerCase();
        return (s.contains("reasoning") && s.contains("unsupported_value"))
                || s.contains("reasoning.summary");
    }

    private String sendRequestViaResponses(String content, String apiKey, String model, String endpoint,
                                           Integer maxOutputTokens) {
        int connectTimeoutSec = 5;
        int requestTimeoutSec = 30;
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(connectTimeoutSec))
                .build();

        JSONObject requestData = new JSONObject();
        requestData.put("model", model);
        requestData.put("temperature", 0.5);
        requestData.put("input", content);
        if (maxOutputTokens != null && maxOutputTokens > 0) {
            requestData.put("max_output_tokens", maxOutputTokens);
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .header("api-key", apiKey)
                .timeout(Duration.ofSeconds(requestTimeoutSec))
                .POST(HttpRequest.BodyPublishers.ofString(requestData.toString()))
                .build();

        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return parseSuccessBody(endpoint, response.body());
            }
            log.error("Responses API 调用失败: status={}, endpoint={}, body={}", response.statusCode(), endpoint, response.body());
            throw AiRequestException.httpFailure("Responses ", response.statusCode(), response.body(),
                    retryAfterMs(response));
        } catch (Exception e) {
            log.warn("Responses API 调用异常: {}", rootMessage(e));
            throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
        }
    }

    // ================= 合并的 AI 配置管理方法 =================

    @Transactional(readOnly = true)
    public AiEntity getAiConfig() {
        var list = aiMapper.selectList(null);
        AiEntity aiEntity = (list == null || list.isEmpty()) ? null : list.get(list.size() - 1);
        if (aiEntity == null) {
            aiEntity = createDefaultConfig();
        }
        return aiEntity;
    }

    @Transactional(readOnly = true)
    public java.util.List<AiEntity> getAllAiConfigs() {
        return aiMapper.selectList(null);
    }

    @Transactional(readOnly = true)
    public AiEntity getAiConfigById(Long id) {
        return aiMapper.selectById(id);
    }

    @Transactional
    public AiEntity saveOrUpdateAiConfig(String introduce, String prompt) {
        var list = aiMapper.selectList(null);
        AiEntity aiEntity = (list == null || list.isEmpty()) ? null : list.get(list.size() - 1);

        if (aiEntity == null) {
            aiEntity = new AiEntity();
            aiEntity.setIntroduce(introduce);
            aiEntity.setPrompt(prompt);
            aiEntity.setCreatedAt(java.time.LocalDateTime.now());
            aiEntity.setUpdatedAt(java.time.LocalDateTime.now());
            aiMapper.insert(aiEntity);
            log.info("创建新的AI配置，ID: {}", aiEntity.getId());
        } else {
            aiEntity.setIntroduce(introduce);
            aiEntity.setPrompt(prompt);
            aiEntity.setUpdatedAt(java.time.LocalDateTime.now());
            aiMapper.updateById(aiEntity);
            log.info("更新AI配置，ID: {}", aiEntity.getId());
        }

        return aiEntity;
    }

    @Transactional
    public boolean deleteAiConfig(Long id) {
        int result = aiMapper.deleteById(id);
        if (result > 0) {
            log.info("删除AI配置成功，ID: {}", id);
            return true;
        }
        return false;
    }

    @Transactional
    protected AiEntity createDefaultConfig() {
        AiEntity aiEntity = new AiEntity();
        aiEntity.setIntroduce("请在此粘贴完整简历文本");
        aiEntity.setPrompt("根据候选人完整简历和岗位 JD 判断岗位是否值得投递。只筛选岗位并提取一项真实简历证据，不要编写招呼语；输出格式由程序限制。禁止编造简历中没有的经历，不要考虑手机号、邮箱、GitHub 等联系方式。\n简历：\n%s\n关键词：%s\n职位名称：%s\n职位描述：%s\n参考语：%s");
        aiEntity.setCreatedAt(java.time.LocalDateTime.now());
        aiEntity.setUpdatedAt(java.time.LocalDateTime.now());
        aiMapper.insert(aiEntity);
        log.info("创建默认AI配置，ID: {}", aiEntity.getId());
        return aiEntity;
    }
}
