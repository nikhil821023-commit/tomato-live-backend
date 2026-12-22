package com.tomato.live.tracking;

import com.tomato.live.orders.OrderStatus;

import java.time.Instant;
import java.util.UUID;

public final class TrackingDtos {

    private TrackingDtos() {
    }

    public record RiderPoint(UUID id, Double lat, Double lng, Instant updatedAt, boolean online) {
    }

    /**
     * Every SSE event carries this full body (JSON, snake_case).
     * type: snapshot | status | location
     */
    public record TrackEvent(
            String type,
            UUID orderId,
            OrderStatus status,
            RiderPoint rider,
            LatLng pickup,
            LatLng destination,
            Integer etaSeconds,
            Instant etaAt,
            String etaStage,
            Instant at
    ) {
    }
}