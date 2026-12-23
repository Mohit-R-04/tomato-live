package com.tomato.tracking;

import com.tomato.config.TomatoProperties;
import com.tomato.order.OrderStatus;
import com.tomato.order.OrderView;
import com.tomato.restaurant.Restaurant;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.RiderService;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * Computes ETA for an order from real data only: the rider's last ping (or the restaurant
 * location when no rider is assigned yet), the drop-off point and an assumed average speed.
 */
@Service
public class EtaService {

    private final RiderService riderService;
    private final RestaurantService restaurantService;
    private final TomatoProperties properties;

    public EtaService(RiderService riderService, RestaurantService restaurantService, TomatoProperties properties) {
        this.riderService = riderService;
        this.restaurantService = restaurantService;
        this.properties = properties;
    }

    public EtaResult compute(OrderView order) {
        double speed = properties.tracking().etaSpeedMps();
        double pickupBuffer = order.status() == OrderStatus.READY ? properties.tracking().pickupBufferSeconds() : 0;

        if (order.status() == OrderStatus.DELIVERED) {
            return new EtaResult(0, 0d, "completed", null, null, null, order.riderId() == null ? null : order.riderId().toString(), null);
        }
        if (order.status() == OrderStatus.CANCELLED) {
            return new EtaResult(null, null, "cancelled", null, null, null, null, null);
        }

        if (order.riderId() != null) {
            RiderService.RiderLocationView location = riderService.locationOf(order.riderId());
            if (location != null && location.lat() != null && location.lng() != null) {
                double distance = EtaCalculator.distanceMeters(location.lat(), location.lng(), order.deliveryLat(), order.deliveryLng());
                int eta = EtaCalculator.etaSeconds(distance, speed, (int) pickupBuffer);
                return new EtaResult(eta, distance, "straight_line_distance/assumed_speed",
                        location.lat(), location.lng(), location.lastSeenAt(), order.riderId().toString(),
                        "Approximate: great-circle distance at " + speed + " m/s, not road routing");
            }
        }

        Restaurant restaurant = restaurantService.getById(order.restaurantId());
        double distance = EtaCalculator.distanceMeters(restaurant.getLat(), restaurant.getLng(), order.deliveryLat(), order.deliveryLng());
        int eta = EtaCalculator.etaSeconds(distance, speed, properties.tracking().pickupBufferSeconds());
        return new EtaResult(eta, distance, "straight_line_distance/assumed_speed",
                null, null, Instant.now(), null,
                "Approximate: restaurant to drop-off great-circle distance plus pickup buffer, not road routing");
    }
}
