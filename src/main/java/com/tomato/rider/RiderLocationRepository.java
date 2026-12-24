package com.tomato.rider;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

public interface RiderLocationRepository extends JpaRepository<RiderLocation, UUID> {

    /** Single-statement snapshot write, replacing SELECT + INSERT/UPDATE on the ping path. */
    @Modifying
    @Query(value = """
            INSERT INTO rider_locations (rider_id, lat, lng, updated_at)
            VALUES (:riderId, :lat, :lng, now())
            ON CONFLICT (rider_id) DO UPDATE
               SET lat = EXCLUDED.lat, lng = EXCLUDED.lng, updated_at = EXCLUDED.updated_at
            """, nativeQuery = true)
    void upsert(@Param("riderId") UUID riderId, @Param("lat") double lat, @Param("lng") double lng);
}
