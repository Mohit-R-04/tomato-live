package com.tomato.rider;

import com.tomato.common.security.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Rider presence, location pings and profile")
public class RiderController {

    private final RiderService riderService;

    public RiderController(RiderService riderService) {
        this.riderService = riderService;
    }

    public record LocationRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng) {
    }

    public record RiderView(UUID id, String name, int capacity, boolean online, OffsetDateTime lastSeenAt) {
    }

    public record AvailabilityRequest(@NotNull Boolean online) {
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Report the rider's current position (riders ping about every 5 seconds)")
    public ResponseEntity<RiderService.RiderLocationView> updateLocation(@PathVariable UUID id, @Valid @RequestBody LocationRequest request) {
        riderService.updateLocation(id, request.lat(), request.lng(), SecurityUtils.current());
        return ResponseEntity.accepted().body(riderService.locationOf(id));
    }

    @GetMapping("/{id}/location")
    @Operation(summary = "Latest known location for a rider")
    public ResponseEntity<RiderService.RiderLocationView> getLocation(@PathVariable UUID id) {
        RiderService.RiderLocationView view = riderService.locationOf(id);
        return view == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(view);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Rider profile")
    public RiderView get(@PathVariable UUID id) {
        Rider rider = riderService.getById(id);
        return new RiderView(rider.getId(), rider.getName(), rider.getCapacity(), rider.isOnline(), rider.getLastSeenAt());
    }

    @PostMapping("/{id}/availability")
    @Operation(summary = "Take a rider offline. Coming back online requires a location ping.")
    public RiderView setAvailability(@PathVariable UUID id, @Valid @RequestBody AvailabilityRequest request) {
        var principal = SecurityUtils.current();
        if (!request.online()) {
            riderService.goOffline(id, principal);
        } else {
            riderService.requireAccessible(id, principal);
        }
        Rider rider = riderService.getById(id);
        return new RiderView(rider.getId(), rider.getName(), rider.getCapacity(), rider.isOnline(), rider.getLastSeenAt());
    }
}
