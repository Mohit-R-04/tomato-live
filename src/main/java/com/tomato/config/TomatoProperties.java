package com.tomato.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

/**
 * Single typed home for all tunables. Every value can be overridden through environment
 * variables (see application.yml) so the same image runs in dev, CI and free-tier hosting.
 */
@ConfigurationProperties(prefix = "tomato")
public record TomatoProperties(
        @DefaultValue Jwt jwt,
        @DefaultValue Payment payment,
        @DefaultValue Eval eval,
        @DefaultValue Dispatch dispatch,
        @DefaultValue Rider rider,
        @DefaultValue Tracking tracking,
        @DefaultValue Support support,
        @DefaultValue Gemini gemini,
        @DefaultValue Cors cors,
        @DefaultValue Delivery delivery) {

    public record Jwt(@DefaultValue("tomato-live-development-secret-key-change-me-0123456789abcdef") String secret,
                      @DefaultValue("PT24H") Duration accessTokenTtl) {
    }

    public record Payment(@DefaultValue("whsec_aiopen_r2_test") String webhookSecret,
                          @DefaultValue("300") long timestampToleranceSeconds) {
    }

    public record Eval(@DefaultValue("false") boolean enabled) {
    }

    public record Dispatch(@DefaultValue("30") int offerTtlSeconds,
                           @DefaultValue("5") double searchRadiusKm,
                           @DefaultValue("50") int maxCandidates,
                           @DefaultValue("30") int maxAttempts,
                           @DefaultValue("3") int retryBackoffSeconds,
                           @DefaultValue("100") long pollIntervalMs,
                           @DefaultValue("8") int workerThreads,
                           @DefaultValue("15") int lockDurationSeconds,
                           @DefaultValue("16") int batchSize,
                           @DefaultValue("true") boolean batchEnabled,
                           @DefaultValue("1.5") double batchMaxDistanceKm,
                           @DefaultValue("0.5") double batchBonus,
                           @DefaultValue("true") boolean surgeEnabled,
                           @DefaultValue("3.0") double surgeMaxMultiplier,
                           @DefaultValue("1.1") double surgeZoneKm) {
    }

    public record Rider(@DefaultValue("60") int offlineThresholdSeconds,
                        @DefaultValue("5000") long heartbeatScanIntervalMs,
                        @DefaultValue("30") int locationSnapshotIntervalSeconds) {
    }

    public record Tracking(@DefaultValue("6.5") double etaSpeedMps,
                           @DefaultValue("120") int pickupBufferSeconds,
                           @DefaultValue("1000") long locationBroadcastMinIntervalMs,
                           @DefaultValue("15000") long heartbeatIntervalMs,
                           @DefaultValue("1800000") long emitterTimeoutMs) {
    }

    public record Support(@DefaultValue("4") int maxToolRounds) {
    }

    public record Gemini(@DefaultValue("") String apiKey,
                         @DefaultValue("gemini-3.5-flash-lite") String model,
                         @DefaultValue("https://generativelanguage.googleapis.com/v1beta") String baseUrl,
                         @DefaultValue("12000") int timeoutMs,
                         @DefaultValue("20000") int totalTimeoutMs) {
    }

    public record Cors(@DefaultValue("*") List<String> allowedOrigins) {
    }

    public record Delivery(@DefaultValue("30.00") BigDecimal fee,
                           @DefaultValue("INR") String currency) {
    }
}
