package com.tomato.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.config.TomatoProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Minimal Gemini REST client with function calling. The client never decides what data to
 * report — it executes the model's tool calls against the backend and feeds the results
 * back, looping until the model produces a final text answer or the round/time budget is spent.
 *
 * Hardening:
 *  - every HTTP call has connect/read timeouts, and the whole tool-calling conversation has a
 *    total deadline ({@code tomato.gemini.total-timeout-ms}) so one slow call cannot pin a request;
 *  - one quick retry on 429/5xx (provider throttling or transient outage);
 *  - model parts are echoed back verbatim (including {@code thoughtSignature}), which Gemini 3
 *    models require for multi-turn function calling;
 *  - any failure raises {@link GeminiException}; the caller answers with the deterministic
 *    tool-grounded fallback instead of failing the request.
 */
@Component
public class GeminiClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiClient.class);

    private final TomatoProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public GeminiClient(TomatoProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.gemini().timeoutMs());
        factory.setReadTimeout(properties.gemini().timeoutMs());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public boolean isConfigured() {
        String key = properties.gemini().apiKey();
        return key != null && !key.isBlank();
    }

    public String model() {
        return properties.gemini().model();
    }

    public record ToolInvocation(String name, Map<String, Object> args) {
    }

    public record ToolSpec(String name, String description) {
    }

    public record GeminiResult(String text, List<String> toolsUsed, int rounds) {
    }

    /**
     * @throws GeminiException on transport/HTTP errors, budget exhaustion or an unusable
     *                         response; callers fall back to the deterministic answer.
     */
    public GeminiResult generate(String systemInstruction, String userPrompt, List<ToolSpec> tools,
                                 Function<ToolInvocation, Map<String, Object>> executor) {
        if (!isConfigured()) {
            throw new GeminiException("GEMINI_API_KEY is not configured");
        }
        long startNanos = System.nanoTime();
        long budgetNanos = properties.gemini().totalTimeoutMs() * 1_000_000L;
        int maxRounds = properties.support().maxToolRounds();
        List<String> toolsUsed = new ArrayList<>();
        List<Map<String, Object>> contents = new ArrayList<>();
        Map<String, Object> userTurn = new LinkedHashMap<>();
        userTurn.put("role", "user");
        userTurn.put("parts", List.of(Map.of("text", userPrompt)));
        contents.add(userTurn);

        String lastText = null;
        for (int round = 0; round <= maxRounds; round++) {
            if (round > 0 && System.nanoTime() - startNanos > budgetNanos) {
                throw new GeminiException("Gemini exceeded the " + properties.gemini().totalTimeoutMs() + " ms time budget");
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("system_instruction", Map.of("parts", List.of(Map.of("text", systemInstruction))));
            body.put("contents", contents);
            body.put("tools", List.of(Map.of("function_declarations", toolDeclarations(tools))));
            body.put("generationConfig", Map.of("temperature", 0.2, "maxOutputTokens", 512));

            JsonNode response = call(body);
            JsonNode parts = response.path("candidates").path(0).path("content").path("parts");
            if (!parts.isArray() || parts.isEmpty()) {
                String blockReason = response.path("promptFeedback").path("blockReason").asText("");
                throw new GeminiException("Gemini returned no content parts" + (blockReason.isEmpty() ? "" : " (blocked: " + blockReason + ")"));
            }

            List<JsonNode> functionCalls = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            for (JsonNode part : parts) {
                if (part.has("functionCall")) {
                    functionCalls.add(part.get("functionCall"));
                } else if (part.has("text")) {
                    text.append(part.get("text").asText());
                }
            }
            if (text.length() > 0) {
                lastText = text.toString();
            }
            if (functionCalls.isEmpty()) {
                if (lastText == null || lastText.isBlank()) {
                    throw new GeminiException("Gemini returned an empty answer");
                }
                log.info("gemini answered model={} rounds={} tools={} elapsedMs={}",
                        properties.gemini().model(), round + 1, toolsUsed, (System.nanoTime() - startNanos) / 1_000_000);
                return new GeminiResult(lastText.trim(), toolsUsed, round + 1);
            }
            if (round == maxRounds) {
                break;
            }

            // Echo the model turn verbatim (keeps thoughtSignature / any extra fields intact).
            Map<String, Object> modelTurn = new LinkedHashMap<>();
            modelTurn.put("role", "model");
            modelTurn.put("parts", objectMapper.convertValue(parts, List.class));
            contents.add(modelTurn);

            List<Map<String, Object>> responseParts = new ArrayList<>();
            for (JsonNode call : functionCalls) {
                String name = call.path("name").asText();
                @SuppressWarnings("unchecked")
                Map<String, Object> args = call.has("args")
                        ? objectMapper.convertValue(call.get("args"), Map.class)
                        : Map.of();
                toolsUsed.add(name);
                Map<String, Object> toolResult;
                try {
                    toolResult = executor.apply(new ToolInvocation(name, args));
                } catch (Exception ex) {
                    // Return the failure to the model so it can say the data is unavailable
                    // instead of inventing an answer.
                    toolResult = Map.of("error", "Tool " + name + " failed: " + ex.getMessage());
                }
                Map<String, Object> part = new LinkedHashMap<>();
                part.put("functionResponse", Map.of("name", name, "response", Map.of("result", toolResult)));
                responseParts.add(part);
            }
            Map<String, Object> toolTurn = new LinkedHashMap<>();
            toolTurn.put("role", "user");
            toolTurn.put("parts", responseParts);
            contents.add(toolTurn);
        }
        if (lastText != null && !lastText.isBlank()) {
            return new GeminiResult(lastText.trim(), toolsUsed, maxRounds + 1);
        }
        throw new GeminiException("Gemini exhausted the tool-call budget without a final answer");
    }

    private JsonNode call(Map<String, Object> body) {
        String payload;
        try {
            payload = objectMapper.writeValueAsString(body);
        } catch (Exception ex) {
            throw new GeminiException("Unable to serialize Gemini request: " + ex.getMessage());
        }
        String url = properties.gemini().baseUrl() + "/models/" + properties.gemini().model()
                + ":generateContent?key=" + properties.gemini().apiKey();

        RestClientResponseException lastHttpError = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                String raw = restClient.post()
                        .uri(URI.create(url))
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(payload)
                        .retrieve()
                        .body(String.class);
                return objectMapper.readTree(raw);
            } catch (RestClientResponseException ex) {
                lastHttpError = ex;
                int status = ex.getStatusCode().value();
                boolean retryable = status == 429 || status >= 500;
                if (!retryable || attempt == 2) {
                    break;
                }
                log.warn("Gemini returned HTTP {} (attempt {}), retrying once", status, attempt);
                sleepQuietly(600);
            } catch (Exception ex) {
                // connection refused, timeout, unreadable body …
                log.warn("Gemini call failed: {}", ex.getMessage());
                throw new GeminiException("Gemini call failed: " + ex.getMessage());
            }
        }
        String detail = lastHttpError == null ? "unknown error"
                : "HTTP " + lastHttpError.getStatusCode().value() + " " + abbreviate(lastHttpError.getResponseBodyAsString(), 240);
        log.warn("Gemini call failed: {}", detail);
        throw new GeminiException("Gemini call failed: " + detail);
    }

    private static String abbreviate(String value, int max) {
        if (value == null) {
            return "";
        }
        String oneLine = value.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "…";
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private List<Map<String, Object>> toolDeclarations(List<ToolSpec> tools) {
        List<Map<String, Object>> declarations = new ArrayList<>();
        for (ToolSpec tool : tools) {
            Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put("type", "OBJECT");
            parameters.put("properties", Map.of("order_id", Map.of("type", "STRING", "description", "Order UUID")));
            parameters.put("required", List.of("order_id"));
            Map<String, Object> declaration = new LinkedHashMap<>();
            declaration.put("name", tool.name());
            declaration.put("description", tool.description());
            declaration.put("parameters", parameters);
            declarations.add(declaration);
        }
        return declarations;
    }

    public static class GeminiException extends RuntimeException {
        public GeminiException(String message) {
            super(message);
        }
    }
}
