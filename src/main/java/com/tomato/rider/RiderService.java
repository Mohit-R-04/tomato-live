package com.tomato.rider;

import com.tomato.auth.Role;
import com.tomato.common.exception.ApiException;
import com.tomato.common.security.AuthPrincipal;
import com.tomato.config.TomatoProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class RiderService {


    private final RiderRepository riderRepository;
    private final RiderLocationRepository riderLocationRepository;
    private final RiderLocationStore locationStore;
    private final TomatoProperties properties;
    private final ApplicationEventPublisher events;

    public RiderService(RiderRepository riderRepository, RiderLocationRepository riderLocationRepository,
                        RiderLocationStore locationStore, TomatoProperties properties, ApplicationEventPublisher events) {
        this.riderRepository = riderRepository;
        this.riderLocationRepository = riderLocationRepository;
        this.locationStore = locationStore;
        this.properties = properties;
        this.events = events;
    }

    @Transactional
    public Rider createProfile(UUID userId, String name, String phone, int capacity) {
        Rider rider = new Rider();
        rider.setId(UUID.randomUUID());
        rider.setUserId(userId);
        rider.setName(name);
        rider.setPhone(phone);
        rider.setCapacity(capacity);
        rider.setOnline(false);
        return riderRepository.save(rider);
    }

    @Transactional(readOnly = true)
    public Rider getById(UUID id) {
        return riderRepository.findById(id).orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found"));
    }

    @Transactional(readOnly = true)
    public Optional<Rider> findByUserId(UUID userId) {
        return riderRepository.findByUserId(userId);
    }

    @Transactional(readOnly = true)
    public boolean isOwner(UUID riderId, UUID userId) {
        return riderRepository.findById(riderId).map(r -> r.getUserId().equals(userId)).orElse(false);
    }

    @Transactional(readOnly = true)
    public Rider requireAccessible(UUID riderId, AuthPrincipal principal) {
        Rider rider = getById(riderId);
        if (principal.role() != Role.ADMIN && !rider.getUserId().equals(principal.userId())) {
            throw ApiException.forbidden("You can only act on your own rider profile");
        }
        return rider;
    }

    /**
     * Stores a location ping. Redis holds the live position and heartbeat; the durable
     * snapshot row is written at most once per configured interval per rider.
     */
    @Transactional
    public void updateLocation(UUID riderId, double lat, double lng, AuthPrincipal principal) {
        Instant now = Instant.now();
        OffsetDateTime nowOffset = OffsetDateTime.now(ZoneOffset.UTC);

        if (principal.role() == Role.ADMIN) {
            requireAccessible(riderId, principal);
            riderRepository.markOnline(riderId, nowOffset);
        } else if (riderRepository.markOnlineOwned(riderId, principal.userId(), nowOffset) == 0) {
            // Not the owner (or rider does not exist): requireAccessible throws the precise 403 / 404.
            requireAccessible(riderId, principal);
            riderRepository.markOnline(riderId, nowOffset);
        }

        // One pipelined Redis round trip records the position, the heartbeat and (when due)
        // claims the durable-snapshot slot; only then is the throttled Postgres upsert written.
        long snapshotIntervalSeconds = Math.max(1, properties.rider().locationSnapshotIntervalSeconds());
        if (locationStore.recordPingAndClaimSnapshotSlot(riderId, lat, lng, now.toEpochMilli(),
                Duration.ofSeconds(snapshotIntervalSeconds))) {
            riderLocationRepository.upsert(riderId, lat, lng);
        }
        events.publishEvent(new RiderMovedEvent(riderId, lat, lng, now));
    }

    /** Marks a rider online at a position without an HTTP caller (used by eval seeding). */
    @Transactional
    public void bringOnline(UUID riderId, double lat, double lng, OffsetDateTime at) {
        locationStore.recordPing(riderId, lat, lng, at.toInstant().toEpochMilli());
        riderRepository.markOnline(riderId, at);
        RiderLocation snapshot = riderLocationRepository.findById(riderId).orElseGet(RiderLocation::new);
        snapshot.setRiderId(riderId);
        snapshot.setLat(lat);
        snapshot.setLng(lng);
        snapshot.setUpdatedAt(at);
        riderLocationRepository.save(snapshot);
    }

    /** Takes a rider offline immediately (they stop receiving offers until their next ping). */
    @Transactional
    public void goOffline(UUID riderId, AuthPrincipal principal) {
        requireAccessible(riderId, principal);
        locationStore.remove(riderId);
        riderRepository.forceOffline(riderId, OffsetDateTime.now(ZoneOffset.UTC));
    }

    /** Nearest riders around a point that have pinged within the freshness threshold. */
    @Transactional(readOnly = true)
    public List<RiderCandidate> findCandidates(double lat, double lng) {
        return findCandidatesWithin(lat, lng, properties.dispatch().searchRadiusKm());
    }

    /** Fresh (online) riders around a point, nearest first, inside an explicit radius. */
    public List<RiderCandidate> findCandidatesWithin(double lat, double lng, double radiusKm) {
        long now = System.currentTimeMillis();
        long thresholdMs = properties.rider().offlineThresholdSeconds() * 1000L;
        return locationStore.searchNearby(lat, lng, radiusKm, properties.dispatch().maxCandidates())
                .stream()
                .filter(candidate -> locationStore.isFresh(candidate.riderId(), now, thresholdMs))
                .toList();
    }

    /** Sweeps riders whose heartbeat is older than the offline threshold. */
    @Transactional
    public int markStaleRidersOffline() {
        long cutoff = System.currentTimeMillis() - properties.rider().offlineThresholdSeconds() * 1000L;
        List<UUID> stale = locationStore.takeStaleRiders(cutoff);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        int changed = 0;
        for (UUID riderId : stale) {
            changed += riderRepository.markOffline(riderId, now);
            events.publishEvent(new RiderOfflineEvent(riderId));
        }
        return changed;
    }

    @Transactional(readOnly = true)
    public RiderLocationView locationOf(UUID riderId) {
        RiderLocation snapshot = riderLocationRepository.findById(riderId).orElse(null);
        Instant lastSeen = locationStore.lastSeen(riderId);
        if (snapshot == null && lastSeen == null) {
            return null;
        }
        return new RiderLocationView(riderId,
                snapshot != null ? snapshot.getLat() : null,
                snapshot != null ? snapshot.getLng() : null,
                lastSeen != null ? lastSeen : (snapshot != null ? snapshot.getUpdatedAt().toInstant() : null));
    }

    public record RiderLocationView(UUID riderId, Double lat, Double lng, Instant lastSeenAt) {
    }
}
