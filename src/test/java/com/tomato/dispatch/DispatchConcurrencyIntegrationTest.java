package com.tomato.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Concurrency and invariant tests for the dispatch engine, against real Postgres + Redis
 * and real background workers.
 */
class DispatchConcurrencyIntegrationTest extends AbstractIntegrationTest {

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
    void capacityIsNeverExceededAndConcurrentAcceptsCreateOneAssignment() throws Exception {
        double lat = 14.0;
        double lng = 80.0;
        JsonNode actors = createActors(1, 1, 2, lat, lng, 1);
        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerA = actors.path("customers").get(0).path("token").asText();
        String customerB = actors.path("customers").get(1).path("token").asText();
        ping(riderId, riderToken, lat, lng);

        String orderA = createPaidReadyOrder(customerA, restaurantToken, restaurantId, lat, lng);
        String orderB = createPaidReadyOrder(customerB, restaurantToken, restaurantId, lat + 0.002, lng + 0.002);

        JsonNode offer = awaitOffer(riderId, riderToken, 10_000);
        assertThat(offer).as("rider with capacity 1 should receive exactly one offer").isNotNull();
        String offerId = offer.path("offer_id").asText();

        // Give the second job several chances to (wrongly) reserve the same rider.
        sleep(1500);
        assertThat(offersOf(riderId, riderToken).size()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from rider_reservations where rider_id = ?::uuid and status = 'ACTIVE'",
                Integer.class, riderId)).isEqualTo(1);

