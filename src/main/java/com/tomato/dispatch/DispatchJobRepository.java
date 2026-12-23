package com.tomato.dispatch;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DispatchJobRepository extends JpaRepository<DispatchJob, UUID> {

    Optional<DispatchJob> findFirstByOrderIdAndStatusInOrderByCreatedAtDesc(UUID orderId, Collection<JobStatus> statuses);

    List<DispatchJob> findByOrderId(UUID orderId);
}
