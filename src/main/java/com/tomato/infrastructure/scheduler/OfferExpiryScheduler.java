package com.tomato.infrastructure.scheduler;

import com.tomato.dispatch.OfferService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Expires offers whose 30-second window has elapsed and releases the reservation. */
@Component
public class OfferExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(OfferExpiryScheduler.class);

    private final OfferService offerService;

    public OfferExpiryScheduler(OfferService offerService) {
        this.offerService = offerService;
    }

    @Scheduled(fixedDelayString = "${tomato.dispatch.expiry-sweep-interval-ms:1000}")
    public void sweep() {
        try {
            int expired = offerService.expireDueOffers();
            if (expired > 0) {
                log.info("expired {} offer(s) past their TTL", expired);
            }
        } catch (Exception ex) {
            log.warn("offer expiry sweep failed: {}", ex.getMessage());
        }
    }
}
