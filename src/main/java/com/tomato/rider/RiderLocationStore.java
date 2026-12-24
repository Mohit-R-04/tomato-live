package com.tomato.rider;

import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.connection.RedisStringCommands.SetOption;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.data.redis.domain.geo.RadiusShape;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Live rider presence in Redis.
 *
 * Writes are O(log N): one GEOADD into the geo set and one ZADD into the heartbeat
 * sorted set per ping (riders ping every ~5 s). Nearest-rider queries are a single
 * GEOSEARCH ... BYRADIUS ASC. Offline detection is a ZRANGEBYSCORE over the heartbeat
 * set, so a silent rider costs no database scan.
 */
@Component
public class RiderLocationStore {

    static final String GEO_KEY = "tomato:rider:geo";
    static final String HEARTBEAT_KEY = "tomato:rider:heartbeat";
    static final String SNAPSHOT_SLOT_PREFIX = "tomato:rider:snapshot:";

    private final StringRedisTemplate redis;

    public RiderLocationStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void recordPing(UUID riderId, double lat, double lng, long epochMillis) {
        redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), riderId.toString());
        redis.opsForZSet().add(HEARTBEAT_KEY, riderId.toString(), epochMillis);
    }

    /**
     * Hot path for location pings: GEOADD + heartbeat ZADD + snapshot-slot SET NX in ONE
     * pipelined round trip (one network latency instead of three — the difference is
     * significant when the app and Redis are in different regions).
     *
     * @return true when this ping should also write the durable snapshot row
     */
    public boolean recordPingAndClaimSnapshotSlot(UUID riderId, double lat, double lng, long epochMillis, Duration snapshotInterval) {
        byte[] geoKey = GEO_KEY.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] heartbeatKey = HEARTBEAT_KEY.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] slotKey = (SNAPSHOT_SLOT_PREFIX + riderId).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] member = riderId.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] value = "1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        List<Object> results = redis.executePipelined((RedisCallback<Object>) connection -> {
            connection.geoCommands().geoAdd(geoKey, new Point(lng, lat), member);
            connection.zSetCommands().zAdd(heartbeatKey, epochMillis, member);
            connection.stringCommands().set(slotKey, value, Expiration.seconds(Math.max(1L, snapshotInterval.toSeconds())),
                    SetOption.ifAbsent());
            return null;
        });
        return results != null && results.size() >= 3 && results.get(2) != null;
    }

    /**
     * Nearest riders around a point, ordered by ascending distance. GEOSEARCH ... BYRADIUS
     * on the GEO key; the heartbeat set is checked separately for freshness.
     */
    public List<RiderCandidate> searchNearby(double lat, double lng, double radiusKm, int limit) {
        GeoResults<GeoLocation<String>> results = redis.opsForGeo().search(
                GEO_KEY,
                GeoReference.fromCoordinate(lng, lat),
                new RadiusShape(new Distance(radiusKm, Metrics.KILOMETERS)),
                GeoSearchCommandArgs.newGeoSearchArgs().includeCoordinates().includeDistance().sortAscending().limit(limit));
        List<RiderCandidate> candidates = new ArrayList<>();
        if (results == null) {
            return candidates;
        }
        for (GeoResult<GeoLocation<String>> result : results) {
            GeoLocation<String> location = result.getContent();
            if (location == null || location.getPoint() == null) {
                continue;
            }
            double distanceMeters = result.getDistance() == null ? 0d : result.getDistance().getNormalizedValue() * 1000d;
            candidates.add(new RiderCandidate(UUID.fromString(location.getName()),
                    location.getPoint().getY(), location.getPoint().getX(), distanceMeters));
        }
        return candidates;
    }

    public boolean isFresh(UUID riderId, long nowMillis, long thresholdMillis) {
        Double score = redis.opsForZSet().score(HEARTBEAT_KEY, riderId.toString());
        return score != null && nowMillis - score.longValue() <= thresholdMillis;
    }

    public java.time.Instant lastSeen(UUID riderId) {
        Double score = redis.opsForZSet().score(HEARTBEAT_KEY, riderId.toString());
        return score == null ? null : java.time.Instant.ofEpochMilli(score.longValue());
    }

    /** Returns ids whose last heartbeat is older than the cutoff and removes them from the live set. */
    public List<UUID> takeStaleRiders(long cutoffMillis) {
        Set<String> stale = redis.opsForZSet().rangeByScore(HEARTBEAT_KEY, 0, cutoffMillis);
        if (stale == null || stale.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = stale.stream().map(UUID::fromString).toList();
        String[] members = stale.toArray(String[]::new);
        redis.opsForZSet().remove(HEARTBEAT_KEY, (Object[]) members);
        redis.opsForGeo().remove(GEO_KEY, members);
        return ids;
    }

    public void remove(UUID riderId) {
        redis.opsForZSet().remove(HEARTBEAT_KEY, riderId.toString());
        redis.opsForGeo().remove(GEO_KEY, riderId.toString());
    }

    /** Best-effort per-rider throttle so the durable snapshot is written at most once per interval. */
    public boolean tryAcquireSnapshotSlot(UUID riderId, Duration interval) {
        Boolean acquired = redis.opsForValue().setIfAbsent(SNAPSHOT_SLOT_PREFIX + riderId, "1", interval);
        return Boolean.TRUE.equals(acquired);
    }
}
