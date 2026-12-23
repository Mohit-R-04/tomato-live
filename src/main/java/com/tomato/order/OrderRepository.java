package com.tomato.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") UUID id);

    List<Order> findByRestaurantIdOrderByPlacedAtDesc(UUID restaurantId);

    List<Order> findByRestaurantIdAndStatusOrderByPlacedAtDesc(UUID restaurantId, OrderStatus status);

    List<Order> findByCustomerIdOrderByPlacedAtDesc(UUID customerId);

    @Query("select o from Order o where o.riderId = :riderId and o.status in (com.tomato.order.OrderStatus.READY, com.tomato.order.OrderStatus.PICKED_UP) order by o.readyAt desc")
    List<Order> findActiveByRider(@Param("riderId") UUID riderId);
}
