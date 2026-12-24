package com.tomato.rider;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

public interface RiderRepository extends JpaRepository<Rider, UUID> {

    Optional<Rider> findByUserId(UUID userId);

    /** Row-locks the rider so capacity checks and reservations are serialised per rider. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Rider r where r.id = :id")
    Optional<Rider> findByIdForUpdate(@Param("id") UUID id);

    @Modifying
    @Query("update Rider r set r.online = true, r.lastSeenAt = :now, r.updatedAt = :now where r.id = :id")
    int markOnline(@Param("id") UUID id, @Param("now") OffsetDateTime now);

    /** Hot path for location pings: marks online only if the caller owns the rider (one statement). */
    @Modifying
    @Query("update Rider r set r.online = true, r.lastSeenAt = :now, r.updatedAt = :now where r.id = :id and r.userId = :userId")
    int markOnlineOwned(@Param("id") UUID id, @Param("userId") UUID userId, @Param("now") OffsetDateTime now);

    @Modifying
    @Query("update Rider r set r.online = false, r.updatedAt = :now where r.id = :id and r.online = true")
    int markOffline(@Param("id") UUID id, @Param("now") OffsetDateTime now);

    @Modifying
    @Query("update Rider r set r.online = false, r.updatedAt = :now where r.id = :id")
    int forceOffline(@Param("id") UUID id, @Param("now") OffsetDateTime now);
}
