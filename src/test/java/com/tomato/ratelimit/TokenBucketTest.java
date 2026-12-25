package com.tomato.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class TokenBucketTest {

    private static final long SECOND = 1_000_000_000L;

    @Test
    void allowsExactlyCapacityThenRejectsWithRetryAfter() {
        AtomicLong clock = new AtomicLong(0);
        TokenBucket bucket = new TokenBucket(3, clock::get);

        assertThat(bucket.tryConsume()).isZero();
        assertThat(bucket.tryConsume()).isZero();
        assertThat(bucket.tryConsume()).isZero();
        assertThat(bucket.remaining()).isZero();

        // 3 per minute = one token every 20 s
        assertThat(bucket.tryConsume()).isEqualTo(20);
        assertThat(bucket.remaining()).isZero();
    }

    @Test
    void refillsContinuouslyAndCapsAtCapacity() {
        AtomicLong clock = new AtomicLong(0);
        TokenBucket bucket = new TokenBucket(3, clock::get);
        bucket.tryConsume();
        bucket.tryConsume();
        bucket.tryConsume();
        assertThat(bucket.tryConsume()).isEqualTo(20);

        clock.addAndGet(20 * SECOND);
        assertThat(bucket.tryConsume()).isZero();
        assertThat(bucket.tryConsume()).isEqualTo(20);

        // a long idle period refills up to the cap, never beyond
        clock.addAndGet(3600 * SECOND);
        assertThat(bucket.remaining()).isEqualTo(3);
        assertThat(bucket.tryConsume()).isZero();
        assertThat(bucket.tryConsume()).isZero();
        assertThat(bucket.tryConsume()).isZero();
        assertThat(bucket.tryConsume()).isEqualTo(20);
    }

    @Test
    void retryAfterRoundsUpToWholeSeconds() {
        AtomicLong clock = new AtomicLong(0);
        TokenBucket bucket = new TokenBucket(60, clock::get); // one token per second
        for (int i = 0; i < 60; i++) {
            assertThat(bucket.tryConsume()).isZero();
        }
        assertThat(bucket.tryConsume()).isEqualTo(1);
        clock.addAndGet(500_000_000L); // half a second: still not enough for a whole token
        assertThat(bucket.tryConsume()).isEqualTo(1);
        clock.addAndGet(500_000_000L);
        assertThat(bucket.tryConsume()).isZero();
    }

    @Test
    void tracksIdleTimeForEviction() {
        AtomicLong clock = new AtomicLong(0);
        TokenBucket bucket = new TokenBucket(10, clock::get);
        clock.addAndGet(601 * SECOND);
        assertThat(bucket.idleSeconds()).isEqualTo(601);
        bucket.tryConsume();
        assertThat(bucket.idleSeconds()).isZero();
    }
}
