package com.tomato.ratelimit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitServiceTest {

    @Test
    void bucketsAreIsolatedPerKey() {
        RateLimitService service = new RateLimitService();
        for (int i = 0; i < 5; i++) {
            assertThat(service.tryAcquire("orders:user-a", 5).allowed()).isTrue();
        }
        RateLimitService.Decision blocked = service.tryAcquire("orders:user-a", 5);
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.retryAfterSeconds()).isPositive();

        // another user is unaffected
        assertThat(service.tryAcquire("orders:user-b", 5).allowed()).isTrue();
        assertThat(service.bucketCount()).isEqualTo(2);
    }

    @Test
    void reportsLimitAndRemainingOnEveryDecision() {
        RateLimitService service = new RateLimitService();
        RateLimitService.Decision first = service.tryAcquire("k", 3);
        assertThat(first.allowed()).isTrue();
        assertThat(first.limit()).isEqualTo(3);
        assertThat(first.remaining()).isEqualTo(2);

        service.tryAcquire("k", 3);
        RateLimitService.Decision third = service.tryAcquire("k", 3);
        assertThat(third.remaining()).isZero();
        RateLimitService.Decision fourth = service.tryAcquire("k", 3);
        assertThat(fourth.allowed()).isFalse();
        assertThat(fourth.remaining()).isZero();
    }

    @Test
    void zeroLimitDisablesTheRule() {
        RateLimitService service = new RateLimitService();
        for (int i = 0; i < 50; i++) {
            assertThat(service.tryAcquire("anything", 0).allowed()).isTrue();
        }
        assertThat(service.bucketCount()).isZero();
    }

    @Test
    void changingTheLimitStartsAFreshBucket() {
        RateLimitService service = new RateLimitService();
        service.tryAcquire("k", 1);
        assertThat(service.tryAcquire("k", 1).allowed()).isFalse();
        // a different rule limit for the same key gets a new bucket at the new capacity
        RateLimitService.Decision wider = service.tryAcquire("k", 10);
        assertThat(wider.allowed()).isTrue();
        assertThat(wider.limit()).isEqualTo(10);
    }
}
