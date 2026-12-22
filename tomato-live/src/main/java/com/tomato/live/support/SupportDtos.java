package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.live.orders.OrderStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class SupportDtos {

    private SupportDtos() {
    }

    public enum DelayCategory {
        NONE,
        PAYMENT_PENDING,
        RESTAURANT_SLOW,
        NO_RIDER_NEARBY,
        OFFERS_NOT_ACCEPTED,
        RIDER_DELAYED_TO_PICKUP,
        RIDER_OFFLINE,
        IN_TRANSIT_DELAY,
        SLOW_OVERALL
    }

    public record AskRequest(
            @JsonAlias({"message", "query", "text"}) @NotBlank @Size(max = 1000) String question,
            @JsonAlias("orderId") UUID orderId
    ) {
    }

    public record AskResponse(
            String answer,
            UUID orderId,
            OrderStatus status,
            Integer etaSeconds,
            boolean late,
            DelayCategory delayCategory,
            String source,                 // "llm" or "rules"
            List<String> toolsUsed
    ) {
    }

    public record DelayAssessment(
            UUID orderId,
            OrderStatus status,
            boolean late,
            boolean ongoing,
            DelayCategory category,
            String summary,
            Map<String, Object> evidence
    ) {
    }

    public record DelaysResponse(
            Instant generatedAt,
            int activeOrders,
            int lateOrders,
            Map<String, Long> byCategory,
            List<DelayAssessment> orders
    ) {
    }
}