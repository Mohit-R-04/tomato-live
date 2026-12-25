package com.tomato.dispatch;

import com.tomato.common.security.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders/{id}/route")
@Tag(name = "Dispatch")
public class RiderRouteController {

    private final RiderRouteService routeService;

    public RiderRouteController(RiderRouteService routeService) {
        this.routeService = routeService;
    }

    @GetMapping
    @Operation(summary = "The rider's current route: pickup and drop-off stops for every active assignment, "
            + "including a second order batched onto the same route (pickup always before drop-off)")
    public RiderRouteService.RouteResponse route(@PathVariable UUID id) {
        return routeService.routeFor(id, SecurityUtils.current());
    }
}
