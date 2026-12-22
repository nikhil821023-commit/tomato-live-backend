package com.tomato.live.dispatch;

import com.tomato.live.auth.AuthUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.dispatch.OfferDtos.AcceptResponse;
import com.tomato.live.dispatch.OfferDtos.OfferItem;
import com.tomato.live.dispatch.OfferDtos.OffersResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders/{riderId}/offers")
@Tag(name = "Dispatch")
public class OfferController {

    private final OfferService offers;

    public OfferController(OfferService offers) {
        this.offers = offers;
    }

    @GetMapping
    public OffersResponse list(@AuthenticationPrincipal AuthUser user, @PathVariable UUID riderId) {
        if (user.role() != Role.ADMIN) assertSelf(user, riderId);
        return new OffersResponse(offers.pending(riderId).stream()
                .map(o -> new OfferItem(o.offerId(), o.orderId(), o.expiresAt()))
                .toList());
    }

    @PostMapping("/{offerId}/accept")
    public AcceptResponse accept(@AuthenticationPrincipal AuthUser user,
                                 @PathVariable UUID riderId,
                                 @PathVariable UUID offerId) {
        assertSelf(user, riderId);
        OfferService.AcceptResult r = offers.accept(riderId, offerId);
        return new AcceptResponse(r.offerId(), r.orderId(), r.riderId(), "ACCEPTED");
    }

    private void assertSelf(AuthUser user, UUID riderId) {
        if (user.role() != Role.RIDER || !user.id().equals(riderId)) {
            throw ApiException.forbidden("Riders can only act on their own offers");
        }
    }
}