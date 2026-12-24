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

    /**
     * Hot path for GET /api/riders/{id}/offers: ownership proof and open-offer lookup in ONE statement.
     * A rider with no open offers still yields one row with NULL offer columns; a non-owner yields none.
     */
    @Query(value = """
            SELECT o.id, o.order_id
              FROM riders r
              LEFT JOIN rider_offers o
                ON o.rider_id = r.id AND o.status = 'PENDING' AND o.expires_at > now()
             WHERE r.id = :riderId AND r.user_id = :userId
             ORDER BY o.created_at DESC
            """, nativeQuery = true)
    List<Object[]> findOpenOffersForOwner(@Param("riderId") UUID riderId, @Param("userId") UUID userId);
}
