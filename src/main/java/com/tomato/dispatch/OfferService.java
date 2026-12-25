package com.tomato.dispatch;

import com.tomato.auth.Role;
import com.tomato.common.exception.ApiException;
import com.tomato.common.security.AuthPrincipal;
import com.tomato.common.util.AfterCommit;
import com.tomato.config.TomatoProperties;
import com.tomato.infrastructure.outbox.OutboxService;
import com.tomato.infrastructure.queue.PostgresDispatchQueue;
import com.tomato.order.OrderQueryPort;
import com.tomato.order.OrderStatus;
import com.tomato.order.OrderView;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderCandidate;
import com.tomato.rider.RiderLocationStore;
import com.tomato.rider.RiderRepository;
import com.tomato.rider.RiderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Offer lifecycle and capacity reservation.
 *
 * Core invariants (enforced by both logic and database constraints):
 *  - At most one PENDING offer per order            -> ux_offers_pending_order
 *  - At most one ACTIVE reservation per order       -> ux_reservations_active_order
 *  - ACTIVE reservations for a rider <= capacity    -> trigger trg_rider_capacity + row lock here
 *  - At most one ACTIVE assignment per order        -> ux_assignments_active_order
 *  - A PENDING offer past expires_at can never be accepted (checked under the row lock)
 */
@Service
public class OfferService {

    private static final Logger log = LoggerFactory.getLogger(OfferService.class);

    private final RiderOfferRepository offerRepository;
    private final RiderReservationRepository reservationRepository;
    private final AssignmentRepository assignmentRepository;
    private final DispatchJobRepository jobRepository;
    private final RiderRepository riderRepository;
    private final PostgresDispatchQueue queue;
    private final OutboxService outboxService;
    private final RiderService riderService;
    private final RiderLocationStore locationStore;
    private final OrderQueryPort orderPort;
    private final TomatoProperties properties;
    private final TransactionTemplate txTemplate;
    private final ApplicationEventPublisher events;

