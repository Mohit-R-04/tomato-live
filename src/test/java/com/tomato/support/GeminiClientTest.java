package com.tomato.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.tomato.config.TomatoProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Exercises the real HTTP tool-calling loop against a local stub of the Gemini REST API —
 * no network, no API key. The stub records every request body so the test can assert the
 * exact contract: tool declarations, verbatim model turn echo (thoughtSignature), and
 * functionResponse carrying the backend tool's output.
 */
class GeminiClientTest {

    private static final String ORDER_ID = "11111111-1111-1111-1111-111111111111";
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger responsesServed = new AtomicInteger();
    private HttpServer server;
    private List<String> responseQueue = List.of();

    private GeminiClient client(int totalTimeoutMs, List<String> responses, int responseStatus) throws IOException {
        responseQueue = responses;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(body);
            int index = responsesServed.getAndIncrement();
            String response = index < responseQueue.size() ? responseQueue.get(index) : responseQueue.get(responseQueue.size() - 1);
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + ((InetSocketAddress) server.getAddress()).getPort() + "/v1beta";
        TomatoProperties props = new TomatoProperties(null, null, null, null, null, null,
                new TomatoProperties.Support(4),
                new TomatoProperties.Gemini("test-key", "test-model", baseUrl, 3000, totalTimeoutMs),
                null, null);
        return new GeminiClient(props, mapper);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static List<GeminiClient.ToolSpec> specs() {
        return List.of(new GeminiClient.ToolSpec("getOrderDetails", "Fetch order"),
                new GeminiClient.ToolSpec("calculateETA", "Compute ETA"));
    }

    private static String functionCallResponse(String signature) {
        return """
                {"candidates":[{"content":{"role":"model","parts":[
                  {"functionCall":{"name":"getOrderDetails","args":{"order_id":"%s"}},"thoughtSignature":"%s"}
                ]}}]}
                """.formatted(ORDER_ID, signature);
    }

    private static String textResponse(String text) {
        return """
                {"candidates":[{"content":{"role":"model","parts":[{"text":"%s"}]}}]}
                """.formatted(text);
    }

    @Test
    void toolCallLoopExecutesBackendToolAndReturnsGroundedText() throws Exception {
        GeminiClient client = client(20_000, List.of(functionCallResponse("sig-abc"), textResponse("Your order is READY.")), 200);
        List<GeminiClient.ToolInvocation> invoked = new ArrayList<>();
        Function<GeminiClient.ToolInvocation, Map<String, Object>> executor = invocation -> {
            invoked.add(invocation);
            return Map.of("status", "READY", "rider_id", "r-1", "eta_seconds", 540);
        };

        GeminiClient.GeminiResult result = client.generate("sys", "Where is my order?", specs(), executor);

        assertThat(result.text()).isEqualTo("Your order is READY.");
        assertThat(result.toolsUsed()).containsExactly("getOrderDetails");
        assertThat(result.rounds()).isEqualTo(2);
        assertThat(invoked).hasSize(1);
        assertThat(invoked.get(0).name()).isEqualTo("getOrderDetails");
        assertThat(invoked.get(0).args()).containsEntry("order_id", ORDER_ID);

        // --- request contract ---
        assertThat(requests).hasSize(2);
        JsonNode first = mapper.readTree(requests.get(0));
        assertThat(first.path("system_instruction").path("parts").get(0).path("text").asText()).isEqualTo("sys");
        assertThat(first.path("tools").get(0).path("function_declarations")).hasSize(2);
        assertThat(first.path("tools").get(0).path("function_declarations").get(0).path("name").asText()).isEqualTo("getOrderDetails");

        JsonNode second = mapper.readTree(requests.get(1));
        JsonNode contents = second.path("contents");
        assertThat(contents).hasSize(3);
        // The model turn is echoed verbatim, including the thoughtSignature Gemini 3 models require.
        assertThat(contents.get(1).path("role").asText()).isEqualTo("model");
        assertThat(contents.get(1).path("parts").get(0).path("thoughtSignature").asText()).isEqualTo("sig-abc");
        // The tool turn carries the real backend result.
        JsonNode toolPart = contents.get(2).path("parts").get(0).path("functionResponse");
        assertThat(toolPart.path("name").asText()).isEqualTo("getOrderDetails");
        assertThat(toolPart.path("response").path("result").path("status").asText()).isEqualTo("READY");
        assertThat(toolPart.path("response").path("result").path("eta_seconds").asInt()).isEqualTo(540);
    }

    @Test
    void toolFailureIsReturnedToTheModelAsAnErrorNotInventedData() throws Exception {
        GeminiClient client = client(20_000, List.of(functionCallResponse("sig"), textResponse("That information is unavailable.")), 200);
        GeminiClient.GeminiResult result = client.generate("sys", "Where is it?", specs(), invocation -> {
            throw new IllegalStateException("order store unavailable");
        });
        assertThat(result.text()).isEqualTo("That information is unavailable.");
        JsonNode second = mapper.readTree(requests.get(1));
        String toolResult = second.path("contents").get(2).path("parts").get(0)
                .path("functionResponse").path("response").path("result").path("error").asText();
        assertThat(toolResult).contains("getOrderDetails").contains("order store unavailable");
    }

    @Test
    void retriesOnceOnTransient503ThenSucceeds() throws Exception {
        responseQueue = List.of();
        // custom sequence with mixed statuses: use a status-aware stub
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(body);
            int n = calls.incrementAndGet();
            byte[] bytes = (n == 1 ? "{\"error\":{\"message\":\"high demand\"}}" : textResponse("Recovered answer"))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(n == 1 ? 503 : 200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + ((InetSocketAddress) server.getAddress()).getPort() + "/v1beta";
        GeminiClient client = new GeminiClient(new TomatoProperties(null, null, null, null, null, null,
                new TomatoProperties.Support(4),
                new TomatoProperties.Gemini("test-key", "test-model", baseUrl, 3000, 20_000), null, null), mapper);

        GeminiClient.GeminiResult result = client.generate("sys", "question", specs(), invocation -> Map.of());
        assertThat(result.text()).isEqualTo("Recovered answer");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void persistentFailureRaisesGeminiExceptionWithHttpStatus() throws Exception {
        GeminiClient client = client(20_000, List.of("{\"error\":{\"message\":\"high demand\"}}"), 503);
        assertThatThrownBy(() -> client.generate("sys", "q", specs(), invocation -> Map.of()))
                .isInstanceOf(GeminiClient.GeminiException.class)
                .hasMessageContaining("HTTP 503")
                .hasMessageContaining("high demand");
        assertThat(requests).hasSize(2); // initial attempt + one retry
    }

    @Test
    void retiredModel404IsNotRetriedAndSurfacesTheApiMessage() throws Exception {
        GeminiClient client = client(20_000,
                List.of("{\"error\":{\"message\":\"models/gemini-2.0-flash is no longer available\"}}"), 404);
        assertThatThrownBy(() -> client.generate("sys", "q", specs(), invocation -> Map.of()))
                .isInstanceOf(GeminiClient.GeminiException.class)
                .hasMessageContaining("HTTP 404")
                .hasMessageContaining("no longer available");
        assertThat(requests).hasSize(1);
    }

    @Test
    void missingCandidatesRaisesGeminiException() throws Exception {
        GeminiClient client = client(20_000, List.of("{}"), 200);
        assertThatThrownBy(() -> client.generate("sys", "q", specs(), invocation -> Map.of()))
                .isInstanceOf(GeminiClient.GeminiException.class)
                .hasMessageContaining("no content parts");
    }

    @Test
    void totalTimeBudgetStopsAdditionalRounds() throws Exception {
        GeminiClient client = client(1, List.of(functionCallResponse("sig"), textResponse("too late")), 200);
        assertThatThrownBy(() -> client.generate("sys", "q", specs(), invocation -> Map.of("status", "READY")))
                .isInstanceOf(GeminiClient.GeminiException.class)
                .hasMessageContaining("time budget");
        assertThat(requests).hasSize(1);
    }

    @Test
    void unconfiguredKeyFailsFast() {
        GeminiClient client = new GeminiClient(new TomatoProperties(null, null, null, null, null, null,
                new TomatoProperties.Support(4),
                new TomatoProperties.Gemini("", "test-model", "http://127.0.0.1:1/v1beta", 500, 1000), null, null), mapper);
        assertThat(client.isConfigured()).isFalse();
        assertThatThrownBy(() -> client.generate("sys", "q", specs(), invocation -> Map.of()))
                .isInstanceOf(GeminiClient.GeminiException.class)
                .hasMessageContaining("not configured");
    }

    @Test
    void directTextAnswerWithoutToolCallIsAccepted() throws Exception {
        GeminiClient client = client(20_000, List.of(textResponse("Hello, how can I help with your order?")), 200);
        GeminiClient.GeminiResult result = client.generate("sys", "hi", specs(), invocation -> Map.of());
        assertThat(result.text()).isEqualTo("Hello, how can I help with your order?");
        assertThat(result.toolsUsed()).isEmpty();
        assertThat(result.rounds()).isEqualTo(1);
        assertThat(UUID.fromString(ORDER_ID)).isNotNull();
    }
}
