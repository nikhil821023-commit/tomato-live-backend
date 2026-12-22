package com.tomato.live.tracking;

import com.tomato.live.orders.OrderStatus;

import java.util.UUID;

/** The parts of an order the tracking stream cares about. */
public record OrderSnapshot(
        UUID orderId,
        OrderStatus status,
        UUID riderId,
        LatLng pickup,         // restaurant
        LatLng destination     // customer
) {
}