    public OfferService(RiderOfferRepository offerRepository, RiderReservationRepository reservationRepository,
                        AssignmentRepository assignmentRepository, DispatchJobRepository jobRepository,
                        RiderRepository riderRepository, PostgresDispatchQueue queue, OutboxService outboxService,
                        RiderService riderService, RiderLocationStore locationStore, OrderQueryPort orderPort,
                        TomatoProperties properties, PlatformTransactionManager transactionManager,
                        ApplicationEventPublisher events) {
        this.events = events;
        this.offerRepository = offerRepository;
        this.reservationRepository = reservationRepository;
        this.assignmentRepository = assignmentRepository;
        this.jobRepository = jobRepository;
        this.riderRepository = riderRepository;
        this.queue = queue;
        this.outboxService = outboxService;
        this.riderService = riderService;
        this.locationStore = locationStore;
        this.orderPort = orderPort;
        this.properties = properties;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    public record OfferOutcome(String status, UUID offerId, UUID orderId, UUID assignmentId) {
    }

    public record OfferSummary(UUID offerId, UUID orderId) {
    }

    /**
     * Atomically reserves one capacity slot on the rider and creates a PENDING offer that
     * expires after the configured TTL. Returns false when the rider is stale, at capacity,
     * already offered for this order, or lost a race (constraint violation) — the caller
     * simply tries the next candidate.
     */
    public boolean tryCreateOffer(UUID orderId, RiderCandidate candidate, UUID jobId) {
        return tryCreateOffer(orderId, candidate, jobId, 1.0, null);
    }

    /**
     * Atomically reserves capacity for the rider and creates a 30 s offer.
     *
     * @param surgeMultiplier  pickup-zone surge factor to record on the offer (1.0 = normal)
     * @param batchWithOrderId when non-null, the order is batched onto this rider's route together
     *                         with the order they already hold an ACTIVE assignment for
     */
    public boolean tryCreateOffer(UUID orderId, RiderCandidate candidate, UUID jobId,
                                  double surgeMultiplier, UUID batchWithOrderId) {
        try {
            Boolean created = txTemplate.execute(status -> {
                OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
                Rider rider = riderRepository.findByIdForUpdate(candidate.riderId()).orElse(null);
                if (rider == null) {
                    log.debug("skip rider {}: not found", candidate.riderId());
                    return false;
                }
                if (!locationStore.isFresh(rider.getId(), System.currentTimeMillis(),
                        properties.rider().offlineThresholdSeconds() * 1000L)) {
                    log.debug("skip rider {}: stale heartbeat", rider.getId());
                    return false;
                }
                if (offerRepository.existsByOrderIdAndRiderId(orderId, rider.getId())) {
                    log.debug("skip rider {}: already offered for order {}", rider.getId(), orderId);
                    return false;
                }
                if (offerRepository.existsByOrderIdAndStatus(orderId, OfferStatus.PENDING)) {
                    log.debug("skip rider {}: order {} already has a pending offer", rider.getId(), orderId);
                    return false;
                }
                if (reservationRepository.countActiveByRider(rider.getId()) >= rider.getCapacity()) {
                    log.debug("skip rider {}: at capacity", rider.getId());
                    return false;
                }

                // Re-verify the batch partner inside the transaction: the rider must still hold an
                // ACTIVE assignment for that order (and it must be this rider). Otherwise fall back
                // to a normal single-order offer.
                UUID effectiveBatchWith = batchWithOrderId;
                if (effectiveBatchWith != null) {
                    boolean stillValid = assignmentRepository.findFirstByOrderIdAndStatus(effectiveBatchWith, AssignmentStatus.ACTIVE)
                            .map(a -> a.getRiderId().equals(rider.getId()))
                            .orElse(false);
                    if (!stillValid) {
                        effectiveBatchWith = null;
                    }
                }

                OffsetDateTime expiresAt = now.plusSeconds(properties.dispatch().offerTtlSeconds());
                RiderReservation reservation = new RiderReservation();
                reservation.setId(UUID.randomUUID());
                reservation.setRiderId(rider.getId());
                reservation.setOrderId(orderId);
                reservation.setExpiresAt(expiresAt);
                reservation.setStatus(ReservationStatus.ACTIVE);
                reservation.setCreatedAt(now);
                reservationRepository.saveAndFlush(reservation);

                RiderOffer offer = new RiderOffer();
                offer.setId(UUID.randomUUID());
                offer.setOrderId(orderId);
                offer.setRiderId(rider.getId());
                offer.setReservationId(reservation.getId());
                offer.setStatus(OfferStatus.PENDING);
                offer.setCreatedAt(now);
                offer.setExpiresAt(expiresAt);
                offer.setBatchWithOrderId(effectiveBatchWith);
                offer.setSurgeMultiplier(BigDecimal.valueOf(surgeMultiplier).setScale(2, RoundingMode.HALF_UP));
                offerRepository.saveAndFlush(offer);

                queue.markWaitingOffer(jobId, expiresAt);
                outboxService.record("ORDER", orderId, "OFFER_CREATED", payload(
                        "order_id", orderId, "offer_id", offer.getId(), "rider_id", rider.getId(),
                        "expires_at", expiresAt.toString(), "distance_meters", Math.round(candidate.distanceMeters()),
                        "surge_multiplier", offer.getSurgeMultiplier(), "batch_with_order_id", effectiveBatchWith));
                return true;
            });
            return Boolean.TRUE.equals(created);
        } catch (DataIntegrityViolationException | ConcurrencyFailureException ex) {
            // Lost a race: the unique pending-offer index, the capacity trigger or a deadlock.
            log.debug("offer not created for rider {} on order {}: {}", candidate.riderId(), orderId, ex.getMostSpecificCause().getMessage());
            return false;
        }
    }

    /**
     * Rider accepts an offer. The offer row is locked first; then the expiry is checked
     * against the database clock. A late accept is rejected AND the offer is expired in a
     * committed transaction so the order immediately moves on to the next rider.
     */
    public OfferOutcome accept(UUID riderId, UUID offerId, AuthPrincipal principal) {
        riderService.requireAccessible(riderId, principal);
        OfferOutcome outcome = txTemplate.execute(status -> doAccept(riderId, offerId));
        if (outcome == null) {
            throw new IllegalStateException("accept produced no outcome");
        }
        if ("ACCEPTED".equals(outcome.status())) {
            return outcome;
        }
        if ("EXPIRED".equals(outcome.status())) {
            throw ApiException.conflict("OFFER_EXPIRED", "This offer has expired and can no longer be accepted");
        }
        throw ApiException.conflict("OFFER_NOT_ACTIVE", "Offer is " + outcome.status() + " and can no longer be accepted");
    }

    private OfferOutcome doAccept(UUID riderId, UUID offerId) {
        RiderOffer offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found"));
        if (!offer.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("This offer belongs to another rider");
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        switch (offer.getStatus()) {
            case ACCEPTED -> {
                UUID assignmentId = assignmentRepository.findFirstByOrderIdAndStatus(offer.getOrderId(), AssignmentStatus.ACTIVE)
                        .map(Assignment::getId).orElse(null);
                return new OfferOutcome("ACCEPTED", offer.getId(), offer.getOrderId(), assignmentId);
            }
            case EXPIRED, DECLINED, CANCELLED -> {
                return new OfferOutcome(offer.getStatus().name(), offer.getId(), offer.getOrderId(), null);
            }
            case PENDING -> {
                // checked below
            }
        }
        if (!offer.getExpiresAt().isAfter(now)) {
            expireLocked(offer, now);
            return new OfferOutcome("EXPIRED", offer.getId(), offer.getOrderId(), null);
        }

        OrderView order = orderPort.findView(offer.getOrderId())
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found"));
        if (order.status() != OrderStatus.READY) {
            throw ApiException.conflict("ORDER_NOT_READY", "Order is no longer waiting for a rider");
        }

        offer.setStatus(OfferStatus.ACCEPTED);
        offer.setRespondedAt(now);
        offerRepository.save(offer);

        Assignment assignment = new Assignment();
        assignment.setId(UUID.randomUUID());
        assignment.setOrderId(offer.getOrderId());
        assignment.setRiderId(riderId);
        assignment.setOfferId(offer.getId());
        assignment.setStatus(AssignmentStatus.ACTIVE);
        assignment.setAssignedAt(now);

        // Route batching: when this offer was batched onto an order the rider already holds,
        // both assignments share one batch_id so the rider app can render a single route.
        if (offer.getBatchWithOrderId() != null) {
            Assignment primary = assignmentRepository
                    .findFirstByOrderIdAndStatus(offer.getBatchWithOrderId(), AssignmentStatus.ACTIVE).orElse(null);
            if (primary != null && primary.getRiderId().equals(riderId)) {
                UUID batchId = primary.getBatchId() != null ? primary.getBatchId() : primary.getId();
                primary.setBatchId(batchId);
                assignmentRepository.save(primary);
                assignment.setBatchId(batchId);
            }
        }
        // Unique partial index ux_assignments_active_order is the last line of defence.
        assignmentRepository.saveAndFlush(assignment);

        // Locks the order row, verifies READY and no other rider, sets rider_id and writes outbox.
        orderPort.assignRider(offer.getOrderId(), riderId);
        queue.completeByOrder(offer.getOrderId());
        outboxService.record("ORDER", offer.getOrderId(), "OFFER_ACCEPTED", payload(
                "order_id", offer.getOrderId(), "offer_id", offer.getId(), "rider_id", riderId,
                "assignment_id", assignment.getId()));
        return new OfferOutcome("ACCEPTED", offer.getId(), offer.getOrderId(), assignment.getId());
    }

    /** Rider declines: the reservation is released immediately and the next rider is tried. */
    public OfferOutcome decline(UUID riderId, UUID offerId, AuthPrincipal principal) {
        riderService.requireAccessible(riderId, principal);
        OfferOutcome outcome = txTemplate.execute(status -> {
            RiderOffer offer = offerRepository.findByIdForUpdate(offerId)
                    .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found"));
            if (!offer.getRiderId().equals(riderId)) {
                throw ApiException.forbidden("This offer belongs to another rider");
            }
            if (offer.getStatus() != OfferStatus.PENDING) {
                return new OfferOutcome(offer.getStatus().name(), offer.getId(), offer.getOrderId(), null);
            }
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            if (!offer.getExpiresAt().isAfter(now)) {
                expireLocked(offer, now);
                return new OfferOutcome("EXPIRED", offer.getId(), offer.getOrderId(), null);
            }
            offer.setStatus(OfferStatus.DECLINED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            releaseReservation(offer.getReservationId(), now);
            requeueJobAfterOffer(offer.getOrderId(), now, "offer declined");
            outboxService.record("ORDER", offer.getOrderId(), "OFFER_DECLINED", payload(
                    "order_id", offer.getOrderId(), "offer_id", offer.getId(), "rider_id", riderId));
            return new OfferOutcome("DECLINED", offer.getId(), offer.getOrderId(), null);
        });
        if (outcome != null && "EXPIRED".equals(outcome.status())) {
            throw ApiException.conflict("OFFER_EXPIRED", "This offer has expired and can no longer be accepted");
        }
        if (outcome != null && !"DECLINED".equals(outcome.status())) {
            throw ApiException.conflict("OFFER_NOT_ACTIVE", "Offer is " + outcome.status() + " and can no longer be declined");
        }
        return outcome;
    }

    public List<OfferSummary> listOpenOffers(UUID riderId, AuthPrincipal principal) {
        if (principal.role() == Role.ADMIN) {
            riderService.requireAccessible(riderId, principal);
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            return offerRepository.findByRiderIdAndStatusOrderByCreatedAtDesc(riderId, OfferStatus.PENDING).stream()
                    .filter(o -> o.getExpiresAt().isAfter(now))
                    .map(o -> new OfferSummary(o.getId(), o.getOrderId()))
                    .toList();
        }
        // Riders poll this endpoint frequently; one statement proves ownership and fetches open offers.
        List<Object[]> rows = offerRepository.findOpenOffersForOwner(riderId, principal.userId());
        if (rows.isEmpty()) {
            riderService.requireAccessible(riderId, principal); // throws the accurate 403 / 404
            return List.of();
        }
        List<OfferSummary> offers = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            if (row[0] != null) {
                offers.add(new OfferSummary((UUID) row[0], (UUID) row[1]));
            }
        }
        return offers;
    }

    /** Expires PENDING offers past their deadline, releases capacity and revives the job. */
    public int expireDueOffers() {
        List<RiderOffer> due = offerRepository.findByStatusAndExpiresAtLessThanEqualOrderByExpiresAt(
                OfferStatus.PENDING, OffsetDateTime.now(ZoneOffset.UTC));
        int expired = 0;
        for (RiderOffer candidate : due) {
            Boolean didExpire = txTemplate.execute(status -> {
                RiderOffer offer = offerRepository.findByIdForUpdate(candidate.getId()).orElse(null);
                if (offer == null || offer.getStatus() != OfferStatus.PENDING) {
                    return false;
                }
                OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
                if (offer.getExpiresAt().isAfter(now)) {
                    return false;
                }
                expireLocked(offer, now);
                return true;
            });
            if (Boolean.TRUE.equals(didExpire)) {
                expired++;
            }
        }
        return expired;
    }

    /** Marks a locked PENDING offer expired, frees the capacity slot and wakes the dispatch job. */
    private void expireLocked(RiderOffer offer, OffsetDateTime now) {
        offer.setStatus(OfferStatus.EXPIRED);
        offer.setRespondedAt(now);
        offerRepository.save(offer);
        releaseReservation(offer.getReservationId(), now);
        requeueJobAfterOffer(offer.getOrderId(), now, "offer expired");
        outboxService.record("ORDER", offer.getOrderId(), "OFFER_EXPIRED", payload(
                "order_id", offer.getOrderId(), "offer_id", offer.getId(), "rider_id", offer.getRiderId()));
    }

    private void releaseReservation(UUID reservationId, OffsetDateTime now) {
        reservationRepository.findById(reservationId).ifPresent(reservation -> {
            if (reservation.getStatus() == ReservationStatus.ACTIVE) {
                reservation.setStatus(ReservationStatus.RELEASED);
                reservation.setReleasedAt(now);
                reservationRepository.save(reservation);
            }
        });
    }

    private void requeueJobAfterOffer(UUID orderId, OffsetDateTime now, String reason) {
        jobRepository.findFirstByOrderIdAndStatusInOrderByCreatedAtDesc(orderId, List.of(JobStatus.WAITING_OFFER))
                .ifPresent(job -> {
                    queue.requeue(job.getId(), now, reason);
                    // Wake the worker as soon as the requeue commits so the next rider is tried immediately.
                    AfterCommit.run(() -> events.publishEvent(new DispatchWakeupEvent()));
                });
    }

    private static Map<String, Object> payload(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }
}
