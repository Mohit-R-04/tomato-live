package com.tomato.dispatch;

import com.tomato.config.TomatoProperties;
import com.tomato.infrastructure.outbox.OutboxService;
import com.tomato.infrastructure.queue.PostgresDispatchQueue;
import com.tomato.order.OrderQueryPort;
import com.tomato.order.OrderStatus;
import com.tomato.order.OrderView;
import com.tomato.restaurant.Restaurant;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.RiderCandidate;
import com.tomato.rider.RiderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Executes one claimed dispatch job: candidate scan, scoring (nearest-first, with surge-aware
 * and batching bonuses), atomic reservation + offer creation, and re-queue with backoff when
 * nobody can take the order this round.
 */
@Component
public class DispatchProcessor {

    private static final Logger log = LoggerFactory.getLogger(DispatchProcessor.class);

    private final DispatchJobRepository jobRepository;
    private final OrderQueryPort orderPort;
    private final RestaurantService restaurantService;
    private final RiderService riderService;
    private final RiderOfferRepository offerRepository;
    private final AssignmentRepository assignmentRepository;
    private final OfferService offerService;
    private final SurgeService surgeService;
    private final PostgresDispatchQueue queue;
    private final OutboxService outboxService;
    private final TomatoProperties properties;
    private final TransactionTemplate txTemplate;

