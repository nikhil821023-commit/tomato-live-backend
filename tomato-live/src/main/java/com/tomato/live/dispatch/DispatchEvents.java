package com.tomato.live.dispatch;

import java.time.Instant;
import java.util.UUID;

public final class DispatchEvents {

    private DispatchEvents() {
    }

    public record OfferCreated(UUID offerId, UUID orderId, UUID riderId, Instant expiresAt) {
    }

    public record OrderAssigned(UUID orderId, UUID riderId) {
    }
}