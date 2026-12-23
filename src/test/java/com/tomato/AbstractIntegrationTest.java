package com.tomato;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared Testcontainers wiring (singleton containers reused by every integration test
 * class in the JVM) plus a small HTTP client tailored to the API.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@SuppressWarnings("unchecked")
public abstract class AbstractIntegrationTest {

    protected static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("tomato")
            .withUsername("tomato")
            .withPassword("tomato");
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379)
            .waitingFor(Wait.forListeningPort());

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.url", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        registry.add("tomato.eval.enabled", () -> "true");
        registry.add("tomato.dispatch.offer-ttl-seconds", () -> "3");
        registry.add("tomato.dispatch.poll-interval-ms", () -> "40");
        registry.add("tomato.dispatch.retry-backoff-seconds", () -> "1");
        registry.add("tomato.dispatch.expiry-sweep-interval-ms", () -> "200");
        registry.add("tomato.dispatch.search-radius-km", () -> "10");
        registry.add("tomato.rider.heartbeat-scan-interval-ms", () -> "500");
        registry.add("tomato.rider.location-snapshot-interval-seconds", () -> "0");
        registry.add("tomato.outbox.poll-interval-ms", () -> "100");
        registry.add("tomato.tracking.location-broadcast-min-interval-ms", () -> "0");
        registry.add("tomato.tracking.heartbeat-interval-ms", () -> "500");
        registry.add("tomato.gemini.api-key", () -> "");
    }

    @Autowired
    protected TestRestTemplate rest;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected ObjectMapper objectMapper;

    private final java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(10)).build();

    // ---------- HTTP helpers (java.net.http.HttpClient: no JDK auth-retry quirks on 401) ----------

    protected ResponseEntity<String> exchange(HttpMethod method, String path, String token, Object body) {
        return send(method.name(), path, token, body, null);
    }

    protected ResponseEntity<String> send(String method, String path, String token, Object body,
                                          java.util.Map<String, String> extraHeaders) {
        String json;
        try {
            json = body == null ? null : body instanceof String s ? s : objectMapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        java.net.http.HttpRequest.Builder builder = java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(rest.getRootUri() + path))
                .timeout(java.time.Duration.ofSeconds(30))
                .header("Content-Type", "application/json");
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (extraHeaders != null) {
            extraHeaders.forEach(builder::header);
        }
        builder.method(method, json == null
                ? java.net.http.HttpRequest.BodyPublishers.noBody()
                : java.net.http.HttpRequest.BodyPublishers.ofString(json));
        try {
            java.net.http.HttpResponse<String> response = client.send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            HttpHeaders headers = new HttpHeaders();
            response.headers().map().forEach((k, v) -> {
                if (!k.startsWith(":")) {
                    headers.put(k, v);
                }
            });
            return new ResponseEntity<>(response.body(), headers, org.springframework.http.HttpStatusCode.valueOf(response.statusCode()));
        } catch (Exception e) {
            throw new IllegalStateException("HTTP " + method + " " + path + " failed", e);
        }
    }

    protected JsonNode json(ResponseEntity<String> response) {
        try {
            return objectMapper.readTree(response.getBody());
        } catch (Exception e) {
            throw new IllegalStateException("Not JSON: " + response.getBody(), e);
        }
    }

    /** Creates riders/restaurants/customers through the public eval hook. */
    protected JsonNode createActors(int riders, int restaurants, int customers, double lat, double lng, int capacity) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("riders", riders);
        body.put("restaurants", restaurants);
        body.put("customers", customers);
        body.put("near", Map.of("lat", lat, "lng", lng));
        body.put("rider_capacity", capacity);
        ResponseEntity<String> response = exchange(HttpMethod.POST, "/api/eval/actors", null, body);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        return json(response);
    }

    protected void ping(String riderId, String token, double lat, double lng) {
        ResponseEntity<String> response = exchange(HttpMethod.POST, "/api/riders/" + riderId + "/location", token,
                Map.of("lat", lat, "lng", lng));
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(202);
    }

    protected ResponseEntity<String> createOrder(String customerToken, String idempotencyKey, String restaurantId,
                                                 double lat, double lng, List<Map<String, Object>> items) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("restaurant_id", restaurantId);
        body.put("delivery_lat", lat);
        body.put("delivery_lng", lng);
        body.put("items", items);
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        if (idempotencyKey != null) {
            headers.put("Idempotency-Key", idempotencyKey);
        }
        return send("POST", "/api/orders", customerToken, body, headers);
    }

    protected List<Map<String, Object>> inlineItems() {
        return List.of(Map.of("name", "Tomato Dosa", "quantity", 2, "unit_price", 210));
    }

    protected ResponseEntity<String> updateStatus(String token, String orderId, String status) {
        return exchange(HttpMethod.POST, "/api/orders/" + orderId + "/status", token, Map.of("status", status));
    }

    protected ResponseEntity<String> getOrder(String token, String orderId) {
        return exchange(HttpMethod.GET, "/api/orders/" + orderId, token, null);
    }

    protected ResponseEntity<String> sendWebhook(String rawBody, String signature) {
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        if (signature != null) {
            headers.put("X-Signature", signature);
        }
        return send("POST", "/api/payments/webhook", null, rawBody, headers);
    }

    protected ResponseEntity<String> payOrder(String orderId, BigDecimal amount, String eventId) {
        String raw = "{\"id\":\"" + eventId + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId
                + "\",\"amount\":" + amount.toPlainString() + "}}";
        long timestamp = java.time.Instant.now().getEpochSecond();
        return sendWebhook(raw, sign(raw, timestamp));
    }

    protected String sign(String rawBody, long timestamp) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(WEBHOOK_SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] digest = mac.doFinal(rawBody.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return "t=" + timestamp + ",v1=" + java.util.HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected String newKey() {
        return "idem-" + UUID.randomUUID();
    }

    protected String orderId(ResponseEntity<String> response) {
        return json(response).path("id").asText();
    }

    protected JsonNode offersOf(String riderId, String riderToken) {
        ResponseEntity<String> response = exchange(HttpMethod.GET, "/api/riders/" + riderId + "/offers", riderToken, null);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        return json(response).path("offers");
    }

    protected ResponseEntity<String> acceptOffer(String riderId, String riderToken, String offerId) {
        return exchange(HttpMethod.POST, "/api/riders/" + riderId + "/offers/" + offerId + "/accept", riderToken, null);
    }

    protected String awaitOrderStatus(String token, String orderId, String expected, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String last = null;
        while (System.currentTimeMillis() < deadline) {
            last = json(getOrder(token, orderId)).path("status").asText();
            if (expected.equals(last)) {
                return last;
            }
            sleep(50);
        }
        throw new AssertionError("Order " + orderId + " never reached " + expected + " (last=" + last + ")");
    }

    protected String awaitRiderAssigned(String token, String orderId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            JsonNode node = json(getOrder(token, orderId));
            if (!node.path("rider_id").isMissingNode() && !node.path("rider_id").isNull()) {
                return node.path("rider_id").asText();
            }
            sleep(50);
        }
        throw new AssertionError("Order " + orderId + " was never assigned to a rider");
    }

    protected static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Runs an order through create (paid) -> ACCEPTED -> READY and returns the order id. */
    protected String createPaidReadyOrder(String customerToken, String restaurantToken, String restaurantId,
                                          double lat, double lng) {
        ResponseEntity<String> created = createOrder(customerToken, newKey(), restaurantId, lat, lng, inlineItems());
        assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
        String orderId = orderId(created);
        BigDecimal total = json(created).path("total").decimalValue();
        ResponseEntity<String> paid = payOrder(orderId, total, "evt-" + UUID.randomUUID());
        assertThat(paid.getStatusCode().value()).as(paid.getBody()).isEqualTo(200);
        assertThat(json(paid).path("status").asText()).isEqualTo("processed");
        assertThat(updateStatus(restaurantToken, orderId, "ACCEPTED").getStatusCode().value()).isEqualTo(200);
        assertThat(updateStatus(restaurantToken, orderId, "READY").getStatusCode().value()).isEqualTo(200);
        return orderId;
    }
}
