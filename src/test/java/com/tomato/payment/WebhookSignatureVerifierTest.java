package com.tomato.payment;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookSignatureVerifierTest {

    private static final String SECRET = "whsec_aiopen_r2_test";
    private static final byte[] BODY = "{\"id\":\"event-123\",\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8);
    private static final long NOW = 1_800_000_000L;

    @Test
    void acceptsCorrectlySignedPayload() {
        String header = WebhookSignatureVerifier.sign(SECRET, NOW, BODY);
        assertThat(WebhookSignatureVerifier.verify(SECRET, header, BODY, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.VALID);
    }

    @Test
    void rejectsTamperedBody() {
        String header = WebhookSignatureVerifier.sign(SECRET, NOW, BODY);
        byte[] tampered = "{\"id\":\"event-123\",\"type\":\"payment.succeeded\",\"x\":1}".getBytes(StandardCharsets.UTF_8);
        assertThat(WebhookSignatureVerifier.verify(SECRET, header, tampered, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.SIGNATURE_MISMATCH);
    }

    @Test
    void rejectsWrongSecret() {
        String header = WebhookSignatureVerifier.sign("whsec_other", NOW, BODY);
        assertThat(WebhookSignatureVerifier.verify(SECRET, header, BODY, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.SIGNATURE_MISMATCH);
    }

    @Test
    void rejectsTimestampOutsideTolerance() {
        String header = WebhookSignatureVerifier.sign(SECRET, NOW - 301, BODY);
        assertThat(WebhookSignatureVerifier.verify(SECRET, header, BODY, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.TIMESTAMP_OUT_OF_TOLERANCE);
        String future = WebhookSignatureVerifier.sign(SECRET, NOW + 400, BODY);
        assertThat(WebhookSignatureVerifier.verify(SECRET, future, BODY, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.TIMESTAMP_OUT_OF_TOLERANCE);
    }

    @Test
    void acceptsTimestampInsideTolerance() {
        String header = WebhookSignatureVerifier.sign(SECRET, NOW - 299, BODY);
        assertThat(WebhookSignatureVerifier.verify(SECRET, header, BODY, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.VALID);
    }

    @Test
    void rejectsMalformedHeaders() {
        assertThat(WebhookSignatureVerifier.verify(SECRET, null, BODY, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.MALFORMED_HEADER);
        assertThat(WebhookSignatureVerifier.verify(SECRET, "v1=abc", BODY, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.MALFORMED_HEADER);
        assertThat(WebhookSignatureVerifier.verify(SECRET, "t=abc,v1=abc", BODY, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.MALFORMED_HEADER);
        assertThat(WebhookSignatureVerifier.verify(SECRET, "t=123", BODY, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.MALFORMED_HEADER);
    }

    @Test
    void acceptsWhenAnyV1SignatureMatches() {
        String valid = WebhookSignatureVerifier.sign(SECRET, NOW, BODY);
        String validV1 = valid.substring(valid.indexOf("v1="));
        String header = "t=" + NOW + ",v1=deadbeef," + validV1;
        assertThat(WebhookSignatureVerifier.verify(SECRET, header, BODY, NOW, 300))
                .isEqualTo(WebhookSignatureVerifier.Result.VALID);
    }

    @Test
    void signatureIsHexHmacOverTimestampDotRawBody() throws Exception {
        String expected = WebhookSignatureVerifier.hexHmacSha256(SECRET, NOW + ".", BODY);
        String header = WebhookSignatureVerifier.sign(SECRET, NOW, BODY);
        assertThat(header).isEqualTo("t=" + NOW + ",v1=" + expected);
        assertThat(expected).hasSize(64);
    }
}
