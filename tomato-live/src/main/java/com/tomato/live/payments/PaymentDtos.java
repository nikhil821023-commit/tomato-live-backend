package com.tomato.live.payments;

import com.tomato.live.orders.OrderStatus;

import java.util.UUID;

public final class PaymentDtos {

    private PaymentDtos() {
    }

    /** result: processed | duplicate | already_paid | ignored */
    public record WebhookResponse(boolean received, String result, UUID orderId, OrderStatus orderStatus) {
    }
}