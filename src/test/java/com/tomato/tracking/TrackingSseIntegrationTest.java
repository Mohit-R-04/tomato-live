package com.tomato.tracking;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives a real SSE connection with java.net.http.HttpClient and checks the event
 * sequence: snapshot on connect, status on transition, location+eta on rider ping,
 * stream completion when the order is delivered.
 */
class TrackingSseIntegrationTest extends AbstractIntegrationTest {

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private String awaitLine(BlockingQueue<String> queue, Predicate<String> predicate, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            String line = queue.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (line == null) {
                return null;
            }
            if (predicate.test(line)) {
                return line;
            }
        }
        return null;
    }

    @Test
    void streamsSnapshotStatusLocationEtaAndCompletesOnDelivery() throws Exception {
        double lat = 15.0;
        double lng = 79.0;
        JsonNode actors = createActors(1, 1, 2, lat, lng, 1);
        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();
        String otherCustomerToken = actors.path("customers").get(1).path("token").asText();
        ping(riderId, riderToken, lat, lng);

        String orderId = createPaidReadyOrder(customerToken, restaurantToken, restaurantId, lat + 0.01, lng + 0.01);

        // Another customer cannot subscribe.
        ResponseEntity<String> forbidden = exchange(HttpMethod.GET, "/api/orders/" + orderId + "/track", otherCustomerToken, null);
        assertThat(forbidden.getStatusCode().value()).isEqualTo(403);
        // No token at all → 401.
        ResponseEntity<String> anonymous = exchange(HttpMethod.GET, "/api/orders/" + orderId + "/track", null, null);
        assertThat(anonymous.getStatusCode().value()).isEqualTo(401);

        HttpRequest request = HttpRequest.newBuilder(URI.create(rest.getRootUri() + "/api/orders/" + orderId + "/track"))
                .header("Authorization", "Bearer " + customerToken)
                .header("Accept", "text/event-stream")
                .GET().build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");

        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    lines.add(line);
                }
            } catch (IOException ignored) {
                // stream closed
            } finally {
                lines.add("__EOF__");
            }
        });
        reader.setDaemon(true);
        reader.start();

        // 1. Immediate snapshot with current state.
        assertThat(awaitLine(lines, l -> l.equals("event:snapshot"), 5000)).isNotNull();
        String snapshotData = awaitLine(lines, l -> l.startsWith("data:"), 5000);
        assertThat(snapshotData).contains("\"type\":\"snapshot\"").contains("\"status\":\"READY\"")
                .contains("\"order_id\":\"" + orderId + "\"");

        // 2. Rider receives the offer and accepts → status event with rider id.
        JsonNode offer = null;
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && offer == null) {
            JsonNode offers = offersOf(riderId, riderToken);
            if (offers.size() > 0) {
                offer = offers.get(0);
            } else {
                sleep(100);
            }
        }
        assertThat(offer).isNotNull();
        assertThat(acceptOffer(riderId, riderToken, offer.path("offer_id").asText()).getStatusCode().value()).isEqualTo(200);

        String statusEvent = awaitLine(lines, l -> l.equals("event:status"), 5000);
        assertThat(statusEvent).isNotNull();
        // Status broadcasts may lag behind the accept; wait for the one that carries the rider.
        String statusData = awaitLine(lines, l -> l.startsWith("data:") && l.contains("\"type\":\"status\"")
                && l.contains("\"rider_id\":\"" + riderId + "\""), 8000);
        assertThat(statusData).isNotNull();

        // 3. Rider ping → location + eta events carrying the real coordinates.
        ping(riderId, riderToken, lat + 0.02, lng + 0.02);
        String locationEvent = awaitLine(lines, l -> l.equals("event:location"), 5000);
        assertThat(locationEvent).isNotNull();
        String locationData = awaitLine(lines, l -> l.startsWith("data:") && l.contains("\"type\":\"location\""), 5000);
        assertThat(locationData).contains("\"rider_id\":\"" + riderId + "\"").contains("\"eta_seconds\":");
        String etaEvent = awaitLine(lines, l -> l.equals("event:eta"), 5000);
        assertThat(etaEvent).isNotNull();
        String etaData = awaitLine(lines, l -> l.startsWith("data:") && l.contains("\"type\":\"eta\""), 5000);
        assertThat(etaData).contains("eta_seconds").contains("straight_line_distance/assumed_speed");

        // 4. Status transitions are pushed live.
        assertThat(updateStatus(riderToken, orderId, "PICKED_UP").getStatusCode().value()).isEqualTo(200);
        String pickedUp = awaitLine(lines, l -> l.startsWith("data:") && l.contains("\"status\":\"PICKED_UP\""), 5000);
        assertThat(pickedUp).isNotNull();

        // 5. Delivery pushes DELIVERED and the server closes the stream.
        assertThat(updateStatus(riderToken, orderId, "DELIVERED").getStatusCode().value()).isEqualTo(200);
        String delivered = awaitLine(lines, l -> l.startsWith("data:") && l.contains("\"status\":\"DELIVERED\""), 5000);
        assertThat(delivered).isNotNull();
        assertThat(awaitLine(lines, l -> l.equals("__EOF__"), 5000)).isNotNull();
    }
}
