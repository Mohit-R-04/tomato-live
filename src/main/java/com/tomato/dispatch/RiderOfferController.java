package com.tomato.dispatch;

import com.tomato.common.security.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders/{id}/offers")
@Tag(name = "Dispatch", description = "Rider offers and offer acceptance")
public class RiderOfferController {

    private final OfferService offerService;

    public RiderOfferController(OfferService offerService) {
        this.offerService = offerService;
    }

    public record OffersResponse(List<OfferView> offers) {
    }

    public record OfferView(String offerId, String orderId) {
    }

    public record AcceptResponse(String status, UUID offerId, UUID orderId, UUID assignmentId) {
    }

    @GetMapping
    @Operation(summary = "Open offers for this rider")
    public OffersResponse offers(@PathVariable UUID id) {
        List<OfferView> offers = offerService.listOpenOffers(id, SecurityUtils.current()).stream()
                .map(o -> new OfferView(o.offerId().toString(), o.orderId().toString()))
                .toList();
        return new OffersResponse(offers);
    }

    @PostMapping("/{offerId}/accept")
    @Operation(summary = "Accept an offer within its 30 second window",
            description = "Rejected with 409 OFFER_EXPIRED if the window elapsed. Idempotent if this rider already accepted.")
    public AcceptResponse accept(@PathVariable UUID id, @PathVariable UUID offerId) {
        OfferService.OfferOutcome outcome = offerService.accept(id, offerId, SecurityUtils.current());
        return new AcceptResponse(outcome.status(), outcome.offerId(), outcome.orderId(), outcome.assignmentId());
    }

    @PostMapping("/{offerId}/decline")
    @Operation(summary = "Decline an offer; capacity is released and the next rider is tried immediately")
    public AcceptResponse decline(@PathVariable UUID id, @PathVariable UUID offerId) {
        OfferService.OfferOutcome outcome = offerService.decline(id, offerId, SecurityUtils.current());
        return new AcceptResponse(outcome.status(), outcome.offerId(), outcome.orderId(), null);
    }
}
