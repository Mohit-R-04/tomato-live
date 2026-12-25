package com.tomato.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bonus features end to end on real Postgres + Redis:
 *  - route batching: a capacity-2 rider holding one active order gets a second nearby order
 *    batched onto the same route (shared batch_id, 4-stop route, capacity still enforced);
 *  - surge-aware assignment: with two waiting orders and one rider coming online, the offer
 *    records the surge factor (> 1.00).
 */
class BatchingAndSurgeIntegrationTest extends AbstractIntegrationTest {

    private static final double LAT = 11.50;
    private static final double LNG = 78.50;

    private JsonNode awaitOffer(String riderId, String token, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            JsonNode offers = offersOf(riderId, token);
            if (offers.size() > 0) {
                return offers.get(0);
            }
            sleep(50);
        }
        return null;
    }

    @Test
    void secondOrderIsBatchedOntoTheSameRidersRouteAndCapacityStillHolds() {
        JsonNode actors = createActors(1, 1, 3, LAT, LNG, 2);
        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String c1 = actors.path("customers").get(0).path("token").asText();
        String c2 = actors.path("customers").get(1).path("token").asText();
        String c3 = actors.path("customers").get(2).path("token").asText();
        ping(riderId, riderToken, LAT, LNG);

        // Order A: offered, accepted -> rider now holds one active assignment, one spare slot.
        String orderA = createPaidReadyOrder(c1, restaurantToken, restaurantId, LAT + 0.01, LNG + 0.01);
        JsonNode offerA = awaitOffer(riderId, riderToken, 8000);
        assertThat(offerA).as("first offer for order A").isNotNull();
        assertThat(offerA.path("order_id").asText()).isEqualTo(orderA);
        ResponseEntity<String> accA = acceptOffer(riderId, riderToken, offerA.path("offer_id").asText());
        assertThat(accA.getStatusCode().value()).as(accA.getBody()).isEqualTo(200);

        // Order B: batched onto the same rider (capacity 2, rider at the restaurant, 1 active order).
        String orderB = createPaidReadyOrder(c2, restaurantToken, restaurantId, LAT + 0.02, LNG + 0.02);
        JsonNode offerB = awaitOffer(riderId, riderToken, 8000);
        assertThat(offerB).as("batched second offer for order B").isNotNull();
        assertThat(offerB.path("order_id").asText()).isEqualTo(orderB);
        Map<String, Object> offerRow = jdbc.queryForMap(
                "select batch_with_order_id::text as batch_with, surge_multiplier from rider_offers where order_id = ?::uuid", orderB);
        assertThat(offerRow.get("batch_with")).as("offer B must be batched with order A").isEqualTo(orderA);

        ResponseEntity<String> accB = acceptOffer(riderId, riderToken, offerB.path("offer_id").asText());
        assertThat(accB.getStatusCode().value()).as(accB.getBody()).isEqualTo(200);

        // Both assignments share one batch id.
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select order_id::text as o, batch_id::text as b from assignments where order_id in (?::uuid, ?::uuid) and status = 'ACTIVE'",
                orderA, orderB);
        assertThat(rows).hasSize(2);
        String batchA = (String) rows.stream().filter(r -> orderA.equals(r.get("o"))).findFirst().orElseThrow().get("b");
        String batchB = (String) rows.stream().filter(r -> orderB.equals(r.get("o"))).findFirst().orElseThrow().get("b");
        assertThat(batchA).isNotBlank().isEqualTo(batchB);

        // Route endpoint: 2 orders on one route -> 4 stops, each pickup before its drop-off.
        ResponseEntity<String> routeResponse = exchange(HttpMethod.GET, "/api/riders/" + riderId + "/route", riderToken, null);
        assertThat(routeResponse.getStatusCode().value()).as(routeResponse.getBody()).isEqualTo(200);
        JsonNode route = json(routeResponse);
        assertThat(route.path("batch_size").asInt()).isEqualTo(2);
        assertThat(route.path("batch_id").asText()).isEqualTo(batchA);
        JsonNode stops = route.path("stops");
        assertThat(stops).hasSize(4);
        Map<String, Integer> pickupSeq = new HashMap<>();
        Map<String, Integer> dropSeq = new HashMap<>();
        for (JsonNode stop : stops) {
            String orderId = stop.path("order_id").asText();
            if ("PICKUP".equals(stop.path("type").asText())) {
                pickupSeq.put(orderId, stop.path("sequence").asInt());
            } else {
                dropSeq.put(orderId, stop.path("sequence").asInt());
            }
        }
        assertThat(pickupSeq.keySet()).containsExactlyInAnyOrder(orderA, orderB);
        for (String orderId : List.of(orderA, orderB)) {
            assertThat(pickupSeq.get(orderId)).isLessThan(dropSeq.get(orderId));
        }

        // Capacity is still enforced for batches: a third order is not offered to the full rider.
        createPaidReadyOrder(c3, restaurantToken, restaurantId, LAT + 0.03, LNG + 0.03);
        sleep(1500);
        assertThat(offersOf(riderId, riderToken)).isEmpty();
        assertThat(jdbc.queryForObject(
                "select count(*) from rider_reservations where rider_id = ?::uuid and status = 'ACTIVE'", Integer.class, riderId))
                .isEqualTo(2);

        // Only the rider (or admin) may read the route.
        ResponseEntity<String> forbidden = exchange(HttpMethod.GET, "/api/riders/" + riderId + "/route", c1, null);
        assertThat(forbidden.getStatusCode().value()).isEqualTo(403);

        // Cleanup: deliver both batched orders.
        for (String orderId : List.of(orderA, orderB)) {
            assertThat(updateStatus(riderToken, orderId, "PICKED_UP").getStatusCode().value()).isEqualTo(200);
            assertThat(updateStatus(riderToken, orderId, "DELIVERED").getStatusCode().value()).isEqualTo(200);
        }
        assertThat(jdbc.queryForObject(
                "select count(*) from rider_reservations where rider_id = ?::uuid and status = 'ACTIVE'", Integer.class, riderId))
                .isZero();
    }

    @Test
    void surgeFactorIsRecordedWhenDemandExceedsSupply() {
        double lat = 11.60;
        double lng = 78.60;
        JsonNode actors = createActors(1, 1, 2, lat, lng, 1);
        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String c1 = actors.path("customers").get(0).path("token").asText();
        String c2 = actors.path("customers").get(1).path("token").asText();
        // Eval riders start online; take this one offline so there is no supply while both orders are placed.
        assertThat(send("POST", "/api/riders/" + riderId + "/availability", riderToken, Map.of("online", false), Map.of())
                .getStatusCode().value()).isEqualTo(200);

        String order1 = createPaidReadyOrder(c1, restaurantToken, restaurantId, lat + 0.01, lng);
        String order2 = createPaidReadyOrder(c2, restaurantToken, restaurantId, lat + 0.01, lng);
        sleep(1200);

        // The only rider comes online: 2 waiting READY orders / 1 free rider in the zone -> surge 2.00.
        ping(riderId, riderToken, lat, lng);
        JsonNode offer = awaitOffer(riderId, riderToken, 10000);
        assertThat(offer).as("offer once the only rider comes online").isNotNull();
        assertThat(List.of(order1, order2)).contains(offer.path("order_id").asText());
        BigDecimal surge = jdbc.queryForObject(
                "select surge_multiplier from rider_offers where id = ?::uuid", BigDecimal.class,
                UUID.fromString(offer.path("offer_id").asText()));
        assertThat(surge).as("surge factor recorded on the offer").isGreaterThan(BigDecimal.ONE);

        // Cleanup.
        assertThat(acceptOffer(riderId, riderToken, offer.path("offer_id").asText()).getStatusCode().value()).isEqualTo(200);
        assertThat(updateStatus(riderToken, offer.path("order_id").asText(), "PICKED_UP").getStatusCode().value()).isEqualTo(200);
        assertThat(updateStatus(riderToken, offer.path("order_id").asText(), "DELIVERED").getStatusCode().value()).isEqualTo(200);
    }
}
