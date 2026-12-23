package com.tomato.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.AbstractIntegrationTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentWebhookIntegrationTest extends AbstractIntegrationTest {

    private static final double LAT = 12.9716;
    private static final double LNG = 80.1000;

    private String restaurantId;
    private String customerToken;

    @BeforeAll
    void setUp() {
        JsonNode actors = createActors(0, 1, 1, LAT, LNG, 1);
        restaurantId = actors.path("restaurants").get(0).path("id").asText();
        customerToken = actors.path("customers").get(0).path("token").asText();
    }

    private String newPendingOrder() {
        ResponseEntity<String> created = createOrder(customerToken, newKey(), restaurantId, LAT, LNG, inlineItems());
        assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
        return orderId(created);
    }

    private String eventBody(String eventId, String type, String orderId, String amount) {
        return "{\"id\":\"" + eventId + "\",\"type\":\"" + type + "\",\"data\":{\"order_id\":\"" + orderId
                + "\",\"amount\":" + amount + "}}";
    }

    @Test
    void forgedAndStaleSignaturesAreRejectedWithoutSideEffects() {
        String orderId = newPendingOrder();
        String eventId = "evt-" + newKey();
        String raw = eventBody(eventId, "payment.succeeded", orderId, "450");
        long now = java.time.Instant.now().getEpochSecond();

        // Signed with the wrong secret.
        String forged = "t=" + now + ",v1=" + WebhookSignatureVerifier.hexHmacSha256("attacker-secret", now + ".", raw.getBytes());
        ResponseEntity<String> r1 = sendWebhook(raw, forged);
        assertThat(r1.getStatusCode().value()).isEqualTo(401);
        assertThat(json(r1).path("code").asText()).isEqualTo("INVALID_SIGNATURE");

        // Correctly signed but body modified after signing.
        String validForOtherBody = sign(raw, now);
        ResponseEntity<String> r2 = sendWebhook(raw.replace("450", "1"), validForOtherBody);
        assertThat(r2.getStatusCode().value()).isEqualTo(401);

        // Missing signature header.
        assertThat(sendWebhook(raw, null).getStatusCode().value()).isEqualTo(401);

        // Correctly signed but an hour old (replay of a captured request).
        ResponseEntity<String> r3 = sendWebhook(raw, sign(raw, now - 3600));
        assertThat(r3.getStatusCode().value()).isEqualTo(401);
        assertThat(json(r3).path("code").asText()).isEqualTo("SIGNATURE_EXPIRED");

        assertThat(json(getOrder(customerToken, orderId)).path("payment_status").asText()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select count(*) from payment_events where id = ?", Integer.class, eventId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from payments where order_id = ?::uuid", Integer.class, orderId)).isZero();
    }

    @Test
    void validWebhookIsProcessedExactlyOnce() {
        String orderId = newPendingOrder();
        String eventId = "evt-" + newKey();

        ResponseEntity<String> first = payOrder(orderId, new BigDecimal("450"), eventId);
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(json(first).path("status").asText()).isEqualTo("processed");
        assertThat(json(first).path("order_id").asText()).isEqualTo(orderId);
        assertThat(json(getOrder(customerToken, orderId)).path("payment_status").asText()).isEqualTo("PAID");

        // Exact replay of the same event id.
        ResponseEntity<String> replay = payOrder(orderId, new BigDecimal("450"), eventId);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(json(replay).path("status").asText()).isEqualTo("duplicate");

        // A second, different event for the already-paid order is acknowledged but not reprocessed.
        ResponseEntity<String> second = payOrder(orderId, new BigDecimal("450"), "evt-" + newKey());
        assertThat(second.getStatusCode().value()).isEqualTo(200);
        assertThat(json(second).path("status").asText()).isEqualTo("duplicate");

        assertThat(jdbc.queryForObject("select count(*) from payment_events where id = ?", Integer.class, eventId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from payments where order_id = ?::uuid", Integer.class, orderId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from outbox_events where aggregate_id = ?::uuid and event_type = 'PAYMENT_SUCCEEDED'",
                Integer.class, orderId)).isEqualTo(1);
    }

    @Test
    void amountMismatchAndUnknownOrdersAreIgnored() {
        String orderId = newPendingOrder();
        ResponseEntity<String> mismatch = payOrder(orderId, new BigDecimal("999.00"), "evt-" + newKey());
        assertThat(mismatch.getStatusCode().value()).isEqualTo(200);
        assertThat(json(mismatch).path("status").asText()).isEqualTo("ignored");
        assertThat(json(mismatch).path("reason").asText()).isEqualTo("amount_mismatch");
        assertThat(json(getOrder(customerToken, orderId)).path("payment_status").asText()).isEqualTo("PENDING");

        // After a correct payment the order becomes payable again? No: only the correct amount settles it.
        ResponseEntity<String> correct = payOrder(orderId, new BigDecimal("450.00"), "evt-" + newKey());
        assertThat(json(correct).path("status").asText()).isEqualTo("processed");

        ResponseEntity<String> unknown = payOrder(java.util.UUID.randomUUID().toString(), new BigDecimal("450"), "evt-" + newKey());
        assertThat(unknown.getStatusCode().value()).isEqualTo(200);
        assertThat(json(unknown).path("status").asText()).isEqualTo("ignored");
        assertThat(json(unknown).path("reason").asText()).isEqualTo("order_not_payable");
    }

    @Test
    void unknownEventTypeAndMalformedBodyAreHandled() {
        String orderId = newPendingOrder();
        String raw = eventBody("evt-" + newKey(), "payment.refunded", orderId, "450");
        ResponseEntity<String> ignored = sendWebhook(raw, sign(raw, java.time.Instant.now().getEpochSecond()));
        assertThat(ignored.getStatusCode().value()).isEqualTo(200);
        assertThat(json(ignored).path("status").asText()).isEqualTo("ignored");

        String broken = "{not-json";
        ResponseEntity<String> malformed = sendWebhook(broken, sign(broken, java.time.Instant.now().getEpochSecond()));
        assertThat(malformed.getStatusCode().value()).isEqualTo(400);
        assertThat(json(malformed).path("code").asText()).isEqualTo("MALFORMED_EVENT");

        // Missing required fields.
        String missingId = "{\"type\":\"payment.succeeded\",\"data\":{}}";
        ResponseEntity<String> missing = sendWebhook(missingId, sign(missingId, java.time.Instant.now().getEpochSecond()));
        assertThat(missing.getStatusCode().value()).isEqualTo(400);
    }
}
