package com.tomato.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SupportAndEvalIntegrationTest extends AbstractIntegrationTest {

    @Test
    void evalActorsAreRealUsersWithUsableTokens() {
        JsonNode actors = createActors(2, 1, 1, 16.0, 78.0, 2);
        assertThat(actors.path("riders").size()).isEqualTo(2);
        assertThat(actors.path("riders").get(0).path("capacity").asInt()).isEqualTo(2);

        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        ResponseEntity<String> profile = exchange(HttpMethod.GET, "/api/riders/" + riderId, riderToken, null);
        assertThat(profile.getStatusCode().value()).isEqualTo(200);
        assertThat(json(profile).path("capacity").asInt()).isEqualTo(2);
        String customerToken = actors.path("customers").get(0).path("token").asText();
        ResponseEntity<String> me = exchange(HttpMethod.GET, "/api/auth/me", customerToken, null);
        assertThat(json(me).path("role").asText()).isEqualTo("CUSTOMER");
        assertThat(jdbc.queryForObject("select count(*) from users where email like 'eval-rider-%@eval.tomato.local'", Integer.class))
                .isGreaterThanOrEqualTo(2);
    }

    @Test
    void supportAnswersOnlyFromToolsAndNeverInventsState() {
        double lat = 16.0;
        double lng = 78.0;
        JsonNode actors = createActors(1, 1, 2, lat, lng, 1);
        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();
        String otherCustomerToken = actors.path("customers").get(1).path("token").asText();
        ping(riderId, riderToken, lat, lng);

        String orderId = createPaidReadyOrder(customerToken, restaurantToken, restaurantId, lat + 0.01, lng + 0.01);

        // Assign the rider so location/ETA tools have real data.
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

        // Without a Gemini key the deterministic grounded fallback answers.
        ResponseEntity<String> response = exchange(HttpMethod.POST, "/api/support/ask", customerToken,
                Map.of("order_id", orderId, "question", "Where is my order and why is it late?"));
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        JsonNode body = json(response);
        assertThat(body.path("order_id").asText()).isEqualTo(orderId);
        assertThat(body.path("source").asText()).isEqualTo("fallback");
        List<String> toolsUsed = new java.util.ArrayList<>();
        body.path("tools_used").forEach(n -> toolsUsed.add(n.asText()));
        assertThat(toolsUsed).contains("getOrderDetails", "calculateETA", "getDelayReason");
        assertThat(body.path("answer").asText())
                .contains("READY")
                .doesNotContain("DELIVERED")
                .contains("Delay assessment");
        assertThat(Set.of("RESTAURANT_DELAY", "RIDER_UNAVAILABLE", "TRAFFIC_DELAY", "PAYMENT_DELAY", "UNKNOWN"))
                .contains(body.path("delay_reason").asText());

        // The classification is persisted on the order for ops.
        assertThat(json(getOrder(customerToken, orderId)).path("delay_reason").asText()).isNotBlank();

        // Access control.
        assertThat(exchange(HttpMethod.POST, "/api/support/ask", otherCustomerToken,
                Map.of("order_id", orderId, "question", "Where is my order?")).getStatusCode().value()).isEqualTo(403);
        assertThat(exchange(HttpMethod.POST, "/api/support/ask", null,
                Map.of("order_id", orderId, "question", "Where is my order?")).getStatusCode().value()).isEqualTo(401);
        assertThat(exchange(HttpMethod.POST, "/api/support/ask", customerToken,
                Map.of("order_id", orderId, "question", "")).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void supportForUnpaidOrderReportsPaymentStateFromData() {
        double lat = 16.1;
        double lng = 78.1;
        JsonNode actors = createActors(0, 1, 1, lat, lng, 1);
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();
        ResponseEntity<String> created = createOrder(customerToken, newKey(), restaurantId, lat, lng, inlineItems());
        String orderId = orderId(created);

        ResponseEntity<String> response = exchange(HttpMethod.POST, "/api/support/ask", customerToken,
                Map.of("order_id", orderId, "question", "Why is my order not being prepared?"));
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode body = json(response);
        assertThat(body.path("answer").asText()).contains("PLACED").contains("pending");
        assertThat(body.path("tools_used").toString()).contains("getOrderDetails");
    }
}
