package com.tomato.payment;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Stripe-style webhook signature check: header {@code t=<unix seconds>,v1=<hex>}, where
 * v1 = hex(HMAC-SHA256(secret, "<t>.<raw body>")). Comparison is constant-time and the
 * timestamp must be inside the tolerance window to stop replay of old captures.
 */
public final class WebhookSignatureVerifier {

    public enum Result {
        VALID,
        MALFORMED_HEADER,
        TIMESTAMP_OUT_OF_TOLERANCE,
        SIGNATURE_MISMATCH
    }

    private WebhookSignatureVerifier() {
    }

    public static Result verify(String secret, String signatureHeader, byte[] rawBody, long nowEpochSeconds, long toleranceSeconds) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            return Result.MALFORMED_HEADER;
        }
        Long timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : signatureHeader.split(",")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if ("t".equals(key)) {
                try {
                    timestamp = Long.parseLong(value);
                } catch (NumberFormatException ex) {
                    return Result.MALFORMED_HEADER;
                }
            } else if ("v1".equals(key)) {
                signatures.add(value);
            }
        }
        if (timestamp == null || signatures.isEmpty()) {
            return Result.MALFORMED_HEADER;
        }
        if (Math.abs(nowEpochSeconds - timestamp) > toleranceSeconds) {
            return Result.TIMESTAMP_OUT_OF_TOLERANCE;
        }
        String expected = hexHmacSha256(secret, timestamp + "." , rawBody);
        byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
        boolean matched = false;
        for (String candidate : signatures) {
            // Evaluate every candidate so timing does not leak which one matched.
            matched |= MessageDigest.isEqual(expectedBytes, candidate.toLowerCase().getBytes(StandardCharsets.UTF_8));
        }
        return matched ? Result.VALID : Result.SIGNATURE_MISMATCH;
    }

    /** Test helper: produce the header a legitimate provider would send. */
    public static String sign(String secret, long timestamp, byte[] rawBody) {
        return "t=" + timestamp + ",v1=" + hexHmacSha256(secret, timestamp + ".", rawBody);
    }

    static String hexHmacSha256(String secret, String prefix, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(prefix.getBytes(StandardCharsets.UTF_8));
            byte[] digest = mac.doFinal(rawBody);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }
}
