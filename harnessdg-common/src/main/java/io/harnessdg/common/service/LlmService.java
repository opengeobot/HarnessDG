package io.harnessdg.common.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.common.exception.ApiError;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class LlmService {
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int timeoutSec;
    private final ObjectMapper mapper;
    private final HttpClient http;

    public LlmService(
            @Value("${dg.llm.base-url:}") String baseUrl,
            @Value("${dg.llm.api-key:}") String apiKey,
            @Value("${dg.llm.model:deepseek}") String model,
            @Value("${dg.llm.timeout-sec:60}") int timeoutSec,
            ObjectMapper mapper) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.strip().replaceAll("/+$", "");
        this.apiKey = apiKey == null ? "" : apiKey.strip();
        this.model = (model == null || model.isBlank()) ? "deepseek" : model.strip();
        this.timeoutSec = Math.max(10, Math.min(180, timeoutSec));
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .proxy(ProxySelector.of(null))
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public boolean isConfigured() {
        return !baseUrl.isEmpty() && !apiKey.isEmpty();
    }

    public String getModel() {
        return model;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public static String maskKey(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String k = raw.strip();
        if (k.length() <= 8) return "****";
        if (k.length() <= 14) return k.substring(0, 3) + "****" + k.substring(k.length() - 3);
        return k.substring(0, 7) + "****" + k.substring(k.length() - 4);
    }

    public Map<String, Object> status() {
        var out = new LinkedHashMap<String, Object>();
        out.put("configured", isConfigured());
        out.put("base_url", baseUrl);
        out.put("model", model);
        out.put("api_key_masked", maskKey(apiKey));
        out.put("timeout_sec", timeoutSec);
        return out;
    }

    public record LlmReply(String content, String resolvedModel, long latencyMs) {}

    public LlmReply chat(String systemPrompt, String userPrompt, double temperature, int maxTokens) {
        if (!isConfigured()) {
            throw new ApiError(503, "LLM_NOT_CONFIGURED", "尚未配置大模型连接信息（DG_LLM_BASE_URL / DG_LLM_API_KEY）");
        }
        long t0 = System.nanoTime();
        try {
            var messages = new ArrayList<Map<String, String>>();
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                messages.add(Map.of("role", "system", "content", systemPrompt));
            }
            messages.add(Map.of("role", "user", "content", userPrompt == null ? "" : userPrompt));

            var payload = new LinkedHashMap<String, Object>();
            payload.put("model", model);
            payload.put("messages", messages);
            payload.put("temperature", temperature);
            payload.put("max_tokens", maxTokens);

            String endpoint = baseUrl.endsWith("/chat/completions") ? baseUrl : baseUrl + "/chat/completions";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long latencyMs = (System.nanoTime() - t0) / 1_000_000L;
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String snippet = resp.body() == null ? "" : resp.body().replaceAll("\\s+", " ");
                if (snippet.length() > 240) snippet = snippet.substring(0, 240) + "...";
                throw new ApiError(502, "LLM_UPSTREAM_ERROR",
                        "大模型接口返回 HTTP " + resp.statusCode() + (snippet.isEmpty() ? "" : ": " + snippet));
            }

            JsonNode root = mapper.readTree(resp.body());
            String resolvedModel = root.path("model").asText(model);
            JsonNode msgNode = root.path("choices").path(0).path("message");
            String content = msgNode.path("content").asText("");
            if (content.isBlank()) {
                content = msgNode.path("reasoning_content").asText("");
            }
            return new LlmReply(content.strip(), resolvedModel, latencyMs);
        } catch (ApiError ae) {
            throw ae;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new ApiError(502, "LLM_INTERRUPTED", "大模型调用被中断");
        } catch (Exception ex) {
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            throw new ApiError(502, "LLM_CALL_FAILED", "调用大模型失败：" + msg);
        }
    }

    public Map<String, Object> testConnectivity() {
        var out = new LinkedHashMap<String, Object>(status());
        if (!isConfigured()) {
            out.put("ok", false);
            out.put("error", "未配置 DG_LLM_BASE_URL 或 DG_LLM_API_KEY");
            return out;
        }
        try {
            LlmReply reply = chat("你是连通性检测助手。", "请仅回复OK两个字母", 0.0, 16);
            out.put("ok", true);
            out.put("resolved_model", reply.resolvedModel());
            out.put("latency_ms", reply.latencyMs());
            out.put("reply_preview", reply.content().length() > 60 ? reply.content().substring(0, 60) : reply.content());
            out.put("error", "");
        } catch (Exception ex) {
            out.put("ok", false);
            out.put("error", ex.getMessage());
        }
        return out;
    }

    public static String extractJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String text = raw.strip();
        if (text.contains("```")) {
            int startFence = text.indexOf("```");
            int lineEnd = text.indexOf('\n', startFence);
            int endFence = text.lastIndexOf("```");
            if (lineEnd > startFence && endFence > lineEnd) {
                text = text.substring(lineEnd + 1, endFence).strip();
            }
        }
        int first = text.indexOf('{');
        int last = text.lastIndexOf('}');
        if (first >= 0 && last > first) {
            return text.substring(first, last + 1).strip();
        }
        return "";
    }
}
