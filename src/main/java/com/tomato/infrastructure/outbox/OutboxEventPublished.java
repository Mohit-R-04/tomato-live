package com.tomato.infrastructure.outbox;

import java.util.UUID;

/** In-process delivery of an outbox event to local consumers (tracking, notifications). */
public record OutboxEventPublished(UUID eventId, String aggregateType, UUID aggregateId, String eventType, String payload) {
}
