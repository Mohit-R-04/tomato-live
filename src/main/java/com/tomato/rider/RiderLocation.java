package com.tomato.rider;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;

/** Durable snapshot of a rider's latest position. Redis GEO is the live read path. */
@Entity
@Table(name = "rider_locations")
@Getter
@Setter
@NoArgsConstructor
public class RiderLocation {

    @Id
    @Column(name = "rider_id")
    private java.util.UUID riderId;

    @Column(nullable = false)
    private double lat;

    @Column(nullable = false)
    private double lng;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;
}
