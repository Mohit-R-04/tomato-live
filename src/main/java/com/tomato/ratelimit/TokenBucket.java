package com.tomato.ratelimit;

import java.util.function.LongSupplier;

/**
 * Classic token bucket: {@code capacityPerMinute} tokens, refilled continuously at
 * {@code capacityPerMinute / 60} tokens per second. One lock per bucket; buckets are sharded
 * by key in {@link RateLimitService}.
 */
final class TokenBucket {

    private final int capacityPerMinute;
    private final double refillPerSecond;
    private final LongSupplier nanoClock;
    private double tokens;
    private long lastRefillNanos;
    private volatile long lastAccessNanos;

    TokenBucket(int capacityPerMinute) {
        this(capacityPerMinute, System::nanoTime);
    }

    TokenBucket(int capacityPerMinute, LongSupplier nanoClock) {
        this.capacityPerMinute = capacityPerMinute;
        this.refillPerSecond = capacityPerMinute / 60.0;
        this.nanoClock = nanoClock;
        this.tokens = capacityPerMinute;
        this.lastRefillNanos = nanoClock.getAsLong();
        this.lastAccessNanos = this.lastRefillNanos;
    }

    int capacityPerMinute() {
        return capacityPerMinute;
    }

    /** @return 0 when the request is allowed, otherwise the whole seconds to wait before retrying. */
    synchronized long tryConsume() {
        refill();
        long now = nanoClock.getAsLong();
        lastAccessNanos = now;
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return 0;
        }
        double missing = 1.0 - tokens;
        return Math.max(1, (long) Math.ceil(missing / refillPerSecond));
    }

    synchronized int remaining() {
        refill();
        return (int) Math.floor(tokens);
    }

    long idleSeconds() {
        return (nanoClock.getAsLong() - lastAccessNanos) / 1_000_000_000L;
    }

    private void refill() {
        long now = nanoClock.getAsLong();
        long elapsed = now - lastRefillNanos;
        if (elapsed > 0) {
            tokens = Math.min(capacityPerMinute, tokens + (elapsed / 1_000_000_000.0) * refillPerSecond);
            lastRefillNanos = now;
        }
    }
}
