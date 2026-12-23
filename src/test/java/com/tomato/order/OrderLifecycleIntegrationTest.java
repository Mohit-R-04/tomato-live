package com.tomato.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.AbstractIntegrationTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end lifecycle over real HTTP against real Postgres + Redis:
 * registration, idempotent creation, payment gating, role/ownership checks, the state
 * machine, dispatch through the queue, offer acceptance and delivery.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OrderLifecycleIntegrationTest extends AbstractIntegrationTest {

    private static final double LAT = 13.0827;
    private static final double LNG = 80.2707;

    private String riderId;
    private String riderToken;
    private String restaurantId;
    private String restaurantToken;
    private String customerToken;
    private String otherCustomerToken;

    @BeforeAll
    void setUpActors() {
        JsonNode actors = createActors(1, 1, 2, LAT, LNG, 1);
        riderId = actors.path("riders").get(0).path("id").asText();
        riderToken = actors.path("riders").get(0).path("token").asText();
        restaurantId = actors.path("restaurants").get(0).path("id").asText();
        restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        customerToken = actors.path("customers").get(0).path("token").asText();
        otherCustomerToken = actors.path("customers").get(1).path("token").asText();
        ping(riderId, riderToken, LAT, LNG);
    }

    @Test
    void fullLifecycleFromPlacedToDelivered() {
        String key = newKey();
        ResponseEntity<String> created = createOrder(customerToken, key, restaurantId, LAT, LNG, inlineItems());
        assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
        JsonNode order = json(created);
        String orderId = order.path("id").asText();
        assertThat(order.path("status").asText()).isEqualTo("PLACED");
        assertThat(order.path("payment_status").asText()).isEqualTo("PENDING");
        assertThat(order.path("total").decimalValue()).isEqualByComparingTo(new BigDecimal("450.00"));

        // Identical retry with the same Idempotency-Key returns the original order.
        ResponseEntity<String> replay = createOrder(customerToken, key, restaurantId, LAT, LNG, inlineItems());
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(json(replay).path("id").asText()).isEqualTo(orderId);
        assertThat(jdbc.queryForObject("select count(*) from orders where id = ?::uuid", Integer.class, orderId)).isEqualTo(1);

        // Same key with a different payload is rejected.
        ResponseEntity<String> reused = createOrder(customerToken, key, restaurantId, LAT, LNG,
                List.of(Map.of("name", "Tomato Dosa", "quantity", 3, "unit_price", 210)));
        assertThat(reused.getStatusCode().value()).isEqualTo(409);
        assertThat(json(reused).path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

        // Ownership: another customer cannot read it.
        assertThat(getOrder(otherCustomerToken, orderId).getStatusCode().value()).isEqualTo(403);
        // Unauthenticated is 401.
        assertThat(exchange(HttpMethod.GET, "/api/orders/" + orderId, null, null).getStatusCode().value()).isEqualTo(401);

        // Payment gate: restaurant cannot accept before payment succeeds.
        ResponseEntity<String> earlyAccept = updateStatus(restaurantToken, orderId, "ACCEPTED");
        assertThat(earlyAccept.getStatusCode().value()).isEqualTo(409);
        assertThat(json(earlyAccept).path("code").asText()).isEqualTo("PAYMENT_REQUIRED");

        // Customer cannot accept their own order.
        assertThat(updateStatus(customerToken, orderId, "ACCEPTED").getStatusCode().value()).isEqualTo(403);

        // Signed webhook marks it paid.
        ResponseEntity<String> paid = payOrder(orderId, new BigDecimal("450.00"), "evt-" + newKey());
        assertThat(json(paid).path("status").asText()).isEqualTo("processed");
        assertThat(json(getOrder(customerToken, orderId)).path("payment_status").asText()).isEqualTo("PAID");

        // Illegal jump: READY before ACCEPTED.
        assertThat(updateStatus(restaurantToken, orderId, "READY").getStatusCode().value()).isEqualTo(409);

        // Restaurant accepts, then marks READY (queues dispatch in the same transaction).
        assertThat(updateStatus(restaurantToken, orderId, "ACCEPTED").getStatusCode().value()).isEqualTo(200);
        assertThat(updateStatus(restaurantToken, orderId, "ACCEPTED").getStatusCode().value()).isEqualTo(200); // idempotent repeat
        assertThat(updateStatus(restaurantToken, orderId, "PLACED").getStatusCode().value()).isEqualTo(409);   // backwards
        assertThat(updateStatus(restaurantToken, orderId, "READY").getStatusCode().value()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from dispatch_jobs where order_id = ?::uuid and status in ('COMPLETED')",
                Integer.class, orderId)).isZero();

        // The background worker offers the order to the only online rider.
        JsonNode offer = awaitOffer(riderId, riderToken, 8000);
        assertThat(offer.path("order_id").asText()).isEqualTo(orderId);
        String offerId = offer.path("offer_id").asText();

        // Customer cannot accept an offer (rider-only action).
        assertThat(exchange(HttpMethod.POST, "/api/riders/" + riderId + "/offers/" + offerId + "/accept", customerToken, null)
                .getStatusCode().value()).isEqualTo(403);

        ResponseEntity<String> accepted = acceptOffer(riderId, riderToken, offerId);
        assertThat(accepted.getStatusCode().value()).as(accepted.getBody()).isEqualTo(200);
        JsonNode acceptBody = json(accepted);
        assertThat(acceptBody.path("status").asText()).isEqualTo("ACCEPTED");
        assertThat(acceptBody.path("assignment_id").asText()).isNotBlank();

        JsonNode afterAssign = json(getOrder(customerToken, orderId));
        assertThat(afterAssign.path("rider_id").asText()).isEqualTo(riderId);
        assertThat(afterAssign.path("status").asText()).isEqualTo("READY");
        assertThat(offersOf(riderId, riderToken)).isEmpty();

        // Accepting again is idempotent for the same rider.
        ResponseEntity<String> acceptAgain = acceptOffer(riderId, riderToken, offerId);
        assertThat(acceptAgain.getStatusCode().value()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from assignments where order_id = ?::uuid", Integer.class, orderId)).isEqualTo(1);

        // Only the assigned rider can pick up; restaurant cannot.
        assertThat(updateStatus(restaurantToken, orderId, "PICKED_UP").getStatusCode().value()).isEqualTo(403);
        assertThat(updateStatus(riderToken, orderId, "PICKED_UP").getStatusCode().value()).isEqualTo(200);
        assertThat(updateStatus(riderToken, orderId, "DELIVERED").getStatusCode().value()).isEqualTo(200);

        JsonNode delivered = json(getOrder(customerToken, orderId));
        assertThat(delivered.path("status").asText()).isEqualTo("DELIVERED");
        assertThat(delivered.path("delivered_at").asText()).isNotBlank();

        assertThat(jdbc.queryForObject("select status from rider_reservations where order_id = ?::uuid", String.class, orderId))
                .isEqualTo("FULFILLED");
        assertThat(jdbc.queryForObject("select status from assignments where order_id = ?::uuid", String.class, orderId))
                .isEqualTo("COMPLETED");
        // Capacity is free again.
        assertThat(jdbc.queryForObject("select count(*) from rider_reservations where rider_id = ?::uuid and status = 'ACTIVE'",
                Integer.class, riderId)).isZero();

        // Delivered is terminal.
        assertThat(updateStatus(riderToken, orderId, "CANCELLED").getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void cancellationRulesAreEnforced() {
        ResponseEntity<String> created = createOrder(customerToken, newKey(), restaurantId, LAT, LNG, inlineItems());
        String orderId = orderId(created);

        // A different customer and the restaurant cannot cancel someone else's PLACED order (restaurant can, customer cannot).
        assertThat(updateStatus(otherCustomerToken, orderId, "CANCELLED").getStatusCode().value()).isEqualTo(403);

        ResponseEntity<String> cancelled = updateStatus(customerToken, orderId, "CANCELLED");
        assertThat(cancelled.getStatusCode().value()).isEqualTo(200);
        assertThat(json(cancelled).path("status").asText()).isEqualTo("CANCELLED");

        // Terminal: nothing can follow.
        assertThat(updateStatus(restaurantToken, orderId, "ACCEPTED").getStatusCode().value()).isEqualTo(409);
        assertThat(updateStatus(customerToken, orderId, "CANCELLED").getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void validationErrorsUseTheConsistentEnvelope() {
        ResponseEntity<String> bad = exchange(HttpMethod.POST, "/api/orders", customerToken,
                Map.of("restaurant_id", restaurantId, "items", List.of(), "delivery_lat", LAT, "delivery_lng", LNG));
        assertThat(bad.getStatusCode().value()).isEqualTo(400);
        JsonNode body = json(bad);
        assertThat(body.path("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(body.path("correlation_id").asText()).isNotBlank();
        assertThat(body.path("details").isArray()).isTrue();

        // Rider location input validation.
        ResponseEntity<String> badPing = exchange(HttpMethod.POST, "/api/riders/" + riderId + "/location", riderToken,
                Map.of("lat", 200, "lng", LNG));
        assertThat(badPing.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void adminCanReadAnyOrder() {
        ResponseEntity<String> login = exchange(HttpMethod.POST, "/api/auth/login", null,
                Map.of("email", "admin@tomato.live", "password", "Admin@12345"));
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        String adminToken = json(login).path("access_token").asText();
        assertThat(adminToken).isNotBlank();
        ResponseEntity<String> list = exchange(HttpMethod.GET, "/api/orders", adminToken, null);
        assertThat(list.getStatusCode().value()).isEqualTo(200);
        assertThat(json(list).size()).isGreaterThan(0);
    }

    @Test
    void registerAndLoginWithBcrypt() {
        String email = "owner-" + newKey() + "@example.com";
        ResponseEntity<String> register = exchange(HttpMethod.POST, "/api/auth/register", null, Map.of(
                "email", email, "password", "Secret123!", "role", "RESTAURANT",
                "restaurant_name", "Test Kitchen", "lat", LAT, "lng", LNG));
        assertThat(register.getStatusCode().value()).as(register.getBody()).isEqualTo(201);
        assertThat(json(register).path("access_token").asText()).isNotBlank();

        assertThat(exchange(HttpMethod.POST, "/api/auth/login", null, Map.of("email", email, "password", "wrong-password"))
                .getStatusCode().value()).isEqualTo(401);
        ResponseEntity<String> login = exchange(HttpMethod.POST, "/api/auth/login", null, Map.of("email", email, "password", "Secret123!"));
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        String token = json(login).path("access_token").asText();
        ResponseEntity<String> me = exchange(HttpMethod.GET, "/api/auth/me", token, null);
        assertThat(json(me).path("role").asText()).isEqualTo("RESTAURANT");
        assertThat(json(me).path("profile_id").asText()).isNotBlank();

        // Duplicate email is rejected.
        assertThat(exchange(HttpMethod.POST, "/api/auth/register", null, Map.of(
                "email", email, "password", "Secret123!", "role", "CUSTOMER", "name", "Dup"))
                .getStatusCode().value()).isEqualTo(409);

        // Admin cannot self-register.
        assertThat(exchange(HttpMethod.POST, "/api/auth/register", null, Map.of(
                "email", "evil-" + newKey() + "@example.com", "password", "Secret123!", "role", "ADMIN"))
                .getStatusCode().value()).isEqualTo(403);
    }

    private JsonNode awaitOffer(String riderId, String token, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            JsonNode offers = offersOf(riderId, token);
            if (offers.size() > 0) {
                return offers.get(0);
            }
            sleep(50);
        }
        throw new AssertionError("No offer arrived for rider " + riderId + " jobs="
                + jdbc.queryForList("select status, attempts, last_error from dispatch_jobs")
                + " offers=" + jdbc.queryForList("select status from rider_offers")
                + " riders=" + jdbc.queryForList("select online, capacity from riders where id = ?::uuid", riderId));
    }
}
