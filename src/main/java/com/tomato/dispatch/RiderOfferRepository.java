package com.tomato.dispatch;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RiderOfferRepository extends JpaRepository<RiderOffer, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from RiderOffer o where o.id = :id")
    Optional<RiderOffer> findByIdForUpdate(@Param("id") UUID id);

    List<RiderOffer> findByRiderIdAndStatusOrderByCreatedAtDesc(UUID riderId, OfferStatus status);

    List<RiderOffer> findByOrderIdAndStatus(UUID orderId, OfferStatus status);

    boolean existsByOrderIdAndStatus(UUID orderId, OfferStatus status);

    boolean existsByOrderIdAndRiderId(UUID orderId, UUID riderId);

    @Query("select o.riderId from RiderOffer o where o.orderId = :orderId")
    List<UUID> findOfferedRiderIds(@Param("orderId") UUID orderId);

    List<RiderOffer> findByStatusAndExpiresAtLessThanEqualOrderByExpiresAt(OfferStatus status, OffsetDateTime cutoff);

    long countByOrderId(UUID orderId);
}
