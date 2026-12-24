package com.tomato.dispatch;

import com.tomato.common.util.AfterCommit;
import com.tomato.infrastructure.outbox.OutboxService;
import com.tomato.infrastructure.queue.PostgresDispatchQueue;
import com.tomato.order.DispatchPort;
import com.tomato.order.OrderQueryPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Synchronous commands the order module issues inside its own transaction. Nothing here
 * does matching work: dispatch happens later in background workers.
 */
@Service
public class DispatchService implements DispatchPort {

    private final PostgresDispatchQueue queue;
    private final RiderOfferRepository offerRepository;
    private final RiderReservationRepository reservationRepository;
    private final AssignmentRepository assignmentRepository;
    private final OrderQueryPort orderPort;
    private final OutboxService outboxService;
    private final ApplicationEventPublisher events;

    public DispatchService(PostgresDispatchQueue queue, RiderOfferRepository offerRepository,
                           RiderReservationRepository reservationRepository, AssignmentRepository assignmentRepository,
                           OrderQueryPort orderPort, OutboxService outboxService, ApplicationEventPublisher events) {
        this.events = events;
        this.queue = queue;
        this.offerRepository = offerRepository;
        this.reservationRepository = reservationRepository;
        this.assignmentRepository = assignmentRepository;
        this.orderPort = orderPort;
        this.outboxService = outboxService;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueForReadyOrder(UUID orderId) {
        // Same transaction as the READY transition: either both the status and the job exist, or neither.
        queue.enqueue(orderId);
        // After commit, wake the worker immediately (the poll tick remains the safety net).
        AfterCommit.run(() -> events.publishEvent(new DispatchWakeupEvent()));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelForOrder(UUID orderId) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        for (RiderOffer offer : offerRepository.findByOrderIdAndStatus(orderId, OfferStatus.PENDING)) {
            offer.setStatus(OfferStatus.CANCELLED);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            releaseReservation(offer.getReservationId(), now);
        }
        assignmentRepository.findFirstByOrderIdAndStatus(orderId, AssignmentStatus.ACTIVE).ifPresent(assignment -> {
            assignment.setStatus(AssignmentStatus.CANCELLED);
            assignment.setEndedAt(now);
            assignmentRepository.save(assignment);
        });
        reservationRepository.findFirstByOrderIdAndStatus(orderId, ReservationStatus.ACTIVE).ifPresent(reservation -> {
            reservation.setStatus(ReservationStatus.RELEASED);
            reservation.setReleasedAt(now);
            reservationRepository.save(reservation);
        });
        queue.completeByOrder(orderId);
        orderPort.releaseRider(orderId);
        outboxService.record("ORDER", orderId, "DISPATCH_CANCELLED", payload("order_id", orderId));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void completeForOrder(UUID orderId) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        reservationRepository.findFirstByOrderIdAndStatus(orderId, ReservationStatus.ACTIVE).ifPresent(reservation -> {
            reservation.setStatus(ReservationStatus.FULFILLED);
            reservation.setReleasedAt(now);
            reservationRepository.save(reservation);
        });
        assignmentRepository.findFirstByOrderIdAndStatus(orderId, AssignmentStatus.ACTIVE).ifPresent(assignment -> {
            assignment.setStatus(AssignmentStatus.COMPLETED);
            assignment.setEndedAt(now);
            assignmentRepository.save(assignment);
        });
        queue.completeByOrder(orderId);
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

    private static Map<String, Object> payload(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }
}
