package com.tomato.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.exception.ApiException;
import com.tomato.config.TomatoProperties;
import com.tomato.order.OrderQueryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Webhook handling: verify HMAC over the exact raw body, reject stale timestamps, then
 * deduplicate on the provider event id (primary key on payment_events) and settle the
 * order inside one transaction. Unknown orders, unknown types and amount mismatches are
 * acknowledged but never mutate payment state.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentEventRepository eventRepository;
    private final PaymentRepository paymentRepository;
    private final OrderQueryPort orderPort;
    private final TomatoProperties properties;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;

    public PaymentService(PaymentEventRepository eventRepository, PaymentRepository paymentRepository,
                          OrderQueryPort orderPort, TomatoProperties properties, ObjectMapper objectMapper,
                          PlatformTransactionManager transactionManager) {
        this.eventRepository = eventRepository;
        this.paymentRepository = paymentRepository;
        this.orderPort = orderPort;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    public record WebhookResult(boolean received, String eventId, String status, UUID orderId, String reason) {
    }

    public WebhookResult handle(String rawBody, String signatureHeader) {
        byte[] rawBytes = rawBody == null ? new byte[0] : rawBody.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        WebhookSignatureVerifier.Result verification = WebhookSignatureVerifier.verify(
                properties.payment().webhookSecret(), signatureHeader, rawBytes,
                Instant.now().getEpochSecond(), properties.payment().timestampToleranceSeconds());
        if (verification != WebhookSignatureVerifier.Result.VALID) {
            throw switch (verification) {
                case MALFORMED_HEADER -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Malformed X-Signature header");
                case TIMESTAMP_OUT_OF_TOLERANCE -> new ApiException(HttpStatus.UNAUTHORIZED, "SIGNATURE_EXPIRED", "Webhook timestamp is outside the tolerance window");
                default -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Webhook signature verification failed");
            };
        }

        WebhookPayload payload = parse(rawBody);
        try {
            WebhookResult result = txTemplate.execute(status -> process(payload, rawBody));
            return result == null ? new WebhookResult(true, payload.id(), "ignored", payload.orderId(), "no_outcome") : result;
        } catch (DataIntegrityViolationException duplicate) {
            // payment_events.id is the primary key: a second delivery of the same event lands here.
            log.info("duplicate payment webhook event {} ignored", payload.id());
            return new WebhookResult(true, payload.id(), "duplicate", payload.orderId(), "event_already_processed");
        }
    }

    private WebhookResult process(WebhookPayload payload, String rawBody) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        PaymentEvent event = new PaymentEvent();
        event.setId(payload.id());
        event.setType(payload.type());
        event.setOrderId(payload.orderId());
        event.setAmount(payload.amount());
        event.setPayload(rawBody);
        event.setReceivedAt(now);

        if (!"payment.succeeded".equals(payload.type())) {
            event.setOutcome("IGNORED_UNKNOWN_TYPE");
            event.setProcessedAt(now);
            eventRepository.saveAndFlush(event);
            return new WebhookResult(true, payload.id(), "ignored", payload.orderId(), "unsupported_event_type");
        }
        if (payload.orderId() == null || payload.amount() == null) {
            event.setOutcome("IGNORED_MALFORMED");
            event.setProcessedAt(now);
            eventRepository.saveAndFlush(event);
            return new WebhookResult(true, payload.id(), "ignored", payload.orderId(), "malformed_event_data");
        }

        OrderQueryPort.PaymentResult result = orderPort.markPaid(payload.orderId(), payload.amount(), payload.id());
        switch (result) {
            case MARKED_PAID -> {
                Payment payment = paymentRepository.findByOrderId(payload.orderId()).orElseGet(Payment::new);
                payment.setOrderId(payload.orderId());
                payment.setAmount(payload.amount());
                payment.setStatus(Payment.SUCCEEDED);
                payment.setProviderEventId(payload.id());
                payment.setPaidAt(now);
                paymentRepository.save(payment);
                event.setOutcome("PROCESSED");
                event.setProcessedAt(now);
                eventRepository.saveAndFlush(event);
                return new WebhookResult(true, payload.id(), "processed", payload.orderId(), null);
            }
            case ALREADY_PAID -> {
                event.setOutcome("ALREADY_PAID");
                event.setProcessedAt(now);
                eventRepository.saveAndFlush(event);
                return new WebhookResult(true, payload.id(), "duplicate", payload.orderId(), "order_already_paid");
            }
            case AMOUNT_MISMATCH -> {
                log.warn("payment event {} amount {} does not match order {}", payload.id(), payload.amount(), payload.orderId());
                event.setOutcome("AMOUNT_MISMATCH");
                event.setProcessedAt(now);
                eventRepository.saveAndFlush(event);
                return new WebhookResult(true, payload.id(), "ignored", payload.orderId(), "amount_mismatch");
            }
            default -> {
                event.setOutcome("ORDER_NOT_PAYABLE");
                event.setProcessedAt(now);
                eventRepository.saveAndFlush(event);
                return new WebhookResult(true, payload.id(), "ignored", payload.orderId(), "order_not_payable");
            }
        }
    }

    private WebhookPayload parse(String rawBody) {
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            String id = root.path("id").asText(null);
            String type = root.path("type").asText(null);
            if (id == null || id.isBlank() || type == null || type.isBlank()) {
                throw ApiException.badRequest("MALFORMED_EVENT", "Webhook body requires id and type");
            }
            JsonNode data = root.path("data");
            UUID orderId = null;
            if (data.hasNonNull("order_id")) {
                try {
                    orderId = UUID.fromString(data.get("order_id").asText());
                } catch (IllegalArgumentException ex) {
                    throw ApiException.badRequest("MALFORMED_EVENT", "data.order_id must be a UUID");
                }
            }
            BigDecimal amount = data.hasNonNull("amount") ? data.get("amount").decimalValue() : null;
            return new WebhookPayload(id, type, orderId, amount);
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.badRequest("MALFORMED_EVENT", "Webhook body is not valid JSON");
        }
    }

    private record WebhookPayload(String id, String type, UUID orderId, BigDecimal amount) {
    }
}
