package com.tomato.dispatch;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AssignmentRepository extends JpaRepository<Assignment, UUID> {

    Optional<Assignment> findFirstByOrderIdAndStatus(UUID orderId, AssignmentStatus status);

    List<Assignment> findByRiderIdAndStatus(UUID riderId, AssignmentStatus status);

    List<Assignment> findByOrderId(UUID orderId);
}
