package com.tomato.tracking;

import com.tomato.common.security.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Tracking", description = "Server-Sent Events stream of order status, rider location and ETA")
public class TrackingController {

    private final TrackingService trackingService;

    public TrackingController(TrackingService trackingService) {
        this.trackingService = trackingService;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Subscribe to live tracking for an order (SSE)",
            description = "Events: snapshot (sent immediately on connect), status, location, eta. Every event carries a "
                    + "monotonically increasing id; reconnects with Last-Event-ID receive a fresh full snapshot.")
    public SseEmitter track(@PathVariable UUID id,
                            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        return trackingService.subscribe(id, SecurityUtils.current(), lastEventId);
    }
}
