package com.tomato.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.AbstractIntegrationTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The critical concurrency simulation from the brief: 100 riders, 300 orders arriving
 * over 2 minutes, riders moving and pinging every 5 seconds.
 *
 * Excluded from the default test run; execute with:
 *     mvn test -Pload-tests                      # baseline: 100 riders, 300 orders, 120 s
 *     mvn test -Pload-tests -Dload.scale=2       # 2x:       200 riders, 600 orders, 120 s
 *
 * Any dimension can be overridden: -Dload.riders=200 -Dload.orders=600 -Dload.duration-seconds=120
 * -Dload.capacity=2 -Dload.restaurants=20 -Dload.customers=100.
 *
 * Real numbers are measured from the database (READY -> rider accepted) and written to
 * docs/load-simulation-results.json (scale 1) or docs/load-simulation-results-2x.json (scale 2).
 * Nothing here is hard-coded or estimated.
 */
@Tag("load")
class LoadSimulationTest extends AbstractIntegrationTest {

    private static final double CENTER_LAT = 17.0;
    private static final double CENTER_LNG = 81.0;
    private static final int SCALE = Integer.getInteger("load.scale", 1);
    private static final int RIDERS = Integer.getInteger("load.riders", 100 * SCALE);
    private static final int RESTAURANTS = Integer.getInteger("load.restaurants", 10 * SCALE);
    private static final int CUSTOMERS = Integer.getInteger("load.customers", 50 * SCALE);
    private static final int CAPACITY = Integer.getInteger("load.capacity", 2);
    private static final int ORDERS = Integer.getInteger("load.orders", 300 * SCALE);
    private static final long WINDOW_MS = Long.getLong("load.duration-seconds", 120L) * 1000L;
    private static final String RESULT_FILE = System.getProperty("load.result-file",
            SCALE > 1 ? "docs/load-simulation-results-" + SCALE + "x.json" : "docs/load-simulation-results.json");

    record RiderActor(String id, String token, double lat, double lng) {
    }

