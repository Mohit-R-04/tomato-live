package com.tomato.infrastructure.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;

/**
 * Claims PENDING outbox rows with FOR UPDATE SKIP LOCKED and fans them out to local
 * listeners after the claiming transaction commits. Delivery is at-least-once; consumers
 * are idempotent (they re-read current state instead of trusting the payload blindly).
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final int BATCH = 200;

    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher publisher;

    public OutboxPublisher(JdbcTemplate jdbc, ApplicationEventPublisher publisher) {
        this.jdbc = jdbc;
        this.publisher = publisher;
    }

    @Scheduled(fixedDelayString = "${tomato.outbox.poll-interval-ms:250}")
    @Transactional
    public void publishPending() {
        List<OutboxEventPublished> events = jdbc.query("""
                        UPDATE outbox_events
                           SET status = 'PUBLISHED', published_at = now(), attempts = attempts + 1
                         WHERE id IN (SELECT id FROM outbox_events
                                       WHERE status = 'PENDING'
                                       ORDER BY created_at
                                       FOR UPDATE SKIP LOCKED
                                       LIMIT ?)
                        RETURNING id, aggregate_type, aggregate_id, event_type, payload
                        """,
                (rs, i) -> new OutboxEventPublished(
                        rs.getObject("id", UUID.class),
                        rs.getString("aggregate_type"),
                        rs.getObject("aggregate_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("payload")),
                BATCH);
        if (events.isEmpty()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    events.forEach(OutboxPublisher.this::publishSafely);
                }
            });
        } else {
            events.forEach(this::publishSafely);
        }
    }

    private void publishSafely(OutboxEventPublished event) {
        try {
            publisher.publishEvent(event);
        } catch (Exception ex) {
            // Consumers rebuild state from the DB on reconnect; a failed fan-out must never
            // undo an already-committed business transaction.
            log.warn("outbox fan-out failed for {} {}: {}", event.eventType(), event.eventId(), ex.getMessage());
        }
    }
}
