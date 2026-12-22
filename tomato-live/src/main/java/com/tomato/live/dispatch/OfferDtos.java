package com.tomato.live.dispatch;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OfferDtos {

    private OfferDtos() {
    }

    public record OfferItem(UUID offerId, UUID orderId, Instant expiresAt) {
    }

    public record OffersResponse(List<OfferItem> offers) {
    }

    public record AcceptResponse(UUID offerId, UUID orderId, UUID riderId, String status) {
    }
}