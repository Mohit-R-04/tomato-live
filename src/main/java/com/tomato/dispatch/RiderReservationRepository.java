package com.tomato.dispatch;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface RiderReservationRepository extends JpaRepository<RiderReservation, UUID> {

    @Query(value = "select count(*) from rider_reservations where rider_id = :riderId and status = 'ACTIVE'", nativeQuery = true)
    int countActiveByRider(@Param("riderId") UUID riderId);

    Optional<RiderReservation> findFirstByOrderIdAndStatus(UUID orderId, ReservationStatus status);

    @Query(value = "select count(*) from rider_reservations where rider_id = :riderId and status = 'ACTIVE' and order_id <> :orderId", nativeQuery = true)
    int countActiveByRiderExcludingOrder(@Param("riderId") UUID riderId, @Param("orderId") UUID orderId);
}
