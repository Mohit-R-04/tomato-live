package com.tomato.rider;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface RiderLocationRepository extends JpaRepository<RiderLocation, UUID> {
}
