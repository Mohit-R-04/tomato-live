package com.tomato.dispatch;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AssignmentRepository extends JpaRepository<Assignment, UUID> {

    Optional<Assignment> findFirstByOrderIdAndStatus(UUID orderId, AssignmentStatus status);

    List<Assignment> findByRiderIdAndStatus(UUID riderId, AssignmentStatus status);

    List<Assignment> findByOrderId(UUID orderId);

    /**
     * One query for the whole candidate list: each rider's capacity plus every ACTIVE
     * assignment (rider_id, order_id) they currently hold. Used by batching eligibility.
     */
    @Query(value = """
            SELECT a.rider_id, r.capacity, a.order_id
              FROM assignments a
              JOIN riders r ON r.id = a.rider_id
             WHERE a.status = 'ACTIVE'
               AND a.rider_id IN (:riderIds)
            """, nativeQuery = true)
    List<Object[]> activeAssignmentsWithCapacity(@Param("riderIds") Collection<UUID> riderIds);
}