    @Test
    void hundredRidersThreeHundredOrdersInTwoMinutes() throws Exception {
        JsonNode actors = createActors(RIDERS, RESTAURANTS, CUSTOMERS, CENTER_LAT, CENTER_LNG, CAPACITY);
        List<RiderActor> riders = new ArrayList<>();
        actors.path("riders").forEach(r -> {
            double lat = CENTER_LAT + (ThreadLocalRandom.current().nextDouble() * 2 - 1) * 0.025;
            double lng = CENTER_LNG + (ThreadLocalRandom.current().nextDouble() * 2 - 1) * 0.025;
            riders.add(new RiderActor(r.path("id").asText(), r.path("token").asText(), lat, lng));
        });
        List<String> restaurantIds = new ArrayList<>();
        List<String> restaurantTokens = new ArrayList<>();
        actors.path("restaurants").forEach(r -> {
            restaurantIds.add(r.path("id").asText());
            restaurantTokens.add(r.path("token").asText());
        });
        List<String> customerTokens = new ArrayList<>();
        actors.path("customers").forEach(c -> customerTokens.add(c.path("token").asText()));
        assertThat(riders).hasSize(RIDERS);

        // Deterministic initial placement: spread riders over a ~5 km box around the center.
        for (int i = 0; i < RIDERS; i++) {
            RiderActor rider = riders.get(i);
            double lat = CENTER_LAT + ((i % 10) - 4.5) * 0.004;
            double lng = CENTER_LNG + ((i / 10) - 4.5) * 0.004;
            ping(rider.id(), rider.token(), lat, lng);
            riders.set(i, new RiderActor(rider.id(), rider.token(), lat, lng));
        }

        ConcurrentHashMap<String, RiderActor> positions = new ConcurrentHashMap<>();
        riders.forEach(r -> positions.put(r.id(), r));
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicInteger pingsSent = new AtomicInteger();
        AtomicInteger offersSeen = new AtomicInteger();
        AtomicInteger offersAccepted = new AtomicInteger();
        AtomicInteger offersRejected = new AtomicInteger();
        List<String> producedOrders = Collections.synchronizedList(new ArrayList<>());

        var pool = Executors.newVirtualThreadPerTaskExecutor();

        // Riders: ping every 5 s from a drifting position, poll for offers, accept and finish quickly
        // so capacity recycles (mirrors a busy real shift).
        for (RiderActor rider : riders) {
            pool.submit(() -> {
                long lastPing = 0;
                while (running.get()) {
                    try {
                        long now = System.currentTimeMillis();
                        if (now - lastPing >= 5_000) {
                            RiderActor current = positions.get(rider.id());
                            double lat = clampLat(current.lat() + (ThreadLocalRandom.current().nextDouble() * 2 - 1) * 0.0006);
                            double lng = current.lng() + (ThreadLocalRandom.current().nextDouble() * 2 - 1) * 0.0006;
                            positions.put(rider.id(), new RiderActor(current.id(), current.token(), lat, lng));
                            send("POST", "/api/riders/" + rider.id() + "/location", rider.token(),
                                    Map.of("lat", lat, "lng", lng), null);
                            pingsSent.incrementAndGet();
                            lastPing = now;
                        }
                        ResponseEntity<String> offersResponse = send("GET", "/api/riders/" + rider.id() + "/offers", rider.token(), null, null);
                        if (offersResponse.getStatusCode().value() == 200) {
                            JsonNode offers = json(offersResponse).path("offers");
                            for (JsonNode offer : offers) {
                                offersSeen.incrementAndGet();
                                String offerId = offer.path("offer_id").asText();
                                String orderId = offer.path("order_id").asText();
                                ResponseEntity<String> accepted = send("POST",
                                        "/api/riders/" + rider.id() + "/offers/" + offerId + "/accept", rider.token(), null, null);
                                if (accepted.getStatusCode().value() == 200) {
                                    offersAccepted.incrementAndGet();
                                    send("POST", "/api/orders/" + orderId + "/status", rider.token(), Map.of("status", "PICKED_UP"), null);
                                    send("POST", "/api/orders/" + orderId + "/status", rider.token(), Map.of("status", "DELIVERED"), null);
                                } else {
                                    offersRejected.incrementAndGet();
                                }
                            }
                        }
                        Thread.sleep(250 + ThreadLocalRandom.current().nextInt(400));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Exception ignored) {
                        // transient client errors must not kill a simulated rider
                    }
                }
            });
        }

        long startMillis = System.currentTimeMillis();
        int created = 0;
        for (int i = 0; i < ORDERS; i++) {
            long due = startMillis + (long) i * WINDOW_MS / ORDERS;
            long wait = due - System.currentTimeMillis();
            if (wait > 0) {
                Thread.sleep(wait);
            }
            int restaurantIdx = i % RESTAURANTS;
            String customerToken = customerTokens.get(i % CUSTOMERS);
            ResponseEntity<String> createdResponse = createOrder(customerToken, null, restaurantIds.get(restaurantIdx),
                    CENTER_LAT + (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.01,
                    CENTER_LNG + (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.01, inlineItems());
            if (createdResponse.getStatusCode().value() != 201) {
                continue;
            }
            created++;
            JsonNode order = json(createdResponse);
            String orderId = order.path("id").asText();
            BigDecimalHolder total = new BigDecimalHolder(order.path("total").decimalValue());
            payOrder(orderId, total.value, "load-evt-" + orderId);
            updateStatus(restaurantTokens.get(restaurantIdx), orderId, "ACCEPTED");
            ResponseEntity<String> ready = updateStatus(restaurantTokens.get(restaurantIdx), orderId, "READY");
            if (ready.getStatusCode().value() == 200) {
                producedOrders.add(orderId);
            }
        }
        long producedAt = System.currentTimeMillis();

        // Drain: give the dispatcher and riders time to finish everything that can be assigned.
        long drainDeadline = System.currentTimeMillis() + 25_000;
        int assigned = 0;
        while (System.currentTimeMillis() < drainDeadline) {
            assigned = jdbc.queryForObject(
                    "select count(*) from orders where id = any(?::uuid[]) and rider_id is not null",
                    Integer.class, "{" + String.join(",", producedOrders) + "}");
            if (assigned >= producedOrders.size()) {
                break;
            }
            Thread.sleep(500);
        }
        running.set(false);
        pool.shutdownNow();
        long finishedAt = System.currentTimeMillis();

        // ---- Measure from the database, not from memory ----
        Timestamp windowStart = Timestamp.from(Instant.ofEpochMilli(startMillis));
        List<Double> latencies = jdbc.queryForList("""
                        SELECT extract(epoch FROM (a.assigned_at - o.ready_at)) * 1000.0 AS latency_ms
                          FROM assignments a
                          JOIN orders o ON o.id = a.order_id
                         WHERE o.ready_at >= ?
                         ORDER BY latency_ms
                        """, Double.class, windowStart);
        // Server-side dispatch decision latency: READY -> first offer row created for the order.
        // This isolates the engine's own speed from the client's offer-poll interval.
        List<Double> decisionLatencies = jdbc.queryForList("""
                        SELECT extract(epoch FROM (MIN(f.created_at) - o.ready_at)) * 1000.0 AS decision_ms
                          FROM rider_offers f
                          JOIN orders o ON o.id = f.order_id
                         WHERE o.ready_at >= ?
                         GROUP BY o.id, o.ready_at
                         ORDER BY decision_ms
                        """, Double.class, windowStart);
        int totalProduced = producedOrders.size();
        int assignedCount = jdbc.queryForObject(
                "select count(*) from orders where id = any(?::uuid[]) and rider_id is not null",
                Integer.class, "{" + String.join(",", producedOrders) + "}");
        int unassignedCount = totalProduced - assignedCount;
        int readyButUnassigned = jdbc.queryForObject(
                "select count(*) from orders where id = any(?::uuid[]) and status = 'READY' and rider_id is null",
                Integer.class, "{" + String.join(",", producedOrders) + "}");
        int failedJobs = jdbc.queryForObject("""
                select count(*) from dispatch_jobs j join orders o on o.id = j.order_id
                 where j.status = 'FAILED' and o.ready_at >= ?
                """, Integer.class, windowStart);

        int doubleAssignments = jdbc.queryForObject(
                "select count(*) from (select order_id from assignments group by order_id having count(*) > 1) d", Integer.class);
        int duplicateActiveReservations = jdbc.queryForObject("""
                select count(*) from (select order_id from rider_reservations where status = 'ACTIVE' group by order_id having count(*) > 1) d
                """, Integer.class);
        int capacityViolations = jdbc.queryForObject("""
                select count(*) from (
                    select r.id from riders r join rider_reservations rr on rr.rider_id = r.id and rr.status = 'ACTIVE'
                    group by r.id, r.capacity having count(*) > r.capacity
                ) v
                """, Integer.class);
        // Informational only: an order legitimately gets a second offer/reservation when the first
        // one expires or is declined, so "more than one reservation row" is NOT an invariant breach.
        int ordersNeedingReoffer = jdbc.queryForObject("""
                select count(*) from (
                    select f.order_id from rider_offers f where f.created_at >= ? group by f.order_id having count(*) > 1
                ) d
                """, Integer.class, windowStart);

        double p50 = percentile(latencies, 50);
        double p95 = percentile(latencies, 95);
        double p99 = percentile(latencies, 99);
        double mean = latencies.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double dP50 = percentile(decisionLatencies, 50);
        double dP95 = percentile(decisionLatencies, 95);
        double dP99 = percentile(decisionLatencies, 99);
        double dMean = decisionLatencies.stream().mapToDouble(Double::doubleValue).average().orElse(0);

        // Bonus feature metrics (informational): how often batching and surge-awareness kicked in.
        int batchedAssignments = jdbc.queryForObject("""
                select count(*) from assignments a join orders o on o.id = a.order_id
                 where o.ready_at >= ? and a.batch_id is not null
                """, Integer.class, windowStart);
        int surgeOffers = jdbc.queryForObject("""
                select count(*) from rider_offers f join orders o on o.id = f.order_id
                 where o.ready_at >= ? and f.surge_multiplier > 1.00
                """, Integer.class, windowStart);

        String summary = """
                {
                  "scenario": {"riders": %d, "restaurants": %d, "customers": %d, "rider_capacity": %d, "orders": %d, "window_seconds": %d},
                  "window_started_at": "%s",
                  "orders_created": %d,
                  "orders_reaching_ready": %d,
                  "assignments": %d,
                  "unassigned_after_drain": %d,
                  "ready_but_never_assigned": %d,
                  "dispatch_jobs_failed": %d,
                  "dispatch_latency_ms": {"p50": %.1f, "p95": %.1f, "p99": %.1f, "mean": %.1f, "max": %.1f, "samples": %d},
                  "dispatch_decision_latency_ms": {"p50": %.1f, "p95": %.1f, "p99": %.1f, "mean": %.1f, "max": %.1f, "samples": %d},
                  "rider_activity": {"pings_sent": %d, "offers_seen": %d, "offers_accepted": %d, "late_accepts_rejected": %d},
                  "invariants": {
                    "double_assignments": %d,
                    "orders_needing_more_than_one_offer": %d,
                    "duplicate_active_reservations": %d,
                    "capacity_violations": %d
                  },
                  "bonus": {"batched_assignments": %d, "surge_aware_offers": %d},
                  "duration_seconds": %.1f,
                  "load_window_ms": %d,
                  "drain_ms": %d
                }
                """.formatted(
                RIDERS, RESTAURANTS, CUSTOMERS, CAPACITY, ORDERS, WINDOW_MS / 1000,
                Instant.ofEpochMilli(startMillis), created, totalProduced, assignedCount, unassignedCount,
                readyButUnassigned, failedJobs,
                p50, p95, p99, mean, latencies.isEmpty() ? 0.0 : latencies.get(latencies.size() - 1), latencies.size(),
                dP50, dP95, dP99, dMean, decisionLatencies.isEmpty() ? 0.0 : decisionLatencies.get(decisionLatencies.size() - 1),
                decisionLatencies.size(),
                pingsSent.get(), offersSeen.get(), offersAccepted.get(), offersRejected.get(),
                doubleAssignments, ordersNeedingReoffer, duplicateActiveReservations, capacityViolations,
                batchedAssignments, surgeOffers,
                (finishedAt - startMillis) / 1000.0, producedAt - startMillis, finishedAt - producedAt);

        Files.createDirectories(Path.of("docs"));
        Files.writeString(Path.of(RESULT_FILE), summary);
        System.out.println("LOAD-SIMULATION-RESULTS " + summary);

        // Hard invariants — the whole point of the test.
        assertThat(doubleAssignments).isZero();
        assertThat(duplicateActiveReservations).isZero();
        assertThat(capacityViolations).isZero();
        assertThat(created).isEqualTo(ORDERS);
        // Every order that became READY was assigned within the drain window.
        assertThat(unassignedCount).as("orders left unassigned: %d", unassignedCount).isZero();
        assertThat(latencies).isNotEmpty();
    }

    private static final class BigDecimalHolder {
        final java.math.BigDecimal value;

        BigDecimalHolder(java.math.BigDecimal value) {
            this.value = value;
        }
    }

    private static double clampLat(double lat) {
        return Math.max(-89.9, Math.min(89.9, lat));
    }

    private static double percentile(List<Double> sorted, int p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int index = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
    }
}