    public DispatchProcessor(DispatchJobRepository jobRepository, OrderQueryPort orderPort,
                             RestaurantService restaurantService, RiderService riderService,
                             RiderOfferRepository offerRepository, AssignmentRepository assignmentRepository,
                             OfferService offerService, SurgeService surgeService,
                             PostgresDispatchQueue queue, OutboxService outboxService, TomatoProperties properties,
                             PlatformTransactionManager transactionManager) {
        this.jobRepository = jobRepository;
        this.orderPort = orderPort;
        this.restaurantService = restaurantService;
        this.riderService = riderService;
        this.offerRepository = offerRepository;
        this.assignmentRepository = assignmentRepository;
        this.offerService = offerService;
        this.surgeService = surgeService;
        this.queue = queue;
        this.outboxService = outboxService;
        this.properties = properties;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    /** A candidate with its computed dispatch score; lower is tried first. */
    private record ScoredCandidate(RiderCandidate candidate, double score, UUID batchWithOrderId) {
    }

    private record Ranked(List<ScoredCandidate> candidates, double surgeMultiplier) {
    }

    public void process(UUID jobId) {
        DispatchJob job = jobRepository.findById(jobId).orElse(null);
        if (job == null || job.getStatus() != JobStatus.RUNNING) {
            return;
        }
        OrderView order = orderPort.findView(job.getOrderId()).orElse(null);
        if (order == null || order.status() != OrderStatus.READY || order.riderId() != null) {
            // Order was cancelled or already handled; close the job without side effects.
            queue.complete(jobId);
            return;
        }

        Restaurant restaurant = restaurantService.getById(order.restaurantId());
        Set<UUID> alreadyOffered = new HashSet<>(offerRepository.findOfferedRiderIds(order.id()));
        Ranked ranked = rankCandidates(restaurant);
        log.debug("dispatch scan job={} order={} candidates={} alreadyOffered={} surge={}",
                jobId, order.id(), ranked.candidates().size(), alreadyOffered.size(), ranked.surgeMultiplier());

        for (ScoredCandidate scored : ranked.candidates()) {
            if (alreadyOffered.contains(scored.candidate().riderId())) {
                continue;
            }
            if (offerService.tryCreateOffer(order.id(), scored.candidate(), jobId,
                    ranked.surgeMultiplier(), scored.batchWithOrderId())) {
                return;
            }
        }

        // Nobody could be reserved in this round.
        if (job.getAttempts() >= properties.dispatch().maxAttempts()) {
            queue.fail(jobId, "NO_RIDER_AVAILABLE");
            recordEvent(order.id(), "DISPATCH_FAILED", payload(
                    "order_id", order.id(), "attempts", job.getAttempts(), "reason", "NO_RIDER_AVAILABLE"));
            log.warn("dispatch failed for order {} after {} attempts: no rider available", order.id(), job.getAttempts());
        } else {
            queue.requeue(jobId, OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(properties.dispatch().retryBackoffSeconds()),
                    "NO_ELIGIBLE_RIDER");
        }
    }

    /**
     * Candidate scan + scoring:
     * <ol>
     *   <li>base GEOSEARCH around the restaurant;</li>
     *   <li>surge factor = waiting READY orders in the pickup zone ÷ fresh riders inside it;
     *       during surge the search radius is widened;</li>
     *   <li>batch eligibility = the rider holds exactly one ACTIVE assignment, still has spare
     *       capacity, and is within {@code batchMaxDistanceKm} of the new pickup;</li>
     *   <li>score = distance, ÷ surge for riders inside the surging zone, × batchBonus for
     *       batch-eligible riders.</li>
     * </ol>
     */
    private Ranked rankCandidates(Restaurant restaurant) {
        TomatoProperties.Dispatch cfg = properties.dispatch();
        double baseRadiusKm = cfg.searchRadiusKm();
        double zoneMeters = cfg.surgeZoneKm() * 1000.0;
        List<RiderCandidate> candidates = riderService.findCandidates(restaurant.getLat(), restaurant.getLng());

        double surgeMultiplier = 1.0;
        if (cfg.surgeEnabled()) {
            int waiting = surgeService.waitingReadyOrdersInZone(restaurant.getLat(), restaurant.getLng());
            int freeInZone = (int) candidates.stream().filter(c -> c.distanceMeters() <= zoneMeters).count();
            surgeMultiplier = DispatchScorer.surgeMultiplier(waiting, freeInZone, cfg.surgeMaxMultiplier());
            double widenedRadiusKm = DispatchScorer.widenedRadiusKm(baseRadiusKm, surgeMultiplier);
            if (widenedRadiusKm > baseRadiusKm + 0.001) {
                candidates = riderService.findCandidatesWithin(restaurant.getLat(), restaurant.getLng(), widenedRadiusKm);
            }
        }

        // One query for the whole candidate list: capacity + active assignments per rider.
        Map<UUID, Integer> capacityByRider = new HashMap<>();
        Map<UUID, List<UUID>> activeOrdersByRider = new HashMap<>();
        if (cfg.batchEnabled() && !candidates.isEmpty()) {
            List<UUID> riderIds = candidates.stream().map(RiderCandidate::riderId).toList();
            for (Object[] row : assignmentRepository.activeAssignmentsWithCapacity(riderIds)) {
                UUID riderId = (UUID) row[0];
                capacityByRider.put(riderId, ((Number) row[1]).intValue());
                activeOrdersByRider.computeIfAbsent(riderId, k -> new ArrayList<>()).add((UUID) row[2]);
            }
        }

        List<ScoredCandidate> ranked = new ArrayList<>(candidates.size());
        for (RiderCandidate candidate : candidates) {
            boolean insideSurgeZone = candidate.distanceMeters() <= zoneMeters;
            UUID batchWithOrderId = null;
            if (cfg.batchEnabled()) {
                List<UUID> activeOrders = activeOrdersByRider.get(candidate.riderId());
                Integer capacity = capacityByRider.get(candidate.riderId());
                if (activeOrders != null && activeOrders.size() == 1 && capacity != null && capacity >= 2
                        && candidate.distanceMeters() <= cfg.batchMaxDistanceKm() * 1000.0) {
                    batchWithOrderId = activeOrders.get(0);
                }
            }
            double score = DispatchScorer.score(candidate.distanceMeters(), insideSurgeZone, surgeMultiplier,
                    batchWithOrderId != null, cfg.batchBonus());
            ranked.add(new ScoredCandidate(candidate, score, batchWithOrderId));
        }
        ranked.sort(Comparator.comparingDouble(ScoredCandidate::score));
        return new Ranked(ranked, surgeMultiplier);
    }

    private void recordEvent(UUID orderId, String type, Map<String, Object> payload) {
        txTemplate.executeWithoutResult(status -> outboxService.record("ORDER", orderId, type, payload));
    }

    private static Map<String, Object> payload(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }
}
