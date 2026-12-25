package com.tomato.dispatch;

import com.tomato.common.security.AuthPrincipal;
import com.tomato.common.util.GeoUtils;
import com.tomato.order.OrderQueryPort;
import com.tomato.order.OrderView;
import com.tomato.restaurant.Restaurant;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.RiderService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Bonus feature: a rider's batched route. Lists the pickup/drop-off stops for every ACTIVE
 * assignment the rider holds (one order, or two when the second was batched onto the route),
 * ordered greedily from the rider's current position with the rule that an order's pickup
 * always precedes its drop-off.
 */
@Service
public class RiderRouteService {

    private final RiderService riderService;
    private final AssignmentRepository assignmentRepository;
    private final OrderQueryPort orderPort;
    private final RestaurantService restaurantService;

    public RiderRouteService(RiderService riderService, AssignmentRepository assignmentRepository,
                             OrderQueryPort orderPort, RestaurantService restaurantService) {
        this.riderService = riderService;
        this.assignmentRepository = assignmentRepository;
        this.orderPort = orderPort;
        this.restaurantService = restaurantService;
    }

    public record RouteStop(int sequence, String type, UUID orderId, double lat, double lng,
                            Long distanceFromPreviousMeters) {
    }

    public record RouteResponse(UUID riderId, int batchSize, UUID batchId, List<RouteStop> stops) {
    }

    private record Stop(UUID orderId, String type, double lat, double lng, boolean pickup) {
    }

    public RouteResponse routeFor(UUID riderId, AuthPrincipal principal) {
        riderService.requireAccessible(riderId, principal);
        List<Assignment> active = assignmentRepository.findByRiderIdAndStatus(riderId, AssignmentStatus.ACTIVE);

        List<Stop> remaining = new ArrayList<>();
        for (Assignment assignment : active) {
            OrderView order = orderPort.findView(assignment.getOrderId()).orElse(null);
            if (order == null) {
                continue;
            }
            Restaurant restaurant = restaurantService.getById(order.restaurantId());
            remaining.add(new Stop(order.id(), "PICKUP", restaurant.getLat(), restaurant.getLng(), true));
            remaining.add(new Stop(order.id(), "DROPOFF", order.deliveryLat(), order.deliveryLng(), false));
        }

        RiderService.RiderLocationView location = riderService.locationOf(riderId);
        boolean havePosition = location != null && location.lat() != null && location.lng() != null;
        double currentLat = havePosition ? location.lat() : 0;
        double currentLng = havePosition ? location.lng() : 0;

        List<RouteStop> ordered = new ArrayList<>();
        Set<UUID> pickedUp = new HashSet<>();
        int sequence = 1;
        while (!remaining.isEmpty()) {
            Stop best = null;
            double bestDistance = Double.MAX_VALUE;
            for (Stop stop : remaining) {
                if (!stop.pickup() && !pickedUp.contains(stop.orderId())) {
                    continue; // a drop-off is only eligible after its pickup
                }
                double distance = havePosition ? GeoUtils.haversineMeters(currentLat, currentLng, stop.lat(), stop.lng()) : 0;
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = stop;
                }
            }
            if (best == null) {
                break;
            }
            remaining.remove(best);
            if (best.pickup()) {
                pickedUp.add(best.orderId());
            }
            ordered.add(new RouteStop(sequence++, best.type(), best.orderId(), best.lat(), best.lng(),
                    havePosition ? Math.round(bestDistance) : null));
            currentLat = best.lat();
            currentLng = best.lng();
            havePosition = true;
        }

        UUID batchId = active.stream().map(Assignment::getBatchId).filter(Objects::nonNull).findFirst().orElse(null);
        return new RouteResponse(riderId, active.size(), batchId, ordered);
    }
}
