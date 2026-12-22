package com.tomato.live.orders;

import java.util.UUID;

/**
 * Published inside the transaction on every status change.
 * Phase 4 (dispatch) listens for READY, Phase 5 (tracking) for everything.
 */
public record OrderStatusChangedEvent(UUID orderId, OrderStatus from, OrderStatus to) {
}