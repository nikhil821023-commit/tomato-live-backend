package com.tomato.live.support;

import com.tomato.live.orders.OrderStatus;
import com.tomato.live.tracking.LatLng;
import com.tomato.live.tracking.TrackingDtos.RiderPoint;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Everything the support tools and the delay classifier know about one order. All of it is read from real data. */
public record OrderFacts(
        UUID orderId,
        UUID customerId,
        UUID riderId,
        OrderStatus status,
        boolean paid,
        BigDecimal total,
        int itemCount,
        Instant createdAt,
        Map<OrderStatus, Instant> reached,     // first time each status was reached
        Instant assignedAt,                    // when a rider accepted
        int offersSent,
        int offersExpired,
        int offersDeclined,
        boolean offerPending,
        RiderPoint rider,                      // null if no rider assigned
        LatLng pickup,
        LatLng destination,
        Integer etaSeconds,
        String etaStage
) {
}