        // 8 concurrent accepts of the same offer: all succeed logically, exactly one assignment exists.
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    ResponseEntity<String> response = acceptOffer(riderId, riderToken, offerId);
                    synchronized (statuses) {
                        statuses.add(response.getStatusCode().value());
                    }
                } catch (Exception ignored) {
                    synchronized (statuses) {
                        statuses.add(-1);
                    }
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();

        assertThat(statuses).containsOnly(200);
        assertThat(jdbc.queryForObject("select count(*) from assignments where order_id in (?::uuid, ?::uuid)",
                Integer.class, orderA, orderB)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from rider_offers where order_id in (?::uuid, ?::uuid)",
                Integer.class, orderA, orderB)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from assignments where order_id = ?::uuid and status = 'ACTIVE'",
                Integer.class, orderA)).isLessThanOrEqualTo(1);

        // Exactly one of the two orders is assigned to the rider; the other is untouched.
        String assignedOrder = jdbc.queryForObject("select order_id::text from assignments where rider_id = ?::uuid", String.class, riderId);
        String otherOrder = assignedOrder.equals(orderA) ? orderB : orderA;
        String otherCustomer = assignedOrder.equals(orderA) ? customerB : customerA;
        assertThat(assignedOrder).isIn(orderA, orderB);

        JsonNode other = json(getOrder(otherCustomer, otherOrder));
        assertThat(other.has("rider_id") && !other.path("rider_id").isNull()).isFalse();
        assertThat(other.path("status").asText()).isEqualTo("READY");

        // Complete the first delivery, which frees the capacity slot.
        assertThat(updateStatus(riderToken, assignedOrder, "PICKED_UP").getStatusCode().value()).isEqualTo(200);
        assertThat(updateStatus(riderToken, assignedOrder, "DELIVERED").getStatusCode().value()).isEqualTo(200);

        // The waiting order is offered to the same rider once capacity exists again.
        String secondOfferOrder = null;
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            JsonNode offers = offersOf(riderId, riderToken);
            if (offers.size() > 0) {
                secondOfferOrder = offers.get(0).path("order_id").asText();
                String secondOfferId = offers.get(0).path("offer_id").asText();
                assertThat(secondOfferOrder).isEqualTo(otherOrder);
                assertThat(acceptOffer(riderId, riderToken, secondOfferId).getStatusCode().value()).isEqualTo(200);
                break;
            }
            sleep(100);
        }
        assertThat(secondOfferOrder).as("second order should be dispatched after capacity frees up").isEqualTo(otherOrder);

        assertThat(jdbc.queryForObject("select count(*) from assignments where order_id = ?::uuid", Integer.class, otherOrder))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from (select order_id from assignments group by order_id having count(*) > 1) d",
                Integer.class)).isZero();
    }

    @Test
    void lateAcceptAfterExpiryIsRejectedAndReservationIsReleased() {
        double lat = 14.4;
        double lng = 80.4;
        JsonNode actors = createActors(1, 1, 1, lat, lng, 1);
        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();
        ping(riderId, riderToken, lat, lng);

        String orderId = createPaidReadyOrder(customerToken, restaurantToken, restaurantId, lat, lng);
        JsonNode offer = awaitOffer(riderId, riderToken, 10_000);
        assertThat(offer).isNotNull();
        String offerId = offer.path("offer_id").asText();

        // Test profile TTL is 3s; the expiry sweeper runs every 200ms.
        sleep(4200);

        ResponseEntity<String> late = acceptOffer(riderId, riderToken, offerId);
        assertThat(late.getStatusCode().value()).isEqualTo(409);
        assertThat(json(late).path("code").asText()).isEqualTo("OFFER_EXPIRED");

        assertThat(jdbc.queryForObject("select status from rider_offers where id = ?::uuid", String.class, offerId))
                .isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("select status from rider_reservations where order_id = ?::uuid", String.class, orderId))
                .isEqualTo("RELEASED");
        assertThat(jdbc.queryForObject("select count(*) from assignments where order_id = ?::uuid", Integer.class, orderId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from rider_reservations where rider_id = ?::uuid and status = 'ACTIVE'",
                Integer.class, riderId)).isZero();

        // The job was re-queued, not lost: it is still non-terminal and the order is still READY.
        String jobStatus = jdbc.queryForObject(
                "select status from dispatch_jobs where order_id = ?::uuid order by created_at desc limit 1", String.class, orderId);
        assertThat(jobStatus).isIn("QUEUED", "RUNNING", "WAITING_OFFER");
        assertThat(json(getOrder(customerToken, orderId)).path("status").asText()).isEqualTo("READY");
    }

    @Test
    void decliningAnOfferMovesItToTheNextNearestRider() {
        double lat = 14.8;
        double lng = 80.8;
        JsonNode actors = createActors(2, 1, 1, lat, lng, 1);
        String nearRiderId = actors.path("riders").get(0).path("id").asText();
        String nearToken = actors.path("riders").get(0).path("token").asText();
        String farRiderId = actors.path("riders").get(1).path("id").asText();
        String farToken = actors.path("riders").get(1).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();

        // Eval restaurants are jittered around `near`; pin riders relative to the restaurant's real position
        // so "nearest" is deterministic (0 m vs ~1.1 km).
        JsonNode restaurantProfile = json(exchange(HttpMethod.GET, "/api/restaurants/" + restaurantId, restaurantToken, null));
        double restLat = restaurantProfile.path("lat").asDouble();
        double restLng = restaurantProfile.path("lng").asDouble();
        ping(nearRiderId, nearToken, restLat, restLng);
        ping(farRiderId, farToken, restLat + 0.01, restLng);

        String orderId = createPaidReadyOrder(customerToken, restaurantToken, restaurantId, lat, lng);

        JsonNode firstOffer = awaitOffer(nearRiderId, nearToken, 10_000);
        assertThat(firstOffer).as("nearest rider should be offered first").isNotNull();
        assertThat(offersOf(farRiderId, farToken)).isEmpty();

        ResponseEntity<String> declined = exchange(HttpMethod.POST,
                "/api/riders/" + nearRiderId + "/offers/" + firstOffer.path("offer_id").asText() + "/decline", nearToken, null);
        assertThat(declined.getStatusCode().value()).isEqualTo(200);
        assertThat(json(declined).path("status").asText()).isEqualTo("DECLINED");

        JsonNode secondOffer = awaitOffer(farRiderId, farToken, 8000);
        assertThat(secondOffer).as("next nearest rider should be offered after decline; order=%s offers=%s reservations=%s job=%s",
                        orderId,
                        jdbc.queryForList("select id, rider_id, status, expires_at from rider_offers where order_id = ?::uuid", orderId),
                        jdbc.queryForList("select rider_id, status from rider_reservations where order_id = ?::uuid", orderId),
                        jdbc.queryForList("select status, attempts, last_error from dispatch_jobs where order_id = ?::uuid", orderId))
                .isNotNull();
        assertThat(secondOffer.path("order_id").asText()).isEqualTo(orderId);

        ResponseEntity<String> accepted = acceptOffer(farRiderId, farToken, secondOffer.path("offer_id").asText());
        assertThat(accepted.getStatusCode().value()).isEqualTo(200);
        assertThat(json(getOrder(customerToken, orderId)).path("rider_id").asText()).isEqualTo(farRiderId);
        assertThat(jdbc.queryForObject("select count(*) from rider_reservations where rider_id = ?::uuid and status = 'ACTIVE'",
                Integer.class, nearRiderId)).isZero();
        // The declined offer can never be accepted afterwards.
        ResponseEntity<String> lateAcceptByDecliner = acceptOffer(nearRiderId, nearToken, firstOffer.path("offer_id").asText());
        assertThat(lateAcceptByDecliner.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void databaseConstraintsRejectDoubleOffersDoubleAssignmentsAndCapacityOverflow() {
        double lat = 15.2;
        double lng = 81.2;
        JsonNode actors = createActors(1, 1, 1, lat, lng, 1);
        String riderId = actors.path("riders").get(0).path("id").asText();
        String riderToken = actors.path("riders").get(0).path("token").asText();
        String restaurantId = actors.path("restaurants").get(0).path("id").asText();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asText();
        String customerToken = actors.path("customers").get(0).path("token").asText();
        ping(riderId, riderToken, lat, lng);

        String order1 = createPaidReadyOrder(customerToken, restaurantToken, restaurantId, lat, lng);
        JsonNode offer = awaitOffer(riderId, riderToken, 10_000);
        assertThat(offer).isNotNull();
        assertThat(acceptOffer(riderId, riderToken, offer.path("offer_id").asText()).getStatusCode().value()).isEqualTo(200);

        // A second order that is not dispatched yet.
        ResponseEntity<String> created2 = createOrder(customerToken, newKey(), restaurantId, lat, lng, inlineItems());
        String order2 = orderId(created2);

        // 1. Capacity overflow: rider already holds 1 ACTIVE reservation, capacity is 1.
        assertThatThrownBy(() -> jdbc.update("""
                        INSERT INTO rider_reservations (id, rider_id, order_id, expires_at, status)
                        VALUES (?, ?::uuid, ?::uuid, now() + interval '60 seconds', 'ACTIVE')
                        """, UUID.randomUUID(), riderId, order2))
                .isInstanceOf(DataIntegrityViolationException.class);

        // 2. Two PENDING offers for the same order.
        UUID reservation2 = UUID.randomUUID();
        // Insert with RELEASED so the capacity trigger lets it through; only the offer index should complain.
        jdbc.update("""
                INSERT INTO rider_reservations (id, rider_id, order_id, expires_at, status, released_at)
                VALUES (?, ?::uuid, ?::uuid, now() + interval '60 seconds', 'RELEASED', now())
                """, reservation2, riderId, order2);
        UUID firstPendingOffer = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO rider_offers (id, order_id, rider_id, reservation_id, status, expires_at)
                VALUES (?, ?::uuid, ?::uuid, ?, 'PENDING', now() + interval '30 seconds')
                """, firstPendingOffer, order2, riderId, reservation2);
        assertThatThrownBy(() -> jdbc.update("""
                        INSERT INTO rider_offers (id, order_id, rider_id, reservation_id, status, expires_at)
                        VALUES (?, ?::uuid, ?::uuid, ?, 'PENDING', now() + interval '30 seconds')
                        """, UUID.randomUUID(), order2, riderId, reservation2))
                .isInstanceOf(DataIntegrityViolationException.class);

        // 3. Two ACTIVE assignments for the same order (order2 has none yet in the assignment table).
        UUID assignmentOrder2 = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO assignments (id, order_id, rider_id, offer_id, status, assigned_at)
                VALUES (?, ?::uuid, ?::uuid, ?, 'ACTIVE', now())
                """, assignmentOrder2, order2, riderId, firstPendingOffer);
        assertThatThrownBy(() -> jdbc.update("""
                        INSERT INTO assignments (id, order_id, rider_id, offer_id, status, assigned_at)
                        VALUES (?, ?::uuid, ?::uuid, ?, 'ACTIVE', now())
                        """, UUID.randomUUID(), order2, riderId, firstPendingOffer))
                .isInstanceOf(DataIntegrityViolationException.class);
        // Clean up the manual rows so the background worker is not confused by them.
        jdbc.update("delete from assignments where id = ?", assignmentOrder2);
        jdbc.update("delete from rider_offers where id = ?", firstPendingOffer);
        jdbc.update("delete from rider_reservations where id = ?", reservation2);

        // 4. Duplicate idempotency key for the same user.
        UUID userId = jdbc.queryForObject("select user_id from customers where id = (select customer_id from orders where id = ?::uuid)",
                UUID.class, order1);
        jdbc.update("INSERT INTO idempotency_keys (id, user_id, idem_key, request_hash) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), userId, "sql-dup-" + UUID.randomUUID(), "hash");
        assertThatThrownBy(() -> jdbc.update("INSERT INTO idempotency_keys (id, user_id, idem_key, request_hash) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), userId, jdbc.queryForObject("select idem_key from idempotency_keys where user_id = ? limit 1", String.class, userId), "hash"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
