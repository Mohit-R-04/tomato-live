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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Executes one claimed dispatch job: nearest-first candidate scan, atomic reservation +
 * offer creation, and re-queue with backoff when nobody can take the order this round.
 */
@Component
public class DispatchProcessor {

    private static final Logger log = LoggerFactory.getLogger(DispatchProcessor.class);

    private final DispatchJobRepository jobRepository;
    private final OrderQueryPort orderPort;
    private final RestaurantService restaurantService;
    private final RiderService riderService;
    private final RiderOfferRepository offerRepository;
    private final OfferService offerService;
    private final PostgresDispatchQueue queue;
    private final OutboxService outboxService;
    private final TomatoProperties properties;
    private final TransactionTemplate txTemplate;

    public DispatchProcessor(DispatchJobRepository jobRepository, OrderQueryPort orderPort,
                             RestaurantService restaurantService, RiderService riderService,
                             RiderOfferRepository offerRepository, OfferService offerService,
                             PostgresDispatchQueue queue, OutboxService outboxService, TomatoProperties properties,
                             PlatformTransactionManager transactionManager) {
        this.jobRepository = jobRepository;
        this.orderPort = orderPort;
        this.restaurantService = restaurantService;
        this.riderService = riderService;
        this.offerRepository = offerRepository;
        this.offerService = offerService;
        this.queue = queue;
        this.outboxService = outboxService;
        this.properties = properties;
        this.txTemplate = new TransactionTemplate(transactionManager);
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
        List<RiderCandidate> candidates = riderService.findCandidates(restaurant.getLat(), restaurant.getLng());
        log.debug("dispatch scan job={} order={} candidates={} alreadyOffered={}",
                jobId, order.id(), candidates.size(), alreadyOffered.size());
        for (RiderCandidate candidate : candidates) {
            if (alreadyOffered.contains(candidate.riderId())) {
                continue;
            }
            if (offerService.tryCreateOffer(order.id(), candidate, jobId)) {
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
