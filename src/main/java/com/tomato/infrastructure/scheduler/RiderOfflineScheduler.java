package com.tomato.infrastructure.scheduler;

import com.tomato.rider.RiderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodic sweep that takes riders offline after 60 s without a location ping. */
@Component
public class RiderOfflineScheduler {

    private static final Logger log = LoggerFactory.getLogger(RiderOfflineScheduler.class);

    private final RiderService riderService;

    public RiderOfflineScheduler(RiderService riderService) {
        this.riderService = riderService;
    }

    @Scheduled(fixedDelayString = "${tomato.rider.heartbeat-scan-interval-ms:5000}")
    public void sweep() {
        try {
            int changed = riderService.markStaleRidersOffline();
            if (changed > 0) {
                log.info("marked {} rider(s) offline after heartbeat timeout", changed);
            }
        } catch (Exception ex) {
            log.warn("rider offline sweep failed: {}", ex.getMessage());
        }
    }
}
