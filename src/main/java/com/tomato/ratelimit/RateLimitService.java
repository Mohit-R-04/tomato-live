package com.tomato.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory token buckets keyed by "rule:subject" (subject = user id, or client IP for
 * anonymous endpoints). Single-instance accurate: Tomato Live runs as one container, and a
 * per-instance limiter has no network round trip on the hot path. For multi-instance
 * deployments the same interface can be backed by Redis counters.
 */
@Service
public class RateLimitService {

    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);

    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    public record Decision(boolean allowed, int limit, int remaining, long retryAfterSeconds) {
    }

    public Decision tryAcquire(String key, int limitPerMinute) {
        if (limitPerMinute <= 0) {
            return new Decision(true, 0, 0, 0);
        }
        TokenBucket bucket = buckets.compute(key, (k, existing) ->
                existing != null && existing.capacityPerMinute() == limitPerMinute ? existing : new TokenBucket(limitPerMinute));
        long retryAfter = bucket.tryConsume();
        int remaining = Math.max(0, bucket.remaining());
        return new Decision(retryAfter == 0, limitPerMinute, remaining, retryAfter);
    }

    /** Drops buckets that have been idle for 10 minutes so memory stays bounded by active clients. */
    @Scheduled(fixedDelay = 300_000)
    public void evictIdleBuckets() {
        int before = buckets.size();
        buckets.entrySet().removeIf(entry -> entry.getValue().idleSeconds() > 600);
        int removed = before - buckets.size();
        if (removed > 0) {
            log.debug("rate limiter evicted {} idle buckets, {} remain", removed, buckets.size());
        }
    }

    int bucketCount() {
        return buckets.size();
    }
}
